#!/usr/bin/env python3
"""Drive the plugin over HTTP: send ``mock`` commands, then assert behaviour.

Why HTTP instead of telnet
--------------------------
``springboot --proxy-http --route /arthas/**`` turns the app's own port into a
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
                        when='#trace.startsWith("null-")')
    print(client.list_mocks())
    client.clear_all()
"""

import json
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
                     when=None, regex=False):
        command = "mock %s %s" % (clazz, method)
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

    def list_mocks(self):
        """Rule lines of ``mock --list``; an empty list means no rule is active.

        ``mock --list`` closes with a ``#trace: ...`` status line, which is not a rule.
        """
        result = self.exec("mock --list")
        lines = result.text.splitlines()
        if lines and lines[0].startswith("Active mocks:"):
            return [line for line in lines[1:]
                    if line.strip() and not line.startswith("#trace:")]
        return []

    def trace_state(self):
        """The ``#trace: ...`` status line reported by ``mock --list`` (None when missing)."""
        for line in self.exec("mock --list").text.splitlines():
            if line.startswith("#trace:"):
                return line.strip()
        return None

    def clear_all(self):
        return self.exec("mock --clear-all")

    def clear(self, clazz, method):
        return self.exec("mock %s %s --clear" % (clazz, method))

    def remove_proxy_route(self, route):
        return self.exec("springboot --remove --route " + route)

    def list_proxy_routes(self):
        result = self.exec("springboot --list")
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
