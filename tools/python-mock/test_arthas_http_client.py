#!/usr/bin/env python3
"""Contract tests for arthas_http_client.py -- a fake Arthas console, no JVM.

    python3 tools/python-mock/test_arthas_http_client.py -v
"""

import json
import os
import sys
import threading
import unittest
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import aes  # noqa: E402
import arthas_http_client as client_module  # noqa: E402


class FakeConsole(object):
    """Speaks the Arthas HTTP console protocol, with optional AES on the wire."""

    def __init__(self, key=None, iv=None, prefix=""):
        self.key, self.iv, self.prefix = key, iv, prefix
        self.commands = []
        self.requests = []
        self.replies = {}
        self.fail_next = None
        console = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *args):
                pass

            def do_POST(self):
                length = int(self.headers.get("Content-Length") or 0)
                raw = self.rfile.read(length)
                if console.key:
                    try:
                        raw = aes.decrypt_b64(raw, console.key, console.iv)
                    except ValueError as error:
                        body = ("decrypt-failed: %s" % error).encode("utf-8")
                        self.send_response(400)
                        self.send_header("Content-Length", str(len(body)))
                        self.end_headers()
                        self.wfile.write(body)
                        return
                payload = json.loads(raw.decode("utf-8"))
                console.requests.append({"path": self.path, "payload": payload,
                                         "content_type": self.headers.get("Content-Type")})
                command = payload.get("command", "")
                console.commands.append(command)
                if console.fail_next:
                    status, answer = console.fail_next
                    console.fail_next = None
                    body = json.dumps(answer).encode("utf-8")
                    self.send_response(status)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                    return
                if callable(console.replies):
                    state, messages = console.replies(command)
                else:
                    state, messages = console.replies.get(command, ("SUCCEEDED", ["OK"]))
                answer = {
                    "state": state,
                    "sessionId": "fake-session",
                    "body": {
                        "command": command,
                        "jobStatus": "TERMINATED",
                        "results": [{"message": message} for message in messages]
                               + [{"statusCode": 0, "type": "status"}],
                    },
                }
                body = json.dumps(answer).encode("utf-8")
                if console.key:
                    body = aes.encrypt_b64(body, console.key, console.iv).encode("ascii")
                self.send_response(200)
                self.send_header("Content-Type", "text/plain;charset=UTF-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.server.daemon_threads = True
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.base_url = "http://127.0.0.1:%d%s" % (self.server.server_address[1], prefix)

    def stop(self):
        self.server.shutdown()
        self.server.server_close()


class ClientTest(unittest.TestCase):
    def setUp(self):
        self.console = FakeConsole()
        self.client = client_module.ArthasHttpClient(self.console.base_url)

    def tearDown(self):
        self.console.stop()

    def test_exec_posts_the_documented_envelope(self):
        result = self.client.exec("version")
        self.assertTrue(result.ok)
        self.assertEqual(["OK"], result.lines)
        self.assertEqual({"action": "exec", "command": "version"}, self.console.requests[-1]["payload"])
        self.assertEqual("/api", self.console.requests[-1]["path"])
        self.assertEqual("application/json", self.console.requests[-1]["content_type"])

    def test_session_id_is_forwarded_when_configured(self):
        client = client_module.ArthasHttpClient(self.console.base_url, session_id="s-1")
        client.exec("version")
        self.assertEqual("s-1", self.console.requests[-1]["payload"]["sessionId"])

    def test_several_messages_are_joined_in_order(self):
        self.console.replies["mock --list"] = ("SUCCEEDED", ["Active mocks:\nrule-a\nrule-b"])
        lines = self.client.list_mocks()
        self.assertEqual(["rule-a", "rule-b"], lines)

    def test_no_active_mocks_yields_an_empty_list(self):
        self.console.replies["mock --list"] = ("SUCCEEDED", ["No active mocks."])
        self.assertEqual([], self.client.list_mocks())

    def test_failed_state_raises_with_the_console_message(self):
        self.console.replies["mock bad"] = ("FAILED", ["mock requires `options strict false` first."])
        with self.assertRaises(client_module.ArthasCommandError) as raised:
            self.client.exec("mock bad")
        self.assertEqual("FAILED", raised.exception.state)
        self.assertIn("options strict false", str(raised.exception))

    def test_busy_session_is_retried_then_succeeds(self):
        # Arthas answers this when the previous exec still holds the session lock
        def flaky(command):
            attempts = len([c for c in self.console.commands if c == "mock busy"])
            if command == "mock busy" and attempts < 2:
                return ("SUCCEEDED", ["someone else is enhancing classes, pls. wait."])
            return ("SUCCEEDED", ["Mock installed.", "OK"])

        self.console.replies = flaky
        result = self.client.exec("mock busy")
        self.assertIn("Mock installed.", result.text)
        self.assertEqual(1, self.client.retries)
        self.assertEqual(2, len([c for c in self.console.commands if c == "mock busy"]))

    def test_busy_session_gives_up_and_raises(self):
        self.console.replies = {"mock busy": ("SUCCEEDED", ["someone else is enhancing classes, pls. wait."])}
        with self.assertRaises(client_module.ArthasCommandError) as raised:
            self.client.exec("mock busy")
        self.assertIn("someone else is enhancing", str(raised.exception))
        self.assertEqual(self.client.busy_retries + 1,
                         len([c for c in self.console.commands if c == "mock busy"]))

    def test_http_error_is_reported_with_the_body(self):
        self.console.fail_next = (502, {"error": "Bad Gateway"})
        with self.assertRaises(RuntimeError) as raised:
            self.client.exec("version")
        self.assertIn("HTTP 502", str(raised.exception))

    def test_install_mock_builds_the_command_line(self):
        self.client.install_mock("demo.DemoApplication$OrderService", "load",
                                 after="#this.returnObj=null", when='#traceId.startsWith("null-")')
        self.assertEqual('mock demo.DemoApplication$OrderService load -a \'#this.returnObj=null\''
                         ' --when \'#traceId.startsWith("null-")\'', self.console.commands[-1])

    def test_install_mock_opts_a_single_rule_into_trace_id(self):
        self.client.install_mock("a.B", "c", after="#this.returnObj=#traceId", trace_id=True)
        self.assertEqual('mock a.B c --trace-id -a \'#this.returnObj=#traceId\'',
                         self.console.commands[-1])

    def test_detect_trace_id_changes_no_state(self):
        self.client.detect_trace_id()
        self.assertEqual("mock --trace-id", self.console.commands[-1])

    def test_rule_ids_are_parsed_from_the_list_output(self):
        self.console.replies["mock --list"] = ("SUCCEEDED", [
            "Active mocks:\n"
            "#7 demo.DemoApplication$OrderService#load[rule 1/2] [enabled=true,"
            " when=#traceId.startsWith(\"null-\"), before=null, after=#this.returnObj=null,"
            " json=null, exception=null, strict=false, traceId=on]\n"
            "#8 demo.DemoApplication$OrderService#load[rule 2/2] [enabled=false, when=<always>,"
            " before=null, after=null, json=null, exception=null, strict=false]"
        ])
        rules = self.client.list_rules()
        self.assertEqual([7, 8], [rule["id"] for rule in rules])
        self.assertEqual("demo.DemoApplication$OrderService#load", rules[0]["target"])
        self.assertTrue(rules[0]["enabled"])
        self.assertFalse(rules[1]["enabled"])
        self.assertTrue(rules[0]["trace_id"])
        self.assertEqual('#traceId.startsWith("null-")', rules[0]["when"])
        self.assertEqual("<always>", rules[1]["when"])

    def test_rule_management_by_id(self):
        self.client.disable_rule(7)
        self.assertEqual("mock --disable 7", self.console.commands[-1])
        self.client.enable_rule(7)
        self.assertEqual("mock --enable 7", self.console.commands[-1])
        self.client.remove_rule(7)
        self.assertEqual("mock --remove 7", self.console.commands[-1])

    def test_install_mock_supports_exception_json_and_regex(self):
        self.client.install_mock("a.B", "c", exception='new java.lang.IllegalStateException("boom")',
                                 regex=True)
        self.assertEqual('mock a.B c --regex -e \'new java.lang.IllegalStateException("boom")\'',
                         self.console.commands[-1])
        self.client.install_mock("a.B", "c", json_body='{"k": 1}', before="#this.skip=true")
        self.assertEqual('mock a.B c -b \'#this.skip=true\' -j \'{"k": 1}\'', self.console.commands[-1])

    def test_quote_mixing_is_rejected_instead_of_corrupting_the_command(self):
        with self.assertRaises(ValueError):
            self.client.install_mock("a.B", "c", after='#this.returnObj="it\'s"')

    def test_clear_helpers(self):
        self.client.clear("a.B", "c")
        self.client.clear_all()
        self.assertEqual(["mock a.B c --clear", "mock --clear-all"], self.console.commands)

    def test_route_helpers(self):
        self.console.replies["mock --list"] = (
            "SUCCEEDED", ["Proxy routes:\n  /ext/** -> 127.0.0.1:1 (spring-mvc, plain)\n"])
        self.assertEqual(["/ext/** -> 127.0.0.1:1 (spring-mvc, plain)"], self.client.list_proxy_routes())
        self.client.serve_console("/ext/**", encrypt=True, key="k", iv="i")
        self.assertEqual("mock --serve --serve-route /ext/** --encrypt --encrypt-secret k:i",
                         self.console.commands[-1])
        self.client.remove_proxy_route("/ext/**")
        self.assertEqual("mock --serve-off", self.console.commands[-1])


class EncryptedClientTest(unittest.TestCase):
    """The proxy route can carry AES; the client must speak it on both directions."""

    def setUp(self):
        self.console = FakeConsole(key="demo-key", iv="0123456789abcdef", prefix="/diag")
        self.client = client_module.ArthasHttpClient(self.console.base_url, key="demo-key",
                                                     iv="0123456789abcdef")

    def tearDown(self):
        self.console.stop()

    def test_command_travels_encrypted_and_is_understood(self):
        result = self.client.exec("mock --list")
        self.assertTrue(result.ok)
        self.assertEqual("/diag/api", self.console.requests[-1]["path"])
        self.assertEqual("mock --list", self.console.requests[-1]["payload"]["command"])
        self.assertEqual("text/plain;charset=UTF-8", self.console.requests[-1]["content_type"])

    def test_response_is_decrypted_before_parsing(self):
        self.console.replies["version"] = ("SUCCEEDED", ["4.1.7"])
        self.assertEqual("4.1.7", self.client.exec("version").text)

    def test_wrong_key_fails_loudly(self):
        # the console answers 400 decrypt-failed; the client must surface that, not parse garbage
        broken = client_module.ArthasHttpClient(self.console.base_url, key="other-key",
                                                iv="0123456789abcdef")
        with self.assertRaises(RuntimeError) as raised:
            broken.exec("version")
        self.assertIn("400", str(raised.exception))


if __name__ == "__main__":
    unittest.main()
