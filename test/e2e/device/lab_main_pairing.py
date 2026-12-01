"""Use the repository lab CA to verify the registered device on the main instance."""
import argparse
import hashlib
import http.client
import json
import os
import re
import ssl
import sys
from pathlib import Path

LAB_CA = Path(__file__).resolve().parents[3] / "android/app/src/labDebug/res/raw/ca_lab.crt"


def request(host, method, path):
    token = os.environ.get("WT_MAIN_TOKEN")
    if not token:
        filename = os.environ.get("WT_MAIN_TOKEN_FILE")
        if not filename:
            raise ValueError("missing main recovery credential")
        token = Path(filename).read_text(encoding="ascii").strip()
    if not re.fullmatch(r"[0-9a-fA-F]{64}", token):
        raise ValueError("invalid main recovery credential format")
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    tls.load_verify_locations(cafile=str(LAB_CA))
    conn = http.client.HTTPSConnection(host, 8463, context=tls, timeout=8)
    try:
        conn.request(method, path, headers={"Authorization": "Bearer " + token})
        response = conn.getresponse()
        if response.status // 100 != 2:
            raise ValueError(f"main API returned HTTP {response.status}")
        return json.loads(response.read())
    finally:
        conn.close()


def device_stamp(payload, expected, require_online):
    matches = [row for row in payload["devices"] if row["deviceId"] == expected]
    if len(matches) != 1:
        raise ValueError("expected exactly one record for the configured test device")
    row = matches[0]
    if require_online and row.get("online") is not True:
        raise ValueError("configured test device is offline")
    # paired_at is preserved on same-device upsert. A new session gets a new timestamp.
    stamp = row.get("lastSessionMs")
    if type(stamp) is not int or stamp <= 0:
        raise ValueError("missing session timestamp")
    binding = row.get("robotId")
    if not isinstance(binding, str):
        raise ValueError("missing robot binding")
    return stamp, hashlib.sha256(binding.encode()).hexdigest()


def run(args):
    if args.action == "issue":
        payload = request(args.host, "POST", "/api/v1/admin/pairing-codes")
        code = payload["pairingCode"]
        if not isinstance(code, str) or not re.fullmatch(r"[0-9]{6}", code):
            raise ValueError("invalid issuance response")
        return code
    stamp, binding = device_stamp(request(args.host, "GET", "/api/v1/admin/devices"),
                         args.device, args.action != "registered")
    if args.after is not None:
        previous, old_binding = args.after.split(":", 1)
        if stamp <= int(previous) or old_binding != binding:
            raise ValueError("fresh session and preserved robot binding not confirmed")
    return f"{stamp}:{binding}"


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("host")
    parser.add_argument("device")
    parser.add_argument("action", choices=["online", "registered", "issue"])
    parser.add_argument("--after")
    try:
        print(run(parser.parse_args()))
    except (ValueError, KeyError, TypeError, OSError, http.client.HTTPException) as exc:
        sys.exit(f"main pairing verification failed: {exc}")
