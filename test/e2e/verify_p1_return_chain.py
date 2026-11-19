"""Reproduce the P1 return chain: real Go v2 session frame bytes -> real Kotlin
DeviceSessionLoop session entry -> Kotlin-produced 904 journal_replay report ORIGINAL
bytes -> real Go authenticated entry (handshake + HMAC + seq + nonce/eventId + ts
window + attribution gate) -> isolated file-DB state/audit read-back, plus duplicate
report, reconnection and DB-reopen semantics.
No device, deployment, real credentials or external destination. Existing caches only.
The output directory must be new. Frame bytes are captured once per run from the real
Go session; cross-run byte hashes need not match (random nonce/eventId/seq meta).
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import time
import xml.etree.ElementTree as ET

ALLOWED_EXECUTABLES = {"go", "go.exe", "gradle", "gradle.bat", "gradle.exe"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output-dir", required=True)
    parser.add_argument("--gradle", required=True)
    parser.add_argument("--go", default="go")
    parser.add_argument("--java-home", required=True)
    parser.add_argument("--android-home", required=True)
    args = parser.parse_args()
    for label, executable in (("go", args.go), ("gradle", args.gradle)):
        if Path(executable).name not in ALLOWED_EXECUTABLES:
            raise SystemExit("unexpected " + label + " executable: " + executable)
    root = Path(__file__).resolve().parents[2]
    out = Path(args.output_dir).resolve()
    out.mkdir(parents=True, exist_ok=False)
    fixtures = out / "fixtures"
    fixtures.mkdir()
    temp = out / "temp"
    temp.mkdir()
    env = {k: v for k, v in os.environ.items()
           if not k.upper().startswith(("WORKTOOL", "WT_", "ORG_GRADLE_PROJECT_WORKTOOL"))}
    env.update(JAVA_HOME=args.java_home, ANDROID_HOME=args.android_home,
               GOPROXY="off", GOSUMDB="off", GOTOOLCHAIN="local", CGO_ENABLED="0",
               GOMAXPROCS="2", TMP=str(temp), TEMP=str(temp))
    record = {"sourceCommit": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root).decode().strip(),
              "scope": "Kotlin-produced 904 journal_replay report original bytes through the real Go authenticated entry into an isolated file DB; not a device or deployed-service test",
              "limits": "Plaintext encryptTypeMax=0 negotiation only; encrypted 904 and reliable-plane paths NOT_RUN. P1 test uses InMemoryJournalStore; production SessionRuntime wires SqliteJournalStore; production App-store reopen/restart NOT covered by this P1 run. Real clocks everywhere (no server clock injection); the stage-0 gradle warm-up keeps stage1->stage2b and stage2b->stage3 frame ages inside the ±30s windows, guarded in-test by a 25s drift budget. No check is disabled.",
              "stages": []}
    sources = ["test/e2e/verify_p1_return_chain.py",
               "server/internal/gateway/p1_export_test.go",
               "server/internal/gateway/p1_consume_test.go",
               "server/internal/gateway/v2.go",
               "server/internal/scheduler/pipeline.go",
               "android/app/src/main/java/cn/worktool/open/app/DeviceSessionLoop.kt",
               "android/core/protocol/src/main/kotlin/cn/worktool/open/core/protocol/session/FrameVerifier.kt",
               "android/app/src/test/java/cn/worktool/open/app/P1JournalReturnCrossEndTest.kt"]
    record["sourceHashes"] = {p: hashlib.sha256((root / p).read_bytes()).hexdigest() for p in sources}
    def save():
        (out / "manifest.json").write_text(json.dumps(record, indent=2), encoding="utf-8")
    def run(name, executable, fixed_arguments, cwd, environment):
        if Path(executable).name not in ALLOWED_EXECUTABLES:
            raise RuntimeError("executable not allowed: " + executable)
        start = time.time()
        with (out / (name + ".log")).open("wb") as log:
            code = subprocess.call([executable] + fixed_arguments, cwd=cwd, env=environment,
                                   stdout=log, stderr=subprocess.STDOUT, shell=False)
        record["stages"].append({"name": name, "executable": Path(executable).name,
                                 "arguments": fixed_arguments, "exit": code, "seconds": time.time() - start})
        save()
        if code:
            raise RuntimeError(name + " failed; see raw log")
    def verify_xml(path, expected):
        suite = ET.parse(path).getroot()
        counts = {key: int(suite.get(key, "0")) for key in ("tests", "failures", "errors", "skipped")}
        if counts != {"tests": expected, "failures": 0, "errors": 0, "skipped": 0} or len(suite.findall("testcase")) != expected:
            raise RuntimeError("unexpected test execution: " + str(counts))
        record[path.stem + "Tests"] = counts
        save()
    def go_stage_events(name):
        events = [json.loads(line) for line in (out / (name + ".log")).read_text(encoding="utf-8").splitlines() if line.startswith("{")]
        return events
    # Stage 0 (gradle warm-up): compile/configure the Kotlin test module WITHOUT the
    # WT_P1_* env so the return test skips; this keeps the stage-1->stage-2b frame-age
    # inside the ±30s windows (real clocks everywhere, no check disabled).
    run("00-gradle-warmup", args.gradle,
        [":app:testLabDebugUnitTest", "--tests", "*P1JournalReturnCrossEndTest",
         "--offline", "--no-daemon", "--max-workers=1", "--console=plain",
         "-Dorg.gradle.jvmargs=-Xmx1536m -Dfile.encoding=UTF-8", "-Pkotlin.compiler.execution.strategy=in-process",
         "-PworktoolCandidateRevision=" + record["sourceCommit"], "-PworktoolLabHost=127.0.0.1", "-PworktoolLabReliablePlane="],
        str(root / "android"), dict(env))
    # Stage 1: real Go v2 session exports hello_ack/dispatch/904 request frame bytes
    # plus return-chain context (token, device, both command IDs).
    run("01-go-export", args.go, ["test", "-p=1", "-json", "./internal/gateway", "-run",
                                  "^TestP1ExportReturnChainSession$", "-count=1", "-timeout=90s"],
        str(root / "server"), dict(env, WT_P1_EXPORT_DIR=str(fixtures)))
    events = go_stage_events("01-go-export")
    target = "TestP1ExportReturnChainSession"
    if any(e.get("Action") in ("fail", "skip") for e in events) or sum(e.get("Action") == "pass" and e.get("Test") == target for e in events) != 1:
        raise RuntimeError("Go export target did not pass exactly once without skip/fail")
    record["goExportTargetPass"] = target
    expected_files = ["hello-ack.frame", "dispatch-503.frame", "control-904.frame",
                      "token-hex", "device-id", "unknown-command-id", "frame-meta.json", "producer.sha256"]
    record["fixtureInputHashes"] = {p.name: hashlib.sha256(p.read_bytes()).hexdigest()
                                    for p in sorted(fixtures.iterdir()) if p.is_file()}
    missing = [n for n in expected_files if n not in record["fixtureInputHashes"]]
    if missing:
        raise RuntimeError("Go export incomplete: missing " + ", ".join(missing))
    save()
    # Stage 2: the real Kotlin session entry consumes those exact bytes; the real
    # DeviceSessionLoop produces the 904 report whose ORIGINAL bytes are exported.
    kotlin_env = dict(env,
                      WT_P1_HELLO_ACK=(fixtures / "hello-ack.frame").read_text(encoding="utf-8"),
                      WT_P1_DISPATCH=(fixtures / "dispatch-503.frame").read_text(encoding="utf-8"),
                      WT_P1_CONTROL=(fixtures / "control-904.frame").read_text(encoding="utf-8"),
                      WT_P1_META_JSON=(fixtures / "frame-meta.json").read_text(encoding="utf-8"),
                      WT_P1_TOKEN_HEX=(fixtures / "token-hex").read_text(encoding="utf-8"),
                      WT_P1_DEVICE_ID=(fixtures / "device-id").read_text(encoding="utf-8"),
                      WT_P1_REPORT_DIR=str(fixtures))
    run("02-kotlin-return", args.gradle,
        [":app:testLabDebugUnitTest", "--tests", "*P1JournalReturnCrossEndTest",
         "--rerun", "--offline", "--no-daemon", "--max-workers=1", "--console=plain",
         "-Dorg.gradle.jvmargs=-Xmx1536m -Dfile.encoding=UTF-8", "-Pkotlin.compiler.execution.strategy=in-process",
         "-PworktoolCandidateRevision=" + record["sourceCommit"], "-PworktoolLabHost=127.0.0.1", "-PworktoolLabReliablePlane="],
        str(root / "android"), kotlin_env)
    xml = root / "android/app/build/test-results/testLabDebugUnitTest"
    shutil.copy2(xml / "TEST-cn.worktool.open.app.P1JournalReturnCrossEndTest.xml", out / "producer.xml")
    verify_xml(out / "producer.xml", 1)
    for name in ("p1-kotlin-904-report.frame", "p1-kotlin-context.json"):
        if name not in {p.name for p in fixtures.iterdir()}:
            raise RuntimeError("Kotlin return export incomplete: missing " + name)
    # The Kotlin report bytes must be untouched by this orchestrator: hash now, and
    # stage 3 must observe the identical bytes.
    report_hash = hashlib.sha256((fixtures / "p1-kotlin-904-report.frame").read_bytes()).hexdigest()
    record["kotlinReportSha256"] = report_hash
    save()
    # Stage 3: the Kotlin-produced ORIGINAL bytes go through the real Go authenticated
    # entry (reconnected session, seq prefill heartbeats, anchored server clock) into
    # an isolated file DB; duplicate/repeat/reopen semantics asserted in-test.
    run("03-go-consume", args.go, ["test", "-p=1", "-json", "./internal/gateway", "-run",
                                   "^TestP1ConsumeKotlinReportReturnChain$", "-count=1", "-timeout=120s"],
        str(root / "server"), dict(env, WT_P1_CONSUME_DIR=str(fixtures)))
    events = go_stage_events("03-go-consume")
    target3 = "TestP1ConsumeKotlinReportReturnChain"
    if any(e.get("Action") in ("fail", "skip") for e in events) or sum(e.get("Action") == "pass" and e.get("Test") == target3 for e in events) != 1:
        raise RuntimeError("Go consume target did not pass exactly once without skip/fail")
    record["goConsumeTargetPass"] = target3
    record["kotlinReportSha256Unchanged"] = hashlib.sha256((fixtures / "p1-kotlin-904-report.frame").read_bytes()).hexdigest() == report_hash
    if not record["kotlinReportSha256Unchanged"]:
        raise RuntimeError("Kotlin report bytes changed after export")
    record["fixturesUnchanged"] = all(hashlib.sha256((fixtures / p).read_bytes()).hexdigest() == h
                                      for p, h in record["fixtureInputHashes"].items())
    if not record["fixturesUnchanged"]:
        raise RuntimeError("Go export files changed after export")
    record["files"] = {p.name: {"bytes": p.stat().st_size, "sha256": hashlib.sha256(p.read_bytes()).hexdigest()}
                       for p in sorted(fixtures.iterdir()) if p.is_file()}
    record["sourceHashesUnchanged"] = all(hashlib.sha256((root / p).read_bytes()).hexdigest() == h
                                          for p, h in record["sourceHashes"].items())
    if not record["sourceHashesUnchanged"]:
        raise RuntimeError("source changed during verification")
    record["status"] = "PASS_KOTLIN_PRODUCED_904_REPORT_THROUGH_GO_REAL_ENTRY_TO_ISOLATED_DB"
    save()
    print(json.dumps(record, indent=2))


if __name__ == "__main__":
    main()
