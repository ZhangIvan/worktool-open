"""Read-only audit of the named WorkTool handover. Argument: original local-private directory."""

import argparse
import hashlib
import json
import sys
from pathlib import Path
from uuid import UUID


# Type, actual error code and stage observed in the original run.
BATCHES = {
    "p219g": [(206, 0, ""), (219, 0, "")] * 3,
    "pA": [(205, 201004, "可信发送后验"), (208, 201004, "可信发送后验"),
           (209, 201004, "可信发送后验"), (218, 201004, "可信发送后验"),
           (223, 101005, "切换企业未校准"), (243, 101002, "扫码流程尚不可用"),
           (233, 201004, "可信绑定"), (511, 201001, "未找到日历入口")],
    "pB": [(221, 201001, "未找到待办按钮"), (227, 201001, "首条待转发消息未找到"),
           (228, 201001, "首条待转发消息未找到"), (220, 201004, "直接发申请未取证")],
    "p244c": [(244, 201001, "群设置页滚动 0 次")],
}
ARTIFACTS = {
    "release/worktool-open-server-503d9e4-linux-amd64.tar.gz": "95366e15101babc61ecb9d1df059d2c1f6aced3d17f73404fa20b7bcbf4c1b6e",
    "release/wtos-windows-amd64-503d9e4.exe": "1f72d33c60589dddc0510c2421b481d6d57504848b45beb4bd060e820f32bda9",
    "app-release-signed-503d9e4.apk": "f43a7ad170017f6413d2d1456dfeb73e26e5336cb535060e33a5f6d5b0b3187c",
    "app-lab-acceptance-capture.apk": "725d1adf778cd0e4e0cf063396e3b016abd7b76ae921f26dc30ade4793460b4e",
}


def check(condition, location):
    if not condition:
        raise ValueError(location)


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def audit_batch(root, name, observations, seen):
    batch = root / name
    report = read(batch / "results.json")
    plan_name = ("p244b" if name == "p244c" else name) + ".json"
    steps = read(root / plan_name)["steps"]
    rows = report["rows"]
    check(report["plan"] == plan_name and len(rows) == len(steps) == len(observations), name + "/plan")
    check(report["device"] == "lab-40b9b02443801ecd" and
          report["base"] == "https://192.168.5.53:18465", name + "/environment")
    receipt_ids = set()
    groups = []
    for index, (row, step, observation) in enumerate(zip(rows, steps, observations), 1):
        typ, code, stage = observation
        where = f"{name} step {index} ({typ})"
        cid = row["cid"]
        check(str(UUID(cid)) == cid and cid not in seen, where + "/command ID")
        seen.add(cid)
        receipt_ids.add(cid + ".json")
        receipt = read(batch / "receipts" / (cid + ".json"))
        command = receipt["command"]
        results = [r["payload"] for r in receipt["results"] if r["kind"] == "exec_result"]
        check(len(results) == 1, where + "/result count")
        result = results[0]
        check(command["commandId"] == result["commandId"] == cid and command["target"] == report["device"],
              where + "/identity")
        check(row["i"] == index and int(row["type"]) == int(step["type"]) == command["type"] ==
              result["commandType"] == typ, where + "/type")
        # The originating runner substitutes <T> in string values; the dated plans have no dynamic keys.
        params = json.loads(json.dumps(step["params"], ensure_ascii=False).replace("<T>", report["stamp"]))
        check(row["params"] == params and json.loads(command["payload"]) == dict(params, type=typ), where + "/params")
        terminal = "succeeded" if code == 0 else "failed"
        check(command["state"] == command["terminalState"] == result["finalState"] ==
              row["terminal"] == row["state"] == terminal, where + "/terminal")
        check(command["dryRun"] is False and result["dryRun"] is False, where + "/dry run")
        check(result["errorCode"] == row["ec"] == code and stage in result["errorReason"] and
              row["reason"] == result["errorReason"][:160], where + "/outcome")
        expected = step.get("expect", {"terminal": "succeeded", "ec": 0})
        ok = expected == {"terminal": terminal, "ec": code}
        check(expected == row["expect"] and row["ok"] is ok and ok == (name != "p244c"), where + "/expectation")
        if name == "p219g":
            groups.append(params["groupName"])
    if groups:
        check(groups[::2] == groups[1::2] and len(set(groups)) == 3, name + "/group pairs")
    check(receipt_ids == {p.name for p in (batch / "receipts").glob("*.json")}, name + "/receipt set")
    check(report["allOk"] is all(row["ok"] for row in rows), name + "/batch verdict")
    print(f"{name}: {len(rows)} receipts matched")


def audit(private):
    evidence = private / "evidence" / "2026-12-01" / "device-acceptance"
    seen = set()
    for name, observations in BATCHES.items():
        audit_batch(evidence, name, observations, seen)
    empty = evidence / "p244b"
    check((empty / "receipts").is_dir() and not any((empty / "receipts").iterdir()) and
          not (empty / "results.json").exists(), "p244b unexpectedly has results or is missing")
    for name, expected in ARTIFACTS.items():
        digest = hashlib.sha256()
        with (private / "build" / name).open("rb") as source:
            for block in iter(lambda: source.read(1024 * 1024), b""):
                digest.update(block)
        check(digest.hexdigest() == expected, name + "/SHA-256")
    print(f"{len(seen)} historical receipts and {len(ARTIFACTS)} artifact hashes matched")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("local_private", type=Path)
    try:
        audit(parser.parse_args().local_private)
    except (OSError, ValueError, KeyError, TypeError) as exc:
        sys.exit(f"Handover audit failed: {exc}")
