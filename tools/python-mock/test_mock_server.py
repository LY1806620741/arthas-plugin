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


class CaseFileValidationTest(unittest.TestCase):
    def test_bad_status_is_rejected_at_load_time(self):
        with self.assertRaises(ValueError):
            mock_server.MockCase({"name": "bad", "response": {"status": "200"}}, 1)

    def test_invalid_regex_is_rejected_at_load_time(self):
        with self.assertRaises(ValueError):
            mock_server.MockCase({"name": "bad", "when": {"path_regex": "("}}, 1)

    def test_loaded_case_names_follow_file_order(self):
        self.assertEqual(
            ["demo-order-ok", "regression-downstream-503", "slow-downstream", "case-header-forced-failure"],
            mock_server.CaseBook(CASES).names,
        )


if __name__ == "__main__":
    unittest.main()
