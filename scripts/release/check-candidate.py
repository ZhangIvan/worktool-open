"""Verify an internal three-file candidate against its source revision and byte manifest."""
import argparse
import hashlib
import re
import subprocess
import sys
import tarfile
import zipfile
from pathlib import Path


def require(ok, message):
    if not ok:
        raise ValueError(message)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def manifest(data):
    entries = {}
    for line in data.decode("ascii").splitlines():
        match = re.fullmatch(r"([0-9a-f]{64})  ([^/\\]+)", line)
        require(match and match[2] not in entries, "invalid or duplicate checksum entry")
        entries[match[2]] = match[1]
    return entries


def git(*args):
    return subprocess.check_output(["git", *args], cwd=Path(__file__).resolve().parents[2])


def verify(folder, revision, build_tools):
    rev = git("rev-parse", "--verify", revision + "^{commit}").decode().strip()
    short = git("rev-parse", "--short", rev).decode().strip()
    package = f"worktool-open-server-{short}-linux-amd64"
    apk = f"app-release-signed-{short}.apk"
    exe = f"wtos-windows-amd64-{short}.exe"
    archive = package + ".tar.gz"
    sums = manifest((folder / ("SHA256SUMS-" + short)).read_bytes())
    require(set(sums) == {apk, exe, archive}, "candidate must bind all three files")
    for name, digest in sums.items():
        require(sha((folder / name).read_bytes()) == digest, "hash mismatch: " + name)

    with tarfile.open(folder / archive, "r:gz") as bundle:
        names = bundle.getnames()
        require(len(names) == len(set(names)), "duplicate tar path")
        for member in bundle:
            require((member.name == package or member.name.startswith(package + "/")) and
                    ".." not in member.name.split("/") and (member.isfile() or member.isdir()), "unexpected tar entry")

        def read(name):
            return bundle.extractfile(package + "/" + name).read()

        require(read("REVISION").decode().strip() == rev, "Linux package revision mismatch")
        inner = manifest(read("SHA256SUMS"))
        require(set(inner) == {"worktool-open-server", "wt-backup"}, "Linux manifest incomplete")
        for name, digest in inner.items():
            require(sha(read(name)) == digest and bundle.getmember(package + "/" + name).mode & 0o111,
                    "Linux binary mismatch: " + name)
        kit = git("ls-tree", "-r", "--name-only", rev, "infra/prod").decode().splitlines()
        for file in kit:
            require(read("kit/" + Path(file).name) == git("show", rev + ":" + file), "deployment kit mismatch: " + file)
        require(read("admin-ui/index.html") and any(p.startswith(package + "/admin-ui/assets/") for p in names),
                "admin UI missing")

    info = subprocess.check_output(["go", "version", "-m", str(folder / exe)], text=True)
    settings = dict(re.findall(r"^\s*build\s+([\w.]+)=(.*)$", info, re.M))
    require(settings.get("GOOS") == "windows" and settings.get("GOARCH") == "amd64",
            "Windows build target mismatch")
    # The release linker injects admin.BuildRevision even when Go omits its optional VCS stamp.
    require(settings.get("vcs.revision", rev) == rev and
            rev.encode("ascii") + b"\0" in (folder / exe).read_bytes(), "Windows build revision mismatch")
    suffix = ".bat" if sys.platform == "win32" else ""
    signature = subprocess.check_output([str(build_tools / ("apksigner" + suffix)), "verify", "--verbose",
                                         "--print-certs", str(folder / apk)], text=True)
    fingerprint = git("show", rev + ":docs/ops/CERT-FINGERPRINT.txt").decode().split("SHA256:")[1].strip()
    certs = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([a-f0-9]+)$", signature, re.M)
    require(certs == [fingerprint.replace(":", "").lower()], "APK signing certificate mismatch")
    for scheme in (2, 3):
        require(re.search(rf"^Verified using v{scheme} scheme [^\n]*: true$", signature, re.M), "APK signing scheme")
    aapt = build_tools / ("aapt.exe" if sys.platform == "win32" else "aapt")
    badging = subprocess.check_output([str(aapt), "dump", "badging", str(folder / apk)]).decode("utf-8")
    require(badging.startswith("package: name='cn.worktool.open'") and "sdkVersion:'26'" in badging and
            "targetSdkVersion:'34'" in badging and "application-debuggable" not in badging, "APK product metadata")
    with zipfile.ZipFile(folder / apk) as product:
        require(not any("ca_lab" in f for f in product.namelist()), "lab CA in product")
        for name in product.namelist():
            if name.endswith(".dex") or name == "AndroidManifest.xml":
                data = product.read(name)
                for marker in ("LabPairingActivity", "NodeTreeDebugActivity", "LabStructureSnapshotReceiver"):
                    require(marker.encode() not in data and marker.encode("utf-16le") not in data, "lab component in product")
    print("Verified candidate", rev)
    for name, value in sorted(sums.items()):
        print(value, name, sep="  ")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    parser.add_argument("revision")
    parser.add_argument("build_tools", type=Path)
    args = parser.parse_args()
    try:
        verify(args.folder.resolve(), args.revision, args.build_tools.resolve())
    except (ValueError, KeyError, OSError, tarfile.TarError, zipfile.BadZipFile, subprocess.CalledProcessError) as error:
        sys.exit(f"Candidate verification failed: {error}")
