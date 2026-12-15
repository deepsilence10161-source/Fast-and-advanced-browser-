"""Host checks for the inert cookie controls; not Android persistence tests."""
import http.server
import threading
import unittest
import urllib.request
from unittest.mock import patch

import emulator_ui_smoke as ui


class SessionFixtureTest(unittest.TestCase):
    def setUp(self):
        with ui.Fixture.requests_changed:
            ui.Fixture.hits.clear()
            ui.Fixture.agents.clear()
            ui.Fixture.cookie_paths.clear()
            ui.Fixture.request_records.clear()
        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), ui.Fixture)
        self.worker = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.worker.start()
        self.base = "http://127.0.0.1:" + str(self.server.server_port)

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.worker.join(timeout=5)

    def test_probe_is_uncached_and_records_only_a_positive_fixture_cookie(self):
        with urllib.request.urlopen(self.base + "/cookie-seed", timeout=5) as response:
            seed = response.headers.get("Set-Cookie", "")
            self.assertIn("Max-Age=", seed)
            self.assertIn("HttpOnly", seed)
        path = "/cookie-probe-after-restart"
        marker = ui.Fixture.request_marker()
        with urllib.request.urlopen(self.base + path, timeout=5) as response:
            self.assertEqual("no-store", response.headers.get("Cache-Control"))
            self.assertEqual(200, response.status)
        self.assertIs(ui.Fixture.wait_cookie_observation(path, marker, 1), False)
        # A prefix/suffix is not accepted as the exact dummy cookie.
        marker = ui.Fixture.request_marker()
        request = urllib.request.Request(self.base + path, headers={"Cookie": "gf_fixture_cookie=not-a-login-extra"})
        with urllib.request.urlopen(request, timeout=5) as response:
            self.assertEqual(200, response.status)
        self.assertIs(ui.Fixture.wait_cookie_observation(path, marker, 1), False)
        marker = ui.Fixture.request_marker()
        request = urllib.request.Request(self.base + path, headers={"Cookie": "other=x; gf_fixture_cookie=not-a-login"})
        with urllib.request.urlopen(request, timeout=5) as response:
            self.assertEqual(200, response.status)
        self.assertIs(ui.Fixture.wait_cookie_observation(path, marker, 1), True)
        # Earlier requests must not be mistaken for the next post-restart probe.
        self.assertIsNone(ui.Fixture.wait_cookie_observation(path, ui.Fixture.request_marker(), .01))

    def test_cookie_result_and_request_become_visible_atomically(self):
        started = threading.Event()
        release = threading.Event()
        finished = threading.Event()
        result = []

        class PausedList(list):
            def append(self, value):
                super().append(value)
                started.set()
                if not release.wait(3):
                    raise AssertionError("test synchronization timeout")

        path = "/cookie-probe-after-restart"
        marker = ui.Fixture.request_marker()
        with patch.object(ui.Fixture, "hits", PausedList()):
            writer = threading.Thread(target=ui.Fixture.record_request, args=(path, "fixture-agent", True))
            waiter = threading.Thread(target=lambda: (result.append(ui.Fixture.wait_cookie_observation(path, marker, 2)), finished.set()))
            writer.start()
            try:
                self.assertTrue(started.wait(2))
                waiter.start()
                # The first list has been touched, but the paired observation
                # cannot be read until the writer commits the entire record.
                self.assertFalse(finished.wait(.1))
            finally:
                release.set()
                writer.join(3)
                if waiter.ident is not None:
                    waiter.join(3)
            self.assertFalse(writer.is_alive())
            self.assertFalse(waiter.is_alive())
        self.assertEqual([True], result)


if __name__ == "__main__":
    unittest.main()
