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

`AnimalService` covers the polymorphism (`@type`) demos — `load()` declares `Animal`, `loadAll()` declares
`AnimalResult` holding a `List<Animal>`, with `Dog` / `Cat` implementations:

```bash
curl -s localhost:8080/animal          # {"name":"real-dog","breed":"unknown"}
curl -s localhost:8080/animal/list     # {"code":"REAL","items":[{"name":"real-dog","breed":"unknown"}]}
```

```text
mock demo.DemoApplication\$AnimalService load -j '{"@type":"demo.DemoApplication$Dog","name":"lucky","breed":"corgi"}' -a '#this.returnObj=#json'
mock demo.DemoApplication\$AnimalService loadAll -j '{"@type":"demo.DemoApplication$AnimalResult","code":"MOCK","items":[{"@type":"demo.DemoApplication$Dog","name":"nested-dog","breed":"shiba"},{"@type":"demo.DemoApplication$Cat","name":"nested-cat","indoor":true}]}' -a '#this.returnObj=#json'
```

> 注意 / Note: 用**可执行 fat jar**（`java -jar target/arthas-plugin-demo-0.0.1.jar`）跑时，attach 之后才首次加载的
> Jackson 类（例如首次序列化"元素类型不同"的列表时用到的 `PropertySerializerMap$Double`）可能抛
> `VerifyError: Bad return type`，这是 Arthas agent + 嵌套 jar 加载器的已知组合问题，与 `mock` 无关。
> 用 exploded classpath 启动可规避：
>
> ```bash
> mvn -f demo/springboot-demo/pom.xml dependency:build-classpath -Dmdep.outputFile=/tmp/demo-cp.txt
> java -cp "demo/springboot-demo/target/classes:$(cat /tmp/demo-cp.txt)" demo.DemoApplication
> ```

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
