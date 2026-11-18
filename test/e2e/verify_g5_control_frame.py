"""Reproduce G5 control-frame chain: Go production 904 journal_replay frame bytes
-> Kotlin real session entry -> FrameVerifier/handleControlPayload -> synthetic
ledger reply, plus tamper/replay/gap/pre-handshake negatives.
No device, deployment, real credentials or external destination. Existing caches only.
The output directory must be new. Frame bytes are captured once per run from the
real Go session; cross-run byte hashes need not match (random nonce/eventId/seq meta).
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
              "scope": "one real Go v2 session's signed frame bytes through the real Kotlin session entry; not a device or deployed-service test",
              "limits": "Plaintext encryptTypeMax=0 negotiation only (Android without sessionCrypto); encrypted 904 and reliable-plane paths NOT_RUN. Kotlin transport is in-memory; no network.",
              "stages": []}
    sources = ["test/e2e/verify_g5_control_frame.py",
               "server/internal/gateway/g5_export_test.go",
               "server/internal/gateway/v2.go",
               "server/internal/gateway/gateway.go",
               "server/internal/wire/control.go",
               "android/app/src/main/java/cn/worktool/open/app/DeviceSessionLoop.kt",
               "android/core/protocol/src/main/kotlin/cn/worktool/open/core/protocol/session/FrameVerifier.kt",
               "android/app/src/test/java/cn/worktool/open/app/G5JournalReplayCrossEndTest.kt"]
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
    # Stage 1: Go session exports its real signed frame bytes.
    run("01-go-export", args.go, ["test", "-p=1", "-json", "./internal/gateway", "-run",
                                  "^TestG5ExportJournalReplayControlFrame$", "-count=1", "-timeout=90s"],
        str(root / "server"), dict(env, WT_G5_EXPORT_DIR=str(fixtures)))
    events = [json.loads(line) for line in (out / "01-go-export.log").read_text(encoding="utf-8").splitlines() if line.startswith("{")]
    target = "TestG5ExportJournalReplayControlFrame"
    if any(e.get("Action") in ("fail", "skip") for e in events) or sum(e.get("Action") == "pass" and e.get("Test") == target for e in events) != 1:
        raise RuntimeError("Go export target did not pass exactly once without skip/fail")
    record["goExportTargetPass"] = target
    expected_files = ["hello-ack.frame", "dispatch-503.frame", "control-904.frame",
                      "token-hex", "device-id", "frame-meta.json", "producer.sha256"]
    record["fixtureInputHashes"] = {p.name: hashlib.sha256(p.read_bytes()).hexdigest()
                                    for p in sorted(fixtures.iterdir()) if p.is_file()}
    missing = [n for n in expected_files if n not in record["fixtureInputHashes"]]
    if missing:
        raise RuntimeError("Go export incomplete: missing " + ", ".join(missing))
    save()
    # Stage 2: Kotlin consumes the exact same bytes through the real session entry.
    kotlin_env = dict(env,
                      WT_G5_HELLO_ACK=(fixtures / "hello-ack.frame").read_text(encoding="utf-8"),
                      WT_G5_DISPATCH=(fixtures / "dispatch-503.frame").read_text(encoding="utf-8"),
                      WT_G5_CONTROL=(fixtures / "control-904.frame").read_text(encoding="utf-8"),
                      WT_G5_META_JSON=(fixtures / "frame-meta.json").read_text(encoding="utf-8"),
                      WT_G5_TOKEN_HEX=(fixtures / "token-hex").read_text(encoding="utf-8"),
                      WT_G5_DEVICE_ID=(fixtures / "device-id").read_text(encoding="utf-8"))
    run("02-kotlin-consume", args.gradle,
        [":app:testLabDebugUnitTest", "--tests", "*G5JournalReplayCrossEndTest",
         "--rerun", "--offline", "--no-daemon", "--max-workers=1", "--console=plain",
         "-Dorg.gradle.jvmargs=-Xmx1536m -Dfile.encoding=UTF-8", "-Pkotlin.compiler.execution.strategy=in-process",
         "-PworktoolCandidateRevision=" + record["sourceCommit"], "-PworktoolLabHost=127.0.0.1", "-PworktoolLabReliablePlane="],
        str(root / "android"), kotlin_env)
    xml = root / "android/app/build/test-results/testLabDebugUnitTest"
    shutil.copy2(xml / "TEST-cn.worktool.open.app.G5JournalReplayCrossEndTest.xml", out / "consumer.xml")
    verify_xml(out / "consumer.xml", 5)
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
    record["status"] = "PASS_GO_PRODUCED_904_FRAME_THROUGH_KOTLIN_REAL_SESSION_ENTRY"
    save()
    print(json.dumps(record, indent=2))


if __name__ == "__main__":
    main()
