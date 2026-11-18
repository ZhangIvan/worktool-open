"""Offline independent verifier for synthetic Go outbox HTTP captures; stdlib only."""
import base64
import hashlib
import hmac
import json
import sys


def verify(secret, timestamp, body, signature):
    expected = hmac.new(secret.encode("utf-8"), timestamp.encode("ascii") + b"." + body,
                        hashlib.sha256).hexdigest()
    return hmac.compare_digest(expected, signature)


def main():
    capture = json.load(sys.stdin)
    body = base64.b64decode(capture["bodyBase64"], validate=True)
    secret, ts, signature = (capture[k] for k in ("secret", "timestamp", "signature"))
    checks = {
        "exact_wire_valid": verify(secret, ts, body, signature),
        "changed_body_rejected": not verify(secret, ts, body + b" ", signature),
        "changed_timestamp_rejected": not verify(secret, str(int(ts) + 1), body, signature),
        "changed_secret_rejected": not verify(secret + "-wrong", ts, body, signature),
    }
    print(json.dumps({"checks": checks, "wireBodySha256": hashlib.sha256(body).hexdigest(),
                      "bodyBytes": len(body), "timestamp": ts}, sort_keys=True))
    return 0 if all(checks.values()) else 1


if __name__ == "__main__":
    sys.exit(main())
