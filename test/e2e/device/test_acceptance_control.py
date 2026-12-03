"""Offline regression tests for the acceptance runner. No ADB, service or credentials."""

import io
import json
import os
import ssl
import sys
import tempfile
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

    def run_plan(self, steps, options=(), env=None, poll=None, devices=None):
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
            client.return_value.api.return_value = devices or {"devices": [{"deviceId": "lab-auto", "online": True}]}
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

    def test_owner_released_212_213_are_writes_not_deny(self):
        # 2026-12-03 所有者放行：212/213 从硬拒进 WRITE；213 的号码仍须逐个 --allow-phone
        for typ in (212, 213):
            with self.subTest(typ=typ), self.assertRaisesRegex(SystemExit, "allow-writes"):
                self.run_plan([{"type": typ, "params": {"friend": {"phone": "13800000000"}}}], ["--dry-run"])
        env = dict(self.ONLINE, WT_DEV="lab-test")
        rc, mkdir, client, adb, _ = self.run_plan(
            [{"type": 213, "params": {"friend": {"phone": "13800000000"}}}],
            ["--allow-writes", "--allow-phone", "13800000000", "--dry-run"], env=env)
        self.assertEqual(0, rc)
        with self.assertRaisesRegex(SystemExit, "allow-phone"):
            self.run_plan([{"type": 213, "params": {"friend": {"phone": "13800000000"}}}],
                          ["--allow-writes", "--dry-run"], env=env)

    def test_clock_and_cache_clear_need_allow_irreversible(self):
        # 2026-12-03 所有者放行：222 打卡 / 237 清缓存不可逆，除 --allow-writes 外还要 --allow-irreversible
        for typ in (222, 237):
            with self.subTest(typ=typ), self.assertRaisesRegex(SystemExit, "allow-irreversible"):
                self.run_plan([{"type": typ}], ["--allow-writes", "--dry-run"], env=dict(self.ONLINE, WT_DEV="lab-test"))
            rc, *_ = self.run_plan([{"type": typ}], ["--allow-writes", "--allow-irreversible", "--dry-run"],
                                   env=dict(self.ONLINE, WT_DEV="lab-test"))
            self.assertEqual(0, rc)

    def test_stop_precedes_post_and_next_step_even_with_any_expectation(self):
        steps = [{"type": 513, "expect": "any", "pre": ["before"], "post": ["after"]}, {"type": 513}]
        for terminal, code in (("failed", 101003), ("execution_unknown", None), ("poll_timeout", None)):
            with self.subTest(terminal=terminal):
                rc, _, client, adb, report = self.run_plan(
                    steps, env={"WT_BASE": "https://example.invalid", "WT_AT": "test", "WT_DEV": "lab-test"},
                    poll={"terminal": terminal, "state": terminal, "ec": code, "doc": {}},
                )
                self.assertEqual(1, rc)
                adb.assert_called_once_with("adb", ["before"], None)
                client.return_value.submit.assert_called_once()
                self.assertFalse(report["allOk"])
                self.assertEqual(1, len(report["rows"]))

    # ---- 联网路径：TLS 校验与目标设备必须显式（2026-12-02 交接修正）----

    def test_default_tls_verifies_chain_and_hostname(self):
        ctx, record = acceptance.build_tls()
        self.assertEqual(ssl.CERT_REQUIRED, ctx.verify_mode)
        self.assertTrue(ctx.check_hostname)
        self.assertEqual({"verify": True, "ca": "system"}, record)
        self.assertEqual(ssl.CERT_REQUIRED, acceptance.Client("https://example.invalid", "test").tls.verify_mode)

    def test_ca_option_trusts_only_the_given_file(self):
        ctx, record = acceptance.build_tls(str(acceptance.LAB_CA))
        self.assertTrue(record["verify"])
        self.assertEqual(str(acceptance.LAB_CA), record["ca"])
        self.assertEqual(ssl.CERT_REQUIRED, ctx.verify_mode)
        self.assertTrue(ctx.check_hostname)
        self.assertEqual(1, ctx.cert_store_stats()["x509_ca"])  # lab CA 恰好一张，且能被解析

    def test_missing_ca_file_is_refused_before_network(self):
        with tempfile.TemporaryDirectory() as folder:
            with self.assertRaisesRegex(SystemExit, "不存在"):
                acceptance.build_tls(os.path.join(folder, "absent.pem"))
            # dry-run（审计步）同样拦住：不必等到联网
            with self.assertRaisesRegex(SystemExit, "不存在"):
                self.run_plan([{"type": 513}], ["--dry-run", "--ca", os.path.join(folder, "absent.pem")])

    def test_dry_run_refuses_conflicting_tls_options(self):
        with self.assertRaisesRegex(SystemExit, "互斥"):
            self.run_plan([{"type": 513}], ["--dry-run", "--ca", "--insecure"])

    def test_insecure_conflicts_with_ca(self):
        with self.assertRaisesRegex(SystemExit, "互斥"):
            acceptance.build_tls(str(acceptance.LAB_CA), insecure=True)

    def test_insecure_disables_verification_and_is_recorded(self):
        with patch("builtins.print"):
            ctx, record = acceptance.build_tls(insecure=True)
        self.assertEqual(ssl.CERT_NONE, ctx.verify_mode)
        self.assertFalse(ctx.check_hostname)
        self.assertEqual({"verify": False, "ca": None}, record)

    ONLINE = {"WT_BASE": "https://192.168.5.53:8463", "WT_AT": "test"}

    def test_plain_http_base_requires_explicit_insecure(self):
        with self.assertRaisesRegex(SystemExit, "https"):
            self.run_plan([{"type": 513}], env={"WT_BASE": "http://192.168.5.53:8463", "WT_AT": "test", "WT_DEV": "lab-test"})

    def test_write_plan_requires_explicit_device_even_when_dry_run(self):
        for options in (["--allow-writes", "--allow-room", "WT-牺牲群-244"], ["--allow-writes", "--allow-room", "WT-牺牲群-244", "--dry-run"]):
            with self.subTest(options=options), self.assertRaisesRegex(SystemExit, "显式指定目标设备"):
                self.run_plan([{"type": 244, "params": {"groupName": "WT-牺牲群-244"}}], options, env=dict(self.ONLINE))

    def test_write_step_with_hooks_requires_adb_serial(self):
        with self.assertRaisesRegex(SystemExit, "adb 序列"):
            self.run_plan([{"type": 244, "params": {"groupName": "WT-牺牲群-244"}, "pre": [["shell", "true"]]}],
                          ["--allow-writes", "--allow-room", "WT-牺牲群-244"],
                          env=dict(self.ONLINE, WT_DEV="lab-test"))

    def test_adb_serial_is_pinned_on_every_hook(self):
        ok = {"terminal": "succeeded", "state": "succeeded", "ec": 0, "doc": {}}
        rc, _, client, adb, report = self.run_plan([{"type": 513, "pre": ["before"], "post": ["after"]}], ["--adb-serial", "192.168.5.78:5555"],
                                                   env=dict(self.ONLINE, WT_DEV="lab-test"), poll=ok)
        self.assertEqual(0, rc)
        self.assertEqual([("adb", ["before"], "192.168.5.78:5555"), ("adb", ["after"], "192.168.5.78:5555")],
                         [c.args for c in adb.call_args_list])
        self.assertEqual("explicit", report["deviceSource"])
        self.assertEqual("192.168.5.78:5555", report["adbSerial"])
        self.assertEqual({"verify": True, "ca": "system"}, report["tls"])

    def test_read_only_plan_may_auto_select_and_records_it(self):
        ok = {"terminal": "succeeded", "state": "succeeded", "ec": 0, "doc": {}}
        rc, _, client, _, report = self.run_plan([{"type": 513}], ["--ca"], env=dict(self.ONLINE), poll=ok)
        self.assertEqual(0, rc)
        client.return_value.api.assert_any_call("/api/v1/admin/devices")
        self.assertEqual("auto", report["deviceSource"])
        self.assertTrue(report["tls"]["verify"])
        self.assertTrue(report["tls"]["ca"].endswith("ca_lab.crt"))

    def test_second_online_device_blocks_auto_selection(self):
        ok = {"terminal": "succeeded", "state": "succeeded", "ec": 0, "doc": {}}
        two = {"devices": [{"deviceId": "lab-a", "online": True}, {"deviceId": "lab-b", "online": True}]}
        with self.assertRaisesRegex(SystemExit, "无法唯一确定在线设备"):
            self.run_plan([{"type": 513}], env=dict(self.ONLINE), poll=ok, devices=two)


if __name__ == "__main__":
    unittest.main()
