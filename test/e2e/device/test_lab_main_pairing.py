import unittest
from argparse import Namespace
from unittest.mock import patch

import lab_main_pairing as main


class MainPairingChecks(unittest.TestCase):
    def setUp(self):
        self.args = Namespace(host="fixture", device="rig", action="online", after=None)
        self.row = {"deviceId": "rig", "online": True, "lastSessionMs": 100, "robotId": "a"}

    def read(self, *rows):
        with patch.object(main, "request", return_value={"devices": list(rows)}) as request:
            try:
                return main.run(self.args)
            finally:
                request.assert_called_once_with("fixture", "GET", "/api/v1/admin/devices")

    def test_other_device_may_be_online(self):
        self.assertEqual(self.read(self.row), self.read(dict(self.row, deviceId="other"), self.row))

    def test_expected_device_must_be_unique_and_online(self):
        for rows in [[], [dict(self.row, deviceId="other")], [self.row, self.row],
                     [dict(self.row, online=False)], [dict(self.row, online="true")]]:
            with self.subTest(rows=rows), self.assertRaises(ValueError):
                self.read(*rows)

    def test_restoration_requires_new_session_and_same_binding(self):
        self.args.action = "registered"
        self.args.after = self.read(dict(self.row, online=False))
        self.args.action = "online"
        for changes in [{}, {"lastSessionMs": 99}, {"lastSessionMs": 101, "robotId": "b"},
                        {"lastSessionMs": 101, "online": False}]:
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                self.read(dict(self.row, **changes))
        self.assertTrue(self.read(dict(self.row, lastSessionMs=101)).startswith("101:"))

    def test_missing_fields_never_count_as_restored(self):
        for changes in [{"lastSessionMs": 0}, {"lastSessionMs": True}, {"robotId": None}]:
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                self.read(dict(self.row, **changes))

    def test_single_issuance_with_no_retry(self):
        self.args.action = "issue"
        for reply in ["012345", "12345", 123456]:
            with self.subTest(reply=reply), patch.object(main, "request", return_value={"pairingCode": reply}) as request:
                if reply == "012345":
                    self.assertEqual(main.run(self.args), reply)
                else:
                    with self.assertRaises(ValueError):
                        main.run(self.args)
                request.assert_called_once_with("fixture", "POST", "/api/v1/admin/pairing-codes")


if __name__ == "__main__":
    unittest.main()
