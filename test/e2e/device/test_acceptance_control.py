"""Offline regression tests for the acceptance runner. No ADB, service or credentials."""

import io
import json
import sys
import unittest
from unittest.mock import MagicMock, patch

import acceptance


class AcceptanceControlTest(unittest.TestCase):
    def test_lost_post_response_is_not_retried(self):
        client = acceptance.Client("https://example.invalid", "test")
        with patch.object(acceptance.urllib.request, "urlopen", side_effect=TimeoutError) as send:
            result = client.submit("lab-test", 513, {}, False, "test")
        self.assertEqual(0, result["__http"])
        self.assertEqual(1, send.call_count)

    def test_lost_approval_response_stops_resubmission(self):
        client = acceptance.Client("https://example.invalid", "test", "test")
        client.api = MagicMock(side_effect=[
            {"state": "awaiting_approval", "approvalId": "approval"}, {"__http": 504},
        ])
        self.assertEqual(504, client.submit("lab-test", 513, {}, True, "test")["__http"])
        self.assertEqual(2, client.api.call_count)

    def test_confirmed_approval_uses_its_id(self):
        client = acceptance.Client("https://example.invalid", "test", "test")
        client.api = MagicMock(side_effect=[
            {"state": "awaiting_approval", "approvalId": "approval"},
            {"approvalId": "approval", "status": "approved"}, {"commandId": "id"},
        ])
        self.assertEqual({"commandId": "id"}, client.submit("lab-test", 513, {}, True, "test"))
        self.assertEqual("approval", client.api.call_args.args[2]["approvalId"])

    def test_mismatched_approval_does_not_resubmit(self):
        client = acceptance.Client("https://example.invalid", "test", "test")
        client.api = MagicMock(side_effect=[
            {"state": "awaiting_approval", "approvalId": "approval"},
            {"approvalId": "other", "status": "approved"},
        ])
        self.assertEqual(0, client.submit("lab-test", 513, {}, True, "test")["__http"])
        self.assertEqual(2, client.api.call_count)

    def test_poll_recognizes_returned_404(self):
        client = acceptance.Client("https://example.invalid", "test")
        client.api = MagicMock(return_value={"__http": 404})
        with patch.object(acceptance.time, "sleep"):
            self.assertEqual("vanished", client.poll("id", 30)["terminal"])
        self.assertEqual(2, client.api.call_count)

    def run_plan(self, steps, options=(), env=None, poll=None):
        plan = json.dumps({"steps": steps})
        documents = {}
        def opened(name, mode="r", **kwargs):
            return io.StringIO(plan) if mode == "r" else MagicMock()
        def save(data, *args, **kwargs):
            if "rows" in data:
                documents.update(data)

        with patch.dict(acceptance.os.environ, env or {}, clear=True), \
             patch.object(sys, "argv", ["acceptance.py", "plan.json", "--out", "out", *options]), \
             patch("builtins.open", side_effect=opened), patch("builtins.print"), \
             patch.object(acceptance.os, "makedirs") as mkdir, patch.object(acceptance, "adb") as adb, \
             patch.object(acceptance, "Client") as client, patch.object(acceptance.json, "dump", side_effect=save):
            client.return_value.device.return_value = {"online": True}
            client.return_value.submit.return_value = {"commandId": "id"}
            client.return_value.poll.return_value = poll
            rc = acceptance.main()
        return rc, mkdir, client, adb, documents

    def test_dry_run_is_offline_and_creates_no_evidence(self):
        rc, mkdir, client, adb, _ = self.run_plan([{"type": 513}], ["--dry-run"])
        self.assertEqual(0, rc)
        for action in (mkdir, client, adb):
            action.assert_not_called()

    def test_offline_plan_still_checks_write_permission(self):
        with self.assertRaisesRegex(SystemExit, "allow-writes"):
            self.run_plan([{"type": 244}], ["--dry-run"])

    def test_stop_precedes_post_and_next_step_even_with_any_expectation(self):
        steps = [{"type": 513, "expect": "any", "pre": ["before"], "post": ["after"]}, {"type": 513}]
        for terminal, code in (("failed", 101003), ("execution_unknown", None), ("poll_timeout", None)):
            with self.subTest(terminal=terminal):
                rc, _, client, adb, report = self.run_plan(
                    steps, env={"WT_BASE": "https://example.invalid", "WT_AT": "test", "WT_DEV": "lab-test"},
                    poll={"terminal": terminal, "state": terminal, "ec": code, "doc": {}},
                )
                self.assertEqual(1, rc)
                adb.assert_called_once_with("adb", ["before"])
                client.return_value.submit.assert_called_once()
                self.assertFalse(report["allOk"])
                self.assertEqual(1, len(report["rows"]))


if __name__ == "__main__":
    unittest.main()
