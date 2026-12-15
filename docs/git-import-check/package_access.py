"""Build and smoke-test a clean, isolated pilot installation from the canonical Skill."""
from pathlib import Path
import hashlib
import subprocess
import sys
import zipfile

root = Path(__file__).resolve().parents[2]
src = root / "src/main/外置angent-skill配置"
out = root / "target/skill-platform-access-v1"
out.mkdir(parents=True, exist_ok=True)
files = ["SKILL.md", "run_skill.py", "agent_install_skill.md",
         "references/task-context.md", "references/host-trace.md"]
source = (src / "SKILL.md").read_text(encoding="utf-8")
start, end = ("<!-- usage-scenario:v1:" + k + " -->" for k in ("start", "end"))
assert source.count(start) == source.count(end) == 1
protocol = source.split(start)[1].split(end)[0].strip() + "\n"
assert all(f"{i}. **" in protocol for i in range(1, 7))
assert all(key in protocol for key in (
    "usageScenario", "prefix", "ignoreCase", "allowNamedPrefixException",
    "SKIPPED", "onlyIds", "targets", "adoptions", "items", "GROUP", "SKILL",
    "nextRef", "cursor", "file", "GROUP 只返回直接下级", "SKILL 才返回正文"
))
manifest = out / "mcp-usage-scenario-v1.md"
manifest.write_bytes(protocol.encode())
package = out / "skill-platform-access-v1.zip"
with zipfile.ZipFile(package, "w", zipfile.ZIP_DEFLATED) as archive:
    for name in files:
        archive.write(src / name, "skill-platform/" + name)
    archive.write(manifest, manifest.name)
with zipfile.ZipFile(package) as archive:
    assert archive.testzip() is None
    archive.extractall(out / "pilot")
pilot = out / "pilot/skill-platform"
assert protocol in (pilot / "SKILL.md").read_text(encoding="utf-8")
help_text = subprocess.check_output([sys.executable, "-B", "-X", "utf8", pilot / "run_skill.py", "--help"])
assert all(action in help_text for action in [b"begin-turn", b"read-skill", b"finish-turn", b"turn-status"])
print("P0-A PASS", hashlib.sha256(protocol.encode()).hexdigest())
