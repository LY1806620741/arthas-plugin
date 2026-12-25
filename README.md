# arthas-plugin

[![Build & Integration Test](https://github.com/LY1806620741/arthas-plugin/actions/workflows/build-arthas-plugin.yml/badge.svg)](https://github.com/LY1806620741/arthas-plugin/actions/workflows/build-arthas-plugin.yml)
[![Release](https://img.shields.io/github/v/release/LY1806620741/arthas-plugin?display_name=tag&sort=semver)](https://github.com/LY1806620741/arthas-plugin/releases)
[![Java](https://img.shields.io/badge/Java-8%2B-blue.svg)](#requirements)
[![Arthas](https://img.shields.io/badge/Arthas-4.1.7-orange.svg)](#requirements)
[![Tests](https://img.shields.io/badge/tests-75%20unit%20%2B%2019%20integration%20%2B%2020%20py-brightgreen.svg)](#build-and-verify-are-two-steps)
[![中文](https://img.shields.io/badge/README-中文-red.svg)](README.zh-CN.md)

An enhancement pack for [Arthas](https://github.com/alibaba/arthas) 4.1.7: one `mock` command plus two defaults.
It exists to **put controlled fake data into a running JVM**, and to keep object views clean when JaCoCo is
instrumenting — no code change, no restart, no redeploy.

The deliverable is a single jar, `arthas-plugin-0.1.8.jar`. It does not replace Arthas: it **merges the patches and
the command into your existing `arthas-core.jar`** (the original is backed up as `arthas-core.jar.bak`; delete the
backup to roll back).

> **Scope: integration / test environments. Not recommended for production.** This is an injection-style enhancement —
> it modifies your own `arthas-core.jar` and weaves into business classes. On production, use the official Arthas and
> your existing change process; what this buys you is the ability to fabricate scenarios while debugging.

> 中文: [README.zh-CN.md](README.zh-CN.md) · Docs site: <https://ly1806620741.github.io/arthas-plugin/> · Runnable demos: [`demo/springboot-demo`](demo/springboot-demo) (MVC), [`demo/webflux-demo`](demo/webflux-demo) (WebFlux)

## Why this enhancement exists

Two problems kept showing up while debugging against a shared environment.

**1. JaCoCo fields drowned the useful output.** The environment runs a JaCoCo agent for coverage, and it adds a
`private static transient boolean[] $jacocoData` field to every instrumented class. Arthas prints static fields too,
so every `watch` / `tt` output ended with a few lines of `@boolean[][]` and the business fields I actually wanted were
pushed below them. That rendering is Arthas' own logic, and upstream deliberately keeps it that way — the object view is supposed to list
fields as they are, so agent-injected fields get no special case. Changing it means forking, which is why this project
carries a patch: a `volatile` switch on `GlobalOptions`, `ignore-jacoco-field` (default `true`), that skips `$jacoco*`
fields while rendering object views. Display only; coverage collection is untouched.

**2. I needed fault injection, but had nowhere to put ChaosBlade / JVM-Sandbox.** Integration testing keeps asking for
"make this downstream time out, return 500, or just throw", and for a way to exercise the upper layers while the
downstream is not ready yet. The proper tool is ChaosBlade or JVM-Sandbox, but on customer sites, inside containers, or
where only the app port is reachable, installing them is often impossible — and changing infrastructure just to verify
one branch is the wrong trade. Arthas is already inside the process and `watch` / `trace` can only observe, so the
missing piece was a way to change: `mock` makes a method return a fake value, throw a chosen exception, or take
different arguments at runtime — no restart, no code change, no redeploy.

One more constraint from the same environments: telnet is usually blocked and only the app's own port is reachable, so
`mock --serve` mounts the console there and scripts drive it over plain HTTP (MVC and WebFlux, optionally AES).

**Why an injection-style enhancement rather than a plugin.** The new Arthas architecture has no plugin mechanism for
third-party commands, so a new command like `mock` cannot be registered as a plugin. The only route is "patch + merge
the jar": patches are applied to `arthas-core.jar` at build time, and at runtime you simply run your own enhanced
Arthas. That ties it to one concrete 4.1.7 implementation — which is exactly why this is meant for integration and test
environments and **not for production**. The merge verifies the target is exactly 4.1.7, backs the original up to
`.bak`, and rolling back is deleting a file. Business classes only gain calls to two dependency-free classes in
`bootstrap` (`MockBridge` / `MockResult`), while OGNL evaluation and the rule table stay in Arthas' own loader:

```text
business class ──direct call──▶ MockBridge (bootstrap) ──reflection──▶ OgnlMockAdvice (Arthas loader)
```

So fat jars and Spring Boot apps never hit "two copies of Jackson" style `VerifyError`s, and the business class loader
never sees a single Arthas implementation class.

## What it adds

| Capability | Usage | Notes |
| --- | --- | --- |
| Fake a return value | `mock <class> <method> -b '#this.returnObj=...'` | body does not run |
| Replace the result only | `mock <class> <method> -a '#this.returnObj=...'` | body runs, side effects are real |
| Throw | `mock <class> <method> -e 'new java.lang.IllegalStateException("boom")'` | thrown on entry, body does not run |
| Build objects from JSON | `-j '{"@type":"...Dog","name":"lucky"}' -a '#this.returnObj=#json'` | converted by signature, generics and polymorphism included |
| Per-case routing | `--when '#traceId.startsWith("aaaa")'` | many rules per method, first match wins |
| traceId source | `--trace-id` / `--trace-id-key` | off by default, per rule; adapts to MDC / OpenTelemetry / SkyWalking |
| Rule management | `--list` / `--enable` / `--disable` / `--remove <id>` / `--clear-all` | every rule has a stable id |
| Console on the app port | `mock --serve --serve-route /arthas/**`, `mock --serve-off` | optional `--encrypt`; restored on exit, never silently overrides an existing mapping |
| ClassLoader binding | `-c <hash>` | when one class name is loaded by several loaders |
| JaCoCo view filter | `options ignore-jacoco-field false` | global switch, default true |

## Requirements

| Item | Version |
| --- | --- |
| JDK | 8+ (integration tests run on 11) |
| Arthas | exactly 4.1.7 (verified at merge time, otherwise refused) |
| Maven (build only) | 3.6+ |

## Quick start

```bash
# 1. Unpack the official arthas-bin.zip and enter the directory
unzip arthas-bin.zip -d arthas && cd arthas

# 2. Merge the enhancement pack
java -jar /path/to/arthas-plugin-0.1.8.jar
# 📥 已写入新类(覆盖/新增)
# ✅ 执行完成，Class已合并至原jar包

# 3. Start Arthas as usual and attach
./as.sh
```

Check the banner: a non-empty `plugin_version` means the merge worked.

```text
version        4.1.7
plugin_version 0.1.8
```

`mock` evaluates OGNL, so turn strict mode off once per session:

```text
options strict false
```

## mock: the common moves

```text
# Return a fake object (body does not run)
mock demo.DemoApplication\$OrderService load -b '#this.returnObj=new demo.DemoApplication$Order(0L,"MOCK-1",0.01)'

# Run the real logic, replace only the result (-a does not skip the body, so coverage is unaffected)
mock demo.DemoApplication\$OrderService load -a '#this.returnObj=null'

# Throw, to exercise fallback or retry paths
mock demo.DemoApplication\$OrderService load -e 'new java.lang.IllegalStateException("payment failed")'

# Build the object from JSON; use @type when the return type is an interface
mock demo.DemoApplication\$AnimalService load \
  -j '{"@type":"demo.DemoApplication$Dog","name":"lucky","breed":"corgi"}' -a '#this.returnObj=#json'
```

```bash
curl localhost:8080/animal
# {"name":"lucky","breed":"corgi"}      # was {"name":"real-dog","breed":"unknown"}
```

Rewrite an argument but keep running the real body with `#this.skip=false`. `#json` is converted to the parameter
type from the target method's signature, so the JSON carries `Order` fields:

```text
mock demo.DemoApplication\$OrderService save \
  -j '{"id":9,"no":"JSON-NO","amount":1.5}' -b '#this.params[0]=#json,#this.skip=false'
```

```bash
curl 'localhost:8080/order/save?id=1&no=X&amount=2.5'
# {"id":9,"no":"JSON-NO-saved","amount":1.5}    # argument swapped for the JSON Order, body still runs
```

Rules without `--when` on one method are mutually exclusive (a new catch-all replaces the previous
catch-all), so when trying them one by one, `mock ... --clear` or `mock --clear-all` first.

List what is installed — each rule shows its id, condition and state:

```text
mock --list
# Active mocks:
# 1 demo.DemoApplication$OrderService#load [enabled=true, when=<always>, before=null, after=#this.returnObj=..., json=null, exception=null, strict=false]
```

Options:

| Option | Effect | Body |
| --- | --- | --- |
| `-b, --beforeOgnl` | runs before the method; may change arguments or return directly | skipped unless `#this.skip=false` |
| `-a, --afterOgnl` | runs after the method; may replace the value or throw | runs |
| `-e, --exception` | throws; the expression must evaluate to `Throwable` | skipped |
| `-j, --json` | preloads JSON into `#json` / `#this.json` | depends on `-b` / `-a` |
| `-w, --when` | the rule only applies when this OGNL condition holds | depends on `-b` / `-a` |
| `-c, --classloader` | only for classes in this ClassLoader hash (same as `ognl -c`) | - |
| `--regex` | class and method names as regex (default is the `*` `?` wildcard) | - |
| `-v, --verbose` | print the decompiled enhanced bytecode | - |
| `--list` / `--clear` / `--clear-all` | list / clear one target / clear everything | - |
| `--enable` / `--disable` / `--remove <id>` | toggle or delete one rule by id | - |

When one class name is loaded by several ClassLoaders (fat jar, hot reload, plugin frameworks), pin it with `-c`;
a wrong hash lists the ones that do have it:

```text
sc -d demo.DemoApplication\$AnimalService
# classLoaderHash   2b71fc7e        # may differ on every start; use your own output

mock -c <hash> demo.DemoApplication\$AnimalService load -a '#this.returnObj=null'

mock -c deadbeef demo.DemoApplication\$AnimalService load -a '#this.returnObj=null'
# No class matched in classloader deadbeef: demo.DemoApplication$AnimalService.
# Loaders that do have it: {2b71fc7e (org.springframework.boot.loader.LaunchedURLClassLoader)=1}
```

## Per-case routing: `--when` and `#traceId`

Attach several rules to one method; they match in registration order and the first hit wins, so a rule without
`--when` is the fallback. `#traceId` is **not resolved by default** (zero cost) — opt in per rule with `--trace-id`:

```text
mock demo.DemoApplication\$OrderService load --trace-id --when '#traceId.startsWith("aaaa")' -a '#this.returnObj=new demo.DemoApplication$Order(0L,"VIP",0.01)'
mock demo.DemoApplication\$OrderService load --trace-id --when '#traceId.startsWith("bbbb")' -a '#this.returnObj=null'
mock demo.DemoApplication\$OrderService load -a '#this.returnObj=null'      # everything else
```

`--when` is just OGNL — arguments, caller, anything:

```text
mock demo.DemoApplication\$OrderService load --when '#this.params[0] == 42L' -e 'new java.lang.IllegalStateException("boom")'
```

Manage whole rules by id; a disabled rule stops participating in matching:

```text
mock --list
# 1 demo.DemoApplication$OrderService#load [enabled=true, when=#traceId.startsWith("aaaa"), ...]
mock --disable 1
mock --enable 1
mock --remove 1
```

## Console on the app port: `mock --serve`

When only the app port is reachable (container, bastion), mount the Arthas HTTP console there and drive it with plain
HTTP:

```text
mock --serve --serve-route /arthas/**
# Console route ready: /arthas/** -> 127.0.0.1:8563 (spring-mvc, plain). Scripts can POST {"action":"exec","command":"mock --list"} to /arthas/api

mock --serve --serve-route /diag/** --encrypt
# Console route ready: /diag/** -> 127.0.0.1:8563 (spring-mvc, AES/CBC/PKCS5Padding). ...

mock --serve-off
# Removed 1 console route(s).
```

- Works on Spring MVC and WebFlux; routes are restored when Arthas exits.
- A collision with an existing app mapping fails loudly instead of silently overriding it. `--serve-off` takes no
  path and removes them all.
- The encrypted route takes a secret (`--encrypt-secret`); the Python client already implements both channels.
- `tools/python-mock/` is exactly that client: it pushes commands over HTTP and asserts on the results — it is not a
  stub server.

## Mocking under JaCoCo

The `$jacocoData` filter is display-only. The real problem is class redefinition: JVMTI forbids adding or removing
fields/methods, while JaCoCo adds `$jacocoData` and `$jacocoInit`. So weaving starts from the bytes **currently in
effect** — one retransform captures the instrumented definition, hooks are added on top, and the field/method set
matches by construction:

```text
mock demo.DemoApplication\$OrderService load -a '#this.returnObj=new demo.DemoApplication$Order(7L,"MOCK-JACOCO",0.5)'
# Mock installed.

curl localhost:8080/order/7
# {"id":7,"no":"MOCK-JACOCO","amount":0.5}
```

Coverage keeps working: JaCoCo registers its transformer with `canRetransform=false`, so our redefinition never
re-runs it and neither the class id nor the probe indices change; the base bytes keep the probe writes, so they still
fire when the body runs. A real report from the same run:

```text
demo/DemoApplication$OrderService load  LINE covered=1 missed=0
```

To confirm instrumentation is still there, switch the filter off and `watch`:

```text
options ignore-jacoco-field false     # output now shows $jacocoData=@boolean[][
options ignore-jacoco-field true      # clean again
```

One command replays the whole chain (real agent, real attach, real mock, real coverage report):

```bash
python3 tools/python-mock/jacoco_field_demo.py --plugin-jar arthas-plugin/target/arthas-plugin-0.1.8.jar
```

> `-a` only post-processes the return value and the body still runs, so line coverage matches a real run. `-b`, a
> plain return-value mock, or `-e` skip the body and those lines show as not covered — mock semantics, not a
> reporting bug.

## Build and verify are two steps

Produce the artifact first, then verify that artifact. CI is cut the same way: `build` only packages and uploads the
jar plus its sha256, and every later job consumes the same artifact.

```bash
mvn -pl arthas-plugin clean package -DskipTests          # 1. artifact
mvn -pl arthas-plugin test                               # 2. unit tests (incl. docs consistency)
mvn -pl arthas-plugin verify                             # 3. artifact-level ITs (real attach)
python3 tools/python-mock/demo_client_drives_mock.py     # 4. HTTP end to end
python3 tools/python-mock/readme_cases_demo.py           # 5. run every sample in this README, for real
python3 tools/python-mock/jacoco_field_demo.py           # 6. JaCoCo coexistence + coverage report
```

| CI job | What it does | Input |
| --- | --- | --- |
| `build` | package, produce jar + sha256 | source |
| `unit-test` | 75 unit tests + `tools/docs/check_site.py` | source |
| `integration-test` | verify artifact sha256, run 19 ITs with a real attach | artifact |
| `python-mock` | 20 contract tests + mock e2e + README-samples e2e + JaCoCo e2e | artifact |
| `release` | create the release, upload assets (tag or manual only) | artifact |

## Troubleshooting

| Symptom | Cause | Fix |
| --- | --- | --- |
| Merge refuses the Arthas version | the pack only supports 4.1.7 | use the matching arthas-packaging |
| `mock requires options strict false` | OGNL is blocked by strict mode | `options strict false` first |
| `No class matched` or several classes match | wrong class name, or the name is loaded by several ClassLoaders | `sc -d` for name and `classLoaderHash`, add `-c` if needed |
| `class redefinition failed: attempted to change the schema` | the weave base does not match the live definition (pre-0.1.8, or another agent adding members during retransform) | upgrade to 0.1.8+; if it persists keep the conflicting agent out of that package |
| `No suitable ObjectReader` when building with `-j` | the `@type` class is missing or not instantiable | check the name (inner classes need `$`) |
| `--serve` reports a route conflict | the app already owns that path | pick another `--serve-route` |
| `watch` output is full of `$jacocoData` | `ignore-jacoco-field` was turned off | `options ignore-jacoco-field true` |
