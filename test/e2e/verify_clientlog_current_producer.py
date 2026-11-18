"""Reproduce synthetic 510 bytes: current Kotlin producer -> Go storage -> Kotlin reply parser.
No device, deployment, real logs, credentials or external destination. Existing caches only.
The output directory must be new. Exact bytes are compared within each run; random
multipart boundaries and ZIP timestamps mean cross-run wire hashes need not match.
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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output-dir", required=True)
    parser.add_argument("--gradle", required=True)
    parser.add_argument("--go", default="go")
    parser.add_argument("--java-home", required=True)
    parser.add_argument("--android-home", required=True)
    args = parser.parse_args()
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
              "scope": "synthetic JVM production methods and loopback Go service; not a device or deployed-service test",
              "limits": "Kotlin interceptor captures RequestBody without networking; Go creates synthetic test authentication. Not APK network/authentication or device proof.",
              "stages": []}
    sources = ["test/e2e/verify_clientlog_current_producer.py",
               "android/app/src/main/java/cn/worktool/open/app/LogSnippetCollector.kt","android/app/src/main/java/cn/worktool/open/app/DevicePortImpls.kt",
               "android/app/src/main/java/cn/worktool/open/app/LogStoreWriter.kt",
               "android/app/src/test/java/cn/worktool/open/app/LogUploadFixtureExportTest.kt",
               "android/app/src/test/java/cn/worktool/open/app/LogUploadCrossEndContractTest.kt",
               "server/internal/api/openapi_upload.go", "server/internal/api/clientlog_reproducible_test.go"]
    record["sourceHashes"] = {p: hashlib.sha256((root / p).read_bytes()).hexdigest() for p in sources}
    def save():
        (out / "manifest.json").write_text(json.dumps(record, indent=2), encoding="utf-8")
    def run(name, command, cwd, environment):
        start = time.time()
        with (out / (name + ".log")).open("wb") as log:
            code = subprocess.call(command, cwd=cwd, env=environment, stdout=log, stderr=subprocess.STDOUT)
        record["stages"].append({"name": name, "command": command, "exit": code, "seconds": time.time() - start})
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
    gradle = [args.gradle, ":app:testLabDebugUnitTest", "--tests"]
    flags = ["--rerun", "--offline", "--no-daemon", "--max-workers=1", "--console=plain",
             "-Dorg.gradle.jvmargs=-Xmx1536m -Dfile.encoding=UTF-8", "-Pkotlin.compiler.execution.strategy=in-process",
             "-PworktoolCandidateRevision=" + record["sourceCommit"], "-PworktoolLabHost=127.0.0.1", "-PworktoolLabReliablePlane="]
    export_env = dict(env, WT_CLIENTLOG_EXPORT_DIR=str(fixtures))
    run("01-kotlin-export", gradle + ["*LogUploadFixtureExportTest"] + flags, root / "android", export_env)
    xml = root / "android/app/build/test-results/testLabDebugUnitTest"
    shutil.copy2(xml / "TEST-cn.worktool.open.app.LogUploadFixtureExportTest.xml", out / "producer.xml")
    verify_xml(out / "producer.xml", 1)
    record["producerInputHashes"] = {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in fixtures.iterdir() if p.is_file()}
    save()
    run("02-go-consume", [args.go, "test", "-p=1", "-json", "./internal/api", "-run",
                           "^TestClientLogCurrentProducerBytesPersistAndExportResponse$", "-count=1", "-timeout=90s"],
        root / "server", export_env)
    events = [json.loads(line) for line in (out / "02-go-consume.log").read_text(encoding="utf-8").splitlines() if line.startswith("{")]
    target = "TestClientLogCurrentProducerBytesPersistAndExportResponse"
    if any(e.get("Action") in ("fail", "skip") for e in events) or sum(e.get("Action") == "pass" and e.get("Test") == target for e in events) != 1:
        raise RuntimeError("Go target did not pass exactly once without skip/fail")
    record["goTargetPass"] = target
    save()
    run("03-kotlin-response", gradle + ["*LogUploadCrossEndContractTest"] + flags, root / "android",
        dict(env, WT_CLIENTLOG_HTTP_FIXTURES=str(fixtures)))
    shutil.copy2(xml / "TEST-cn.worktool.open.app.LogUploadCrossEndContractTest.xml", out / "response.xml")
    verify_xml(out / "response.xml", 2)
    if (fixtures / "expected.zip").read_bytes() != (fixtures / "stored.zip").read_bytes():
        raise RuntimeError("stored ZIP bytes differ")
    record["producerInputsUnchanged"] = all(hashlib.sha256((fixtures / p).read_bytes()).hexdigest() == h for p, h in record["producerInputHashes"].items())
    if not record["producerInputsUnchanged"]:
        raise RuntimeError("producer inputs changed after export")
    record["files"] = {p.name: {"bytes": p.stat().st_size, "sha256": hashlib.sha256(p.read_bytes()).hexdigest()}
                       for p in fixtures.iterdir() if p.is_file()}
    record["sourceHashesUnchanged"] = all(hashlib.sha256((root / p).read_bytes()).hexdigest() == h
                                         for p, h in record["sourceHashes"].items())
    if not record["sourceHashesUnchanged"]:
        raise RuntimeError("source changed during verification")
    record["status"] = "PASS_SYNTHETIC_CURRENT_PRODUCER_TO_STORAGE_AND_RESPONSE"
    save()
    print(json.dumps(record, indent=2))


if __name__ == "__main__":
    main()
