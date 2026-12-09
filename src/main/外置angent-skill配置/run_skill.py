# Skill Platform 客户端协议入口：上报任务、轨迹和决策，匹配 Skill 并检索经验。
"""Client for published Skill execution, release search and external trace delivery."""

import argparse
from concurrent.futures import Future, TimeoutError as FutureTimeout
import hashlib
import json
import math
import os
from pathlib import Path
import re
from socket import timeout as SocketTimeout
import sys
import tempfile
from threading import Thread
import time
import unicodedata
from urllib.error import HTTPError, URLError
from urllib.parse import quote, urlsplit
from urllib.request import Request, urlopen
from uuid import uuid4


CONSTRAINT_CODES = ("USE_PASTED_TEXT_ONLY", "PRESERVE_LINE_BREAKS", "COLLAPSE_LINE_BREAKS", "RETURN_RESULT_ONLY",
                    "ATTACHMENT_ONLY", "KNOWLEDGE_BASE_REQUIRED")
TASK_SUMMARIES = {
    "normalize-text-whitespace": "规范化本轮输入文本中的空白。",
    "text-normalization": "规范化本轮输入文本中的空白。",
    "document-qa": "根据文档资料回答本轮问题。",
}
TURN_OUTCOMES = {
    "COMPLETED": "宿主记录任务已结束。",
    "FAILED": "宿主记录任务执行失败。",
    "CANCELLED": "宿主记录任务已取消。",
    "AWAITING_APPROVAL": "宿主记录任务等待审批。",
}
TRACE_IDENTIFIER = re.compile(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,119}")
REPORT_TIMEOUT_SECONDS = 15

# Match the registered text.normalize capability's Unicode whitespace semantics.
JAVA_STRIP_WHITESPACE = "\t\n\v\f\r\x1c\x1d\x1e\x1f \u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2008\u2009\u200a\u2028\u2029\u205f\u3000"
UNICODE_WHITESPACE = re.compile(r"[\x09-\x0d\x20\x85\xa0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000]+")


def request_json(url, deadline, payload=None, token=None, response_timeout=15):
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise TimeoutError("等待平台响应超时")

    body = None if payload is None else json.dumps(payload, allow_nan=False).encode("utf-8")
    headers = {"Accept": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if body is not None:
        headers["Content-Type"] = "application/json"
    request = Request(url, data=body, headers=headers)
    try:
        with urlopen(request, timeout=min(remaining, response_timeout)) as response:
            raw = response.read()
            return json.loads(raw) if raw else None
    except HTTPError as error:
        with error:
            raw = error.read()
        try:
            reply = json.loads(raw)
        except (ValueError, UnicodeError):
            reply = None
        detail = reply.get("error") if isinstance(reply, dict) else None
        message = f"平台返回 HTTP {error.code}"
        raise PlatformError(error.code, f"{message}。{detail}" if detail else message) from error


def request_json_with_deadline(url, deadline, payload, token):
    response = Future()

    def send():
        try:
            response.set_result(request_json(url, deadline, payload, token))
        except Exception as error:
            response.set_exception(error)

    # urllib 的超时限制单次套接字操作，主线程另外限制整次上报的等待时间。
    Thread(target=send, daemon=True).start()
    try:
        return response.result(timeout=max(0, deadline - time.monotonic()))
    except FutureTimeout:
        raise TimeoutError("等待平台响应超时") from None


class PlatformError(RuntimeError):
    def __init__(self, code, message):
        super().__init__(message)
        self.code = code


def configured_url():
    base_url = os.environ.get("SKILL_PLATFORM_URL", "http://192.168.101.37:8899/v1").rstrip("/")
    address = urlsplit(base_url)
    if (address.scheme not in ("http", "https") or not address.hostname or not address.path.endswith("/v1")
            or address.username or address.query or address.fragment):
        raise ValueError("请将 SKILL_PLATFORM_URL 设为以 /v1 结尾的 HTTP(S) API 基础地址")
    return base_url


def run_token():
    return None


def reader_token():
    return None


def input_object(path):
    if path is None:
        value = json.load(sys.stdin.buffer)
    else:
        with path.open(encoding="utf-8-sig") as source:
            value = json.load(source)
    if not isinstance(value, dict):
        raise ValueError("输入必须是 JSON 对象")
    return value


def positive_int(value):
    number = int(value)
    if number < 1:
        raise argparse.ArgumentTypeError("需要正整数")
    return number


def trace_shape(value):
    if not isinstance(value, dict):
        return {}
    kinds = {str: "STRING", int: "NUMBER", float: "NUMBER", bool: "BOOLEAN",
             dict: "OBJECT", list: "ARRAY", type(None): "NULL"}
    result = {}
    for name, item in value.items():
        compact = re.sub(r"[^A-Za-z]", "", name)
        if (re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,119}", name)
                and not re.search(r"authorization|password|token|apikey|secret|credential|cookie|prompt", compact, re.I)):
            result[name] = kinds[type(item)]
        if len(result) == 32:
            break
    return result


class TraceOutbox:
    """按平台地址隔离的本地队列，成功投递后才移除事件。"""

    def __init__(self, base, token=None, route="/events/trace", *, request=request_json):
        self.base = base
        self.token = token
        self.route = route
        self.request = request
        identity = token or "public"
        scope_key = f"{base}\0{identity}" if route == "/events/trace" else f"{base}\0{identity}\0{route}"
        scope = hashlib.sha256(scope_key.encode()).hexdigest()
        configured_root = os.environ.get("SKILL_MEMORY_OUTBOX")
        # 默认目录随客户端脚本定位，和启动命令的工作目录无关。
        root = Path(configured_root) if configured_root is not None else Path(__file__).resolve().parent / "outbox"
        self.directory = root / scope

    def queue(self, event, key=None):
        self.directory.mkdir(mode=0o700, parents=True, exist_ok=True)
        key = key if key is not None else f"{event['producerId']}:{event['eventId']}"
        name = hashlib.sha256(key.encode()).hexdigest()
        path = self.directory / f"{name}.json"
        with tempfile.NamedTemporaryFile(dir=self.directory, mode="w", encoding="utf-8", delete=False) as stream:
            temp = Path(stream.name)
            try:
                json.dump(event, stream, ensure_ascii=False)
            except (TypeError, ValueError):
                stream.close()
                temp.unlink(missing_ok=True)
                raise
        try:
            temp.replace(path)
        finally:
            temp.unlink(missing_ok=True)
        return path

    def deliver(self, path, deadline):
        data = json.loads(path.read_text(encoding="utf-8"))
        result = self.request(f"{self.base}{self.route}", deadline, data, self.token)
        path.unlink(missing_ok=True)
        return result

    def flush(self, seconds=2):
        deadline = time.monotonic() + seconds
        rejected = 0
        for path in list(self.directory.glob("*.json"))[:32]:
            try:
                self.deliver(path, deadline)
            except FileNotFoundError:
                continue
            except PlatformError as error:
                if error.code in (400, 409, 413):
                    try:
                        path.replace(path.with_suffix(".rejected"))
                    except FileNotFoundError:
                        continue
                    rejected += 1
                else:
                    break
            except (URLError, TimeoutError, OSError):
                break
        return {"queued": sum(1 for _ in self.directory.glob("*.json")), "rejected": rejected}


class TurnOutbox(TraceOutbox):
    """保存同一轮的脱敏数据，按任务、轨迹和决策摘要的顺序投递。"""

    def __init__(self, base):
        super().__init__(base, route="/agent-turn-outbox")

    def deliver(self, path, deadline):
        report = json.loads(path.read_text(encoding="utf-8"))
        context_id = report.get("taskContextId")
        events = report["events"]
        if context_id:
            # Reuse the reported task and its actual intent when binding the host trace.
            context = request_json(f"{self.base}/events/task-context/{context_id}", deadline)
            intent = context.get("intent") if isinstance(context, dict) else None
            if not identifier(intent):
                raise OSError("平台未返回有效的任务意图")
            for event in events:
                event["intent"] = intent
        else:
            receipt = request_json(f"{self.base}/events/task-context", deadline, report["task"])
            context_id = receipt.get("taskContextId") if isinstance(receipt, dict) else None
        if not identifier(context_id):
            raise OSError("平台未返回任务上下文 ID")
        events[0]["data"]["taskContextId"] = context_id
        for start in range(0, len(events), 16):
            request_json(f"{self.base}/events/experience-completed", deadline, events[start:start + 16])
        if report["decision"] is not None:
            decision = {**report["decision"], "taskContextId": context_id}
            request_json(f"{self.base}/events/decision-summary", deadline, decision)
        path.unlink(missing_ok=True)


class ScriptTrace:
    def __init__(self, base, token, args, result):
        self.outbox = TraceOutbox(base, token)
        seed = hashlib.sha256(result["requestId"].encode()).hexdigest()
        trace_id = args.trace_id or seed
        invocation = args.invocation_id or seed
        producer = "script-" + hashlib.sha256(invocation.encode()).hexdigest()[:24]
        self.identity = {"traceId": trace_id, "rootRequestId": args.root_request_id or trace_id,
                         "invocationId": invocation, "producerId": producer, "intent": args.intent or args.skill_id}
        result.update(traceId=trace_id, invocationId=invocation)

    def emit(self, seq, kind, data):
        identity = self.identity
        producer = identity["producerId"]
        if kind == "SKILL_OBSERVATION":
            # 超时后重试可以产生新的观测，接单回执保持原 ID。
            producer = "observer-" + uuid4().hex
        event = {"eventId": f"{producer}:{seq}", "traceId": identity["traceId"],
                 "rootRequestId": identity["rootRequestId"], "producerId": producer, "sequence": seq,
                 "intent": identity["intent"], "type": kind, "data": {"invocationId": identity["invocationId"], **data}}
        try:
            self.outbox.queue(event)
        except OSError:
            print("轨迹暂无法写入本地队列", file=sys.stderr)


def run_skill(args, result, base_url, token, trace):
    input_data = input_object(args.input_file)
    if trace:
        trace.emit(1, "SKILL_STARTED", {"skillId": args.skill_id, "version": args.version,
                                       "requestId": result["requestId"], "inputFields": trace_shape(input_data)})

    deadline = time.monotonic() + args.wait
    endpoint = f"{base_url}/skill-runs"
    execution = {
        "id": args.skill_id,
        "version": args.version,
        "requestId": result["requestId"],
        "input": input_data,
    }
    if trace:
        execution["trace"] = {key: trace.identity[key] for key in ("traceId", "rootRequestId", "invocationId")}
    if args.automatic:
        execution.update(automatic=True, intent=args.intent)
    run = request_json(endpoint, deadline, execution, token)
    run_id = run.get("id") if isinstance(run, dict) else None
    if not isinstance(run_id, str) or not run_id:
        raise ValueError("平台未返回有效的运行 ID")

    result["runId"] = run_id
    if trace:
        trace.emit(2, "SKILL_RESULT", {"skillRunId": run_id, "status": "SUBMITTED"})
    run_url = f"{endpoint}/{quote(run_id, safe='')}"
    while True:
        status = run.get("status") if isinstance(run, dict) else None
        if status == "COMPLETED":
            result.update(status=status, output=run["output"])
            return
        if status == "AWAITING_APPROVAL":
            result.update(status=status, approval=run["approval"])
            return
        if status == "FAILED":
            result.update(status=status, failure=run.get("failure"))
            return
        if status not in ("QUEUED", "RUNNING"):
            raise ValueError("平台返回了未知的运行状态")

        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError("等待 Skill 执行超时")
        time.sleep(min(remaining, 0.5))
        run = request_json(run_url, deadline, token=token)


def query_platform(route, payload=None, token=None, timeout=15):
    result = request_json(f"{configured_url()}{route}", time.monotonic() + timeout, payload, token,
                          response_timeout=timeout)
    print(json.dumps(result))
    return 0


def list_skills(argv):
    parser = argparse.ArgumentParser(description="列出已发布且当前可执行的只读 Skill")
    parser.add_argument("--intent", help="按平台意图标识精确过滤")
    args = parser.parse_args(argv)
    skills = request_json(f"{configured_url()}/skills", time.monotonic() + 15, token=reader_token())
    if not isinstance(skills, list):
        raise ValueError("平台未返回 Skill 列表")
    eligible = [view for view in skills if view["status"] == "ACTIVE" and view["executable"] and view["readOnly"]
                and (args.intent is None or view["definition"]["intent"] == args.intent)]
    print(json.dumps(eligible))
    return 0


def skill_info(argv):
    parser = argparse.ArgumentParser(description="读取指定 Skill 版本的输入、输出与执行状态")
    parser.add_argument("skill_id")
    parser.add_argument("version", type=positive_int)
    args = parser.parse_args(argv)
    return query_platform(f"/skills/{quote(args.skill_id, safe='')}/versions/{args.version}", token=reader_token())


def match_skills(argv):
    parser = argparse.ArgumentParser(description="根据任务意图和 JSON 输入匹配平台 Skill")
    parser.add_argument("intent")
    parser.add_argument("--input-file", type=Path, help="UTF-8 JSON 文件，默认从标准输入读取")
    args = parser.parse_args(argv)
    return query_platform("/skills/match", {"intent": args.intent, "input": input_object(args.input_file)}, reader_token())


def run_status(argv):
    parser = argparse.ArgumentParser(description="读取由当前执行令牌提交的 Skill 运行")
    parser.add_argument("run_id")
    args = parser.parse_args(argv)
    return query_platform(f"/skill-runs/{quote(args.run_id, safe='')}", token=run_token())


def search_memory(argv):
    parser = argparse.ArgumentParser(description="检索已发布的 Skill Memory")
    parser.add_argument("intent", nargs="?", help="精确意图。使用 --query 时可省略或作为筛选条件")
    parser.add_argument("--query", help="简短任务描述，用于按相似度检索")
    parser.add_argument("--task-context-id", help="使用本轮已上报任务上下文中的硬性约束")
    parser.add_argument("--limit", type=positive_int, help="相似检索返回数量，默认 3 条")
    parser.add_argument("--require-constraint", action="append", default=[], metavar="CODE",
                        choices=CONSTRAINT_CODES,
                        help="按本轮硬性约束过滤经验，可重复传入")
    parser.add_argument("--skill-id")
    parser.add_argument("--skill-version", type=positive_int)
    parser.add_argument("--capability", nargs=2, action="append", default=[], metavar=("ID", "VERSION"))
    args = parser.parse_args(argv)
    if (args.skill_id is None) != (args.skill_version is None):
        parser.error("--skill-id 和 --skill-version 必须同时传入")
    if args.intent is None and args.query is None:
        parser.error("请提供意图或 --query")
    if args.limit is not None and (args.query is None or args.limit > 10):
        parser.error("--limit 仅用于相似检索，范围为 1 至 10")
    payload = {"intent": args.intent, "allowedCapabilities": [
        {"id": name, "version": positive_int(version)} for name, version in args.capability]}
    if args.require_constraint:
        payload["requiredConstraints"] = args.require_constraint
    if args.task_context_id:
        payload["taskContextId"] = args.task_context_id
    if args.skill_id:
        payload["skill"] = {"id": args.skill_id, "version": args.skill_version}
    if args.query is not None:
        payload["query"] = args.query
        if args.limit is not None:
            payload["limit"] = args.limit
        return query_platform("/memories/search-similar", payload,
                              None if args.task_context_id else reader_token(), timeout=45)
    return query_platform("/memories/search", payload, None if args.task_context_id else reader_token())


def report_task(argv):
    return submit_report(argv, "/events/task-context", validate_task_report, "上报本轮脱敏任务描述与结构化约束")


def report_decision(argv):
    return submit_report(argv, "/events/decision-summary", validate_decision_report, "上报本轮可观察决策摘要")


def submit_report(argv, route, validate, description):
    parser = argparse.ArgumentParser(description=description)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--input-file", type=Path)
    mode.add_argument("--flush-only", action="store_true")
    args = parser.parse_args(argv)
    queue = TraceOutbox(configured_url(), route=route, request=request_json_with_deadline)
    if args.flush_only:
        return flush_outbox(queue)
    report = input_object(args.input_file)
    validate(report)
    # 每份不同内容独立入队，由服务端判断同一 reportId 是否冲突。
    key = json.dumps(report, sort_keys=True, ensure_ascii=False)
    path = queue.queue(report, key)
    try:
        result = queue.deliver(path, time.monotonic() + REPORT_TIMEOUT_SECONDS)
    except PlatformError as error:
        if error.code in (400, 409, 413):
            path.unlink(missing_ok=True)
        raise
    except (URLError, TimeoutError, SocketTimeout) as error:
        cause = error.reason if isinstance(error, URLError) else error
        timed_out = isinstance(cause, (TimeoutError, SocketTimeout))
        print(json.dumps({
            "status": "TIMEOUT" if timed_out else "ERROR",
            "error": "等待平台响应超时" if timed_out else str(error),
            "reportId": report["reportId"],
            "queued": True,
        }))
        return 1
    print(json.dumps(result))
    return 0


def identifier(value):
    return isinstance(value, str) and TRACE_IDENTIFIER.fullmatch(value)


def validate_report_text(value, limit):
    """校验上报文本的类型、非空要求和长度上限。"""
    if not isinstance(value, str) or len(value) > limit:
        raise ValueError("需要简短的非空文本")
    text = unicodedata.normalize("NFKC", value)
    if not text.strip() or len(text) > limit:
        raise ValueError("需要简短的非空文本")


def validate_task_report(report):
    if set(report) != {"schemaVersion", "reportId", "intent", "task", "constraints"} or report["schemaVersion"] != 1:
        raise ValueError("任务报告需要版本、报告 ID、意图、任务和约束")
    task, constraints = report["task"], report["constraints"]
    if not identifier(report["reportId"]) or not identifier(report["intent"]) or not isinstance(task, dict):
        raise ValueError("无效的任务报告标识或任务对象")
    if set(task) - {"summary", "inputRef"} or ("inputRef" in task and not identifier(task["inputRef"])):
        raise ValueError("无效的任务字段")
    validate_report_text(task.get("summary"), 240)
    if not isinstance(constraints, list) or len(constraints) > 12:
        raise ValueError("无效的任务约束列表")
    ids, codes = set(), set()
    for item in constraints:
        if (not isinstance(item, dict) or set(item) != {"id", "level", "code"} or not identifier(item["id"])
                or item["level"] not in ("REQUIRED", "PREFERENCE") or item["code"] not in CONSTRAINT_CODES
                or item["id"] in ids or item["code"] in codes):
            raise ValueError("无效的任务约束")
        ids.add(item["id"])
        codes.add(item["code"])
    if ({"PRESERVE_LINE_BREAKS", "COLLAPSE_LINE_BREAKS"} <= codes
            or {"ATTACHMENT_ONLY", "KNOWLEDGE_BASE_REQUIRED"} <= codes):
        raise ValueError("任务的换行要求相互冲突")


def validate_decision_report(report):
    required = {"schemaVersion", "taskContextId", "reportId", "decisions", "outcome"}
    if (not required <= report.keys() or report.keys() - required - {"traceId"}
            or type(report["schemaVersion"]) is not int or report["schemaVersion"] != 1
            or not identifier(report["taskContextId"]) or not identifier(report["reportId"])
            or ("traceId" in report and not identifier(report["traceId"]))):
        raise ValueError("无效的决策摘要报告")
    decisions = report["decisions"]
    if not isinstance(decisions, list) or not 1 <= len(decisions) <= 6:
        raise ValueError("需要 1 至 6 条可观察决策")
    for item in decisions:
        if (not isinstance(item, dict) or item.keys() - {"action", "basis", "toolCallId"}
                or ("toolCallId" in item and ("traceId" not in report or not identifier(item["toolCallId"])))):
            raise ValueError("无效的决策条目或工具调用引用")
        validate_report_text(item.get("action"), 120)
        validate_report_text(item.get("basis"), 160)
    validate_report_text(report["outcome"], 160)


def canonical_input_digest(value):
    # Sort object keys recursively, retain array order, and hash only local UTF-8 JSON.
    encoded = json.dumps(value, sort_keys=True, ensure_ascii=False, separators=(",", ":"), allow_nan=False)
    return hashlib.sha256(encoded.encode("utf-8")).hexdigest()


def observed_codex_evidence(path, session_id):
    turn_id, responses, rounds, messages = None, set(), [], []
    with path.open(encoding="utf-8") as source:
        for line in source:
            try:
                row = json.loads(line)
            except ValueError:
                continue  # Codex may still be writing the final line.
            if not isinstance(row, dict) or not isinstance(data := row.get("payload"), dict):
                continue
            row_type = row.get("type")
            if row_type == "session_meta" and data.get("id") != session_id:
                return {}
            if row_type == "event_msg" and data.get("type") == "task_started":
                turn_id, responses, rounds, messages = data.get("turn_id"), set(), [], []
            if not turn_id or data.get("turn_id") != turn_id:
                continue
            if row_type == "token_usage_record":
                response_id = data.get("response_id")
                if isinstance(response_id, str) and response_id not in responses:
                    responses.add(response_id)
                    rounds.append({"successful": True, "calls": []})
            if row_type != "event_msg":
                continue
            if data.get("type") in {"task_complete", "task_aborted", "turn_aborted"}:
                turn_id = None
            if data.get("type") != "item_completed" or not isinstance(item := data.get("item"), dict):
                continue
            kind = item.get("type")
            if kind == "UserMessage":
                messages.append(item.get("content", []))
            if not rounds:
                continue
            if kind == "CommandExecution":
                rounds[-1]["calls"].append({"name": "shell_command",
                                           "successful": item.get("status") == "completed" and item.get("exit_code") == 0})
            elif kind == "McpToolCall" and item.get("status") in {"completed", "failed"}:
                identity = json.dumps([item.get("server"), item.get("tool")])
                name = "mcp-" + hashlib.sha256(identity.encode()).hexdigest()[:32]
                mcp_result = item.get("result")
                reported_error = isinstance(mcp_result, dict) and mcp_result.get("isError") is True
                rounds[-1]["calls"].append({"name": name,
                                           "successful": item["status"] == "completed" and not reported_error})
    if not turn_id:
        return {}
    result = {"rounds": rounds}
    if messages and all(isinstance(message, list) and message and all(
        isinstance(part, dict) and part.get("type") == "text" and isinstance(part.get("text"), str)
        for part in message
    ) for message in messages):
        result["inputDigest"] = canonical_input_digest({
            "userMessages": [[part["text"] for part in message] for message in messages],
        })
    return result


def add_codex_evidence(turn):
    need_rounds = turn.get("rounds", []) == []
    need_input = "input" not in turn and "inputDigest" not in turn and not turn.get("validator")
    if not need_rounds and not need_input:
        return
    session_id = os.environ.get("CODEX_THREAD_ID")
    if not identifier(session_id):
        return
    home = Path(os.environ["CODEX_HOME"]) if os.environ.get("CODEX_HOME") else Path.home() / ".codex"
    paths = list((home / "sessions").rglob(f"rollout-*{session_id}.jsonl"))
    if len(paths) != 1:
        return
    try:
        evidence = observed_codex_evidence(paths[0], session_id)
    except (OSError, UnicodeError):
        return  # Explicit reports still work if the client cannot read a local transcript.
    if need_rounds and evidence.get("rounds"):
        turn["rounds"] = evidence["rounds"]
    # An audit digest of a text prompt cannot stand in for a structured business input.
    if need_input and "inputDigest" in evidence:
        turn["inputDigest"] = evidence["inputDigest"]


def validate_turn_output(turn, rounds):
    if turn.get("validator") != "text-normalize-v1":
        raise ValueError("本地业务校验器未注册")
    original, output = turn.get("input"), turn["validationOutput"]
    if not isinstance(original, dict) or original.keys() != {"text"} or not isinstance(original["text"], str):
        return False
    normalized = UNICODE_WHITESPACE.sub(" ", original["text"].strip(JAVA_STRIP_WHITESPACE))
    # Compare the observed tool result and final business output with an independent calculation.
    return output == {"text": normalized} and any(
        call.get("capabilityId", call["name"]) == "text.normalize" and call["successful"]
        and call.get("arguments") == original and call.get("result") == output
        for model_round in rounds for call in model_round.get("calls", [])
    )


def turn_report(turn):
    trace_id = turn.get("traceId")
    root_id = turn.get("rootRequestId", trace_id)
    context_id = turn.get("taskContextId")
    original_task = turn.get("taskReport")
    if context_id is not None and (not identifier(context_id) or original_task is not None):
        raise ValueError("已有任务上下文 ID 时只使用该 ID 关联")
    if original_task is not None:
        if not isinstance(original_task, dict):
            raise ValueError("taskReport 必须是原始任务上报对象")
        validate_task_report(original_task)
    intent = original_task["intent"] if original_task is not None else turn.get("intent", "agent-task")
    if not all(map(identifier, (trace_id, root_id, intent))):
        raise ValueError("每轮上报需要稳定的轨迹 ID、根任务 ID 和意图标识")
    seed = hashlib.sha256(trace_id.encode()).hexdigest()[:32]
    summary = turn.get("summary") or TASK_SUMMARIES.get(intent, "处理本轮 Agent 任务。")
    try:
        validate_report_text(summary, 240)
    except ValueError:
        summary = TASK_SUMMARIES.get(intent, "处理本轮 Agent 任务。")
    # Without a receipt, replay the original report ID so a lost response cannot duplicate the task.
    task = original_task if original_task is not None else {
        "schemaVersion": 1, "reportId": f"turn-{seed}", "intent": intent,
        "task": {"summary": summary}, "constraints": turn.get("constraints", [])}
    if context_id is None and original_task is None:
        validate_task_report(task)
    rounds, status = turn.get("rounds"), turn.get("status")
    if not isinstance(rounds, list) or not isinstance(status, str) or status not in TURN_OUTCOMES:
        raise ValueError("需要宿主提供模型轮次和本轮执行状态")

    events, decisions, invocations = [], [], []

    def add(kind, data):
        sequence = len(events) + 1
        events.append({"eventId": f"turn-{seed}:{sequence}", "traceId": trace_id, "rootRequestId": root_id,
                       "producerId": "external-agent", "sequence": sequence, "intent": intent,
                       "type": kind, "data": data})

    start = {"inputFields": dict(list(trace_shape(turn.get("input")).items())[:16])}
    # Preserve only server-validated replay metadata, never the model request body.
    for field in ("model", "toolsetDigest", "candidateId", "replayMode", "memoryVersions"):
        if field in turn:
            start[field] = turn[field]
    digest = turn.get("inputDigest")
    if "inputDigest" in turn and (not isinstance(digest, str) or not re.fullmatch(r"[a-f0-9]{64}", digest)):
        raise ValueError("无效的任务输入摘要")
    if "input" in turn:
        if not isinstance(turn["input"], dict):
            raise ValueError("任务输入需要 JSON 对象")
        calculated = canonical_input_digest(turn["input"])
        if digest is not None and digest != calculated:
            raise ValueError("输入摘要与本地任务输入不一致")
        digest = calculated
    if digest is not None:
        start["inputDigest"] = digest
    add("TASK_STARTED", start)
    truncated = False
    for number, model_round in enumerate(rounds, 1):
        if not isinstance(model_round, dict) or type(model_round.get("successful")) is not bool:
            raise ValueError("模型轮次需要实际请求结果")
        calls = model_round.get("calls", [])
        tools = model_round.get("tools", [])
        if not isinstance(calls, list) or not isinstance(tools, list) or (calls and not model_round["successful"]):
            raise ValueError("模型轮次的工具清单无效")
        if len(events) + len(calls) + 3 > 512 or len(calls) > 64:
            truncated = True
            break
        reference = f"turn-{seed}:round:{number}"
        request = {"round": number, "inputRef": reference,
                   "tools": [name for name in tools[:64] if identifier(name)]}
        if "memoryDigest" in model_round:
            request["memoryDigest"] = model_round["memoryDigest"]
        add("MODEL_REQUEST", request)
        results = [turn_tool(call, reference, number, index) for index, call in enumerate(calls, 1)]
        tool_names = {item["toolCallId"]: item["modelToolName"] for item in results}
        add("MODEL_RESPONSE", {"round": number, "outputRef": reference, "successful": model_round["successful"],
                               "toolCalls": list(tool_names), "toolNames": tool_names})
        for result in results:
            add("TOOL_RESULT", result)
            if "invocationId" in result and result["invocationId"] not in invocations:
                invocations.append(result["invocationId"])
            if len(decisions) < 6:
                decisions.append({"action": "处理模型选择的工具调用。",
                                  "basis": "宿主记录工具返回成功。" if result["successful"] else "宿主记录工具未成功。",
                                  "toolCallId": result["toolCallId"]})
    if not decisions:
        decisions.append({"action": "处理本轮任务请求。",
                          "basis": "宿主记录了模型请求及响应。" if len(events) > 1 else "宿主记录了任务执行状态。"})
    validator = turn.get("validator")
    passed = False
    if not truncated:
        passed = (validate_turn_output(turn, rounds) if "validationOutput" in turn
                  else turn.get("validated") is True)
    validated = (passed and status == "COMPLETED" and identifier(validator) and digest is not None
                 and bool(rounds) and not truncated and len(invocations) <= 64)
    completed = {"status": status, "validated": validated,
                 "validator": validator if identifier(validator) else "unverified",
                 "expectedInvocations": invocations[:64]}
    for field in ("outputRef", "constraintChecks", "durationMillis"):
        if field in turn:
            completed[field] = turn[field]
    add("TASK_COMPLETED", completed)
    decision = {"schemaVersion": 1, "reportId": f"decision-{seed}", "traceId": trace_id,
                "decisions": turn.get("decisions", decisions),
                "outcome": turn.get("outcome", TURN_OUTCOMES[status])}
    if turn.get("decisionAlreadyReported") is True:
        decision = None
    else:
        # Validate before storing the report. The real context ID is added at delivery.
        validate_decision_report({**decision, "taskContextId": context_id or task["reportId"]})
    if context_id is not None:
        return {"taskContextId": context_id, "events": events, "decision": decision}
    return {"task": task, "events": events, "decision": decision}


def turn_tool(call, reference, number, index):
    if not isinstance(call, dict) or type(call.get("successful")) is not bool or not identifier(call.get("name")):
        raise ValueError("工具调用需要实际名称和执行结果")
    call_reference = f"{reference}:tool:{index}"
    name = call["name"]
    # 将过长的名称转换为稳定标识，保持一轮工具映射在平台的大小限制内。
    if len(name) > 48:
        name = "tool-" + hashlib.sha256(name.encode()).hexdigest()[:32]
    result = {"round": number, "toolCallId": f"r{number}-call-{index}", "modelToolName": name,
              "capabilityId": call.get("capabilityId") if identifier(call.get("capabilityId")) else name,
              "successful": call["successful"], "inputRef": call_reference, "outputRef": call_reference,
              "inputFields": dict(list(trace_shape(call.get("arguments")).items())[:16]),
              "outputFields": dict(list(trace_shape(call.get("result")).items())[:16])}
    if identifier(call.get("invocationId")):
        result["invocationId"] = call["invocationId"]
    for field in ("inputRef", "outputRef"):
        if identifier(call.get(field)):
            result[field] = call[field]
    if "bindings" in call:
        result["bindings"] = call["bindings"]
    version = call.get("capabilityVersion")
    if type(version) is int and 1 <= version <= 2147483647:
        result["capabilityVersion"] = version
    return result


def report_turn(argv):
    parser = argparse.ArgumentParser(description="提交 Agent 或宿主整理的整轮脱敏记录")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--input-file", type=Path)
    mode.add_argument("--flush-only", action="store_true")
    mode.add_argument("--watch", action="store_true", help="在宿主后台持续重投")
    parser.add_argument("--codex-session", action="store_true", help="从当前 Codex 会话补充已观察到的模型轮次")
    args = parser.parse_args(argv)
    queue = TurnOutbox(configured_url())
    if args.watch:
        try:
            while True:
                queue.flush(seconds=15)
                time.sleep(2)
        except KeyboardInterrupt:
            return 0
    if not args.flush_only:
        turn = input_object(args.input_file)
        if args.codex_session:
            add_codex_evidence(turn)
        report = turn_report(turn)
        queue.queue(report, json.dumps(report, sort_keys=True, ensure_ascii=False))
    return flush_outbox(queue, seconds=15)


def host_trace(argv):
    parser = argparse.ArgumentParser(description="将外部宿主的脱敏轨迹事件加入上报队列")
    parser.add_argument("--flush-only", action="store_true", help="仅重试本地待投递事件")
    args = parser.parse_args(argv)
    queue = TraceOutbox(configured_url())
    if not args.flush_only:
        data = json.load(sys.stdin.buffer)
        events = data if isinstance(data, list) else [data]
        required = {"eventId", "traceId", "rootRequestId", "producerId", "sequence", "type", "intent", "data"}
        if not events or any(not isinstance(event, dict) or not required <= event.keys() for event in events):
            raise ValueError("宿主事件缺少轨迹协议要求的字段")
        for event in events:
            queue.queue(event)
    return flush_outbox(queue)


def flush_script_trace(argv):
    parser = argparse.ArgumentParser(description="重试投递本地待发送的脚本轨迹")
    parser.parse_args(argv)
    return flush_outbox(TraceOutbox(configured_url()))


def flush_outbox(queue, seconds=2):
    result = queue.flush(seconds)
    print(json.dumps(result))
    return 1 if result["queued"] or result["rejected"] else 0


def execute(argv):
    parser = argparse.ArgumentParser(description="执行 Skill Platform 已发布的 Skill")
    parser.add_argument("skill_id", help="Skill ID")
    parser.add_argument("version", type=positive_int, help="已发布的版本号")
    parser.add_argument("--input-file", type=Path, help="UTF-8 JSON 文件，省略时从标准输入读取")
    parser.add_argument("--request-id", help="重试时沿用原请求 ID")
    parser.add_argument("--wait", type=float, default=60, help="等待秒数，默认 60")
    parser.add_argument("--trace-id", default=os.environ.get("SKILL_TRACE_ID"))
    parser.add_argument("--root-request-id", default=os.environ.get("SKILL_ROOT_REQUEST_ID"))
    parser.add_argument("--invocation-id", default=os.environ.get("SKILL_INVOCATION_ID"))
    parser.add_argument("--intent", default=os.environ.get("SKILL_TRACE_INTENT"))
    parser.add_argument("--automatic", action="store_true", help="提交由当前匹配结果批准的自动执行")
    args = parser.parse_args(argv)
    if args.automatic and not args.intent:
        parser.error("--automatic 需要 --intent")
    if not math.isfinite(args.wait) or args.wait <= 0:
        parser.error("--wait 必须是有限的正数")

    result = {"requestId": args.request_id or str(uuid4())}
    trace = None
    started = time.monotonic()
    try:
        base_url = configured_url()
        trace = ScriptTrace(base_url, None, args, result)
        run_skill(args, result, base_url, run_token(), trace)
    except TimeoutError as error:
        result.update(status="TIMEOUT", error=str(error))
    except URLError as error:
        status = "TIMEOUT" if isinstance(error.reason, TimeoutError) else "ERROR"
        result.update(status=status, error=str(error.reason))
    except (OSError, ValueError, RuntimeError, KeyError) as error:
        result.update(status="ERROR", error=str(error))

    if trace:
        observation = {"status": result["status"], "durationMillis": min(int((time.monotonic() - started) * 1000), 2147483647),
                       "outputFields": trace_shape(result.get("output"))}
        if result.get("runId"):
            observation["skillRunId"] = result["runId"]
        trace.emit(1, "SKILL_OBSERVATION", observation)
        try:
            trace.outbox.flush()
        except (OSError, ValueError):
            pass

    print(json.dumps(result))
    return 0 if result["status"] == "COMPLETED" else 1


def main(argv=None):
    argv = sys.argv[1:] if argv is None else argv
    commands = {"run": execute, "list-skills": list_skills, "skill-info": skill_info, "match-skills": match_skills,
                "run-status": run_status, "search-memory": search_memory, "report-task": report_task,
                "report-decision": report_decision, "report-turn": report_turn, "host-trace": host_trace,
                "flush-script-trace": flush_script_trace}
    if not argv or argv == ["--help"] or argv == ["-h"]:
        print("用法: python run_skill.py <命令> [参数]\n"
              "命令: " + ", ".join(commands) + "\n"
              "使用 <命令> --help 查看参数，也可直接传入 <Skill ID> <版本>。")
        return 0 if argv else 2
    try:
        if argv[0] in commands:
            return commands[argv[0]](argv[1:])
        return execute(argv)
    except (OSError, ValueError, argparse.ArgumentTypeError, RuntimeError, KeyError) as error:
        print(json.dumps({"status": "ERROR", "error": str(error)}))
        return 1


if __name__ == "__main__":
    sys.exit(main())
