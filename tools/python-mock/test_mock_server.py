#!/usr/bin/env python3
"""Contract tests for mock_server.py -- stdlib unittest, no JVM required.

These run anywhere Python 3.8+ exists, which is the point: when the JVM cannot
be instrumented, this is the part of the regression you can still keep.

    python3 tools/python-mock/test_mock_server.py -v
"""

import json
import os
import sys
import unittest
import urllib.error
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import aes  # noqa: E402
import mock_server  # noqa: E402

CASES = os.path.join(os.path.dirname(os.path.abspath(__file__)), "cases.json")


class MockServerTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.server, cls.port = mock_server.start_server(CASES)

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()

    def call(self, path, trace=None, headers=None, method="GET"):
        url = "http://127.0.0.1:%d%s" % (self.port, path)
        request = urllib.request.Request(url, method=method)
        if trace:
            request.add_header("X-Trace-Id", trace)
        for name, value in (headers or {}).items():
            request.add_header(name, value)
        try:
            with urllib.request.urlopen(request, timeout=5) as response:
                return response.status, dict(response.headers), response.read().decode("utf-8")
        except urllib.error.HTTPError as error:
            return error.code, dict(error.headers), error.read().decode("utf-8")

    def test_trace_prefix_selects_case_and_echoes_trace_id(self):
        status, headers, body = self.call("/order/7", trace="demo-42")
        self.assertEqual(200, status)
        self.assertEqual("demo-order-ok", headers["X-Py-Mock-Case"])
        self.assertEqual("MOCK-demo-42", json.loads(body)["no"])
        self.assertEqual("python-mock", json.loads(body)["source"])

    def test_other_trace_prefix_hits_the_failure_case(self):
        status, headers, body = self.call("/order/7", trace="regression-abc")
        self.assertEqual(503, status)
        self.assertEqual("regression-downstream-503", headers["X-Py-Mock-Case"])
        self.assertEqual("DOWNSTREAM_UNAVAILABLE", json.loads(body)["code"])
        self.assertEqual("regression-abc", json.loads(body)["traceId"])

    def test_regex_trace_rule_wins_over_prefix_rules(self):
        status, _, body = self.call("/order/7", trace="slow-1")
        self.assertEqual(200, status)
        self.assertEqual("SLOW-slow-1", json.loads(body)["no"])

    def test_unmatched_request_returns_loud_default(self):
        status, headers, body = self.call("/order/7")
        self.assertEqual(404, status)
        self.assertEqual("no-case-matched", headers["X-Py-Mock-Case"])
        payload = json.loads(body)
        self.assertEqual("PY_MOCK_NO_CASE", payload["code"])
        self.assertEqual("/order/7", payload["path"])

    def test_header_rule_is_method_agnostic_and_forced(self):
        status, _, body = self.call("/anything", trace="demo-1", headers={"X-Case": "fail"})
        self.assertEqual(500, status)
        self.assertEqual("FORCED_FAILURE", json.loads(body)["code"])

    def test_traceparent_header_is_understood(self):
        # a W3C traceparent id belongs to no demo prefix, so it must fall to the default case,
        # and the echo proves the second segment was parsed as the trace id.
        status, _, body = self.call(
            "/order/7", headers={"traceparent": "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"})
        self.assertEqual(404, status)
        self.assertEqual("4bf92f3577b34da6a3ce929d0e0e4736", json.loads(body)["traceId"])

    def test_method_rule_is_enforced(self):
        # demo-order-ok only claims GET, so the same path on POST must not be faked
        status, _, body = self.call("/order/7", trace="demo-1", method="POST")
        self.assertEqual(404, status)
        self.assertEqual("PY_MOCK_NO_CASE", json.loads(body)["code"])

    def test_head_has_no_body_but_keeps_status(self):
        status, headers, body = self.call("/anything", headers={"X-Case": "fail"}, method="HEAD")
        self.assertEqual(500, status)
        self.assertEqual("", body)
        self.assertEqual("case-header-forced-failure", headers["X-Py-Mock-Case"])


class RequestBodyTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.server, cls.port = mock_server.start_server(CASES)

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()

    def test_post_body_is_echoed_with_json_escaping(self):
        payload = '{"pay": "a\"b"}'
        status, _headers, body = self._post("/echo", payload.encode("utf-8"), trace="demo-9")
        self.assertEqual(200, status)
        echoed = json.loads(body)["echo"]
        self.assertEqual(payload, echoed)
        self.assertEqual("demo-9", json.loads(body)["traceId"])

    def test_post_body_is_not_matched_by_get_only_cases(self):
        status, _headers, body = self._post("/order/7", b"x", trace="demo-1")
        self.assertEqual(404, status)
        self.assertEqual("PY_MOCK_NO_CASE", json.loads(body)["code"])

    def _post(self, path, data, trace=None):
        request = urllib.request.Request("http://127.0.0.1:%d%s" % (self.port, path), data=data, method="POST")
        if trace:
            request.add_header("X-Trace-Id", trace)
        try:
            with urllib.request.urlopen(request, timeout=5) as response:
                return response.status, dict(response.headers), response.read().decode("utf-8")
        except urllib.error.HTTPError as error:
            return error.code, dict(error.headers), error.read().decode("utf-8")


class AesTest(unittest.TestCase):
    """The crypto the demo uses must match Java's AES/CBC/PKCS5Padding + Base64."""

    def test_fips197_block_vector(self):
        round_keys = aes._expand_key(bytes(range(16)))
        plain = bytes.fromhex("00112233445566778899aabbccddeeff")
        self.assertEqual("69c4e0d86a7b0430d8cdb78070b4c55a", aes.encrypt_block(plain, round_keys).hex())
        self.assertEqual(plain, aes.decrypt_block(bytes.fromhex("69c4e0d86a7b0430d8cdb78070b4c55a"), round_keys))

    def test_nist_cbc_vector(self):
        key = bytes.fromhex("2b7e151628aed2a6abf7158809cf4f3c")
        iv = bytes.fromhex("000102030405060708090a0b0c0d0e0f")
        plain = bytes.fromhex("6bc1bee22e409f96e93d7e117393172a")
        self.assertEqual("7649abac8119b246cee98e9b12e9197d", aes.encrypt(plain, key, iv, pad=False).hex())

    def test_key_and_iv_are_zero_padded_like_the_plugin(self):
        self.assertEqual(b"arthas" + b"\0" * 10, aes.normalize("arthas"))
        self.assertEqual(b"0123456789abcdef", aes.normalize("0123456789abcdef"))
        self.assertEqual(16, len(aes.normalize("a-much-longer-key-than-16-bytes")))

    def test_padding_is_pkcs5_not_spaces(self):
        # Java uses PKCS5Padding, i.e. a run of N bytes each equal to N -- not space padding,
        # which is what an invalid Cipher.doFinal would reject on the plugin side.
        padded = aes.pkcs7_pad(b"abc")
        self.assertEqual(16, len(padded))
        self.assertEqual(b"\x0d" * 13, padded[3:])
        cipher = aes.encrypt(b"abc", "arthas", "0123456789abcdef")
        self.assertEqual(16, len(cipher))
        self.assertEqual(b"abc", aes.decrypt(cipher, "arthas", "0123456789abcdef"))

    def test_wrong_key_fails_loudly(self):
        data = aes.encrypt_b64("hello", "arthas", "0123456789abcdef")
        with self.assertRaises(ValueError):
            aes.decrypt_b64(data, "another-key", "0123456789abcdef")

    def test_self_check_vectors(self):
        aes._self_check()


class CaseFileValidationTest(unittest.TestCase):
    def test_bad_status_is_rejected_at_load_time(self):
        with self.assertRaises(ValueError):
            mock_server.MockCase({"name": "bad", "response": {"status": "200"}}, 1)

    def test_invalid_regex_is_rejected_at_load_time(self):
        with self.assertRaises(ValueError):
            mock_server.MockCase({"name": "bad", "when": {"path_regex": "("}}, 1)

    def test_loaded_case_names_follow_file_order(self):
        self.assertEqual(
            ["demo-order-ok", "regression-downstream-503", "slow-downstream", "echo-request-body",
             "case-header-forced-failure"],
            mock_server.CaseBook(CASES).names,
        )


if __name__ == "__main__":
    unittest.main()
