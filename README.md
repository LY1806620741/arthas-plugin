# arthas-plugin

[![Build & Integration Test](https://github.com/LY1806620741/arthas-plugin/actions/workflows/build-arthas-plugin.yml/badge.svg)](https://github.com/LY1806620741/arthas-plugin/actions/workflows/build-arthas-plugin.yml)
[![Release](https://img.shields.io/github/v/release/LY1806620741/arthas-plugin?display_name=tag&sort=semver)](https://github.com/LY1806620741/arthas-plugin/releases)
[![Java](https://img.shields.io/badge/Java-8%2B-blue.svg)](#requirements)
[![Arthas](https://img.shields.io/badge/Arthas-4.1.7-orange.svg)](#requirements)
[![Tests](https://img.shields.io/badge/tests-56%20unit%20%2B%2014%20integration%20%2B%2033%20py-brightgreen.svg)](#regression-tests)
[![中文](https://img.shields.io/badge/README-中文-red.svg)](README.zh-CN.md)

An **Arthas 4.1.7 enhancement pack** that adds pragmatic commands to [Arthas](https://github.com/alibaba/arthas):

- **`mock`** — change a running method's return value, throw an exception, or rewrite its arguments. No restart, no redeploy, no code change. Supports **per-case routing**: different callers (matched by a trace id or any OGNL condition) get different mock results from the same method.
- **`v-trace`** — inspect the trace context of the current thread and expose it to `mock` as the `#trace` variable. Auto-detects **OpenTelemetry**, **SkyWalking**, and **SLF4J MDC**.
- **`springboot`** — expose the Arthas HTTP console through your Spring MVC app's own port, optionally AES-encrypted. Routes can be listed and removed at runtime, and never silently override your own mappings.

The deliverable is a single jar, `arthas-plugin-0.0.1.jar`, which **patches the official `arthas-core.jar`**.

> 中文说明：[README.zh-CN.md](README.zh-CN.md) · **Docs site: <https://ly1806620741.github.io/arthas-plugin/>** · **Runnable demo: [`demo/springboot-demo`](demo/springboot-demo)**

## Contents

- [Requirements](#requirements)
- [Quick start](#quick-start)
- [mock: fake a method](#mock-fake-a-method)
- [Per-case routing with `--when` and `#trace`](#per-case-routing-with---when-and-trace)
- [springboot: proxy the console](#springboot-proxy-the-console)
- [When the JVM cannot be instrumented](#when-the-jvm-cannot-be-instrumented)
- [Regression tests](#regression-tests)
- [Troubleshooting](#troubleshooting)
- [FAQ](#faq)

## Requirements

| Item | Version |
| --- | --- |
| JDK | 8+ (integration tests run on 11) |
| Arthas | 4.1.7 exactly (validated before patching) |
| Maven (build only) | 3.6+ |

## Quick start

```bash
# 1. Unpack a stock arthas-bin.zip
unzip arthas-bin.zip -d arthas && cd arthas

# 2. Patch it (arthas-core.jar is replaced, the original is kept as arthas-core.jar.bak)
java -jar /path/to/arthas-plugin-0.0.1.jar

# 3. Attach as usual
./as.sh              # or: java -jar arthas-boot.jar
```

Check the banner — a non-empty `plugin_version` means the patch is live:

```text
version        4.1.7
plugin_version 0.0.1-SNAPSHOT (2026-12-22 12:54:00 +08:00)
```

`mock` evaluates OGNL, so turn strict mode off once per session:

```text
options strict false
```

### Pick a command by goal

| What you want | One command |
| --- | --- |
| Return fake data from a method without touching code | `mock com.demo.OrderService load -b '#this.returnObj=@{...}'` |
| One method, different results per case | `mock ... --when '#trace.startsWith("aaaa")' -b '...'` |
| Make a method throw, to verify fallback/retry | `mock com.demo.OrderService load -e 'new java.lang.IllegalStateException("boom")'` |
| Find out where the trace id actually lives | `v-trace --detect` |
| Drop every mock | `mock --clear-all` |
| Expose the Arthas console on the app port | `springboot --proxy-http --route /arthas/**` |
| Withdraw injected routes | `springboot --remove-all` |
| Drive mocks from a Python script and assert over HTTP | `python3 tools/python-mock/demo_client_drives_mock.py` |
| The environment refuses attach / bytecode is off limits | [HTTP-level fallback](#when-the-jvm-cannot-be-instrumented) |

To see the whole chain run before touching anything (it packages, unpacks Arthas, starts the app, attaches and verifies 7 steps):

```bash
python3 tools/python-mock/demo_springboot_proxy.py
```

## mock: fake a method

Imagine production code like this:

```java
public class OrderService {
    public Order getOrder(long id) {
        return orderMapper.selectById(id);   // we want to skip this call
    }
}
```

### Return a fake object, skip the body

```text
mock com.demo.OrderService getOrder -b '#this.returnObj=new com.demo.Order("MOCK-1", 0.01)'
```

`-b` runs **before** the method. `#this.skip` defaults to `true`, so the real body never executes.

### Run the real logic, then replace the result

```text
mock com.demo.OrderService getOrder -a '#this.returnObj=null'
```

`-a` runs **after** the body, so side effects and timing still happen; only the return value is swapped.

### Simulate a downstream failure

```text
mock com.demo.PayService pay -e 'new java.lang.IllegalStateException("payment failed")'
```

The `-e` expression must evaluate to a `Throwable`; it is thrown at method entry and the body is skipped.
To throw *after* the real call instead:

```text
mock com.demo.PayService pay -a '#this.throwExp=new java.lang.IllegalStateException("payment failed")'
```

### Build values from JSON

```text
mock com.demo.OrderService getOrder -j '{"id":100,"no":"MOCK-100","amount":0.01}' -a '#this.returnObj=#json'
```

`-j` converts the JSON to the **declared return / parameter type** (generics included) and binds it to `#json`
(short for `#this.json`). Add `@type` for polymorphism:

```text
mock com.demo.AnimalService load -j '{"@type":"com.demo.Dog","name":"lucky","breed":"corgi"}' -a '#this.returnObj=#json'
```

Nested generics (container *and* element types):

```text
mock com.demo.AnimalService save -j '{"@type":"com.demo.GenericListResult","items":[{"@type":"com.demo.Dog","name":"lucky"}]}' -b '#json.items[0].name="patched",#this.params[0]=#json,#this.skip=false'
```

### Rewrite an argument but keep executing

```text
mock com.demo.UserService save -j '{"name":"arthas"}' -b '#this.params[0]=#json,#this.skip=false'
```

`#this.skip=false` is the key: the argument is replaced and the real body still runs.

### Inspect and clean up

```text
mock --list
# Active mocks:
# com.demo.OrderService#getOrder [before=null, after=#this.returnObj=null, json=null, exception=null, strict=false]

mock com.demo.OrderService getOrder --clear
mock --clear-all
```

### Options

| Option | Effect | Method body |
| --- | --- | --- |
| `-b, --beforeOgnl` | OGNL before the call; may rewrite args or return directly | Skipped unless `#this.skip=false` |
| `-a, --afterOgnl` | OGNL after the call; may replace the result or throw | Executed |
| `-e, --exception` | Throw the expression's `Throwable` | Skipped |
| `-j, --json` | Preload JSON into `#json` / `#this.json` | Depends on `-b` / `-a` |
| `-w, --when` | Apply this rule only when the OGNL condition is true | Depends on `-b` / `-a` |
| `--list` | List active mocks | - |
| `--clear` | Remove mocks for one class + method | - |
| `--clear-all` | Remove every mock | - |
| `--regex` | Match class / method names as regex (default: wildcard `*`, `?`) | - |
| `-v, --verbose` | Print the decompiled, enhanced bytecode | - |

> Gotcha: `--regex` also applies to class names, so escape `$` in nested class names.

## Per-case routing with `--when` and `#trace`

One method can hold **several mock rules at once**. Each rule has a `--when` condition; the first matching rule wins,
and a rule without `--when` acts as the fallback.

### 1. Ask the app where its trace ids live

```text
v-trace --detect
```

```text
mock variable : #trace / #traceId  ->  OgnlContext.traceId
usage         : mock <class> <method> --when '#trace.startsWith("aaaa")' -a '#this.returnObj=...'
usage         : mock <class> <method> -a '#this.returnObj=#this.traceId'
note          : 同一个方法的 --when 规则按注册顺序匹配，第一个命中的规则生效；不带 --when 的规则作为兜底
enabled       : true
mdc key       : <auto>
MDC(slf4j)    : available, keys=[traceId]
OpenTelemetry : not found
SkyWalking    : not found
resolved      : 4bf92f3577b34da6a3ce929d0e0e4736 (source=mdc:traceId)
```

Resolution order: an explicit override → **MDC** (`traceId`, `trace_id`, `traceid`, `tid`, `trace-id`,
`X-B3-TraceId`, `otelTraceId`, ...) → **OpenTelemetry** (`Span.current().getSpanContext().getTraceId()`) →
**SkyWalking** (`TraceContext.traceId()`). The first non-blank value becomes `#trace`.

The override (`v-trace --override <id>`) is ThreadLocal: it only affects the thread running the command, so business
threads keep reading their own MDC / OTel / SkyWalking context.

Handy options:

```text
v-trace                          # print the variable and its usage
v-trace --detect                 # also dump adapter detection details
v-trace --detect --mdc-key requestId    # your app logs the trace id under a custom MDC key
v-trace --override demo-1234     # force #trace for the current thread only (local experiments)
v-trace --clear-override
v-trace --disable / --enable     # turn resolution off / on
```

### 2. Install several rules for the same method

```text
# trace id starting with "aaaa" -> canned VIP response
mock com.demo.OrderService getOrder --when '#trace.startsWith("aaaa")' -a '#this.returnObj=new com.demo.Order("VIP", 0.01)'

# trace id starting with "bbbb" -> empty result
mock com.demo.OrderService getOrder --when '#trace.startsWith("bbbb")' -a '#this.returnObj=new com.demo.Order("EMPTY", 0)'

# anything else -> fallback: body still runs, but the result is tagged with the trace id
mock com.demo.OrderService getOrder -a '#this.returnObj=new com.demo.Order("trace=" + #this.traceId, 0)'
```

```text
mock --list
# Active mocks:
# com.demo.OrderService#getOrder [rule 1/3, when=#trace.startsWith("aaaa"), ...]
# com.demo.OrderService#getOrder [rule 2/3, when=#trace.startsWith("bbbb"), ...]
# com.demo.OrderService#getOrder [rule 3/3, when=<always>, ...]
```

Now one running JVM answers differently per request (any MDC/OTel/Agent propagation works, a header filter is enough):

```bash
curl -H 'X-Trace-Id: aaaa1111' localhost:8080/order/1   # -> Order("VIP")
curl -H 'X-Trace-Id: bbbb2222' localhost:8080/order/1   # -> Order("EMPTY")
curl localhost:8080/order/1                            # -> Order("trace=")
```

Rules can be written repeatedly: re-running a rule with the **same** `--when` replaces it, while different conditions
accumulate. Re-mocking **without** `--when` resets the method to a single default rule — that keeps the classic
"last mock wins" behaviour.

### 3. Any condition works, trace is just the common one

```text
# route by argument value
mock com.demo.OrderService getOrder --when '#this.params[0] == 42L' -e 'new java.lang.IllegalStateException("boom")'

# route by caller class
mock com.demo.OrderService getOrder --when '#this.clazz.name.contains("Admin")' -a '#this.returnObj=null'

# route by trace id shape
mock com.demo.OrderService getOrder --when '#trace != null && #trace.length() == 32' -a '#this.json={"id":1}'
```

`--when` gates the **whole rule**, so it composes with every other option:

| Combination | Behaviour when the condition matches | When it does not match |
| --- | --- | --- |
| `--when` + `-b` | runs the before expression; body skipped unless `#this.skip=false` | body runs untouched |
| `--when` + `-a` | body runs, then the after expression rewrites the result | body runs untouched |
| `--when` + `-e` | throws at entry, body skipped | body runs untouched |
| `--when` + `-j` | JSON is parsed only for the matched rule | no JSON parsing cost |

```text
# only requests whose trace id starts with "kkkk" hit this override
mock com.demo.OrderService getOrder --when '#trace.startsWith("kkkk")' -b '#this.returnObj=new com.demo.Order("BEFORE-CASE", 0)'

# rewrite an argument for one caller group, then still run the real body
mock com.demo.UserService save --when '#this.params[0].name.startsWith("test-")' \
     -b '#this.params[0].name="arthas",#this.skip=false'
```

Expression aliases available in `--when` / `-b` / `-a`: `#trace` and `#traceId` (both map to `#this.traceId`),
`#json` (maps to `#this.json`), plus `startswith` / `endswith` as lenient spellings of `startsWith` / `endsWith`.
`#this` exposes `params`, `clazz`, `method`, `returnObj`, `throwExp`, `json`, `skip`, `traceId`.

## springboot: proxy the console

```text
springboot --proxy-http
# Route injected successfully: /arthas/** -> 127.0.0.1:8563

springboot --proxy-http --route /debug/arthas/** --target-host 127.0.0.1 --target-port 8563
springboot --proxy-http --encrypt --encrypt-key arthas --encrypt-iv 0123456789abcdef
```

```bash
curl http://127.0.0.1:8080/arthas/
```

Re-injecting the same route is safe: the old mapping is unregistered first, so you never hit `Ambiguous mapping`.

### Route lifecycle

```text
springboot --list                       # what this plugin currently serves
# Injected proxy routes:
#   /arthas/** -> 127.0.0.1:8563 (plain)

springboot --remove --route /arthas/**  # Removed 1 proxy route(s) for /arthas/**.
springboot --remove-all                 # Removed 2 proxy route(s).
```

- **Injection is idempotent**: re-running the same `--route` unregisters the previous mapping before registering the new one
  (this is why re-injection never throws `Ambiguous mapping`), and the previous registration is dropped from `--list`.
- **Removal is verified, not fire-and-forget**: after calling `unregisterMapping`, the plugin re-reads
  `getHandlerMethods()` and only reports `Removed` when the mapping is really gone. Requests to that path then fall
  back to the application's own handling (usually a 404).
- **Conflicts are pre-checked**: before registering, the plugin compares the target pattern with every existing
  `RequestMappingInfo` on that `RequestMappingHandlerMapping`. If the application already owns `/arthas/**`, you get:

  ```text
  Route /conflict/** conflicts with an existing Spring MVC mapping (/conflict/**). Choose another --route, or remove the application mapping first.
  ```

  Nothing is registered in that case, so the application's own handler keeps working. (Spring itself would happily
  register a duplicate pattern and silently shadow your handler, which is exactly what this check prevents.)
- **Partial failure is reported, not hidden**: if a JVM has several Spring contexts and one of them conflicts,
  the command still injects the rest and appends the conflict message to the success line.

### Python client: install mocks over HTTP

Once `springboot --proxy-http --route /arthas/**` exposes the Arthas HTTP console on the application port, a test
script never needs telnet: `POST /arthas/api` with `{"action":"exec","command":"..."}`, check `state`, and read the
console text out of `results[*].message` (the whole `mock --list` table arrives as one message).
`tools/python-mock/arthas_http_client.py` wraps that protocol:

```python
from arthas_http_client import ArthasHttpClient

client = ArthasHttpClient("http://127.0.0.1:8080/arthas")   # route injected by springboot
client.strict_off()
client.install_mock("demo.DemoApplication$OrderService", "load",
                    after="#this.returnObj=null",
                    when='#trace.startsWith("null-")')
print(client.list_mocks())        # rule lines with when / strict
client.clear_all()                # drop the rules, behaviour is real again
```

A test case is three steps: install -> hit the application -> assert. Failures surface as `ArthasCommandError`
carrying `state`, the raw JSON and the console's own wording, so nothing fails silently. The encrypted route is the
same client with key/iv:

```python
enc = ArthasHttpClient("http://127.0.0.1:8080/diag", key="demo-key", iv="0123456789abcdef")
enc.exec("mock --list")
```

The full flow (two trace-routed rules -> hit/miss assertions -> `--list` -> `--clear-all` -> encrypted console ->
the client revoking its own routes):

```bash
python3 tools/python-mock/demo_client_drives_mock.py
```

One honest limitation: the bookkeeping map lives in the Arthas plugin classloader. If you `stop`/detach Arthas
without `--remove`, the mapping stays in the application and a fresh Arthas session can no longer remove it
(its own `--list` is empty). Either `--remove` before you quit, or restart the JVM.

With `--encrypt`, requests must be `AES/CBC/PKCS5Padding` ciphertext and responses come back encrypted
(`Content-Type: text/plain;charset=UTF-8`). A plain browser will not work:

```python
# pure standard library, shipped in this repo -- no pycryptodome needed
import sys; sys.path.insert(0, "tools/python-mock")
import aes

KEY, IV = "arthas", "0123456789abcdef"          # the plugin UTF-8 encodes, zero-pads and truncates to 16 bytes
body = aes.encrypt_b64('{"id": 1}', KEY, IV)    # send this as the request body
plain = aes.decrypt_b64(response_text, KEY, IV)  # decrypt the response back to JSON
```

Padding is **PKCS#5** (a run of `N` bytes each equal to `N`), not space padding. `tools/python-mock/aes.py`
self-checks against the FIPS-197 and NIST SP 800-38A vectors, and the end-to-end demo decrypts a real
plugin response with it -- which verifies both sides at once.

Known limits: Spring MVC only (no WebFlux); buffered (non-streaming) proxying; symmetric crypto meant for
internal tooling rather than a public gateway; and if the plugin's bookkeeping is lost (Arthas detached without
`--remove`), only a JVM restart clears the leftover mapping.

## When the JVM cannot be instrumented

`mock` works by rewriting bytecode, so it needs a usable attach + retransform path. In test environments that path
breaks in a few recognisable ways — match your symptom first:

| Symptom | Usual cause | What still works |
| --- | --- | --- |
| `AttachNotSupportedException` / `No such process` | container lacks `perf_event_paranoid` / ptrace rights, or a different user / PID namespace | the HTTP-level fallback below (no Arthas at all) |
| `-XX:+DisableAttachMechanism` | attach disabled at JVM start | same |
| native image / GraalVM | no JVM bytecode to rewrite | same |
| attach works, but a `mock` rule has no effect | target is `final`, inlined by JIT, a constructor, an interface default, or `static` init | fall back to HTTP (mode B), or pick another method |
| attach works, but you want to replace a whole downstream | dozens of downstream endpoints to stub one by one | one HTTP stand-in replaces the chain |

The fallback moves the fake one level up, from *method* to *HTTP*. The repo ships a dependency-free implementation
(standard library only):

```bash
# 1. start the mock server (cases.json decides what a hit returns)
python3 tools/python-mock/mock_server.py --port 19090

# 2A. mode A: point the app's downstream base-url at it (no Arthas needed)
java -jar app.jar -Ddownstream.base-url=http://127.0.0.1:19090

# 2B. mode B: leave the app alone, hand a prefix to the mock (attach only)
#     /ext/order/7 lands on the mock as /order/7 (prefix stripped)
java -jar arthas-boot.jar -c 'springboot --proxy-http --route /ext/** --target-port 19090'

# 2C. need ciphertext? add --encrypt (decrypt client-side with tools/python-mock/aes.py)
java -jar arthas-boot.jar -c 'springboot --proxy-http --route /enc/** --target-port 19090 --encrypt'
```

Cases live in `cases.json`: matched in order, first hit wins, and anything unmatched returns `default`
(a 404, so an unexpected call cannot silently look like success):

```json
{
  "cases": [
    {
      "name": "demo-order-ok",
      "when": { "path_regex": "^/order/\\d+$", "trace_prefix": "demo-" },
      "response": { "status": 200, "json": { "no": "MOCK-${traceId}", "amount": 0.01 } }
    }
  ],
  "default": { "name": "no-case-matched", "response": { "status": 404, "json": { "code": "PY_MOCK_NO_CASE" } } }
}
```

Real behaviour, one endpoint, case switching by trace id:

```text
GET /ext/order/7  X-Trace-Id: demo-1         -> 200 {"no": "MOCK-demo-1", "amount": 0.01, "source": "python-mock"}
GET /ext/order/7  X-Trace-Id: regression-abc -> 503 {"code": "DOWNSTREAM_UNAVAILABLE", "traceId": "regression-abc"}
GET /ext/order/7  (no trace)                 -> 404 {"code": "PY_MOCK_NO_CASE", "path": "/order/7"}
GET /ext/anything X-Case: fail               -> 500 {"code": "FORCED_FAILURE"}
```

`when` accepts `path_regex` / `methods` / `trace_prefix` / `trace_regex` / `headers`; the trace id comes from
`X-Trace-Id` and also understands W3C `traceparent` and B3 `X-B3-TraceId`. Full details in
[`tools/python-mock/README.md`](tools/python-mock/README.md).

How to choose: **if bytecode can be rewritten, use `mock` (more precise — it can even fake private and static
methods); if it cannot, or you want to replace an entire downstream, use the HTTP stand-in.** Both can run together.

## Regression tests

```bash
mvn -pl arthas-plugin test      # unit tests
mvn -pl arthas-plugin verify    # artifact-level integration tests (real arthas-bin, real attach, real HTTP)
```

Current size: **56 unit tests + 14 integration tests + 33 Python contract tests**, all green.

```bash
python3 tools/python-mock/test_mock_server.py -v          # 19 contract tests for the mock server
python3 tools/python-mock/test_arthas_http_client.py -v   # 14 contract tests for the HTTP client
python3 tools/python-mock/demo_client_drives_mock.py      # client: install mocks over HTTP, then assert
python3 tools/python-mock/demo_springboot_proxy.py        # stand-in: inject route -> python mock, 7-step e2e
```

The integration tests are not stubs. Each one downloads the real `arthas-bin.zip`, merges the real `arthas-core.jar`,
attaches to a live Spring Boot / plain Java process, then asserts on real HTTP responses or command output.

| Scenario | Unit | Real attach |
| --- | --- | --- |
| `-b` replaces the return value (body skipped) | ✓ | ✓ response becomes `mock-before` |
| `-a` replaces the return value | ✓ | ✓ on a Spring CGLIB proxy |
| `-e` throws | ✓ | ✓ HTTP 500 + exception type and message |
| `-a '#this.throwExp=...'` | ✓ | - |
| `-j` + `#json` (nested generics) | ✓ | ✓ controller `List<T>` / `GenericListResult<T>` |
| `@type` polymorphism | ✓ | ✓ declared `Animal`, returns `Dog` |
| Argument rewrite + `#this.skip=false` | ✓ | ✓ echo becomes `hello:patched` |
| `--list` / `--clear` / `--clear-all` | ✓ | ✓ behaviour restored after cleanup |
| `--regex` | ✓ | ✓ regex hits a batch of methods |
| `-v` prints enhanced bytecode | ✓ | ✓ decompiled text appears in command output |
| `--when` multi-rule routing | ✓ | ✓ two conditional rules + fallback on one method |
| `--when` + `-b` (return early / rewrite args) | ✓ | ✓ `before-case` returned only for matching trace id |
| `springboot --list` / `--remove` / `--remove-all` | ✓ | ✓ route removed, path falls back to 404 |
| Proxy route conflicts with an app mapping | ✓ | ✓ clear error, app's handler untouched |
| `mock` + native `watch` / `trace` in one session | - | ✓ `watch` prints `@String[mocked]`, `trace` shows `OgnlMockAdvice` |
| `#trace` / `#this.traceId` inside OGNL | ✓ | ✓ trace id injected into the return value |
| Unmatched condition falls back to real logic | ✓ | ✓ `origin` returned when nothing matches |
| `v-trace` availability & `--detect` | ✓ | ✓ real attach, prints variable + detection |
| strict mode rejection | ✓ | ✓ prompts `options strict false` |
| `springboot --proxy-http` (default / custom route) | ✓ | ✓ real forwarding |
| Same route re-injected | ✓ | ✓ no `Ambiguous mapping`, still forwarding |
| `--encrypt` AES round-trip | ✓ | ✓ client decrypts the response |
| jar merge / version validation | ✓ | ✓ real `arthas-bin.zip` |
| Python mock routing rules (prefix / regex / header / default / `traceparent` / `${body}`) | - | - (19 stdlib contract tests) |
| Python HTTP client installs `mock` rules and asserts per trace id | - | - (real console: install / list / clear-all / revoke) |
| `springboot` inject (plain + `--encrypt`) -> python mock dispatch -> `--remove` withdraw | - | - (8-step e2e, real attach + real HTTP + real decryption) |

GitHub Actions runs three layers, and **the integration stage uses the built jar itself**:

1. `build`: `mvn clean package` (unit tests included) → uploads `arthas-plugin-*.jar` + sha256 as an artifact;
2. `integration-test`: downloads that artifact into `arthas-plugin/target/`, re-computes and compares the sha256,
   runs `test-compile` + `failsafe:integration-test`, then parses `failsafe-reports` and fails unless there are
   **≥ 14 test cases, 0 failures, 0 skipped**; reports are uploaded as an artifact;
3. `python-mock`: reuses that jar artifact, runs the 33 contract tests plus both end-to-end demos
   (real route injection, real per-trace-id case switching, real withdrawal);
4. `release` runs only when every job above succeeds.

## Troubleshooting

| Symptom | Cause | Fix |
| --- | --- | --- |
| `mock requires \`options strict false\` ...` | Arthas starts with strict mode on | Run `options strict false` |
| `No class matched: xxx` | Wrong class name, class not loaded, unescaped regex | Confirm with `sc xxx` |
| `No method matched: xxx` | Wrong method name, or `abstract` / `native` / constructor | Confirm with `sm com.demo.Foo bar` |
| `mock --exception expression must evaluate to java.lang.Throwable` | `-e` holds a plain value | Use `new java.lang.IllegalStateException("boom")` |
| `--list` shows rules but results do not change | Attached to a different PID, or rules were cleared | Check the PID, reinstall the rule |
| `--when` rules never fire | `#trace` is empty in that thread (no MDC/OTel/SkyWalking) | `v-trace --detect`, then set `--mdc-key` |
| Every request hits the same rule | A rule without `--when` was installed last | Reinstall only the conditional rules |
| `command not found: v-trace` | The patch jar was not applied to this `arthas-core.jar` | Re-run `java -jar arthas-plugin-*.jar` |

## FAQ

- **Does `mock` conflict with `watch` / `tt`?** No — it does its own ASM enhancement plus retransform, and does not
  take over the watch observer.
- **What happens on an Arthas upgrade?** `version.properties` pins `arthas.spec.version`; the merger validates the
  target `arthas-core.jar` `Specification-Version` and refuses a mismatched pack.
- **Can I run the patch jar twice?** Yes — the second run merges from `arthas-core.jar.bak`, never stacking patches.
- **What does routing cost when nothing matches?** One OGNL evaluation per conditional rule; a method with no rules
  keeps the original bytecode path.
- **Can a mock be removed without a restart?** Yes — `mock <class> <method> --clear` or `mock --clear-all`.
