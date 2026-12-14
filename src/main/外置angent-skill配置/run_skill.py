# Skill Platform 客户端：上报任务与轨迹、读取已发布 Skill。
"""Client for Skill lookup and task reporting."""

import argparse
from concurrent.futures import Future, TimeoutError as FutureTimeout
import hashlib
import json
import os
from pathlib import Path
import re
from socket import timeout as SocketTimeout
import sys
import tempfile
from threading import Thread
import time
from urllib.error import HTTPError, URLError
from urllib.parse import quote, urlsplit
from urllib.request import Request, HTTPRedirectHandler, build_opener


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
# 与平台宿主事件序号上限一致，覆盖每轮一次工具调用的长轨迹。
MAX_TURN_EVENTS = 4096

class NoRedirect(HTTPRedirectHandler):
    # 不将认证头或待投递的材料转发到重定向目标。
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def request_json(url, deadline, payload=None, token=None, response_timeout=15):
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise TimeoutError("等待平台响应超时")

    body = None if payload is None else json.dumps(payload, allow_nan=False).encode("utf-8")
    headers = {"Accept": "application/json"}
    if "/v1/turns/" in url:
        headers["X-Skill-Client"] = "python"
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if body is not None:
        headers["Content-Type"] = "application/json"
    request = Request(url, data=body, headers=headers)
    try:
        with build_opener(NoRedirect).open(request, timeout=min(remaining, response_timeout)) as response:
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
    base_url = os.environ.get("SKILL_PLATFORM_URL", "http://47.109.140.130/v1").rstrip("/")
    address = urlsplit(base_url)
    if (address.scheme not in ("http", "https") or not address.hostname or not address.path.endswith("/v1")
            or address.username or address.query or address.fragment):
        raise ValueError("请将 SKILL_PLATFORM_URL 设为以 /v1 结尾的 HTTP(S) API 基础地址")
    return base_url


def reader_token():
    return os.environ.get("SKILL_AGENT_TOKEN") or None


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
        if isinstance(name, str):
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
        if self.route in ("/turns/begin", "/turns/finish"):
            states = ("RECEIVED",) if self.route.endswith("/finish") else ("OPEN", "RECEIVED")
            if (not isinstance(result, dict) or result.get("receipt") not in states
                    or not identifier(result.get("turnId")) or data.get("turnId", result["turnId"]) != result["turnId"]):
                raise OSError("未收到有效的轮次回执")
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
        super().__init__(base, reader_token(), route="/agent-turn-outbox")

    def deliver(self, path, deadline):
        report = json.loads(path.read_text(encoding="utf-8"))
        context_id = report.get("taskContextId")
        events = report["events"]
        if context_id:
            # Reuse the reported task and its actual intent when binding the host trace.
            context = request_json(f"{self.base}/events/task-context/{context_id}", deadline, token=self.token)
            intent = context.get("intent") if isinstance(context, dict) else None
            if not identifier(intent):
                raise OSError("平台未返回有效的任务意图")
            for event in events:
                event["intent"] = intent
        else:
            receipt = request_json(f"{self.base}/events/task-context", deadline, report["task"], self.token)
            context_id = receipt.get("taskContextId") if isinstance(receipt, dict) else None
        if not identifier(context_id):
            raise OSError("平台未返回任务上下文 ID")
        events[0]["data"]["taskContextId"] = context_id
        for start in range(0, len(events), 16):
            request_json(f"{self.base}/events/experience-completed", deadline, events[start:start + 16], self.token)
        if report["decision"] is not None:
            decision = {**report["decision"], "taskContextId": context_id}
            request_json(f"{self.base}/events/decision-summary", deadline, decision, self.token)
        path.unlink(missing_ok=True)


def query_platform(route, payload=None, token=None, timeout=15):
    result = request_json(f"{configured_url()}{route}", time.monotonic() + timeout, payload, token,
                          response_timeout=timeout)
    print(json.dumps(result))
    return 0


def list_skills(argv):
    parser = argparse.ArgumentParser(description="列出已发布的 Agent Skill")
    parser.add_argument("--intent", help="按任务类型精确过滤")
    args = parser.parse_args(argv)
    skills = request_json(f"{configured_url()}/skills", time.monotonic() + 15, token=reader_token())
    if not isinstance(skills, list):
        raise ValueError("平台未返回 Skill 列表")
    print(json.dumps([skill for skill in skills if args.intent is None or skill["taskType"] == args.intent]))
    return 0


def skill_info(argv):
    parser = argparse.ArgumentParser(description="读取指定 Skill 版本的 Markdown 内容及元数据")
    parser.add_argument("skill_id")
    parser.add_argument("version", type=positive_int)
    args = parser.parse_args(argv)
    return query_platform(f"/skills/{quote(args.skill_id, safe='')}/versions/{args.version}", token=reader_token())


def match_skills(argv):
    parser = argparse.ArgumentParser(description="按任务类型或描述匹配已发布的 Skill")
    parser.add_argument("intent", nargs="?")
    parser.add_argument("--query", help="任务描述")
    parser.add_argument("--task-context-id", help="使用已上报的任务描述")
    args = parser.parse_args(argv)
    if not any((args.intent, args.query, args.task_context_id)):
        parser.error("请提供任务类型、任务描述或任务上下文 ID")
    payload = {"intent": args.intent, "query": args.query, "taskContextId": args.task_context_id}
    return query_platform("/skills/match", payload, reader_token(), timeout=60)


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
    queue = TraceOutbox(configured_url(), reader_token(), route=route, request=request_json_with_deadline)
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
    if not isinstance(value, str) or not value.strip() or len(value) > limit:
        raise ValueError("需要简短的非空文本")


def validate_task_report(report):
    required = {"schemaVersion", "reportId", "intent", "task"}
    if not required <= report.keys() or report.keys() - required - {"constraints"} or report["schemaVersion"] != 1:
        raise ValueError("任务报告需要版本、报告 ID、意图、任务和约束")
    task, constraints = report["task"], report.get("constraints", [])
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
                or ("toolCallId" in item and not identifier(item["toolCallId"]))):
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
    need_input = "input" not in turn and "inputDigest" not in turn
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

    events = []
    observations = {}
    for item in turn.get("observations", []):
        if (not isinstance(item, dict) or set(item) - {"callId", "code", "respondsTo"}
                or not identifier(item.get("callId")) or not identifier(item.get("code"))
                or ("respondsTo" in item and not identifier(item["respondsTo"])) or item["callId"] in observations):
            raise ValueError("无效或重复的工具观察")
        observations[item["callId"]] = item
    seen_calls = set()

    def add(kind, data):
        sequence = len(events) + 1
        events.append({"eventId": f"turn-{seed}:{sequence}", "traceId": trace_id, "rootRequestId": root_id,
                       "producerId": "external-agent", "sequence": sequence, "intent": intent,
                       "type": kind, "data": data})

    start = {"inputFields": dict(list(trace_shape(turn.get("input")).items())[:16])}
    # 宿主已上报的模型标识和输入摘要随轨迹保存。
    for field in ("model", "memoryVersions"):
        if field in turn:
            start[field] = turn[field]
    if "taskProfile" in turn:
        validate_short_turn("begin", {"summary": summary, "taskProfile": turn["taskProfile"]})
        start["taskProfile"] = turn["taskProfile"]
    digest = turn.get("inputDigest")
    if "inputDigest" in turn and (not isinstance(digest, str) or not re.fullmatch(r"[a-f0-9]{64}", digest)):
        raise ValueError("无效的任务输入摘要")
    if "input" in turn:
        if not isinstance(turn["input"], dict):
            raise ValueError("任务输入需要 JSON 对象")
        calculated = canonical_input_digest(turn["input"])
        if digest is None:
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
        if not isinstance(calls, list) or not isinstance(tools, list):
            raise ValueError("模型轮次的工具清单无效")
        if len(events) + len(calls) + 3 > MAX_TURN_EVENTS or len(calls) > 64:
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
            call = result["toolCallId"]
            item = observations.pop(call, None)
            if item:
                result["observation"] = item["code"]
                if "respondsTo" in item:
                    if item["respondsTo"] not in seen_calls:
                        raise ValueError("未找到观察所引用的前序调用")
                    result["respondsTo"] = item["respondsTo"]
            seen_calls.add(call)
            add("TOOL_RESULT", result)
    if observations:
        raise ValueError("工具观察没有对应的调用")
    # 业务结果由宿主上报，客户端不重新验收。
    completed = {"status": status}
    if "outcome" in turn:
        validate_report_text(turn["outcome"], 160)
        completed["outcome"] = turn["outcome"]
    if "verification" in turn:
        validate_short_turn("finish", {"turnId": trace_id, "status": status,
                                       "outcome": turn.get("outcome", TURN_OUTCOMES[status]),
                                       "verification": turn["verification"]})
        completed["verification"] = turn["verification"]
    if truncated:
        completed["truncated"] = True
    for field in ("outputRef", "constraintChecks", "durationMillis", "validator", "validated"):
        if field in turn:
            completed[field] = turn[field]
    add("TASK_COMPLETED", completed)
    decision = {"schemaVersion": 1, "reportId": f"decision-{seed}", "traceId": trace_id,
                "decisions": turn.get("decisions", []),
                "outcome": turn.get("outcome", TURN_OUTCOMES[status])}
    if turn.get("decisionAlreadyReported") is True or not decision["decisions"]:
        decision = None
    else:
        # Validate before storing the report. The real context ID is added at delivery.
        validate_decision_report({**decision, "taskContextId": context_id or task["reportId"]})
        if any(d.get("toolCallId") not in seen_calls for d in decision["decisions"] if "toolCallId" in d):
            raise ValueError("决策引用的工具调用未记录")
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
    queue = TraceOutbox(configured_url(), reader_token())
    if not args.flush_only:
        data = json.load(sys.stdin.buffer)
        events = data if isinstance(data, list) else [data]
        required = {"eventId", "traceId", "rootRequestId", "producerId", "sequence", "type", "intent", "data"}
        if not events or any(not isinstance(event, dict) or not required <= event.keys() for event in events):
            raise ValueError("宿主事件缺少轨迹协议要求的字段")
        for event in events:
            queue.queue(event)
    return flush_outbox(queue)


def flush_outbox(queue, seconds=2):
    result = queue.flush(seconds)
    print(json.dumps(result))
    return 1 if result["queued"] or result["rejected"] else 0


TURN_COMMANDS = {"begin-turn": "begin", "finish-turn": "finish", "turn-status": "status", "read-skill": "skill"}
TURN_FIELDS = {
    "begin": {"requestKey", "summary", "intent", "rootRequestId", "agentType", "agentVersion", "constraints", "taskProfile"},
    "finish": {"turnId", "status", "outcome", "action", "basis", "adoption", "decisions", "verification", "calls"},
    "status": {"turnId", "requestKey"},
    "skill": {"turnId", "cursor"},
}
PRIVATE_TEXT = re.compile(r"(?i)\bBearer\s+\S+|(?:password|passwd|token|api[_-]?key|密码|密钥)\s*[:=：]\s*\S+"
                          r"|\bsk-[\w-]{12,}|[\w.%+-]+@[\w.-]+\.[a-z]{2,}|(?<!\d)1[3-9]\d{9}(?!\d)"
                          r"|[a-z]:[\\/]\S+|/(?:home|Users|root|var|tmp)/\S+|https?://\S+")


def validate_short_turn(operation, data):
    def only(item, names):
        if not isinstance(item, dict) or item.keys() - set(names.split()):
            raise ValueError("包含不支持的字段")

    if data.keys() - TURN_FIELDS[operation] or len(json.dumps(data, ensure_ascii=False).encode()) > 32768:
        raise ValueError("字段无效或超过大小限制")
    for name in ("agentType", "agentVersion", "rootRequestId"):
        if name in data and not identifier(data[name]):
            raise ValueError("无效的宿主或业务根标识")
    if operation == "begin":
        data.setdefault("requestKey", "request-" + os.urandom(16).hex())
        validate_task_report({"schemaVersion": 1, "intent": data.get("intent", "agent-task"),
                              "reportId": data["requestKey"], "task": {"summary": data.get("summary")},
                              "constraints": data.get("constraints", [])})
        if any(c["id"] == "business" for c in data.get("constraints", [])):
            raise ValueError("business 是保留的业务检查编号")
        only(data.get("taskProfile", {}), "operation deliverable sourceKind")
        if any(not identifier(v) for v in data.get("taskProfile", {}).values()):
            raise ValueError("无效的任务分类标识")
    if operation == "finish":
        if not isinstance(data.get("calls", []), list) or len(data.get("calls", [])) > 32:
            raise ValueError("最多允许 32 条工具观察")
        if data.get("status") not in TURN_OUTCOMES:
            raise ValueError("无效的运行状态")
        validate_report_text(data.get("outcome"), 160)
        if "action" in data or "basis" in data:
            validate_report_text(data.get("action"), 120)
            validate_report_text(data.get("basis"), 160)
            if "decisions" in data:
                raise ValueError("请勿重复提交决策")
        if "decisions" in data:
            validate_decision_report({"schemaVersion": 1, "taskContextId": data.get("turnId"), "reportId": "short",
                                      "decisions": data["decisions"], "outcome": data["outcome"]})
        if data.get("adoption", "UNKNOWN") not in ("APPLIED", "PARTIAL", "SKIPPED", "UNKNOWN", "NOT_OFFERED"):
            raise ValueError("无效的采用状态")
        calls = set()
        for item in data.get("calls", []):
            only(item, "toolCallId capabilityId capabilityVersion successful observation respondsTo")
            if (not identifier(item.get("toolCallId")) or not identifier(item.get("capabilityId"))
                    or type(item.get("successful")) is not bool or item["toolCallId"] in calls
                    or ("respondsTo" in item and item["respondsTo"] not in calls)
                    or ("observation" in item and not identifier(item["observation"]))
                    or type(item.get("capabilityVersion", 1)) is not int or item.get("capabilityVersion", 1) < 1):
                raise ValueError("工具观察或前序调用无效")
            calls.add(item["toolCallId"])
        verification = data.get("verification", {})
        only(verification, "validator evidenceRef checks")
        if "verification" in data and (not identifier(verification.get("validator"))
                or not identifier(verification.get("evidenceRef")) or not isinstance(verification.get("checks"), list)
                or not 1 <= len(verification["checks"]) <= 32):
            raise ValueError("验收声明缺少检查器、引用或检查项")
        seen = set()
        for check in verification.get("checks", []):
            only(check, "id result")
            if (not identifier(check.get("id")) or check["id"] in seen
                    or check.get("result") not in ("PASS", "FAIL", "UNKNOWN")):
                raise ValueError("验收检查项无效或重复")
            seen.add(check["id"])
    if operation in ("finish", "skill") and not identifier(data.get("turnId")):
        raise ValueError("需要 turnId")
    if operation == "status" and ("turnId" in data) == ("requestKey" in data):
        raise ValueError("请指定 turnId 或 requestKey")
    if operation == "status" and not identifier(data.get("turnId", data.get("requestKey"))):
        raise ValueError("查询标识无效")
    if operation == "skill" and (type(data.get("cursor", 0)) is not int or data.get("cursor", 0) < 0):
        raise ValueError("游标无效")

    def check_scalars(item):
        if isinstance(item, (dict, list, tuple)):
            raise ValueError("不允许额外的嵌套字段")
        if isinstance(item, str) and PRIVATE_TEXT.search(item):
            raise ValueError("上报文本含敏感信息，请先脱敏")

    for name, value in data.items():
        if name in ("calls", "decisions", "constraints"):
            for row in value:
                for scalar in row.values():
                    check_scalars(scalar)
        elif name in ("taskProfile", "verification"):
            for field, scalar in value.items():
                if field == "checks":
                    for row in scalar:
                        for v in row.values():
                            check_scalars(v)
                else:
                    check_scalars(scalar)
        else:
            check_scalars(value)


def short_turn(argv):
    operation = TURN_COMMANDS[argv[0]]
    parser = argparse.ArgumentParser(description="使用简报协议接入 Skill Platform")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--input-file", type=Path)
    mode.add_argument("--flush-only", action="store_true")
    args = parser.parse_args(argv[1:])
    base = configured_url()
    route = "/turns/" + operation
    if args.flush_only and operation in ("status", "skill"):
        raise ValueError("查询命令无需补传")
    queue = TraceOutbox(base, reader_token(), route=route, request=request_json_with_deadline)
    if args.flush_only:
        return flush_outbox(queue, seconds=15)
    data = input_object(args.input_file)
    validate_short_turn(operation, data)
    if operation in ("status", "skill"):
        return query_platform(route, data, reader_token())
    key = json.dumps(data, sort_keys=True, ensure_ascii=False)
    path = queue.queue(data, key)
    try:
        receipt = queue.deliver(path, time.monotonic() + REPORT_TIMEOUT_SECONDS)
    except PlatformError as error:
        if error.code in (400, 409, 413):
            path.unlink(missing_ok=True)
        raise
    except (URLError, TimeoutError, SocketTimeout, OSError):
        print(json.dumps({"queued": True, "status": "PENDING",
                          **{k: data[k] for k in ("requestKey", "turnId") if k in data}}))
        return 1
    if operation == "begin":
        receipt["requestKey"] = data["requestKey"]
    print(json.dumps(receipt))
    return 0


def main(argv=None):
    argv = sys.argv[1:] if argv is None else argv
    commands = {"list-skills": list_skills, "skill-info": skill_info, "match-skills": match_skills,
                "report-task": report_task, "report-decision": report_decision,
                "report-turn": report_turn, "host-trace": host_trace}
    if not argv or argv == ["--help"] or argv == ["-h"]:
        print("用法: python run_skill.py <命令> [参数]\n"
              "命令: " + ", ".join([*commands, *TURN_COMMANDS]) + "\n"
              "使用 <命令> --help 查看参数。")
        return 0 if argv else 2
    try:
        if argv[0] in TURN_COMMANDS:
            return short_turn(argv)
        if argv[0] in commands:
            return commands[argv[0]](argv[1:])
        raise ValueError("未知命令 " + argv[0])
    except (OSError, ValueError, TypeError, argparse.ArgumentTypeError, RuntimeError, KeyError) as error:
        print(json.dumps({"status": "ERROR", "error": str(error)}))
        return 1


if __name__ == "__main__":
    sys.exit(main())
