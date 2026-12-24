#!/usr/bin/env python3
"""Drive the plugin over HTTP: send ``mock`` commands, then assert behaviour.

Why HTTP instead of telnet
--------------------------
``mock --serve --serve-route /arthas/**`` turns the app's own port into a
door to Arthas's HTTP console, so a test client needs nothing but ``urllib``:
no telnet, no expect-style scripting, no extra port opened for test tooling.
With ``--encrypt`` the same door speaks AES, and this client handles it.

Protocol
--------
``POST <base>/api`` with ``{"action": "exec", "command": "..."}``; Arthas replies

    {"state": "SUCCEEDED",
     "sessionId": "...",
     "body": {"command": "...", "jobStatus": "TERMINATED",
              "results": [{"message": "Mock installed."}, {"statusCode": 0}]}}

``state`` is the success signal, ``results[*].message`` is the text a human would
see in the console (``mock --list`` puts the whole table in one ``message``).
Every exec gets its own session; the plugin's rules and the ``strict`` option
live in the target JVM, so they survive across sessions.

Usage
-----
    from arthas_http_client import ArthasHttpClient

    client = ArthasHttpClient("http://127.0.0.1:8080/arthas")
    client.strict_off()
    client.install_mock("demo.DemoApplication$OrderService", "load",
                        after="#this.returnObj=null",
                        when='#traceId.startsWith("null-")', trace_id=True)
    print(client.list_mocks())
    client.clear_all()
"""

import json
import re
import time
import urllib.error
import urllib.request

import aes


class ArthasCommandError(RuntimeError):
    """The console answered, but the command itself did not succeed."""

    def __init__(self, command, state, text, raw):
        self.command = command
        self.state = state
        self.text = text
        self.raw = raw
        detail = text.strip() or json.dumps(raw)[:400]
        RuntimeError.__init__(self, "command failed [%s]: %s -> %s" % (state, command, detail))


class CommandResult(object):
    def __init__(self, command, state, text, raw, session_id):
        self.command = command
        self.state = state
        self.text = text
        self.raw = raw
        self.session_id = session_id

    @property
    def ok(self):
        return self.state == "SUCCEEDED"

    @property
    def lines(self):
        return [line for line in self.text.splitlines() if line.strip()]

    def __repr__(self):
        return "<CommandResult %s state=%s lines=%d>" % (self.command, self.state, len(self.lines))


def _quote(expression):
    """Quote an OGNL expression the way the Arthas CLI expects it."""
    if expression is None:
        return None
    if "'" not in expression:
        return "'%s'" % expression
    if '"' not in expression:
        return '"%s"' % expression
    raise ValueError("expression mixes both quote styles, cannot pass it safely: %r" % expression)


BUSY_MARKERS = ("someone else is enhancing classes",)


class ArthasHttpClient(object):
    def __init__(self, base_url, key=None, iv=None, timeout=30, session_id=None, busy_retries=3,
                 busy_delay=0.2):
        self.base_url = base_url.rstrip("/")
        self.key = key
        self.iv = iv
        self.timeout = timeout
        self.session_id = session_id
        self.busy_retries = busy_retries
        self.busy_delay = busy_delay
        self.last_request = None
        self.retries = 0

    # ---------------- transport ----------------

    def _encode(self, payload):
        raw = json.dumps(payload).encode("utf-8")
        if self.key:
            return aes.encrypt_b64(raw, self.key, self.iv).encode("ascii")
        return raw

    def _decode(self, body):
        if self.key:
            body = aes.decrypt_b64(body, self.key, self.iv)
        text = body.decode("utf-8", "replace") if isinstance(body, bytes) else body
        return json.loads(text)

    def exec(self, command, timeout=None):
        """Run one command; a session that is still busy is retried, a failure is raised."""
        attempt = 0
        while True:
            result = self._exec_once(command, timeout)
            busy = any(marker in result.text for marker in BUSY_MARKERS)
            if busy and attempt < self.busy_retries:
                attempt += 1
                self.retries += 1
                time.sleep(self.busy_delay)
                continue
            if busy or not result.ok:
                raise ArthasCommandError(command, result.state, result.text, result.raw)
            return result

    def _exec_once(self, command, timeout=None):
        payload = {"action": "exec", "command": command}
        if self.session_id:
            payload["sessionId"] = self.session_id
        self.last_request = payload
        request = urllib.request.Request(self.base_url + "/api", data=self._encode(payload), method="POST")
        request.add_header("Content-Type", "text/plain;charset=UTF-8" if self.key else "application/json")
        try:
            with urllib.request.urlopen(request, timeout=timeout or self.timeout) as response:
                body = response.read()
        except urllib.error.HTTPError as error:
            snippet = error.read().decode("utf-8", "replace")[:400]
            raise RuntimeError("HTTP %d from %s: %s" % (error.code, self.base_url, snippet))
        answer = self._decode(body)
        state = answer.get("state", "UNKNOWN")
        text = self._text(answer.get("body") or {})
        return CommandResult(command, state, text, answer, answer.get("sessionId"))

    @staticmethod
    def _text(body):
        parts = []
        for item in body.get("results") or []:
            if isinstance(item, dict) and item.get("message"):
                parts.append(str(item["message"]))
        return "\n".join(parts)

    # ---------------- convenience ----------------

    def version(self):
        result = self.exec("version")
        for item in (result.raw.get("body") or {}).get("results") or []:
            if isinstance(item, dict) and item.get("version"):
                return str(item["version"])
        return ""

    def strict_off(self):
        return self.exec("options strict false")

    def install_mock(self, clazz, method, before=None, after=None, json_body=None, exception=None,
                     when=None, regex=False, trace_id=False):
        """Build one ``mock`` rule; ``trace_id=True`` opts this single rule into ``#traceId``."""
        command = "mock %s %s" % (clazz, method)
        if trace_id:
            command += " --trace-id"
        if regex:
            command += " --regex"
        if before is not None:
            command += " -b " + _quote(before)
        if after is not None:
            command += " -a " + _quote(after)
        if json_body is not None:
            command += " -j " + _quote(json_body)
        if exception is not None:
            command += " -e " + _quote(exception)
        if when is not None:
            command += " --when " + _quote(when)
        return self.exec(command)

    def option(self, name):
        """一个全局开关的当前值（`options` 结果是结构化的，不在 message 里）。"""
        result = self.exec("options")
        for item in (result.raw.get("body") or {}).get("results") or []:
            for option in item.get("options") or []:
                if option.get("name") == name:
                    return option.get("value")
        return None

    def watch_value(self, command, timeout=90):
        """`watch` 把对象视图放在 results[type=watch].value 里，这里拼成一段文本。"""
        result = self.exec(command, timeout=timeout)
        parts = []
        for item in (result.raw.get("body") or {}).get("results") or []:
            if isinstance(item, dict) and item.get("type") == "watch" and item.get("value"):
                parts.append(str(item["value"]))
        return "\n".join(parts), result

    def list_mocks(self):
        """Rule lines of ``mock --list``; an empty list means no rule is active.

        ``mock --list`` may also append a ``Proxy routes:`` block (console routes opened by
        ``mock --serve``); those lines are not rules and are filtered out here.
        """
        result = self.exec("mock --list")
        lines = result.text.splitlines()
        if lines and lines[0].startswith("Active mocks:"):
            rules = []
            for line in lines[1:]:
                if line.startswith("Proxy routes:") or ("->" in line and "  " == line[:2]):
                    break
                if line.strip():
                    rules.append(line)
            return rules
        return []

    _RULE_ID = re.compile(r"^#(\d+)\s+(.+?)#([^\s\[]+)(?:\[rule (\d+)/(\d+)\])?\s+\[(.*)\]$")

    def list_rules(self):
        """Structured view of ``mock --list``: id, target, enabled, when, trace_id.

        The rule id is what ``--enable`` / ``--disable`` / ``--remove`` take, so a test can
        switch one rule on or off without reinstalling anything.
        """
        rules = []
        for line in self.list_mocks():
            match = self._RULE_ID.match(line)
            if not match:
                rules.append({"id": None, "line": line, "enabled": None, "when": None, "trace_id": None})
                continue
            tail = match.group(6)
            when = None
            when_match = re.search(r"when=(.*?), before=", tail)
            if when_match:
                when = when_match.group(1)
            rules.append({
                "id": int(match.group(1)),
                "target": "%s#%s" % (match.group(2), match.group(3)),
                "rule_index": int(match.group(4)) if match.group(4) else 1,
                "rule_total": int(match.group(5)) if match.group(5) else 1,
                "enabled": "enabled=true" in tail,
                "when": when,
                "trace_id": "traceId=on" in tail,
                "line": line,
            })
        return rules

    def enable_rule(self, rule_id):
        return self.exec("mock --enable %d" % int(rule_id))

    def disable_rule(self, rule_id):
        return self.exec("mock --disable %d" % int(rule_id))

    def remove_rule(self, rule_id):
        return self.exec("mock --remove %d" % int(rule_id))

    def detect_trace_id(self):
        """Ask the JVM where ``#traceId`` could come from; changes no mock state."""
        return self.exec("mock --trace-id")

    def clear_all(self):
        return self.exec("mock --clear-all")

    def clear(self, clazz, method):
        return self.exec("mock %s %s --clear" % (clazz, method))

    def serve_console(self, route="/arthas/**", encrypt=False, key=None, iv=None):
        """Open a console route on the app port: ``mock --serve --serve-route``."""
        command = "mock --serve --serve-route " + route
        if encrypt:
            command += " --encrypt"
            if key:
                command += " --encrypt-secret %s:%s" % (key, iv or "0123456789abcdef")
        return self.exec(command)

    def stop_serving(self):
        """Close every console route in the JVM: ``mock --serve-off`` (no path argument)."""
        return self.exec("mock --serve-off")

    def remove_proxy_route(self, route=None):
        """Compatibility helper: ``--serve-off`` removes all routes, so the path is ignored."""
        return self.stop_serving()

    def list_proxy_routes(self):
        result = self.exec("mock --list")
        return [line.strip() for line in result.text.splitlines() if "->" in line]


def main(argv=None):
    """Smoke-test the client against a live base URL: python3 arthas_http_client.py URL [key iv]"""
    import sys

    argv = list(sys.argv[1:] if argv is None else argv)
    if not argv:
        print(__doc__)
        return 2
    base = argv[0]
    key = argv[1] if len(argv) > 1 else None
    iv = argv[2] if len(argv) > 2 else None
    client = ArthasHttpClient(base, key=key, iv=iv)
    print("version    :", client.version())
    print("strict off :", client.strict_off().ok)
    print("mocks      :", client.list_mocks() or "<none>")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
