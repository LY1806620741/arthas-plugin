#!/usr/bin/env python3
"""Zero-dependency HTTP stand-in for ``mock``, for environments where the JVM
cannot be instrumented.

Why it exists
-------------
``mock`` rewrites bytecode, so it needs a working attach + retransform path.
When that path is unavailable -- ``-XX:+DisableAttachMechanism``, a container
without attach permission, a native image, or a method retransform simply
refuses to take effect (final / inlined / constructor / interface default) --
you can still fake behaviour one level higher: at HTTP.

Two ways to wire it in
----------------------
1. config mode (no Arthas at all): point the app's downstream base-url at this
   server, e.g. ``-Ddownstream.url=http://127.0.0.1:19090``.
2. proxy mode (Arthas, but no bytecode mock): keep the app untouched and let
   ``springboot --proxy-http --route /ext/** --target-port <port>`` forward
   ``/ext/**`` to this server. The route prefix is stripped, so ``/ext/order/7``
   arrives here as ``/order/7``.

Case matching
-------------
Cases are evaluated in file order; the first match wins. A request that matches
nothing returns the ``default`` response, so a fired call you did not expect is
loud instead of invisible. Every case can be keyed on:

* ``path_regex`` -- ``re.search`` against the request path (no query string)
* ``methods``    -- list of upper-case HTTP methods
* ``trace_prefix`` / ``trace_regex`` -- match the trace id (see ``--trace-header``)
* ``headers``    -- exact header name/value pairs

Placeholders ``${traceId}``, ``${path}``, ``${method}`` and ``${query}`` are
expanded in text bodies and header values, so a response can echo the trace id.

Usage
-----
    python3 tools/python-mock/mock_server.py --port 19090 --cases tools/python-mock/cases.json
    curl -s 'http://127.0.0.1:19090/order/7' -H 'X-Trace-Id: demo-1'
"""

import argparse
import json
import os
import re
import socket
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse

DEFAULT_CASES_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "cases.json")
TRACE_HEADERS = ("X-Trace-Id", "traceparent", "X-B3-TraceId")


def pick_trace_id(headers, header_name="X-Trace-Id"):
    """Return the trace id for a request, tolerating the usual header spellings."""
    candidates = [header_name] + [name for name in TRACE_HEADERS if name != header_name]
    for name in candidates:
        value = headers.get(name)
        if not value:
            continue
        value = value.strip()
        if not value:
            continue
        if name.lower() == "traceparent":
            parts = value.split("-")
            if len(parts) >= 3 and parts[1]:
                return parts[1]
            continue
        return value
    return ""


def expand_json(value, context):
    """Expand placeholders inside a JSON structure without re-parsing it.

    Expanding a serialised string would break as soon as a body contains a quote,
    so walk the structure and let json.dumps handle the escaping.
    """
    if isinstance(value, str):
        return expand(value, context)
    if isinstance(value, list):
        return [expand_json(item, context) for item in value]
    if isinstance(value, dict):
        return {key: expand_json(item, context) for key, item in value.items()}
    return value


def expand(value, context):
    if not isinstance(value, str):
        return value
    for key, replacement in context.items():
        value = value.replace("${" + key + "}", str(replacement))
    return value


class MockCase(object):
    def __init__(self, raw, index):
        self.index = index
        self.name = raw.get("name") or "case-%d" % index
        when = raw.get("when") or {}
        response = raw.get("response") or {}
        if not isinstance(when, dict) or not isinstance(response, dict):
            raise ValueError("case %r: 'when' and 'response' must be objects" % self.name)

        self.path_regex = self._compile(when.get("path_regex"), "path_regex")
        self.trace_regex = self._compile(when.get("trace_regex"), "trace_regex")
        self.trace_prefix = when.get("trace_prefix") or None
        self.methods = [str(item).upper() for item in (when.get("methods") or [])]
        self.headers = {str(k): str(v) for k, v in (when.get("headers") or {}).items()}

        status = response.get("status", 200)
        if not isinstance(status, int) or status < 100 or status > 599:
            raise ValueError("case %r: invalid status %r" % (self.name, status))
        self.status = status
        self.text = response.get("text")
        self.json_body = response.get("json")
        self.body = response.get("body")
        self.delay_ms = int(response.get("delay_ms") or 0)
        self.headers_out = {str(k): str(v) for k, v in (response.get("headers") or {}).items()}
        if self.text is None and self.json_body is None and self.body is None:
            self.text = ""

    @staticmethod
    def _compile(pattern, field):
        if pattern is None:
            return None
        try:
            return re.compile(pattern)
        except re.error as error:
            raise ValueError("invalid %s %r: %s" % (field, pattern, error))

    def matches(self, method, path, trace_id, headers):
        if self.methods and method not in self.methods:
            return False
        if self.path_regex is not None and not self.path_regex.search(path):
            return False
        if self.trace_prefix is not None:
            if not trace_id.startswith(str(self.trace_prefix)):
                return False
            # an explicit prefix rule must not fire on an empty trace id
            if not trace_id:
                return False
        if self.trace_regex is not None:
            if not trace_id or not self.trace_regex.search(trace_id):
                return False
        for name, expected in self.headers.items():
            if headers.get(name) != expected:
                return False
        return True

    def render(self, context):
        if self.json_body is not None:
            payload = expand_json(self.json_body, context)
            return json.dumps(payload, ensure_ascii=False).encode("utf-8"), "application/json;charset=UTF-8"
        raw = self.body if self.body is not None else self.text
        if isinstance(raw, str):
            raw = expand(raw, context).encode("utf-8")
            content_type = "text/plain;charset=UTF-8"
        else:
            raw = json.dumps(raw, ensure_ascii=False).encode("utf-8")
            content_type = "application/json;charset=UTF-8"
        return raw, content_type


class CaseBook(object):
    """Case file wrapper with mtime based hot reload, so edits apply without restart."""

    def __init__(self, path):
        self.path = path
        self._mtime = None
        self._cases = []
        self._default = None
        self._lock = threading.Lock()

    def load(self, force=False):
        with self._lock:
            mtime = os.path.getmtime(self.path)
            if not force and mtime == self._mtime:
                return
            with open(self.path, "r", encoding="utf-8") as handle:
                raw = json.load(handle)
            cases = raw.get("cases")
            if not isinstance(cases, list) or not cases:
                raise ValueError("%s: 'cases' must be a non-empty list" % self.path)
            self._cases = [MockCase(item, index + 1) for index, item in enumerate(cases)]
            self._default = MockCase(raw.get("default") or {"name": "default", "response": {"status": 404,
                                                                                            "json": {"code": "PY_MOCK_NO_CASE"}}}, 0)
            self._mtime = mtime

    def match(self, method, path, trace_id, headers):
        self.load()
        for case in self._cases:
            if case.matches(method, path, trace_id, headers):
                return case
        return self._default

    @property
    def names(self):
        self.load()
        return [case.name for case in self._cases]


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "python-mock/1.0"

    def log_message(self, fmt, *args):  # keep stderr readable, one line per request
        sys.stderr.write("[py-mock] %s\n" % (fmt % args))

    def _handle(self, method, body=b""):
        parsed = urlparse(self.path)
        trace_id = pick_trace_id(self.headers, self.server.trace_header)
        case = self.server.casebook.match(method, parsed.path, trace_id, self.headers)
        context = {
            "traceId": trace_id,
            "path": parsed.path,
            "method": method,
            "query": parsed.query,
            "body": body.decode("utf-8", "replace"),
        }
        body, content_type = case.render(context)
        if case.delay_ms:
            time.sleep(case.delay_ms / 1000.0)
        self.send_response(case.status)
        headers = dict(case.headers_out)
        headers.setdefault("Content-Type", content_type)
        headers.setdefault("Content-Length", str(len(body)))
        headers.setdefault("X-Py-Mock-Case", case.name)
        for name, value in headers.items():
            self.send_header(name, expand(value, context))
        self.end_headers()
        if method != "HEAD":
            self.wfile.write(body)
        sys.stderr.write("[py-mock] %s %s trace=%r -> case=%s status=%d\n"
                         % (method, self.path, trace_id, case.name, case.status))

    def do_GET(self):
        self._handle("GET")

    def do_POST(self):
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length) if length > 0 else b""
        self._handle("POST", body)

    def do_PUT(self):
        self.do_POST()

    def do_DELETE(self):
        self._handle("DELETE")

    def do_HEAD(self):
        self._handle("HEAD")


class MockServer(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, address, casebook, trace_header="X-Trace-Id"):
        ThreadingHTTPServer.__init__(self, address, Handler)
        self.casebook = casebook
        self.trace_header = trace_header


def free_port():
    sock = socket.socket()
    try:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]
    finally:
        sock.close()


def start_server(cases_file, port=0, trace_header="X-Trace-Id"):
    """Start the server on a background thread. Returns (server, port)."""
    casebook = CaseBook(cases_file)
    casebook.load(force=True)
    server = MockServer(("127.0.0.1", port), casebook, trace_header)
    thread = threading.Thread(target=server.serve_forever, name="py-mock", daemon=True)
    thread.start()
    return server, server.server_address[1]


def main(argv=None):
    parser = argparse.ArgumentParser(description="Zero-dependency HTTP mock server (stand-in for `mock`)")
    parser.add_argument("--cases", default=DEFAULT_CASES_FILE, help="JSON case file (default: %(default)s)")
    parser.add_argument("--port", type=int, default=19090, help="listen port, 0 picks a free one (default: %(default)s)")
    parser.add_argument("--trace-header", default="X-Trace-Id", help="primary trace header (default: %(default)s)")
    parser.add_argument("--print-cases", action="store_true", help="print the loaded case names and exit")
    args = parser.parse_args(argv)

    casebook = CaseBook(args.cases)
    casebook.load(force=True)
    names = casebook.names
    if args.print_cases:
        print("cases: " + ", ".join(names))
        return 0

    server = MockServer(("127.0.0.1", args.port), casebook, args.trace_header)
    port = server.server_address[1]
    print("cases: " + ", ".join(names))
    print("LISTENING 127.0.0.1:%d" % port, flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nbye")
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
