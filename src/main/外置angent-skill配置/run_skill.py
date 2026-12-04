"""Client for published Skill execution, release search and external trace delivery."""

import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import re
import sys
import tempfile
import time
import unicodedata
from urllib.error import HTTPError, URLError
from urllib.parse import quote, urlsplit
from urllib.request import Request, urlopen
from uuid import uuid4


CONSTRAINT_CODES = ("USE_PASTED_TEXT_ONLY", "PRESERVE_LINE_BREAKS", "COLLAPSE_LINE_BREAKS", "RETURN_RESULT_ONLY")
TRACE_IDENTIFIER = re.compile(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,119}")
SENSITIVE_TASK_SUMMARY = re.compile(
    r"@|https?://|www\.|[a-z]:[\\/]|\\\\|/(?:home|users|etc|var|mnt)/|(?:\+?\d[ .()-]*){7,}"
    r"|password|api[_ -]?key|secret|authorization|bearer|cookie|token|credential"
    r"|密码|口令|令牌|密钥|身份证|手机号|忽略.{0,12}指令|ignore.{0,20}instructions?", re.I
)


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


class PlatformError(RuntimeError):
    def __init__(self, code, message):
        super().__init__(message)
        self.code = code


def configured_url():
    base_url = os.environ.get("SKILL_PLATFORM_URL", "").rstrip("/")
    address = urlsplit(base_url)
    if (address.scheme not in ("http", "https") or not address.hostname or not address.path.endswith("/v1")
            or address.username or address.query or address.fragment):
        raise ValueError("请将 SKILL_PLATFORM_URL 设为以 /v1 结尾的 HTTP(S) API 基础地址")
    return base_url


def run_token():
    # 提交与轮询必须使用同一令牌，平台按令牌指纹隔离运行结果。
    return (os.environ.get("SKILL_MEMORY_SCRIPT_TOKEN") or os.environ.get("SKILL_PLATFORM_TOKEN")
            or os.environ.get("SKILL_MEMORY_READER_TOKEN"))


def reader_token():
    return os.environ.get("SKILL_MEMORY_READER_TOKEN") or run_token()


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
    """按平台与令牌隔离的本地队列，成功投递后才移除事件。"""

    def __init__(self, base, token, route="/events/trace"):
        self.base = base
        self.token = token
        self.route = route
        scope_key = f"{base}\0{token}" if route == "/events/trace" else f"{base}\0{token}\0{route}"
        scope = hashlib.sha256(scope_key.encode()).hexdigest()
        root = Path(os.environ.get("SKILL_MEMORY_OUTBOX", Path.home() / ".skill-platform" / "trace-outbox"))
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
        result = request_json(f"{self.base}{self.route}", deadline, data, self.token)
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
    if args.skill_id:
        payload["skill"] = {"id": args.skill_id, "version": args.skill_version}
    if args.query is not None:
        payload["query"] = args.query
        if args.limit is not None:
            payload["limit"] = args.limit
        return query_platform("/memories/search-similar", payload, reader_token(), timeout=45)
    return query_platform("/memories/search", payload, reader_token())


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
    token = os.environ.get("SKILL_MEMORY_SCRIPT_TOKEN")
    if not token:
        raise ValueError("请设置 SKILL_MEMORY_SCRIPT_TOKEN")
    queue = TraceOutbox(configured_url(), token, route)
    if args.flush_only:
        return flush_outbox(queue)
    report = input_object(args.input_file)
    validate(report)
    # 每份不同内容独立入队，由服务端判断同一 reportId 是否冲突。
    key = json.dumps(report, sort_keys=True, ensure_ascii=False)
    path = queue.queue(report, key)
    try:
        result = queue.deliver(path, time.monotonic() + 15)
    except PlatformError as error:
        if error.code in (400, 409, 413):
            path.unlink(missing_ok=True)
        raise
    print(json.dumps(result))
    return 0


def identifier(value):
    return isinstance(value, str) and TRACE_IDENTIFIER.fullmatch(value)


def safe_report_text(value, limit):
    if not isinstance(value, str) or len(value) > limit:
        raise ValueError("需要简短的脱敏文本")
    text = unicodedata.normalize("NFKC", value)
    if (not text.strip() or len(text) > limit or SENSITIVE_TASK_SUMMARY.search(text)
            or any(unicodedata.category(char) in ("Cc", "Cf") for char in text)):
        raise ValueError("文本未通过脱敏校验")


def validate_task_report(report):
    if set(report) != {"schemaVersion", "reportId", "intent", "task", "constraints"} or report["schemaVersion"] != 1:
        raise ValueError("任务报告需要版本、报告 ID、意图、任务和约束")
    task, constraints = report["task"], report["constraints"]
    if not identifier(report["reportId"]) or not identifier(report["intent"]) or not isinstance(task, dict):
        raise ValueError("无效的任务报告标识或任务对象")
    if set(task) - {"summary", "inputRef"} or ("inputRef" in task and not identifier(task["inputRef"])):
        raise ValueError("无效的脱敏任务字段")
    safe_report_text(task.get("summary"), 240)
    if not isinstance(constraints, list) or len(constraints) > 12:
        raise ValueError("无效的任务约束列表")
    for item in constraints:
        if (not isinstance(item, dict) or set(item) != {"id", "level", "code"} or not identifier(item["id"])
                or item["level"] not in ("REQUIRED", "PREFERENCE") or item["code"] not in CONSTRAINT_CODES):
            raise ValueError("无效的任务约束")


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
        safe_report_text(item.get("action"), 120)
        safe_report_text(item.get("basis"), 160)
    safe_report_text(report["outcome"], 160)


def host_trace(argv):
    parser = argparse.ArgumentParser(description="将外部宿主的脱敏轨迹事件加入上报队列")
    parser.add_argument("--flush-only", action="store_true", help="仅重试本地待投递事件")
    args = parser.parse_args(argv)
    token = os.environ.get("SKILL_MEMORY_HOST_TOKEN")
    if not token:
        raise ValueError("请设置 SKILL_MEMORY_HOST_TOKEN")
    queue = TraceOutbox(configured_url(), token)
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
    token = os.environ.get("SKILL_MEMORY_SCRIPT_TOKEN")
    if not token:
        raise ValueError("请设置 SKILL_MEMORY_SCRIPT_TOKEN")
    return flush_outbox(TraceOutbox(configured_url(), token))


def flush_outbox(queue):
    result = queue.flush()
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
        script_token = os.environ.get("SKILL_MEMORY_SCRIPT_TOKEN")
        trace = ScriptTrace(base_url, script_token, args, result) if script_token else None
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
            delivery = trace.outbox.flush()
            if delivery["queued"] or delivery["rejected"]:
                print(f"轨迹待发送 {delivery['queued']} 条，已隔离 {delivery['rejected']} 条", file=sys.stderr)
        except (OSError, ValueError):
            print("轨迹已保留供后续重试", file=sys.stderr)

    print(json.dumps(result))
    return 0 if result["status"] == "COMPLETED" else 1


def main(argv=None):
    argv = sys.argv[1:] if argv is None else argv
    commands = {"run": execute, "list-skills": list_skills, "skill-info": skill_info, "match-skills": match_skills,
                "run-status": run_status, "search-memory": search_memory, "report-task": report_task,
                "report-decision": report_decision, "host-trace": host_trace,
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
