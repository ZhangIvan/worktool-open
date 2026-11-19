"""Encrypted 904 both-direction production chain (package B): one real negotiated
v2 session (encryptTypeMax=2, X25519+HKDF session key) carries Go-produced
encrypted dispatch/904-request original bytes to the real Kotlin entry (production
SessionCrypto derive + FrameVerifier + DeviceSessionLoop), and the Kotlin-produced
encrypted 904 report original bytes return through the SAME live Go session (HMAC
on ciphertext digest -> GCM decrypt -> attribution gate -> scheduler -> isolated
DB read-back). Negatives: wrong-key GCM, wrong-session ciphertext, cross-device
entries. Live-session file bridge with bounded budgets (Kotlin readiness wait
150s before the session starts, Go reply wait 40s inside the 45s session
deadline - no frames are sent while waiting, heartbeats only backfill seq
2..K-1 after the reply arrives); any timeout fails explicitly - no production
time window is widened. Synthetic identities and keys only; Kotlin transport
remains an in-memory stand-in (no real network/device).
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
    bridge = out / "bridge"
    bridge.mkdir()
    temp = out / "temp"
    temp.mkdir()
    env = {k: v for k, v in os.environ.items()
           if not k.upper().startswith(("WORKTOOL", "WT_", "ORG_GRADLE_PROJECT_WORKTOOL"))}
    env.update(JAVA_HOME=args.java_home, ANDROID_HOME=args.android_home,
               GOPROXY="off", GOSUMDB="off", GOTOOLCHAIN="local", CGO_ENABLED="0",
               GOMAXPROCS="2", TMP=str(temp), TEMP=str(temp))
    record = {"sourceCommit": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root).decode().strip(),
              "sourceTreeDirty": subprocess.run(["git", "status", "--porcelain"], cwd=root,
                                                capture_output=True, text=True,
                                                encoding="utf-8").stdout.strip() or "clean",
              "scope": "encrypted 904 both directions through one live negotiated session via file bridge; not a device or deployed-service test",
              "limits": "encryptTypeMax=2 GCM session crypto only; reliable-plane 904 NOT_RUN. Kotlin transport is in-memory (no network); Kotlin journal is InMemoryJournalStore (App-restart persistence NOT covered). All uplink/downlink checks (HMAC/nonce/seq/ts/GCM/attribution) run as production code with real clocks; bridge waits are bounded and fail on timeout.",
              "stages": []}
    sources = ["test/e2e/verify_b_encrypted904.py",
               "server/internal/gateway/b_encrypted904_test.go",
               "server/internal/gateway/v2.go",
               "android/app/src/main/java/cn/worktool/open/app/DeviceSessionLoop.kt",
               "android/core/protocol/src/main/kotlin/cn/worktool/open/core/protocol/session/SessionCrypto.kt",
               "android/core/protocol/src/main/kotlin/cn/worktool/open/core/protocol/session/FrameBuilder.kt",
               "android/app/src/test/java/cn/worktool/open/app/BEncrypted904CrossEndTest.kt"]
    record["sourceHashes"] = {p: hashlib.sha256((root / p).read_bytes()).hexdigest() for p in sources}
    def save():
        (out / "manifest.json").write_text(json.dumps(record, indent=2), encoding="utf-8")

    def gradle_cmd(tests):
        return [":app:testLabDebugUnitTest", "--tests", tests,
                "--rerun", "--offline", "--no-daemon", "--max-workers=1", "--console=plain",
                "-Dorg.gradle.jvmargs=-Xmx1536m -Dfile.encoding=UTF-8",
                "-Pkotlin.compiler.execution.strategy=in-process",
                "-PworktoolCandidateRevision=" + record["sourceCommit"],
                "-PworktoolLabHost=127.0.0.1", "-PworktoolLabReliablePlane="]

    def stage(name, executable, argv, cwd, environment, wait=True, timeout=None):
        if Path(executable).name not in ALLOWED_EXECUTABLES:
            raise RuntimeError("executable not allowed: " + executable)
        start = time.time()
        log = (out / (name + ".log")).open("wb")
        proc = subprocess.Popen([executable] + argv, cwd=cwd, env=environment,
                                stdout=log, stderr=subprocess.STDOUT, shell=False)
        record["stages"].append({"name": name, "executable": Path(executable).name,
                                 "arguments": argv, "pid": proc.pid, "started": True})
        save()
        if not wait:
            return proc, log
        try:
            code = proc.wait(timeout=timeout)
        except subprocess.TimeoutExpired:
            proc.kill()
            record["stages"][-1].update(exit="TIMEOUT", seconds=time.time() - start)
            save()
            raise RuntimeError(name + " timed out")
        record["stages"][-1].update(exit=code, seconds=time.time() - start)
        save()
        if code:
            raise RuntimeError(name + " failed; see raw log")
        return proc, log

    # Stage 0: gradle warm-up WITHOUT env (target test skips; compile/config cached).
    stage("00-gradle-warmup", args.gradle, gradle_cmd("*BEncrypted904CrossEndTest"),
          str(root / "android"), dict(env))
    # Stage 1: Kotlin side first - it polls the bridge for Go's frames (150s budget).
    kotlin_env = dict(env, WT_B_BRIDGE_DIR=str(bridge))
    kotlin_proc, kotlin_log = stage("01-kotlin-bridge", args.gradle,
                                    gradle_cmd("*BEncrypted904CrossEndTest"),
                                    str(root / "android"), kotlin_env, wait=False)
    # Stage 2: Go bridge test - builds the live encrypted session, exports original
    # bytes, waits for the Kotlin encrypted report (180s, heartbeat keepalive),
    # replays it on the same session and runs all assertions + negatives.
    go_env = dict(env, WT_B_BRIDGE_DIR=str(bridge))
    go_proc = subprocess.run([args.go, "test", "-p=1", "-json", "./internal/gateway", "-run",
                              "^TestBEncrypted904Bridge$", "-count=1", "-timeout=400s"],
                             cwd=str(root / "server"), env=go_env,
                             stdout=(out / "02-go-bridge.log").open("wb"),
                             stderr=subprocess.STDOUT, shell=False)
    record["stages"].append({"name": "02-go-bridge", "executable": "go",
                             "arguments": ["test", "-p=1", "-json", "./internal/gateway", "-run",
                                           "^TestBEncrypted904Bridge$", "-count=1", "-timeout=400s"],
                             "exit": go_proc.returncode})
    save()
    # Join Kotlin (bounded): it should finish right after writing the report.
    try:
        kotlin_code = kotlin_proc.wait(timeout=240)
    except subprocess.TimeoutExpired:
        kotlin_proc.kill()
        kotlin_log.close()
        record["stages"][1].update(exit="TIMEOUT")
        save()
        raise RuntimeError("kotlin bridge stage timed out")
    kotlin_log.close()
    record["stages"][1].update(exit=kotlin_code, seconds=None)
    save()
    if go_proc.returncode != 0 or kotlin_code != 0:
        raise RuntimeError(f"bridge stages failed: go={go_proc.returncode} kotlin={kotlin_code}")
    # Go target passed exactly once without skip/fail noise.
    events = [json.loads(line) for line in (out / "02-go-bridge.log").read_text(encoding="utf-8", errors="ignore").splitlines() if line.startswith("{")]
    target = "TestBEncrypted904Bridge"
    if any(e.get("Action") in ("fail", "skip") for e in events) or sum(e.get("Action") == "pass" and e.get("Test") == target for e in events) != 1:
        raise RuntimeError("Go bridge target did not pass exactly once without skip/fail")
    record["goBridgeTargetPass"] = target
    # Kotlin XML: both tests ran (env present), zero fail/skip.
    xml = root / "android/app/build/test-results/testLabDebugUnitTest"
    shutil.copy2(xml / "TEST-cn.worktool.open.app.BEncrypted904CrossEndTest.xml", out / "kotlin-bridge.xml")
    suite = ET.parse(out / "kotlin-bridge.xml").getroot()
    counts = {key: int(suite.get(key, "0")) for key in ("tests", "failures", "errors", "skipped")}
    if counts != {"tests": 1, "failures": 0, "errors": 0, "skipped": 0}:
        raise RuntimeError("unexpected Kotlin bridge execution: " + str(counts))
    record["kotlinBridgeTests"] = counts
    # Bridge evidence hashes: exported Go frames + Kotlin report original bytes.
    record["bridgeFiles"] = {p.name: {"bytes": p.stat().st_size, "sha256": hashlib.sha256(p.read_bytes()).hexdigest()}
                             for p in sorted(bridge.iterdir()) if p.is_file()}
    needed = {"context.json", "00-helloack.frame", "01-dispatch.frame", "02-904.frame", "03-up-904.frame"}
    if not needed.issubset(record["bridgeFiles"]):
        raise RuntimeError("bridge evidence incomplete: missing " + ",".join(sorted(needed - set(record["bridgeFiles"]))))
    record["sourceHashesUnchanged"] = all(hashlib.sha256((root / p).read_bytes()).hexdigest() == h
                                          for p, h in record["sourceHashes"].items())
    if not record["sourceHashesUnchanged"]:
        raise RuntimeError("source changed during verification")
    record["status"] = "PASS_ENCRYPTED_904_BOTH_DIRECTIONS_ONE_LIVE_SESSION"
    save()
    print(json.dumps(record, indent=2))


if __name__ == "__main__":
    main()
