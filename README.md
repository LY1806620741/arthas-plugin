# arthas-plugin

[![Build & Integration Test](https://github.com/LY1806620741/arthas-plugin/actions/workflows/build-arthas-plugin.yml/badge.svg)](https://github.com/LY1806620741/arthas-plugin/actions/workflows/build-arthas-plugin.yml)
[![Release](https://img.shields.io/github/v/release/LY1806620741/arthas-plugin?display_name=tag&sort=semver)](https://github.com/LY1806620741/arthas-plugin/releases)
[![Java](https://img.shields.io/badge/Java-8%2B-blue.svg)](#requirements)
[![Arthas](https://img.shields.io/badge/Arthas-4.1.7-orange.svg)](#requirements)
[![Tests](https://img.shields.io/badge/tests-75%20unit%20%2B%2019%20integration%20%2B%2020%20py-brightgreen.svg)](#build-and-verify-are-two-separate-steps)
[![中文](https://img.shields.io/badge/README-中文-red.svg)](README.zh-CN.md)

An **Arthas 4.1.7 enhancement pack** that adds pragmatic commands to [Arthas](https://github.com/alibaba/arthas):

- **`mock`** — change a running method's return value, throw an exception, or rewrite its arguments. No restart, no redeploy, no code change. Supports **per-case routing**: different callers (matched by a trace id or any OGNL condition) get different mock results from the same method. Expressions can use `#traceId` (**off by default** — one rule opts in with `--trace-id`, other rules pay nothing); the source is auto-detected from **SLF4J MDC**, **OpenTelemetry** or **SkyWalking**.
- **`mock --serve`** — expose the Arthas HTTP console through your **Spring MVC or WebFlux** app's own port, optionally AES-encrypted. Routes are listed and withdrawn at runtime, are restored when Arthas exits, and never silently override your own mappings.

The deliverable is a single jar, `arthas-plugin-0.1.8.jar`, which **patches the official `arthas-core.jar`**.

> 中文说明：[README.zh-CN.md](README.zh-CN.md) · **Docs site: <https://ly1806620741.github.io/arthas-plugin/>** · **Runnable demos: [`demo/springboot-demo`](demo/springboot-demo) (MVC) and [`demo/webflux-demo`](demo/webflux-demo) (reactive)**

## Contents

- [Requirements](#requirements)
- [Quick start](#quick-start)
- [mock: fake a method](#mock-fake-a-method)
- [Per-case routing: `--when` + `#traceId`](#per-case-routing-with---when-and-traceid-off-by-default-opt-in-per-rule)
- [Served console: `mock --serve`](#served-console-mock---serve-spring-mvc--webflux)
- [JaCoCo instrumentation: filter `$jacocoData`](#running-under-jacoco-the-object-view-hides-jacocodata)
- [Build and verify](#build-and-verify-are-two-separate-steps)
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
java -jar /path/to/arthas-plugin-0.1.8.jar

# 3. Attach as usual
./as.sh              # or: java -jar arthas-boot.jar
```

Check the banner — a non-empty `plugin_version` means the patch is live:

```text
version        4.1.7
plugin_version 0.1.8 (2026-12-24 14:05:11 +08:00)
```

`mock` evaluates OGNL, so turn strict mode off once per session:

```text
options strict false
```

### How it works: a Spy-style bridge

A mocked method only gains a call to `io.github.ly1806620741.arthas.bridge.MockBridge`. The plugin packs the `bridge` package (`MockBridge` + `MockResult`, two dependency-free classes, a few KB) into a tiny jar and appends it to the **bootstrap** classpath, so every classloader can see it. OGNL evaluation and the rule table stay in Arthas' own `ArthasClassloader`, invisible to the application:

```text
app class ──direct call──▶ MockBridge (bootstrap) ──reflection──▶ MockCommand.OgnlMockAdvice (Arthas loader)
```

That means no Arthas class is ever appended to the system classloader, so a fat jar / Spring Boot app can no longer end up with two copies of Jackson and throw `VerifyError`. `-b / -a / -e / -j / -w / -c` behave exactly as before.

### Pick a command by goal

| What you want | One command |
| --- | --- |
| Return fake data from a method without touching code | `mock com.demo.OrderService load -b '#this.returnObj=@{...}'` |
| One method, different results per case | `mock ... --trace-id --when '#traceId.startsWith("aaaa")' -b '...'` |
| Make a method throw, to verify fallback/retry | `mock com.demo.OrderService load -e 'new java.lang.IllegalStateException("boom")'` |
| Find out where the trace id actually lives (read-only) | `mock --trace-id` |
| Drop every mock | `mock --clear-all` |
| Expose the Arthas console on the app port | `mock --serve --serve-route /arthas/**` |
| Withdraw injected routes | `mock --serve-off` |
| Drive mocks from a Python script and assert over HTTP | `python3 tools/python-mock/demo_client_drives_mock.py` |

To see the whole chain first: `python3 tools/python-mock/demo_client_drives_mock.py` — it packages, unpacks Arthas,
starts the app, attaches, installs mocks over HTTP and asserts every step.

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
(short for `#this.json`). When the declared type is an interface or abstract class, add `@type` to say which implementation to build
(in the demo, `AnimalService#load()` declares `Animal`):

```text
mock demo.DemoApplication\$AnimalService load -j '{"@type":"demo.DemoApplication$Dog","name":"lucky","breed":"corgi"}' -a '#this.returnObj=#json'
```

```bash
curl localhost:8080/animal
# {"name":"lucky","breed":"corgi"}      without the mock: {"name":"real-dog","breed":"unknown"}
```

Put `@type` on the container **and** on each element to get two levels of polymorphism:

```text
mock demo.DemoApplication\$AnimalService loadAll \
  -j '{"@type":"demo.DemoApplication$AnimalResult","code":"MOCK","items":[{"@type":"demo.DemoApplication$Dog","name":"nested-dog","breed":"shiba"},{"@type":"demo.DemoApplication$Cat","name":"nested-cat","indoor":true}]}' \
  -a '#this.returnObj=#json'
```

```bash
curl localhost:8080/animal/list
# {"code":"MOCK","items":[{"name":"nested-dog","breed":"shiba"},{"name":"nested-cat","indoor":true}]}
```

A wrong `@type` is not rejected at install time (JSON is parsed **per call**), but the first request fails with a
readable error instead of silently degrading:

```text
mock demo.DemoApplication\$AnimalService load -j '{"@type":"demo.NoSuchDog","name":"x"}' -a '#this.returnObj=#json'
curl localhost:8080/animal
# fastjson2.JSONException: No suitable ObjectReader found for demo.NoSuchDog ...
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
| `-c, --classloader` | Only classes loaded by this classloader hash (same as `ognl -c` / `sc -c`) | - |

> Gotcha: `--regex` also applies to class names, so escape `$` in nested class names.

### One class name, several classloaders: `-c`

Spring Boot fat jars, plugin frameworks and hot-reload setups can load the same class name more than once.
Grab the hash of the loader that owns the class:

```text
sc -d demo.DemoApplication\$AnimalService | grep classLoaderHash
#  classLoaderHash   2b71fc7e
```

then pin the rule to that loader:

```text
mock -c 2b71fc7e demo.DemoApplication\$AnimalService loadAll -j '{"@type":"demo.DemoApplication$AnimalResult","code":"MOCK","items":[...]}' -a '#this.returnObj=#json'
```

A wrong hash (or a loader that does not have the class) tells you what is available:

```text
mock -c deadbeef demo.DemoApplication\$AnimalService load -a '#this.returnObj=null'
# No class matched in classloader deadbeef: demo.DemoApplication$AnimalService.
# Loaders that do have it: {2b71fc7e (org.springframework.boot.loader.LaunchedURLClassLoader)=1}
```

Without `-c` the rule matches by class name, and OGNL is evaluated against **the target class's own classloader**
(not the thread context loader), so `new com.foo.Bar(...)` and static references resolve to the same copy inside a
fat jar instead of failing with `ClassNotFoundException`.

## Per-case routing with `--when` and `#traceId` (off by default, opt in per rule)

One method can hold **several mock rules at once**. Each rule has a `--when` condition; the first matching rule wins,
and a rule without `--when` acts as the fallback.

### 1. Off by default: you pay nothing unless you ask

`#traceId` is an optional variable on a rule and it is **off by default**. A rule without `--trace-id`
never triggers a single MDC / OpenTelemetry / SkyWalking lookup — the same cost as not using the feature.

Ask the JVM where its trace ids live (a bare `mock --trace-id` with no class/method is just a probe:
it changes no state):

```text
mock --trace-id
```

```text
mdc key       : <auto>
MDC(slf4j)    : available, keys=[traceId]
OpenTelemetry : not found
SkyWalking    : not found
resolved      : 4bf92f3577b34da6a3ce929d0e0e4736  (source: mdc:traceId)
```

Resolution order: **MDC** (`traceId`, `trace_id`, `traceid`, `tid`, `trace-id`, `X-B3-TraceId`, `otelTraceId`, ...) →
**OpenTelemetry** (`Span.current().getSpanContext().getTraceId()`) → **SkyWalking** (`TraceContext.traceId()`). The
first non-blank value becomes `#traceId`; when nothing is available it is null, so rules that test it do not match and
the original logic runs.

Opt one rule in with a single flag:

```text
mock <class> <method> --trace-id --when '#traceId.startsWith("aaaa")' -a '...'   # only this rule resolves #traceId
mock <class> <method> --trace-id-key requestId --trace-id -a '...'              # custom MDC key
```

### 2. Manage a whole rule by id: disable, enable, remove

Every line of `mock --list` starts with `#N`, the rule id, and shows whether the rule is live:

```text
mock --list
# Active mocks:
# 1 com.demo.OrderService#getOrder[rule 1/2] [enabled=true, when=#traceId.startsWith("aaaa"), ..., traceId=on]
# 2 com.demo.OrderService#getOrder[rule 2/2] [enabled=true, when=#traceId.startsWith("bbbb"), ..., traceId=on]
```

With the id you can act on the whole rule without reinstalling anything:

```text
mock --disable 1     # stays listed as enabled=false, but stops matching
mock --enable 1      # matches again immediately
mock --remove 1      # the whole rule disappears
```

Each command touches only that rule and answers `Rule #1 disabled.` / `enabled.` / `removed.`;
an unknown id tells you to run `mock --list`.

### 3. Install several rules for the same method


```text
# trace id starting with "aaaa" -> canned VIP response
mock com.demo.OrderService getOrder --trace-id --when '#traceId.startsWith("aaaa")' -a '#this.returnObj=new com.demo.Order("VIP", 0.01)'

# trace id starting with "bbbb" -> empty result
mock com.demo.OrderService getOrder --trace-id --when '#traceId.startsWith("bbbb")' -a '#this.returnObj=new com.demo.Order("EMPTY", 0)'

# anything else -> fallback: body still runs, but the result is tagged with the trace id
mock com.demo.OrderService getOrder --trace-id -a '#this.returnObj=new com.demo.Order("trace=" + #traceId, 0)'
```

```text
mock --list
# Active mocks:
# 1 com.demo.OrderService#getOrder[rule 1/3] [enabled=true, when=#traceId.startsWith("aaaa"), ..., traceId=on]
# 2 com.demo.OrderService#getOrder[rule 2/3] [enabled=true, when=#traceId.startsWith("bbbb"), ..., traceId=on]
# 3 com.demo.OrderService#getOrder[rule 3/3] [enabled=true, when=<always>, ..., traceId=on]
```

Now one running JVM answers differently per request (any MDC/OTel/Agent propagation works, a header filter is enough):

```bash
curl -H 'X-Trace-Id: aaaa1111' localhost:8080/order/1   # -> Order("VIP")
curl -H 'X-Trace-Id: bbbb2222' localhost:8080/order/1   # -> Order("EMPTY")
curl localhost:8080/order/1                            # -> Order("trace=")
```

Rules can be written repeatedly: **the same `--when` replaces the earlier rule**, different conditions accumulate.
**Mocking again without `--when` resets the method** to a single fallback rule, keeping the "last mock wins" behaviour.

Re-installing never silently piles up duplicate rules: every install prints one line saying what happened.

```text
Rule #1 added (method now has 1 rule).
Rule #1 already exists (same --when, identical action, id kept) (method now has 1 rule).
Rule #1 replaced (same --when, action updated) (method now has 1 rule).
Rule #7 added (method now has 1 rule); cleared 2 previous rule(s) of this method, because no --when means catch-all.
```

| Case | What happens | Output |
| --- | --- | --- |
| Same condition, same action | nothing new, the id is kept | `already exists (... id kept)` |
| Same condition, different action | that rule is replaced, id unchanged | `replaced (... action updated)` |
| Only formatting differs (`startswith` vs `startsWith`, extra spaces, `#traceId` vs `#this.traceId`) | treated as the same rule | `replaced (same --when after normalization, ...)` |
| No `--when` (fallback) | clears the other rules of that method | `cleared N previous rule(s) ... catch-all` |

So running the same script twice is idempotent; if you want two effects at once, give them different `--when` values.

### 4. Any condition works, traceId is just the most common one
, trace is just the common one

```text
# route by argument value
mock com.demo.OrderService getOrder --when '#this.params[0] == 42L' -e 'new java.lang.IllegalStateException("boom")'

# route by caller class
mock com.demo.OrderService getOrder --when '#this.clazz.name.contains("Admin")' -a '#this.returnObj=null'

# route by trace id shape
mock com.demo.OrderService getOrder --trace-id --when '#traceId != null && #traceId.length() == 32' -a '#this.json={"id":1}'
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
mock com.demo.OrderService getOrder --trace-id --when '#traceId.startsWith("kkkk")' -b '#this.returnObj=new com.demo.Order("BEFORE-CASE", 0)'

# rewrite an argument for one caller group, then still run the real body
mock com.demo.UserService save --when '#this.params[0].name.startsWith("test-")' \
     -b '#this.params[0].name="arthas",#this.skip=false'
```

Expression aliases available in `--when` / `-b` / `-a`: `#traceId` (maps to `#this.traceId`, needs `--trace-id` on that rule),
`#json` (maps to `#this.json`), plus `startswith` / `endswith` as lenient spellings of `startsWith` / `endsWith`.
`#this` exposes `params`, `clazz`, `method`, `returnObj`, `throwExp`, `json`, `skip`, `traceId`.

### 5. `--json` as a config object: feed arguments into a calculation

A realistic case: during integration testing or load testing you want one endpoint to answer from a config
you can tweak, without touching code or restarting anything.

The demo method (`demo/springboot-demo`, `GET /order/{id}`):

```java
public Order load(long id) { return new Order(id, "REAL-" + id, 99.0); }
```

One command loads the config into OGNL and computes the result from that config plus the real arguments:

```text
mock demo.DemoApplication\$OrderService load \
  -j '{"profile":{"rate":0.75,"fee":12.5,"tag":"VIP"},"items":[{"qty":2,"price":30},{"qty":1,"price":40}]}' \
  -b '#total=0, #json.items.{ #total = #total + (#this.qty * #this.price) }, #this.returnObj=new demo.DemoApplication$Order(#this.params[0], #json.profile.tag+"-"+#this.params[0]+"-"+#total, #total * #json.profile.rate + #json.profile.fee)'
```

```bash
curl localhost:8080/order/7
# {"id":7,"no":"VIP-7-100","amount":87.5}      # without the mock: {"id":7,"no":"REAL-7","amount":99.0}
```

Piece by piece:

| Piece | Meaning |
| --- | --- |
| `-j '{...}'` | The JSON is preloaded as `#json` (alias `#this.json`); the whole config is available to the expression |
| `#json.items.{ ... }` | OGNL projection: evaluate per element and accumulate in `#total` → 2×30 + 1×40 = 100 |
| `#this.params[0]` | The real argument (here `7`), so config and arguments can be combined |
| `new demo.DemoApplication$Order(...)` | Build the replacement and assign it to `#this.returnObj`; a hit `-b` rule **skips the method body** |

Multiple cases work the same way — several rules on one method, routed by trace id, each with its own config:

```text
mock demo.DemoApplication\$OrderService load --trace-id --when '#traceId.startsWith("vip-")' \
  -j '{"profile":{"rate":0.75,"fee":12.5,"tag":"VIP"},"items":[{"qty":2,"price":30},{"qty":1,"price":40}]}' \
  -b '#total=0, #json.items.{ #total = #total + (#this.qty * #this.price) }, #this.returnObj=new demo.DemoApplication$Order(#this.params[0], #json.profile.tag+"-"+#this.params[0]+"-"+#total, #total * #json.profile.rate + #json.profile.fee)'

mock demo.DemoApplication\$OrderService load --trace-id --when '#traceId.startsWith("svip-")' \
  -j '{"profile":{"rate":0.5,"fee":0,"tag":"SVIP"},"items":[{"qty":10,"price":30}]}' \
  -b '#total=0, #json.items.{ #total = #total + (#this.qty * #this.price) }, #this.returnObj=new demo.DemoApplication$Order(#this.params[0], #json.profile.tag+"-"+#this.params[0]+"-"+#total, #total * #json.profile.rate + #json.profile.fee)'
```

```bash
curl -H 'X-Trace-Id: vip-1'  localhost:8080/order/7   # {"id":7,"no":"VIP-7-100","amount":87.5}
curl -H 'X-Trace-Id: svip-1' localhost:8080/order/7   # {"id":7,"no":"SVIP-7-300","amount":150.0}
curl localhost:8080/order/7                           # {"id":7,"no":"REAL-7","amount":99.0}  real logic
```

> Besides exposing the payload as `#json`, `-j` still tries to convert it to the declared parameter / return type
> (the "JSON as an argument template" use case). A scalar parameter such as `load(long)` can never accept a
> config object, so the plugin **keeps the raw JSON structure** for OGNL and the call keeps working.
> Conversion errors are only raised when the payload declares `@type` explicitly.

## Served console: `mock --serve` (Spring MVC + WebFlux)

`mock --serve` turns the **application's own port** into an Arthas HTTP console endpoint, so a test or dashboard can
drive mocks over plain HTTP: no telnet, no extra port to open, no firewall change. Both **Spring MVC** and
**WebFlux (reactive)** applications are supported; the detected stack is printed back to you.

```text
mock --serve
# Console route ready: /arthas/** -> 127.0.0.1:8563 (spring-mvc, plain). Scripts can POST {"action":"exec","command":"mock --list"} to /arthas/api

mock --serve --serve-route /debug/arthas/**
# Console route ready: /debug/arthas/** -> 127.0.0.1:8563 (spring-mvc, plain). ... to /debug/arthas/api

mock --serve --serve-route /diag/** --encrypt --encrypt-secret demo-key:0123456789abcdef
# Console route ready: /diag/** -> 127.0.0.1:8563 (spring-mvc, AES/CBC/PKCS5Padding). ...
```

```bash
curl -s http://127.0.0.1:8080/arthas/api \
  -H 'Content-Type: application/json' \
  -d '{"action":"exec","command":"version"}'
```

| Piece | Default | Meaning |
| --- | --- | --- |
| `--serve` | off | Inject the console route (the only switch that turns it on) |
| `--serve-route` | `/arthas/**` | Path prefix the application exposes |
| `--encrypt` + `--encrypt-secret key:iv` | off / `arthas:0123456789abcdef` | AES/CBC/PKCS5Padding + Base64 on request and response bodies |
| `--serve-target host:port` | auto-detected | Override the console address (proxy a different port / a sidecar) |
| `--serve-off` | — | Withdraw **all** routes; takes no path argument |

The target port needs no manual wiring: the plugin reads `getHttpPort()` from the running `ArthasBootstrap`, which is
why `mock --serve` "just knows" where the console lives. Attach without an HTTP port and it refuses up front instead of
injecting a route that can only return 502:

```text
mock --serve
# Arthas HTTP console is off in this JVM (attach with --http-port <port> first), so there is nothing to proxy. Nothing was injected.
```

### Route lifecycle

```text
mock --list
# No active mocks.
# Proxy routes:
#   /arthas/** -> 127.0.0.1:8563 (spring-mvc, plain)

mock --serve-off
# Removed 1 console route(s).
```

- **Idempotent**: serving the same route twice is a no-op (`Console route already served: ...`), so scripts can call it
  defensively.
- **Withdrawal is whole-JVM and verified**: `mock --serve-off` re-reads `getHandlerMethods()` (MVC) / the
  `DispatcherHandler` chain (WebFlux) and only reports `Removed` when the mapping is really gone. Requests to that path
  then fall back to your application (usually a 404). No path argument is accepted — one command, one state, nothing to
  mistype.
- **Restored when Arthas exits**: `stop` (and JVM shutdown) runs the same withdrawal through a patch on Arthas's own
  `StopCommand`, so a closed console never leaves a route pointing at a dead port.
- **Conflicts are refused before injection**: if your application already owns the prefix (or an endpoint under it),
  nothing is registered and you get an actionable message:

  ```text
  Route /sample/** conflicts with an existing Spring MVC mapping (/sample/list). Choose another --serve-route, or remove the application mapping first.
  ```

  Spring on its own would happily register a duplicate pattern and silently shadow your handler; this check is what
  prevents that. Pick `--serve-route` outside your API surface (`/arthas/**` by default) and both live together.
- **Partial failure is reported, not hidden**: with several Spring contexts in one JVM, the routes that can be injected
  are injected, and the conflict text is appended to the success line.


### Python client: install mocks over HTTP

Once `mock --serve` exposes the console on the application port, a test never needs telnet: `POST <prefix>/api` with
`{"action":"exec","command":"..."}`, check `state`, and read the console text out of `results[*].message` (the whole
`mock --list` table arrives as one message). `tools/python-mock/arthas_http_client.py` wraps that protocol:

```python
from arthas_http_client import ArthasHttpClient

client = ArthasHttpClient("http://127.0.0.1:8080/arthas")   # route opened by `mock --serve`
client.strict_off()
client.install_mock("demo.DemoApplication$OrderService", "load",
                    after="#this.returnObj=null",
                    when='#traceId.startsWith("null-")',
                    trace_id=True)                          # opt this one rule into #traceId
rules = client.list_rules()       # structured: id / target / enabled / when / trace_id
rule_id = rules[0]["id"]          # the #N at the start of each --list line
client.disable_rule(rule_id)      # the whole rule stops matching
client.enable_rule(rule_id)       # and matches again
client.remove_rule(rule_id)       # the whole rule disappears
print(client.list_mocks())        # raw rule lines
client.clear_all()                # drop the rules, behaviour is real again
```

The interesting part is that the Python side only ever speaks HTTP; the mock itself runs inside the JVM. The whole
chain — start app, attach, `mock --serve`, install rules, assert per trace id, `mock --serve-off`, assert 404 — is one
command:

```bash
python3 tools/python-mock/demo_client_drives_mock.py --plugin-jar arthas-plugin/target/arthas-plugin-0.1.8.jar
```

The encrypted route is the same client with key/iv:

```python
enc = ArthasHttpClient("http://127.0.0.1:8080/diag", key="demo-key", iv="0123456789abcdef")
enc.exec("mock --list")
```

## Running under JaCoCo: the object view hides `$jacocoData`

JaCoCo's `-javaagent` adds one field to every instrumented class:
`private static transient boolean[] $jacocoData`. `watch` / `tt` render objects through Arthas' ObjectView,
where that field is pure noise, so the patched `arthas-core` ships a switch — `options ignore-jacoco-field`,
**default `true`** — that skips every `$jacoco*` field.

Clean output by default (demo app really running under the JaCoCo agent):

```text
[arthas@1234]$ watch demo.DemoApplication$OrderService load -x 3 -n 1
@ArrayList[
    @Object[][
        @Long[7],
    ],
    @OrderService[
    ],
    @Order[
        id=@Long[7],
        no=@String[REAL-7],
        amount=@Double[99.0],
    ],
]
```

Need to see it (for example to confirm the coverage array is really collected)? Turn the filter off for a moment:

```text
[arthas@1234]$ options ignore-jacoco-field false
[arthas@1234]$ watch demo.DemoApplication$OrderService load -x 3 -n 1
    @OrderService[
        $jacocoData=@boolean[][
            @Boolean[true],
            @Boolean[true],
        ],
    ],
    @Order[
        id=@Long[7],
        no=@String[REAL-7],
        amount=@Double[99.0],
        $jacocoData=@boolean[][
            @Boolean[true],
            @Boolean[true],
            @Boolean[true],
            @Boolean[true],
        ],
    ],
[arthas@1234]$ options ignore-jacoco-field true
```

It is a global switch (a `volatile` field on `GlobalOptions`): set it once and it applies to every later
`watch` / `tt` in that JVM. It only changes how the object view is rendered, never coverage collection itself.

One command replays all of it (real JaCoCo agent, real attach, real mock install, real coverage report):

```bash
python3 tools/python-mock/jacoco_field_demo.py --plugin-jar arthas-plugin/target/arthas-plugin-0.1.8.jar
```

It ends with `ALL CHECKS PASSED`. The eight steps cover toggling `$jacocoData` on and off (itself the proof the
class really was instrumented), installing a mock **on the instrumented class** and seeing it take effect, and
finally running `jacococli` to assert `OrderService#load` is still counted as covered.

### Mocking under JaCoCo: they now coexist

Weaving starts from the bytes that are **currently in effect** — one retransform captures the agent-instrumented
definition, and the hooks are added on top of it. The field/method set therefore matches the live definition and
redefinition is accepted (before this change it failed with
`class redefinition failed: attempted to change the schema (add/remove fields)`):

```text
[arthas@1234]$ mock demo.DemoApplication$OrderService load -a '#this.returnObj=new demo.DemoApplication$Order(7L,"MOCK-JACOCO",0.5)'
Mock installed.
[arthas@1234]$ # call the endpoint again
{"id":7,"no":"MOCK-JACOCO","amount":0.5}
```

Coverage keeps working, for two reasons:

- JaCoCo registers its transformer with `canRetransform=false`, so our redefinition never re-runs it —
  **the class id and probe indices stay exactly as they were**;
- the base bytes keep the `$jacocoData` field and the probe writes, so probes still record while the body runs.

A real `jacococli report` from the same run (mock installed):

```text
demo/DemoApplication$OrderService load  LINE covered=1 missed=0
```

> `-a` and `-b` differ in what they do to coverage: `-a` only post-processes the return value, so the **original
> body still executes** and line coverage matches a real run. `-b '#this.returnObj=...'`, a plain return-value
> mock, or `-e` skip the body, so those lines show as not covered — that is mock semantics, not a reporting bug.
> Want fake data without losing coverage? Use `-a`.

## Build and verify are two separate steps

Locally and in CI the split is the same: verification always takes the built jar as input, never the source tree.

```bash
mvn -pl arthas-plugin clean package -DskipTests   # 1. build only: jar + sha256
mvn -pl arthas-plugin test                        # 2. unit tests: no artifact needed, can run in parallel
mvn -pl arthas-plugin verify                      # 3. artifact-level IT: real arthas-bin, real attach, real HTTP
```

Four CI jobs, with the artifact flowing one way only:

| Job | What it does | Input |
| --- | --- | --- |
| `build` | package only, uploads `arthas-plugin-*.jar` + `.sha256` | source |
| `unit-test` | 75 unit tests + docs consistency check | source |
| `integration-test` | downloads `build`'s artifact, merges it into arthas, real attach, real HTTP assertions | artifact |
| `python-mock` | same artifact, HTTP end-to-end (mock / serve / JaCoCo field filter) | artifact |

Current size: **72 unit tests + 19 integration tests + 20 Python contract tests + 2 python end-to-end scripts**, all green.

The site pages (`docs/index.html` / `docs/zh.html`) are hand-written — no template engine. Before a release, one
command turns "version / commands / anchors / bilingual sections" consistency into assertions:

```bash
python3 tools/docs/check_site.py     # also runs in the CI unit-test job
```

```bash
python3 tools/python-mock/test_arthas_http_client.py -v   # 20 contract tests for the HTTP client
python3 tools/python-mock/demo_client_drives_mock.py      # real attach: install mocks over HTTP, assert
python3 tools/python-mock/jacoco_field_demo.py            # real attach + JaCoCo agent: the $jacocoData filter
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
| `mock --serve` / `mock --list` / `mock --serve-off` (MVC) | ✓ | ✓ route removed, path falls back to 404 |
| `mock --serve` on a WebFlux app | - | ✓ real reactive forwarding, `(webflux, plain)` |
| `mock --serve` with the HTTP console off | ✓ | ✓ refuses up front, injects nothing |
| Route restored after `stop` | - | ✓ real attach: 200 while attached, 404 after exit |
| Proxy route conflicts with an app mapping | ✓ | ✓ clear error, app's handler untouched |
| `mock` + native `watch` / `trace` in one session | - | ✓ `watch` prints `@String[mocked]`, `trace` shows `OgnlMockAdvice` |
| `#traceId` / `#this.traceId` inside OGNL (only on `--trace-id` rules) | ✓ | ✓ trace id injected into the return value |
| Unmatched condition falls back to real logic | ✓ | ✓ `origin` returned when nothing matches |
| `mock --trace-id` probe / `#N` and `traceId=on` in `--list` | ✓ | ✓ real attach, prints detection and resolution |
| `--disable` / `--enable` / `--remove` by rule id | ✓ | ✓ real attach: disabled falls back to real logic, enabled matches again, removed disappears |
| strict mode rejection | ✓ | ✓ prompts `options strict false` |
| `mock --serve` (default / custom route) | ✓ | ✓ real forwarding |
| Same route served twice | ✓ | ✓ idempotent, still forwarding |
| `--encrypt` AES round-trip | ✓ | ✓ client decrypts the response |
| jar merge / version validation | ✓ | ✓ real `arthas-bin.zip` |
| Python HTTP client installs `mock` rules and asserts per trace id | - | - (real attach + real console: install / list / clear-all / revoke) |
| `mock --serve` (plain + `--encrypt`) -> python mock dispatch -> `--serve-off` withdraw | - | - (8-step e2e, real attach + real HTTP + real decryption) |

GitHub Actions runs three layers, and **the integration stage uses the built jar itself**:

1. `build`: `mvn clean package` (unit tests included) → uploads `arthas-plugin-*.jar` + sha256 as an artifact;
2. `integration-test`: downloads that artifact into `arthas-plugin/target/`, re-computes and compares the sha256,
   runs `test-compile` + `failsafe:integration-test`, then parses `failsafe-reports` and fails unless there are
   **≥ 14 test cases, 0 failures, 0 skipped**; reports are uploaded as an artifact;
3. `python-mock`: reuses that jar artifact, runs the 20 client contract tests plus the client end-to-end
   (real route injection, real per-trace-id case switching, real withdrawal);
4. `release` runs only when every job above succeeds.

## Troubleshooting

| Symptom | Cause | Fix |
| --- | --- | --- |
| `class redefinition failed: attempted to change the schema (add/remove fields)` | The weave base no longer matches the live definition, so the field/method set changed (pre-0.1.8 clean classpath bytes, or another agent adding members during retransform) | Upgrade to 0.1.8+ (the base is now the live bytes); if it persists, keep the conflicting agent out of that package (`includes` / `excludes`); for observation only use `options ignore-jacoco-field` (default true) |
| `NoClassDefFoundError: io/github/ly1806620741/arthas/bridge/MockBridge` | The bridge classes never reached bootstrap, so the application classloader cannot see them | Since 0.1.4 the plugin appends a tiny bridge-only jar to bootstrap automatically; check that Arthas may attach and that `unzip -l arthas-core.jar | grep bridge/` lists `MockBridge.class` |
| `VerifyError: Bad return type` / `IllegalAccessError ... loader 'app'` | Up to 0.1.3 a copy of `arthas-core.jar` (unrelocated Jackson included) was appended to the system classloader, so a fat jar ended up with two copies of Jackson | 0.1.4 switched to a Spy-style bridge: the application only sees two zero-dependency classes in `bridge`, no Arthas class is appended at all, so this cannot happen any more |
| `mock requires \`options strict false\` ...` | Arthas starts with strict mode on | Run `options strict false` |
| `No class matched: xxx` | Wrong class name, class not loaded, unescaped regex | Confirm with `sc xxx` |
| `No method matched: xxx` | Wrong method name, or `abstract` / `native` / constructor | Confirm with `sm com.demo.Foo bar` |
| `mock --exception expression must evaluate to java.lang.Throwable` | `-e` holds a plain value | Use `new java.lang.IllegalStateException("boom")` |
| `--list` shows rules but results do not change | Attached to a different PID, or rules were cleared | Check the PID, reinstall the rule |
| `--when` rules never fire | the rule is missing `--trace-id`, `#traceId` is null on that thread (no MDC/OTel/SkyWalking), or the rule was `--disable`d | `mock --trace-id` probe; check `enabled=` in `mock --list`; then `--trace-id-key tid` |
| Every request hits the same rule | A rule without `--when` was installed last | Reinstall only the conditional rules |
| `command not found: mock` | The patch jar was not applied to this `arthas-core.jar` | Re-run `java -jar arthas-plugin-*.jar` |

## FAQ

- **Does `mock` conflict with `watch` / `tt`?** No — it does its own ASM enhancement plus retransform, and does not
  take over the watch observer.
- **What happens on an Arthas upgrade?** `version.properties` pins `arthas.spec.version`; the merger validates the
  target `arthas-core.jar` `Specification-Version` and refuses a mismatched pack.
- **Can I run the patch jar twice?** Yes — the second run merges from `arthas-core.jar.bak`, never stacking patches.
- **What does routing cost when nothing matches?** One OGNL evaluation per conditional rule; a method with no rules
  keeps the original bytecode path.
- **Can a mock be removed without a restart?** Yes — `mock <class> <method> --clear` or `mock --clear-all`.
