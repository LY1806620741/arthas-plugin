# Python mock — an HTTP-level stand-in when the JVM cannot be instrumented

> 中文: [README.zh-CN.md](README.zh-CN.md)

The `mock` command rewrites bytecode, so it needs a working attach + retransform path. When that path is unavailable in a test environment (no attach permission inside the container, `-XX:+DisableAttachMechanism`, a native image, or a target that retransform simply cannot touch — `final` methods, inlined code, constructors, interface defaults), this folder offers a dependency-free fallback: move the fake data one level up, from *method* to *HTTP*.

Standard library only — nothing to `pip install`.

## What is here

| File | Purpose |
| --- | --- |
| `mock_server.py` | Standalone mock HTTP server; routes on path / method / trace id / headers, hot-reloads the case file |
| `cases.json` | Case definitions: what to return on a hit, and on a miss |
| `demo_springboot_proxy.py` | End-to-end demo: start the demo app, start the mock, inject `/ext/**` with `springboot --proxy-http`, verify per trace id, withdraw with `--remove`, `stop` |
| `test_mock_server.py` | 11 standard-library contract tests that never touch a JVM — the part of the regression you keep when instrumentation is impossible |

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

## End-to-end demo (actually runs)

```bash
python3 tools/python-mock/demo_springboot_proxy.py
```

It prints seven steps, all driven by real HTTP calls:

```text
=== 3. inject /ext/** -> python mock
  [PASS] injection command  -> Route injected successfully: /ext/** -> 127.0.0.1:38073
=== 4. same endpoint, different case per trace id
  [PASS] trace=demo-1 -> 200 MOCK-demo-1  -> {"id": 7, "no": "MOCK-demo-1", "amount": 0.01, "source": "python-mock"}
  [PASS] trace=regression-abc -> 503 DOWNSTREAM_UNAVAILABLE
  [PASS] no trace -> 404 default (never a silent fake success)
=== 6. withdraw
  [PASS] remove  -> Removed 1 proxy route(s) for /ext/**.
  [PASS] after remove /ext/order/7 -> 404
ALL CHECKS PASSED
```

The first run builds the plugin and demo jars and unpacks Arthas into `.cache/python-mock-demo/` (gitignored); later runs reuse it.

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
