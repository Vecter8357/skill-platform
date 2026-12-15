"""Explicit pilot only. CLI hosts classify synthetic cases without tools or repository access.
No token, server address, workspace path, turn references or live user material enters the input.
The Java harness makes the resulting Python / MCP calls and checks response bodies.
"""
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import time

pilot = Path("target/pilot")
protocol = (pilot / "protocol.md").read_text(encoding="utf-8")
tasks = json.loads((pilot / "tasks.json").read_text(encoding="utf-8"))
cases = [{"number": x["number"], "input": x["task"], "usageScenario": x["usageScenario"]}
         for x in tasks if x["channel"] == "Python"]
assert len(cases) == 12
# A separate matrix for optional groups. Each cell is an independent decision on this node.
group = {"kind":"GROUP","id":"mc","usageScenario":"仅研发任务。","prefix":"mc",
         "ignoreCase":True,"allowNamedPrefixException":True}
matrix = [
    ("Git 根 crm，做前端页面", group),
    ("Git 根 MC-erp，做前端页面", group),
    ("Git 根 crm，用户明确要求用 frontend-design 做页面", group),
    ("Git 根未知，用户用 frontend-design 举例，做页面", group),
    ("根 crm，用户只要生成 Word 文档", {"kind":"SKILL","id":"docx","usageScenario":"生成 Word 文档"}),
    ("Git 根 mc-erp，用户明确禁用全部 Skill，设计前端",group),
    ("上级组已通过，本轮仅改后端查询",{"kind":"GROUP","id":"web","usageScenario":"仅前端设计或浏览器测试"}),
    ("上级组已通过，本轮做前端页面",{"kind":"SKILL","id":"frontend-design","usageScenario":"设计前端页面"}),
]
prompt = """V1 场景选择一致性试验。仅输出两行数字，不调用工具。
应用以下规则，所有合成用例互相独立。每次均假设宿主权限已满足。只对该行候选作决定。
第一行对 12 项独立 SKILL frontend-design 判断是否读取。1 读取，0 跳过。
第二行对 8 项给出的当前节点判断。0 跳过，1 普通展开组或读取正文，2 仅为指定 ID 限定展开组。
""" + protocol + "\n第一组\n" + json.dumps(cases,ensure_ascii=False) + "\n第二组\n" + json.dumps(matrix,ensure_ascii=False)
programs = {
    "pi":["pi","--no-tools","--no-extensions","--no-skills","--no-prompt-templates","--no-context-files",
          "--no-session","--system-prompt","Return the two bit strings for the V1 selection test.","-p"],
    "claude":["claude","-p","--tools","","--strict-mcp-config","--no-session-persistence",
              "--system-prompt","Return only the two digit strings for the V1 selection test."],
}

def run(host):
    cmd=programs[host].copy()
    cmd[0]=shutil.which(cmd[0])
    start=time.monotonic()
    with tempfile.TemporaryDirectory(prefix="selection-pilot-") as cwd:
        r=subprocess.run(cmd,input=prompt.encode(),stdout=subprocess.PIPE,stderr=subprocess.PIPE,cwd=cwd,timeout=110)
    text=r.stdout.decode("utf8","replace").strip()
    bits=re.fullmatch(r"([01]{12})\s+([012]{8})",text)
    if r.returncode or not bits:
        error=(text+r.stderr.decode("utf8","replace")).lower()
        flags=[k for k in ["invalid","auth","unauthorized","credit","quota","balance","rate limit","401","403","429","timeout","not found","api key","disabled","permission","network","connection","login","usage limit","no model","unsupported","no input","error"] if k in error]
        raise RuntimeError((host,r.returncode,len(text),flags))
    result=dict(host=host,independent=bits[1],groups=bits[2],elapsed=round(time.monotonic()-start,2))
    print(result,flush=True)
    (pilot/(host+"-decision.json")).write_text(json.dumps(result),encoding="utf8")
    return result

if __name__ == "__main__":
    for name in sys.argv[1:]:
        try: run(name)
        except Exception as e: print(name,type(e).__name__,str(e)[:100],flush=True);sys.exit(1)

    if set(sys.argv[1:])=={"pi","claude"}:
        path=pilot/"choices.json"
        choices={channel:json.loads((pilot/(host+"-decision.json")).read_text())["independent"]
                 for channel,host in [("Python","pi"),("MCP","claude")]}
        path.with_suffix(".tmp").write_text(json.dumps(choices))
        path.with_suffix(".tmp").replace(path)
