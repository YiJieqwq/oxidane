"""Offline shape checks. Run with Python 3 and jsonschema 4.18+ installed."""
from copy import deepcopy
from pathlib import Path
import json

from jsonschema import Draft202012Validator

folder = Path(__file__).resolve().parent
schema = json.loads((folder / "contract.schema.json").read_text(encoding="utf8"))
examples = json.loads((folder / "examples.json").read_text(encoding="utf8"))
Draft202012Validator.check_schema(schema)
validator = Draft202012Validator(schema)

for record in examples:
    validator.validate(record)

rejected = 0


def reject(index, section, change, remove=()):
    global rejected
    record = deepcopy(examples[index])
    for key in remove:
        del record[section][key]
    record[section].update(change)
    if validator.is_valid(record):
        raise ValueError(f"Invalid fixture accepted: {record!r}")
    rejected += 1


for path in (
    "", "source.zip", "/workspace", "/workspace/",
    "/workspace/../private", "/workspace/./x", "/workspace/dir//a",
    "/workspace/x/..", "/workspace/a\\b", "/workspace/x\ny", "/workspace/x\n",
    "/workspace/x\0", "/data/user/0/db", "file:///workspace/x",
    "/oxidane/environments/Dev/workspace/x", "artifact://",
):
    reject(1, "input", {"from": path})
for target in (
    "artifact://a_demo_v1", "/oxidane/library/a",
    examples[0]["input"]["from"], "/workspace/dir/", "/workspace/foo/../b",
):
    reject(1, "input", {"to": target})
reject(1, "input", {"if_exists": "overwrite"})
reject(1, "input", {"grant": "admin"})
reject(1, "result", {"bytes": -1})
reject(4, "input", {"from": "artifact://a_demo_v1"})
reject(4, "input", {"recipient_thread_id": "Reviewer"})
reject(6, "input", {"code": ""})
reject(7, "input", {"timeout_ms": 0})
reject(7, "input", {"cwd": "/home"})
reject(8, "result", {"output": "/workspace"})
reject(9, "result", {}, ["exit_code"])
reject(10, "input", {"cwd": "/workspace"})
reject(10, "input", {"environment_id": examples[8]["input"]["environment_id"]})
reject(11, "result", {"exit_code": 0})
reject(12, "input", {"session_id": "sh_1"}, ["run_id"])
reject(13, "input", {"cursor": -1})
reject(14, "input", {"run_id": "run_3"}, ["session_id"])

for path in ("/workspace/海边 散步.zip", "/workspace/.gitignore", "/workspace/docs/a...b"):
    copy = deepcopy(examples[1])
    copy["input"]["from"] = path
    validator.validate(copy)

for status in ("unknown", "needs_approval"):
    copy = deepcopy(examples[1])
    copy["result"] = {"operation_id": "op_check", "status": status}
    validator.validate(copy)

print(f"{len(examples)} example pairs and 5 additional valid cases passed, "
      f"{rejected} malformed records rejected. Shape checks only.")

# Publication records must keep the actual destination after the default changes.
reject(0, "input", {"from": examples[0]["input"]["from"].replace("v_msg1/att_1/", "")})
reject(0, "result", {"to": "/workspace/source.zip"})
reject(0, "result", {"binding_generation": 0})
reject(0, "result", {}, ["binding_generation"])
for status in ("failed", "running", "unknown", "needs_approval", "not_started"):
    reject(6, "result", {"events": [{"operation_id": "op_child", "status": status}]})
partial = deepcopy(examples[6])
partial["result"].update(status="partial", events=[
    {"operation_id": "op_1", "status": "succeeded"},
    {"operation_id": "op_2", "status": "needs_approval"},
    {"operation_id": "op_3", "status": "not_started"},
    {"operation_id": "op_4", "status": "failed", "code": "DENIED"},
])
validator.validate(partial)
print("Checked explicit file identities and partial program receipts")
