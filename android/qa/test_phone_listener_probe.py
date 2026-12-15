import subprocess
import unittest
from unittest.mock import call, patch

import probe_phone_listener as probe

HEADER = "  sl  local_address rem_address st tx_queue rx_queue tr tm->when retrnsmt uid timeout inode\n"
GF_LISTEN = "  0: 0100007F:2253 00000000:0000 0A 00000000:00000000 00:00000000 00000000 0 0 1\n"
GF_ESTABLISHED = "  1: 0100007F:2253 0100007F:A123 01 00000000:00000000 00:00000000 00000000 0 0 2\n"
OTHER_LISTEN = "  2: 0100007F:1F90 00000000:0000 0A 00000000:00000000 00:00000000 00000000 0 0 3\n"


def done(output="", code=0):
    return subprocess.CompletedProcess(["adb"], code, stdout=output, stderr="")


class PhoneListenerProbeTest(unittest.TestCase):
    def test_counts_only_exact_port_and_listen_state(self):
        self.assertEqual(probe.parse_listeners(HEADER + GF_LISTEN + GF_ESTABLISHED + OTHER_LISTEN), 1)
        self.assertEqual(probe.parse_listeners(HEADER + GF_ESTABLISHED + OTHER_LISTEN), 0)
        self.assertEqual(probe.parse_listeners(HEADER), 0)

    def test_missing_or_malformed_table_is_inconclusive(self):
        for table in ("", "permission denied", HEADER + "not a valid row", HEADER + "0: BAD:2253 0:0 0A"):
            self.assertIsNone(probe.parse_listeners(table))

    @patch.object(probe, "identifies_gf_health", return_value=True)
    @patch.object(probe, "adb")
    def test_on_requires_health_and_device_control(self, adb, _health):
        adb.side_effect = [done("device\n"), done(HEADER + GF_LISTEN), done("device\n"), done("device\n")]
        self.assertEqual(probe.probe(), "GF_LISTENER_IDENTIFIED")

    @patch.object(probe, "identifies_gf_health", return_value=False)
    @patch.object(probe, "adb")
    def test_other_listener_cannot_be_called_gf(self, adb, _health):
        adb.side_effect = [done("device\n"), done(HEADER + GF_LISTEN), done("device\n")]
        self.assertEqual(probe.probe(), "PORT_LISTENING_UNIDENTIFIED")

    @patch.object(probe, "adb")
    def test_empty_visible_table_and_missing_adb_are_distinct(self, adb):
        adb.side_effect = [done("device\n"), done(HEADER), done("device\n")]
        self.assertEqual(probe.probe(), "NO_LISTENER_DETECTED")
        adb.side_effect = FileNotFoundError()
        self.assertEqual(probe.probe(), "INCONCLUSIVE_ADB")

    @patch.object(probe, "adb")
    def test_permission_denied_never_means_closed(self, adb):
        adb.side_effect = [done("device\n"), done("", 1)]
        self.assertEqual(probe.probe(), "INCONCLUSIVE_TCP_TABLE")

    @patch.object(probe.http.client, "HTTPConnection")
    @patch.object(probe, "adb")
    def test_ephemeral_forward_is_removed_after_health_control(self, adb, http):
        adb.side_effect = [done("23456\n"), done()]
        response = http.return_value.getresponse.return_value
        response.status = 200
        response.read.return_value = b'{"app_version":"1.2","engine":"webview","gf_mode":true}'
        self.assertTrue(probe.identifies_gf_health())
        adb.assert_has_calls([call("forward", "--no-rebind", "tcp:0", "tcp:8787"), call("forward", "--remove", "tcp:23456")])
        http.return_value.close.assert_called_once()

    @patch.object(probe.http.client, "HTTPConnection")
    @patch.object(probe, "adb")
    def test_current_patch_version_is_identified(self, adb, http):
        adb.side_effect = [done("23456\n"), done()]
        response = http.return_value.getresponse.return_value
        response.status = 200
        response.read.return_value = b'{"app_version":"1.2.1","engine":"webview","gf_mode":true}'
        self.assertTrue(probe.identifies_gf_health())

    @patch.object(probe.http.client, "HTTPConnection")
    @patch.object(probe, "adb")
    def test_forward_is_removed_when_health_fails(self, adb, http):
        adb.side_effect = [done("23456\n"), done()]
        http.return_value.getresponse.side_effect = probe.http.client.HTTPException()
        self.assertFalse(probe.identifies_gf_health())
        adb.assert_has_calls([call("forward", "--no-rebind", "tcp:0", "tcp:8787"), call("forward", "--remove", "tcp:23456")])


if __name__ == "__main__":
    unittest.main()
