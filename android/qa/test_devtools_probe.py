"""Regression tests: HTTP errors/timeouts cannot falsely prove DevTools closure."""
import http.server
import socket
import threading
import unittest
import urllib.error
from unittest import mock

from emulator_ui_smoke import assert_devtools_http_reachable, assert_devtools_http_unreachable, assert_no_devtools_socket


class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(404)
        self.end_headers()

    def log_message(self, *args):
        pass


class DevtoolsProbeTest(unittest.TestCase):
    def test_http_404_is_reachable_not_closed(self):
        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            with self.assertRaisesRegex(AssertionError, "HTTP 404"):
                assert_devtools_http_unreachable("http://127.0.0.1:%d/json/list" % server.server_port)
        finally:
            server.shutdown()
            server.server_close()
            thread.join()

    def test_http_404_is_a_positive_reachability_control(self):
        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            assert_devtools_http_reachable("http://127.0.0.1:%d/json/list" % server.server_port)
        finally:
            server.shutdown()
            server.server_close()
            thread.join()

    def test_timeout_is_inconclusive(self):
        with mock.patch("urllib.request.urlopen", side_effect=urllib.error.URLError(socket.timeout("timeout"))):
            with self.assertRaisesRegex(AssertionError, "inconclusive"):
                assert_devtools_http_unreachable("http://127.0.0.1:1")

    def test_connection_reset_is_not_http_response(self):
        with mock.patch("urllib.request.urlopen", side_effect=ConnectionResetError()):
            assert_devtools_http_unreachable("http://127.0.0.1:1")

    def test_socket_table_requires_valid_header_and_absent_exact_pid(self):
        header = "Num       RefCount Protocol Flags Type St Inode Path\n"
        with self.assertRaisesRegex(AssertionError, "unverified"):
            assert_no_devtools_socket("permission denied", "123")
        with self.assertRaisesRegex(AssertionError, "remains present"):
            assert_no_devtools_socket(header + "a b c d e f g @webview_devtools_remote_123\n", "123")
        assert_no_devtools_socket(header + "a b c d e f g @webview_devtools_remote_1234\n", "123")


if __name__ == "__main__":
    unittest.main()
