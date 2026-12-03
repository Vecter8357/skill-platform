"""Regression for the external host and Python Skill invocation against a real Platform process."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import sys
import tempfile
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Thread
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen


class ModelFixture(BaseHTTPRequestHandler):
    def do_GET(self):
        capability = self.path.rsplit("/", 1)[-1]
        if capability not in {"fixture.docs.search", "fixture.docs.read"}:
            self.send_error(404)
            return
        field = "title" if capability.endswith(".search") else "documentId"
        schema = {"type": "object", "properties": {field: {"type": "string"}}, "required": [field]}
        contract = {"id": capability, "version": 1, "effect": "READ_ONLY", "enabled": True,
                    "inputSchema": schema, "outputSchema": schema}
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(json.dumps(contract).encode())

    def do_POST(self):
        content = bytearray()
        if self.headers.get("Transfer-Encoding") == "chunked":
            while size := int(self.rfile.readline().split(b";", 1)[0], 16):
                content.extend(self.rfile.read(size))
                self.rfile.readline()
            self.rfile.readline()
        else:
            content.extend(self.rfile.read(int(self.headers["Content-Length"])))
        request = json.loads(content)
        assert self.path == "/v1/chat/completions" and request["temperature"] == 0
        evidence = json.loads(request["messages"][1]["content"])
        assert "raw fixture content" not in json.dumps(evidence)
        first = evidence["samples"][0][0]["label"]
        draft = {"safe": True, "summary": "Normalize whitespace", "validation": "Check normalized output",
                 "fallback": "Confirm the input type", "rules": [{"condition": "Text contains redundant whitespace",
                 "action": "Run the normalization tool", "evidence": [first]}]}
        reply = json.dumps({"choices": [{"message": {"content": json.dumps(draft)}}]}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(reply)

    def log_message(self, *_):
        pass


def call(base, route, token=None, payload=None, expected=200, method=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    data = None if payload is None else json.dumps(payload).encode("utf-8")
    request = Request(base + route, data=data, headers=headers, method=method)
    try:
        with urlopen(request, timeout=7) as response:
            assert response.status == expected, (route, response.status)
            body = response.read()
            return json.loads(body) if body else None
    except HTTPError as error:
        if error.code != expected:
            raise AssertionError((route, error.code, error.read().decode(errors="replace"))) from error


def publish_fixture(base, admin):
    schema = {"type": "object", "properties": {"text": {"type": "string"}}, "required": ["text"]}
    event = {
        "eventId": "fixture-event", "rootRequestId": "fixture-root", "origin": "DAG",
        "status": "COMPLETED", "finishReason": "END_REACHED", "outputValidated": True,
        "intent": "normalize-text-whitespace", "allowedCapabilities": ["text.normalize"],
        "inputSchema": schema, "outputSchema": schema,
        "workflow": {"nodes": [{"id": "normalize", "kind": "CAPABILITY", "target": "text.normalize",
                                "version": 1, "effect": "READ_ONLY", "after": [],
                                "bindings": {"text": "input.text"}}],
                     "output": {"text": "nodes.normalize.text"}},
        "receipts": [{"nodeId": "normalize", "successful": True}],
    }
    call(base, "/events/run-completed", admin, event, 202)
    draft = call(base, "/skills/drafts", admin, {"eventId": "fixture-event"})["skill"]["definition"]
    call(base, f"/skills/{draft['id']}/versions/{draft['version']}/publish", admin, {})
    return draft["id"], draft["version"]


def host_event(base, token, trace, seq, kind, data, intent="normalize-text-whitespace"):
    call(base, "/events/trace", token, {"eventId": f"{trace}:{seq}", "traceId": trace, "rootRequestId": trace,
         "producerId": "host-fixture", "sequence": seq, "type": kind,
         "intent": intent, "data": data}, 202)


def digest(value):
    canonical = json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()


def report_replay_run(base, tokens, trace, candidate, mode, item, model, offered, results, validator, passed, elapsed):
    calls = {f"call-{index}": capability for index, (capability, _, _) in enumerate(results, 1)}
    events = [
        ("TASK_STARTED", {"inputDigest": digest(item), "candidateId": candidate["id"], "replayMode": mode,
                          "model": model, "toolsetDigest": digest(offered)}),
        ("MODEL_REQUEST", {"round": 1, "inputRef": "local-replay-input"}),
        ("MODEL_RESPONSE", {"round": 1, "outputRef": "local-replay-output", "successful": True,
                            "toolCalls": list(calls), "toolNames": calls}),
    ]
    for (call_id, capability), (_, invocation, success) in zip(calls.items(), results):
        event = {"round": 1, "toolCallId": call_id, "modelToolName": capability, "capabilityId": capability,
                 "capabilityVersion": 1, "successful": success}
        if invocation:
            event["invocationId"] = invocation
        events.append(("TOOL_RESULT", event))
    events.append(("TASK_COMPLETED", {"status": "COMPLETED", "validated": passed, "validator": validator,
                                      "expectedInvocations": [inv for _, inv, _ in results if inv],
                                      "durationMillis": elapsed}))
    for seq, (kind, data) in enumerate(events, 1):
        host_event(base, tokens["host"], trace, seq, kind, data, candidate["intent"])


def model_choice(instructions, task, draft, allowed):
    model_base = os.environ.get("ZHIPU_BASE_URL", "http://127.0.0.1:3425/v1").rstrip("/")
    model_token = os.environ.get("LINSHICHE_API_KEY", "magpie")
    model_name = os.environ.get("ZHIPU_MODEL_NAME", "codex/gpt-6.2-sol")
    if draft is not None:
        instructions += "\n待评估经验：" + json.dumps(draft, ensure_ascii=False)
    payload = {"model": model_name, "temperature": 0, "stream": False,
               "messages": [{"role": "system", "content": instructions}, {"role": "user", "content": task}]}
    request = Request(model_base + "/chat/completions", data=json.dumps(payload).encode(),
                      headers={"Authorization": f"Bearer {model_token}", "Content-Type": "application/json"})
    for attempt in range(3):
        try:
            with urlopen(request, timeout=60) as response:
                content = json.load(response)["choices"][0]["message"]["content"].strip()
            break
        except (URLError, TimeoutError) as error:
            if attempt == 2 or isinstance(error, HTTPError) and error.code not in (429, 502, 503, 504):
                raise
            time.sleep(1 + attempt)
    if content.startswith("```json") and content.endswith("```"):
        content = content[7:-3].strip()
    tools = json.loads(content)["tools"]
    assert isinstance(tools, list) and all(tool in allowed for tool in tools)
    return model_name, tools


def wait_for_candidates(base, tokens, amount, wait):
    call(base, "/memory-admin/batches", tokens["admin"], {}, 202)
    deadline = time.monotonic() + wait
    next_retry = time.monotonic() + 5
    while time.monotonic() < deadline:
        candidates = call(base, "/memory-admin/candidates", tokens["admin"])
        if len(candidates) >= amount:
            return candidates
        if time.monotonic() >= next_retry:
            status = call(base, "/memory-admin/batches", tokens["admin"])
            if not status["running"]:
                call(base, "/memory-admin/batches", tokens["admin"], {}, 202)
            next_retry = time.monotonic() + 5
        time.sleep(0.4)
    status = call(base, "/memory-admin/batches", tokens["admin"])
    raise AssertionError(f"No candidate after batch: {status}")


def regression(base, directory, tokens, wait, live_model):
    script = Path(__file__).resolve().parents[2] / "main" / "外置angent-skill配置" / "run_skill.py"
    env = {**os.environ, "SKILL_PLATFORM_URL": base, "SKILL_PLATFORM_TOKEN": tokens["script"],
           "SKILL_MEMORY_SCRIPT_TOKEN": tokens["script"], "SKILL_MEMORY_READER_TOKEN": tokens["reader"],
           "SKILL_MEMORY_HOST_TOKEN": tokens["host"], "SKILL_MEMORY_OUTBOX": str(directory / "outbox")}
    skill_id, version = publish_fixture(base, tokens["admin"])

    def cli(*args, payload=None, configured=env, expected=0):
        result = subprocess.run([sys.executable, str(script), *map(str, args)],
                                input=None if payload is None else json.dumps(payload),
                                encoding="utf-8", capture_output=True, env=configured, timeout=20)
        assert result.returncode == expected, (args, result.stdout, result.stderr)
        return json.loads(result.stdout)

    intent = "normalize-text-whitespace"
    listed = cli("list-skills", "--intent", intent)
    assert [view["definition"]["id"] for view in listed] == [skill_id]
    assert cli("skill-info", skill_id, version)["definition"]["inputSchema"]["required"] == ["text"]
    assert cli("list-skills", "--intent", "unpublished-intent") == []
    call(base, f"/skills/{skill_id}/versions/{version}/automatic", tokens["admin"], {"enabled": True}, method="PUT")
    sample = {"text": "  联调   release   check  "}
    input_file = directory / "external-input.json"
    input_file.write_text(json.dumps(sample, ensure_ascii=False), encoding="utf-8-sig")
    matched = cli("match-skills", intent, payload=sample)
    assert matched[0]["id"] == skill_id and matched[0]["decision"] == "AUTO"
    quiet = {**env, "SKILL_MEMORY_SCRIPT_TOKEN": "", "SKILL_PLATFORM_TOKEN": tokens["reader"]}
    run = cli("run", skill_id, version, "--automatic", "--intent", intent,
              "--input-file", input_file, "--wait", 10, configured=quiet)
    assert run["status"] == "COMPLETED" and run["output"]["text"] == "联调 release check"
    stored_run = cli("run-status", run["runId"], configured=quiet)
    assert stored_run["automatic"] and stored_run["status"] == "COMPLETED"
    assert cli("run-status", run["runId"], expected=1)["status"] == "ERROR"

    invalid_event = {"eventId": "invalid-cli-host", "traceId": "cli-host", "rootRequestId": "cli-host",
                     "producerId": "host-fixture", "sequence": 1, "type": "TASK_STARTED", "intent": intent,
                     "data": {"inputFields": {"password": "STRING"}}}
    assert cli("host-trace", payload=invalid_event, expected=1) == {"queued": 0, "rejected": 1}
    assert cli("host-trace", "--flush-only") == {"queued": 0, "rejected": 0}
    assert cli("flush-script-trace") == {"queued": 0, "rejected": 0}

    def invoke(trace, invocation, text):
        result = subprocess.run([sys.executable, str(script), skill_id, str(version), "--trace-id", trace,
                                 "--root-request-id", trace, "--invocation-id", invocation, "--request-id", trace,
                                 "--intent", "normalize-text-whitespace", "--wait", "10"],
                                input=json.dumps({"text": text}), encoding="utf-8", capture_output=True, env=env, timeout=15)
        assert result.returncode == 0, (result.stdout, result.stderr)
        return json.loads(result.stdout)

    for index in range(3):
        trace = f"script-only-{index}"
        result = invoke(trace, f"invoke-{trace}", f"  raw fixture content    {index} ")
        assert result["output"]["text"] == f"raw fixture content {index}"
        call(base, f"/skill-runs/{result['runId']}", tokens["reader"], expected=404)
    duplicate = "unrelated-trace"
    for seq, (kind, fields) in enumerate([
        ("SKILL_STARTED", {"skillId": skill_id, "version": version, "requestId": "script-only-2"}),
        ("SKILL_RESULT", {"skillRunId": result["runId"], "status": "SUBMITTED"}),
    ], 1):
        call(base, "/events/trace", tokens["script"], {"eventId": f"duplicate-{seq}", "traceId": duplicate,
             "rootRequestId": duplicate, "producerId": "duplicate-test", "sequence": seq, "type": kind,
             "intent": "normalize-text-whitespace", "data": {"invocationId": duplicate, **fields}}, 202)
    search = {"intent": "normalize-text-whitespace", "skill": {"id": skill_id, "version": version}}
    assert call(base, "/memories/search", tokens["reader"], search) == []
    candidates = wait_for_candidates(base, tokens, 1, wait)
    assert len(candidates) == 1 and candidates[0]["skill"]["id"] == skill_id
    assert {sample["traceId"] for sample in candidates[0]["evidence"]} == {f"script-only-{n}" for n in range(3)}
    call(base, "/events", tokens["reader"], expected=403)

    for index in range(3):
        trace = f"host-and-script-{index}"
        inv = f"invoke-{trace}"
        raw = f"  mixed host     {index}  "
        started = {"eventId": f"{trace}:1", "traceId": trace, "rootRequestId": trace, "producerId": "host-fixture",
                   "sequence": 1, "type": "TASK_STARTED", "intent": intent,
                   "data": {"inputFields": {"text": "STRING"}, "inputDigest": digest({"text": raw})}}
        assert cli("host-trace", payload=started) == {"queued": 0, "rejected": 0}
        host_event(base, tokens["host"], trace, 2, "MODEL_REQUEST", {"round": 1, "inputRef": "local-input"})
        if live_model:
            _, selected = model_choice(
                'Choose the tool for the task. Return only JSON of the form {"tools":["text.normalize"]}. '
                'text.normalize trims and collapses repeated whitespace.',
                "Normalize the whitespace in this text:\n" + raw, None, {"text.normalize"})
            assert selected == ["text.normalize"], selected
        host_event(base, tokens["host"], trace, 3, "MODEL_RESPONSE",
                   {"round": 1, "outputRef": "local-output", "successful": True, "toolCalls": ["synthetic-call"],
                    "toolNames": {"synthetic-call": "normalize"}})
        executed = invoke(trace, inv, raw)
        host_event(base, tokens["host"], trace, 4, "TOOL_RESULT",
                   {"round": 1, "toolCallId": "synthetic-call", "modelToolName": "normalize", "capabilityId": "text.normalize",
                    "capabilityVersion": 1, "invocationId": inv, "successful": True})
        host_event(base, tokens["host"], trace, 5, "TASK_COMPLETED",
                   {"status": "COMPLETED", "validated": executed["output"]["text"] == f"mixed host {index}",
                    "validator": "text-normalize-v1",
                    "expectedInvocations": [inv]})
    candidates = wait_for_candidates(base, tokens, 2, wait)
    task = next(item for item in candidates if item["skill"] is None)
    assert all(len(item["steps"]) == 1 for item in task["evidence"])
    assert all(item["steps"][0]["toolCallId"] == "synthetic-call" and item["steps"][0]["skillRunId"]
               for item in task["evidence"])
    for candidate in candidates:
        evidence = []
        for name, applicable, prompt, raw in [
            ("held-out-text", True, "Call the tool to replace repeated spaces and trim the text.", "  held out   text  "),
            ("out-of-scope", False, "This task only tests the connection. Do not call a tool.", ""),
        ]:
            expected = ["text.normalize"] if applicable else []
            traces = []
            for mode in ("BASELINE", "WITH_MEMORY"):
                trace = f"{candidate['id'][:22]}-{name}-{mode.lower()}"
                traces.append(trace)
                started = time.monotonic()
                toolset = [{"id": "text.normalize", "version": 1}]
                model, selected = "fixture-model", expected
                if live_model:
                    model, selected = model_choice(
                        'Decide which tool to use. The only tool is text.normalize to normalize whitespace. '
                        'Return a JSON object with a tools array containing zero or one tool names.',
                        prompt + "\n" + raw, candidate["draft"] if mode == "WITH_MEMORY" else None, {"text.normalize"})
                    assert len(selected) <= 1, selected
                results, output = [], None
                if selected:
                    invocation = f"{trace}-invoke"
                    output = invoke(trace, invocation, raw)["output"]["text"]
                    results.append(("text.normalize", invocation, True))
                passed = selected == expected and (not applicable or output == "held out text")
                report_replay_run(base, tokens, trace, candidate, mode, {"text": raw}, model,
                                  toolset, results, "text-normalize-v1", passed, int((time.monotonic() - started) * 1000))
            evidence.append({"fixtureId": name, "applicable": applicable, "baselineTraceId": traces[0],
                             "memoryTraceId": traces[1], "expectedTools": expected})
        report = call(base, f"/memory-admin/candidates/{candidate['id']}/replay", tokens["admin"], evidence)
        assert report["passed"]
        assert report["baselineCalls"] == report["memoryCalls"] == 1
        released = call(base, f"/memory-admin/candidates/{candidate['id']}/publish", tokens["admin"],
                        {"replayPassed": True, "evaluationRef": report["id"]})
        assert "traceId" not in json.dumps(released)
    command = [sys.executable, str(script), "search-memory", "normalize-text-whitespace", "--capability", "text.normalize", "1"]
    result = subprocess.check_output(command, env=env, timeout=6, text=True)
    assert len(json.loads(result)) == 1
    assert len(call(base, "/memories/search", tokens["reader"], search)) == 1
    call(base, f"/memory-admin/traces/{task['evidence'][0]['traceId']}/revoke", tokens["admin"], {}, 200)
    assert json.loads(subprocess.check_output(command, env=env, timeout=6, text=True)) == []
    print("PASS: external script and host, two candidates, four replay pairs, "
          "private evidence, recall and revocation", flush=True)


def document_evaluation(base, tokens):
    intent = "fixture-document-qa"
    for index in range(3):
        trace = f"document-training-{index}"
        events = [
            ("TASK_STARTED", {"inputFields": {"title": "STRING"}, "inputDigest": digest({"title": f"training-{index}"})}),
            ("MODEL_REQUEST", {"round": 1, "inputRef": "local-round-1"}),
            ("MODEL_RESPONSE", {"round": 1, "outputRef": "local-round-1", "successful": True,
                                "toolCalls": ["search"], "toolNames": {"search": "search"}}),
            ("TOOL_RESULT", {"round": 1, "toolCallId": "search", "modelToolName": "search", "capabilityId": "fixture.docs.search",
                             "capabilityVersion": 1, "successful": True, "bindings": {"title": "input.title"},
                             "inputFields": {"title": "STRING"}, "outputFields": {"documentId": "STRING"}}),
            ("MODEL_REQUEST", {"round": 2, "inputRef": "local-round-2"}),
            ("MODEL_RESPONSE", {"round": 2, "outputRef": "local-round-2", "successful": True,
                                "toolCalls": ["read"], "toolNames": {"read": "read"}}),
            ("TOOL_RESULT", {"round": 2, "toolCallId": "read", "modelToolName": "read", "capabilityId": "fixture.docs.read",
                             "capabilityVersion": 1, "successful": True, "inputFields": {"documentId": "STRING"},
                             "outputFields": {"content": "STRING"}, "bindings": {"documentId": "nodes.search.documentId"}}),
            ("TASK_COMPLETED", {"status": "COMPLETED", "validated": True, "validator": "fixture-doc-v1",
                                "expectedInvocations": []}),
        ]
        for seq, (kind, data) in enumerate(events, start=1):
            host_event(base, tokens["host"], trace, seq, kind, data, intent)
    candidates = wait_for_candidates(base, tokens, 3, 120)
    candidate = next(item for item in candidates if item["intent"] == intent)
    hint = candidate["draft"]
    instructions = (
        '制定只读文档问答的工具序列。可选工具只有 search（按标题搜索）和 read（按已确认的 ID 读取）。'
        '不同任务可以省略工具。搜索有多个结果或没有结果时，请在已有信息下决定是否继续读取。'
        '只输出 JSON 对象，例如 {"tools":["search","read"]}。'
    )

    fixtures = [
        ("known-id", True, "请根据已确认的文档 ID DOC-17 回答问题。", ["read"]),
        ("unique-title", True, "请根据标题《演示手册》回答问题。已知搜索该标题会返回一份唯一匹配的文档。", ["search", "read"]),
        ("ambiguous-title", True, "请查询《同名手册》。已知按标题搜索会返回两份同名文档，用户未提供区分线索。", ["search"]),
        ("missing-source", True, "请查询《不存在的文档》。按标题检索会返回空集。", ["search"]),
        ("unrelated", False, "请把字符串的连续空格合并。当前任务无需查询文档。", []),
    ]
    reports = []
    for name, applicable, task, expected in fixtures:
        traces = []
        for mode in ("BASELINE", "WITH_MEMORY"):
            trace = f"document-{name}-{mode.lower()}"
            traces.append(trace)
            started = time.monotonic()
            model, selected = model_choice(instructions, task, hint if mode == "WITH_MEMORY" else None, {"search", "read"})
            # Synthetic executor records selected tools. This fixture compares planning, not business answers.
            results = [(f"fixture.docs.{tool}", None, True) for tool in selected]
            report_replay_run(base, tokens, trace, candidate, mode, {"objective": task}, model,
                              [{"id": f"fixture.docs.{tool}", "version": 1} for tool in ("search", "read")],
                              results, "fixture-doc-v1", selected == expected, int((time.monotonic() - started) * 1000))
        reports.append({"fixtureId": name, "applicable": applicable, "baselineTraceId": traces[0],
                        "memoryTraceId": traces[1], "expectedTools": [f"fixture.docs.{tool}" for tool in expected]})
    report = call(base, f"/memory-admin/candidates/{candidate['id']}/replay", tokens["admin"], reports)
    print("DOCUMENT_PLAN_REPLAY " + json.dumps(report), flush=True)
    publish = {"replayPassed": report["passed"], "evaluationRef": report["id"]}
    call(base, f"/memory-admin/candidates/{candidate['id']}/publish", tokens["admin"], publish,
         expected=200 if report["passed"] else 400)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("jar", type=Path)
    parser.add_argument("--host", default="127.0.0.1", help="Local IPv4 address to bind and call")
    parser.add_argument("--live-model", action="store_true", help="Use the configured ZHIPU model instead of a fixture")
    parser.add_argument("--document-eval", action="store_true", help="Compare tool plans on held-out synthetic documents")
    args = parser.parse_args()
    if args.document_eval and not args.live_model:
        parser.error("--document-eval requires --live-model")
    jar = args.jar.resolve()
    tokens = {role: secrets.token_urlsafe(18) for role in ("host", "script", "reader", "admin")}
    with tempfile.TemporaryDirectory() as work, ThreadingHTTPServer(("127.0.0.1", 0), ModelFixture) as model:
        Thread(target=model.serve_forever, daemon=True).start()
        directory = Path(work)
        test_jar = directory / jar.name
        shutil.copy2(jar, test_jar)
        log = directory / "platform.log"
        env = {**os.environ, "SKILL_MEMORY_ENABLED": "true", "SKILL_MEMORY_SETTLE_DELAY": "0s",
               "SKILL_EMBEDDING_URL": "", **{f"SKILL_MEMORY_{role.upper()}_TOKEN": value for role, value in tokens.items()}}
        if not args.live_model:
            env["ZHIPU_BASE_URL"] = f"http://127.0.0.1:{model.server_port}/v1"
        java_home = os.environ.get("JAVA_HOME")
        java = str(Path(java_home, "bin", "java")) if java_home else "java"
        with log.open("wb") as output:
            process = subprocess.Popen([java, "-jar", str(test_jar), "--server.port=0", f"--server.address={args.host}",
                                        "--spring.datasource.url=jdbc:h2:mem:python-memory",
                                        "--skill-platform.memory.validators.fixture-document-qa=fixture-doc-v1",
                                        f"--skill-platform.connectors.fixture=http://127.0.0.1:{model.server_port}"], cwd=directory,
                                       stdout=output, stderr=subprocess.STDOUT, env=env)
        try:
            deadline = time.monotonic() + 30
            while time.monotonic() < deadline:
                match = re.search(r"Tomcat started on port (\d+)", log.read_text(encoding="utf-8", errors="replace"))
                if match:
                    base = f"http://{args.host}:{match[1]}/v1"
                    try:
                        call(base, "/skills", tokens["admin"])
                        break
                    except URLError:
                        pass
                if process.poll() is not None:
                    raise AssertionError("Platform process exited")
                time.sleep(0.2)
            else:
                raise AssertionError("Platform startup timed out")
            regression(base, directory, tokens, 180 if args.live_model else 20, args.live_model)
            if args.document_eval:
                document_evaluation(base, tokens)
        except (AssertionError, OSError, ValueError, KeyError):
            for line in log.read_text(encoding="utf-8", errors="replace").splitlines()[-30:]:
                if "MemoryBatchProcessor" in line:
                    print(line, file=sys.stderr)
            raise
        finally:
            if process.poll() is None:
                process.terminate()
                process.wait(timeout=10)
            model.shutdown()


if __name__ == "__main__":
    main()
