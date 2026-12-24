# Demo

Minimal, self-contained examples that pair with the docs site.

## springboot-demo

A tiny Spring Boot 2.7 app used by the screenshots and walkthroughs on the GitHub Pages site.

```bash
mvn -f demo/springboot-demo/pom.xml spring-boot:run
curl -s localhost:8080/hello
curl -s localhost:8080/order/1 -H 'X-Trace-Id: aaaa-1'
```

`OrderService.load(long)` is the method used in the `mock` demos:

- `-b '#this.returnObj=new demo.DemoApplication$Order(1L,"MOCK-1",0.01)'` → body skipped, fake order returned
- `-a '#this.returnObj=null'` → real logic runs, return value replaced
- `--trace-id --when '#traceId.startsWith("aaaa")'` → routing by the trace id put into MDC by `OrderController`
  (`#traceId` is off by default; only rules with `--trace-id` resolve it)

`X-Trace-Id` is copied into SLF4J MDC under the key `traceId`, which is exactly what `mock`'s `#traceId` variable reads (when the rule opts in with `--trace-id`).

## webflux-demo

The same idea on the reactive stack (Spring Boot 2.7 + `spring-boot-starter-webflux`, pure Netty — no servlet container).
It exists because `mock --serve` has a separate WebFlux implementation, and the integration test needs a real reactive app.

```bash
mvn -f demo/webflux-demo/pom.xml spring-boot:run
curl -s localhost:8080/wf/hello
```

Endpoints: `/wf/hello`, `/wf/greet?name=x` (calls the mockable `GreetingService#greet(String)`).

```text
[arthas@1234]$ mock --serve
# Console route ready: /arthas/** -> 127.0.0.1:8563 (webflux, plain). ... to /arthas/api
[arthas@1234]$ mock demo.GreetingService greet -b '#this.returnObj="MOCKED-Reactive"'
[arthas@1234]$ mock --serve-off
# Removed 1 console route(s).
```

## Full chain without building anything by hand

```bash
python3 tools/python-mock/demo_client_drives_mock.py
```

That script packages the plugin and this app if needed, unpacks Arthas into `.cache/`, starts the app, attaches, injects
`/arthas/**` and `/diag/**` with `mock --serve`, then drives `mock` through the Python HTTP client and
asserts per trace id before revoking the routes and stopping Arthas.

Client details: [`tools/python-mock/README.md`](../tools/python-mock/README.md).
