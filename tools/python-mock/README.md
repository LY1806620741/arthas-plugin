# Python tooling — an HTTP client that drives `mock`, and an HTTP stand-in

> 中文: [README.zh-CN.md](README.zh-CN.md)

Two independent roles, one folder:

| Role | When | Entry point |
| --- | --- | --- |
| **Client (primary)** | You want tests to install `mock` rules over HTTP and assert against the app — no telnet, no CLI scripting | `arthas_http_client.py` / `demo_client_drives_mock.py` |
| **Stand-in** | Bytecode instrumentation is impossible in that environment, so the fake data moves up from *method* to *HTTP* | `mock_server.py` / `demo_springboot_proxy.py` |

## Role 1: client — install mocks over HTTP

`springboot --proxy-http --route /arthas/**` maps the Arthas HTTP console onto the application port, so a test can
talk to Arthas with the same base URL it already uses for the app:

```text
POST http://127.0.0.1:8080/arthas/api
{"action":"exec","command":"mock --list"}
-> {"body":{"jobStatus":"TERMINATED","results":[{"message":"No active mocks."}]},"state":"SUCCEEDED"}
```

`state == "SUCCEEDED"` is the success signal, `results[*].message` is the console text, and every `exec` gets a fresh
`sessionId` (the client can pin one with `session_id=`, but `mock` rules live in the target JVM, so they survive
across sessions; `options strict` is a global option and must be sent once before installing OGNL mocks).

```python
from arthas_http_client import ArthasHttpClient

client = ArthasHttpClient("http://127.0.0.1:8080/arthas")
client.strict_off()
client.install_mock("demo.DemoApplication$OrderService", "load",
                    after="#this.returnObj=null", when='#trace.startsWith("null-")')
assert client.list_mocks()                     # rule lines with when / strict
client.clear_all()
```

| File | Purpose |
| --- | --- |
| `arthas_http_client.py` | The client: `exec` / `version` / `strict_off` / `install_mock` / `list_mocks` / `clear` / `clear_all` / `list_proxy_routes` / `remove_proxy_route`, optional AES on the wire |
| `demo_client_drives_mock.py` | End-to-end: attach + inject plain and encrypted console routes, install two trace-routed rules over HTTP, assert hit/miss/exception, `--list`, `--clear-all`, encrypted console, revoke routes through the client, `stop` |
| `test_arthas_http_client.py` | 14 contract tests against a fake console — request envelope, session pinning, message joining, `FAILED` state, HTTP 502, generated command strings, encryption round trip |

Encrypted route (`/diag/** --encrypt`): same client, pass the key, everything on the wire is
`AES/CBC/PKCS5Padding` ciphertext in Base64 — see [Encryption](#optional-encryption).

```bash
python3 tools/python-mock/test_arthas_http_client.py -v
python3 tools/python-mock/demo_client_drives_mock.py      # needs maven + a JDK on PATH
```

## Role 2: stand-in — mock at the HTTP boundary

The `mock` command rewrites bytecode, so it needs a working attach + retransform path. When that path is unavailable in a test environment (no attach permission inside the container, `-XX:+DisableAttachMechanism`, a native image, or a target that retransform simply cannot touch — `final` methods, inlined code, constructors, interface defaults), this folder offers a dependency-free fallback: move the fake data one level up, from *method* to *HTTP*.

Standard library only — nothing to `pip install`.

## What is here

| File | Purpose |
| --- | --- |
| `mock_server.py` | Standalone mock HTTP server; routes on path / method / trace id / headers, hot-reloads the case file |
| `cases.json` | Case definitions: what to return on a hit, and on a miss |
| `demo_springboot_proxy.py` | End-to-end demo: start the demo app, start the mock, inject `/ext/**` with `springboot --proxy-http`, verify per trace id, withdraw with `--remove`, `stop` |
| `aes.py` | Pure-stdlib AES-128-CBC (PKCS#5 + Base64) matching the plugin's `--encrypt` wire format, with FIPS-197 / NIST self-checks |
| `test_mock_server.py` | 19 standard-library contract tests that never touch a JVM — the part of the regression you keep when instrumentation is impossible |
| `harness.py` | Shared plumbing for both demos: build helpers, HTTP helpers, `App` / `Mock` wrappers, `arthas()` runner |

## Run the server on its own

```bash
python3 tools/python-mock/mock_server.py --port 19090
# cases: demo-order-ok, regression-downstream-503, slow-downstream, case-header-forced-failure
# LISTENING 127.0.0.1:19090

curl -s 'http://127.0.0.1:19090/order/7' -H 'X-Trace-Id: demo-1'
# {"id": 7, "no": "MOCK-demo-1", "amount": 0.01, "source": "python-mock"}
```

## Two ways to attach it to Spring Boot

**A. Config only (no Arthas at all)** — point the app's downstream base URL at the mock:

```bash
java -jar app.jar -Ddownstream.base-url=http://127.0.0.1:19090
```

**B. Route injection (attach works, method mocking does not)** — leave the app untouched and hand a prefix to the mock:

```bash
java -jar arthas-boot.jar --telnet-port 3658 -c \
  'springboot --proxy-http --route /ext/** --target-host 127.0.0.1 --target-port 19090'
```

`--route /ext/**` strips the prefix, so `GET /ext/order/7` reaches the mock as `GET /order/7`.

## Case file

Cases are matched in file order, first hit wins; anything unmatched falls through to `default` (a 404 by default, so an unexpected call is loud instead of silently faking success).

```json
{
  "cases": [
    {
      "name": "demo-order-ok",
      "when": { "path_regex": "^/order/\\d+$", "methods": ["GET"], "trace_prefix": "demo-" },
      "response": { "status": 200, "json": { "no": "MOCK-${traceId}", "amount": 0.01 } }
    }
  ],
  "default": { "name": "no-case-matched", "response": { "status": 404, "json": { "code": "PY_MOCK_NO_CASE" } } }
}
```

| `when` field | Meaning |
| --- | --- |
| `path_regex` | `re.search` on the path (query string excluded) |
| `methods` | Method allow-list, e.g. `["GET","POST"]` |
| `trace_prefix` | Prefix match on the trace id; an empty id never matches |
| `trace_regex` | Regex match on the trace id |
| `headers` | Exact header match, e.g. `{"X-Case":"fail"}` |

`response` accepts `status` / `json` / `text` / `headers` / `delay_ms`, and text bodies can echo `${traceId}` `${path}` `${method}` `${query}`.

The trace id comes from `X-Trace-Id` by default; W3C `traceparent` and B3 `X-B3-TraceId` are also understood. Use `--trace-header` to change the primary header.
The request body is available too: `${body}` expands to the received plaintext body (POST/PUT), correctly escaped inside JSON.

## End-to-end demo (actually runs)

```bash
python3 tools/python-mock/demo_springboot_proxy.py
```

It prints eight steps, all driven by real HTTP calls:

```text
=== 3. inject /ext/** -> python mock
  [PASS] injection command  -> Route injected successfully: /ext/** -> 127.0.0.1:42537
=== 4. same endpoint, different case per trace id
  [PASS] trace=demo-1 -> 200 MOCK-demo-1  -> {"id": 7, "no": "MOCK-demo-1", "amount": 0.01, "source": "python-mock"}
  [PASS] trace=regression-abc -> 503 DOWNSTREAM_UNAVAILABLE
  [PASS] no trace -> 404 default (never a silent fake success)
=== 5. add an --encrypt route on the same mock
  [PASS] inject /enc/**  -> Route injected successfully: /enc/** -> 127.0.0.1:42537
  [PASS] body is ciphertext  -> ZjFNms0xDpfG5SGM9suF1kBFoSfWztSx+lJM6q/nLsDbXX1J...
  [PASS] X-Arthas-Proxy-Encrypted  -> AES/CBC/PKCS5Padding
  [PASS] decrypted on the client  -> {"id": 7, "no": "MOCK-demo-1", "amount": 0.01, "source": "python-mock"}
  [PASS] encrypted request body echoed back in plaintext by the mock
=== 6. route table (one plain, one AES)
  [PASS] /ext/** -> 127.0.0.1:42537 (plain)
  [PASS] /enc/** -> 127.0.0.1:42537 (AES)
=== 7. withdraw
  [PASS] remove  -> Removed 1 proxy route(s) for /ext/**.
  [PASS] after remove /ext/order/7 -> 404
ALL CHECKS PASSED
```

The first run builds the plugin and demo jars and unpacks Arthas into `.cache/python-mock-demo/` (gitignored); later runs reuse it.

## Optional encryption (`--encrypt`)

The plugin's encrypted mode is `AES/CBC/PKCS5Padding` over Base64: the key and IV are UTF-8 encoded, zero padded and
truncated to 16 bytes (default key `arthas`, default IV `0123456789abcdef`). Responses carry
`X-Arthas-Proxy-Encrypted: AES/CBC/PKCS5Padding` and `Content-Type: text/plain;charset=UTF-8`, and **request bodies
must be ciphertext** too — the proxy decrypts them before forwarding.

`aes.py` is the matching pure-stdlib implementation (test environments rarely have pycryptodome):

```python
import sys; sys.path.insert(0, "tools/python-mock")
import aes

KEY, IV = "demo-key", "0123456789abcdef"
cipher_text = aes.encrypt_b64('{"pay": "enc-demo"}', KEY, IV)   # send as the request body
plain = aes.decrypt_b64(response_text, KEY, IV)                # decrypt the response
```

Verify the algorithm itself first — no JVM needed:

```bash
python3 tools/python-mock/aes.py
# aes self-check ok (FIPS-197 + NIST SP 800-38A + base64 round trip)
```

The end-to-end demo injects an extra `/enc/**` route and decrypts a real plugin response with exactly this code, so
interoperability is executed, not assumed.

## Choosing between `mock` and the Python stand-in

| | `mock` command | Python mock |
| --- | --- | --- |
| Level | method invocation (OGNL: return value / args / exception) | HTTP boundary |
| Needs attach + retransform | yes | mode A no, mode B attach only |
| Can fake | any Java method, including private/static | only calls that go through HTTP |
| Case selection | `--when` with OGNL, e.g. `#trace.startsWith("aaaa")` | prefix / regex / headers in JSON |
| Cost of a change | one command, instant | edit `cases.json` (hot reload) or restart |
| Best for | precise stubbing, verifying degradation branches | replacing a whole downstream, when bytecode is off limits |

Rule of thumb: **if bytecode can be rewritten, use `mock`; if it cannot — or you want to replace a whole downstream — use the HTTP stand-in.** They do not conflict.
