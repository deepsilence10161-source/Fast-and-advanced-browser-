"""Host checks for the inert cookie controls; not Android persistence tests."""
import http.server
import threading
import unittest
import urllib.request

import emulator_ui_smoke as ui


class SessionFixtureTest(unittest.TestCase):
    def setUp(self):
        ui.Fixture.hits.clear()
        ui.Fixture.cookie_paths.clear()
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
        with urllib.request.urlopen(self.base + "/cookie-probe-after-restart", timeout=5) as response:
            self.assertEqual("no-store", response.headers.get("Cache-Control"))
            self.assertEqual(200, response.status)
        self.assertIn("/cookie-probe-after-restart", ui.Fixture.hits)
        self.assertNotIn("/cookie-probe-after-restart", ui.Fixture.cookie_paths)
        request = urllib.request.Request(self.base + "/cookie-probe-after-restart", headers={
            "Cookie": "gf_fixture_cookie=not-a-login",
        })
        with urllib.request.urlopen(request, timeout=5) as response:
            self.assertEqual(200, response.status)
        self.assertIn("/cookie-probe-after-restart", ui.Fixture.cookie_paths)


if __name__ == "__main__":
    unittest.main()
