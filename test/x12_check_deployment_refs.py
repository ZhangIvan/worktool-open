#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""X12 部署成套性引用一致性检查（V2 合同 §十二.X12：程序/配置/证书密钥引用）。

对一份部署描述符（JSON）逐项核对：
  - 每个 files.* 引用的文件存在、非空、（可选）sha256 与 expectedSha256 一致；
  - database：sqlite 可开、quick_check=ok、schema_migrations 成套（连续 1..N，
    N<=11——未来版本门禁由 server 侧拒绝，此处只报形态）；
  - snapshot + snapshotManifest：清单哈希/计数与快照实测一致（wt-backup 同口径
    的独立第三实现：不依赖 Go 工具链即可在恢复点做前置检查）；
  - TLS：证书 PEM 可解析、未过期、（cryptography 可用时）证书/私钥公钥配对；
  - callbackUrl：空（默认禁外发）或 loopback；非 loopback 标记为 needs-review
    （生产放开属显式运维决策，本检查不替人放行）。

退出码：0 = 全部通过；1 = 存在 problems；2 = 描述符/环境错误。
报告：JSON 打印到 stdout。

用法：python -I x12_check_deployment_refs.py --deployment deployment.json
"""

import argparse
import hashlib
import json
import sqlite3
import sys
import time
from pathlib import Path
from urllib.parse import urlparse

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    sys.stderr.reconfigure(encoding="utf-8", errors="replace")

KNOWN_KEYS = ("binary", "database", "snapshot", "snapshotManifest", "tlsCert", "tlsKey", "adminUi")


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def is_loopback(url):
    if not url:
        return True
    host = urlparse(url).hostname or ""
    return host in ("localhost", "127.0.0.1", "::1", "0.0.0.0") or host.startswith("127.")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--deployment", required=True, help="部署描述符 JSON 路径")
    args = ap.parse_args()

    try:
        desc = json.loads(Path(args.deployment).read_text(encoding="utf-8"))
    except (OSError, ValueError) as e:
        print(f"descriptor error: {e}", file=sys.stderr)
        sys.exit(2)
    files = desc.get("files", {})
    expected = desc.get("expectedSha256", {})
    problems = []
    warnings = []
    report = {"deployment": args.deployment, "checks": []}

    def add(name, ok, detail=""):
        report["checks"].append({"name": name, "ok": bool(ok), "detail": detail[:500]})
        if not ok:
            problems.append(f"{name}: {detail}")
        print(f"  [{'PASS' if ok else 'FAIL'}] {name}" + (f" — {detail}" if not ok else ""))

    # 1) 引用在场性与哈希。
    for key in KNOWN_KEYS:
        if key not in files:
            continue  # 未配置的引用不强制（如无 TLS 部署）；在场即须可读。
        path = files[key]
        p = Path(path)
        if not p.exists():
            add(f"file.{key}.exists", False, f"{path} 不存在")
            continue
        if p.is_dir():
            if key == "adminUi":
                add(f"file.{key}.present", True, f"dir {path}")
            else:
                add(f"file.{key}.exists", False, f"{path} 是目录而非文件")
            continue
        if p.stat().st_size == 0:
            add(f"file.{key}.nonEmpty", False, f"{path} 为空文件")
            continue
        if path in expected:
            add(f"file.{key}.sha256", sha256_file(p) == expected[path],
                f"期望 {expected[path][:16]}… 实测 {sha256_file(p)[:16]}…")
        else:
            add(f"file.{key}.present", True, f"{p.stat().st_size} bytes sha256={sha256_file(p)[:16]}…")

    # 2) database 形态。
    dbp = files.get("database")
    if dbp and Path(dbp).is_file():
        try:
            conn = sqlite3.connect(f"file:{Path(dbp).as_posix()}?mode=ro", uri=True, timeout=10)
            try:
                quick = conn.execute("PRAGMA quick_check").fetchone()[0]
                add("database.quickCheck", quick == "ok", f"quick_check={quick}")
                versions = [r[0] for r in conn.execute(
                    "SELECT version FROM schema_migrations ORDER BY version").fetchall()]
                contiguous = versions == list(range(1, len(versions) + 1)) and 0 < len(versions) <= 11
                add("database.schemaMigrationsContiguous", contiguous,
                    f"versions={versions}（应连续且 <=11；未来版本由 server 启动门禁拒绝）")
            finally:
                conn.close()
        except (sqlite3.Error, OSError) as e:
            add("database.openable", False, str(e))

    # 3) snapshot ↔ manifest 独立复核（不依赖 Go 工具）。
    snap = files.get("snapshot")
    mani = files.get("snapshotManifest")
    if snap and mani and Path(snap).is_file() and Path(mani).is_file():
        try:
            m = json.loads(Path(mani).read_text(encoding="utf-8"))
            sha = sha256_file(snap)
            add("snapshot.sha256MatchesManifest", sha == m["snapshot"]["sha256"],
                f"manifest={m['snapshot']['sha256'][:16]}… actual={sha[:16]}…")
            add("snapshot.sizeMatchesManifest",
                Path(snap).stat().st_size == m["snapshot"]["sizeBytes"])
            for suffix in ("-wal", "-shm"):
                add(f"snapshot.noSidecar{suffix}", not Path(snap + suffix).exists())
        except (OSError, KeyError, ValueError) as e:
            add("snapshot.manifestReadable", False, str(e))

    # 4) TLS 证书/密钥引用一致性。
    cert, key = files.get("tlsCert"), files.get("tlsKey")
    if cert and key and Path(cert).is_file() and Path(key).is_file():
        cert_pub = key_pub = None
        cert_exp = None
        try:
            from cryptography import x509
            from cryptography.hazmat.primitives import serialization
            c = x509.load_pem_x509_certificate(Path(cert).read_bytes())
            not_after = c.not_valid_after_utc
            cert_exp = not_after.timestamp()
            add("TLS.certParseable", True, f"subject={c.subject.rfc4514_string()} notAfter={not_after.isoformat()}")
            if cert_exp < time.time():
                add("TLS.certNotExpired", False, f"已过期 notAfter={not_after.isoformat()}")
            else:
                add("TLS.certNotExpired", True)
            k = serialization.load_pem_private_key(Path(key).read_bytes(), password=None)
            cert_pub = c.public_key().public_numbers()
            key_pub = k.public_key().public_numbers()
        except ImportError:
            add("TLS.cryptographyUnavailable", False,
                "cryptography 库不可用：降级为 PEM 头检查（公钥配对未验证，warnings 记录）")
            warnings.append("TLS 公钥配对未验证（缺 cryptography）")
            cert_body = Path(cert).read_bytes()
            key_body = Path(key).read_bytes()
            add("TLS.pemHeaders", b"BEGIN CERTIFICATE" in cert_body and b"PRIVATE KEY" in key_body)
        except (ValueError, TypeError) as e:
            add("TLS.parse", False, f"{e}")
        if cert_pub is not None and key_pub is not None:
            add("TLS.certKeyPairMatches", cert_pub == key_pub,
                "证书与私钥公钥不配对（引用一致性破坏——恢复后 TLS 将握手失败）")
    elif cert or key:
        add("TLS.pairComplete", False, "tlsCert/tlsKey 须成对配置")

    # 5) 回调策略（默认禁外发口径）。
    cb = desc.get("callbackUrl", "")
    if is_loopback(cb):
        add("callback.policy", True, "空或 loopback（默认禁外发口径符合隔离恢复要求）")
    else:
        add("callback.policy", False,
            f"非 loopback 回调 {cb}——恢复点不得预配外发；放开属显式运维决策（needs-review）")

    report["problems"] = problems
    report["warnings"] = warnings
    print(json.dumps(report, ensure_ascii=False, indent=2))
    sys.exit(1 if problems else 0)


if __name__ == "__main__":
    main()
