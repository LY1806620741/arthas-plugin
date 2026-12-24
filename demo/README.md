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

> 注意 / Note: 0.1.3 及更早，用**可执行 fat jar** 跑这段示例时，attach 后首次用到 Jackson 会抛
> `VerifyError: Bad return type` —— 旧实现把整个 `arthas-core.jar`（内含未重定位的 Jackson）追加到系统 ClassLoader，
> fat jar 里 Jackson 就被两个加载器各加载一份。0.1.4 起改成 Spy 式桥接（只把 `bridge` 包两个类放上 bootstrap），
> 不再追加任何 Arthas 类，`@type` 嵌套用例在 fat jar 下实测 0 处链接错误；详见根目录 README 的"原理"一节。
> 若业务里确实存在多个 ClassLoader 加载同名类，用 `-c <classloader hash>` 锁目标加载器
> （hash 来自 `sc -d <class> | grep classLoaderHash`）。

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

## JaCoCo：覆盖率插桩下看对象、改返回值

JaCoCo 会给每个类加 `$jacocoData` 字段。想亲手验一遍（不依赖脚本）：

```bash
# 1. 拿 JaCoCo agent（只需要这一个 jar）
curl -sL -o jacocoagent.jar \
  https://repo1.maven.org/maven2/org/jacoco/org.jacoco.agent/0.8.14/org.jacoco.agent-0.8.14-runtime.jar

# 2. 带覆盖率跑演示应用
java -javaagent:jacocoagent.jar=destfile=/tmp/demo-jacoco.exec \
     -jar demo/springboot-demo/target/arthas-plugin-demo-0.0.1.jar --server.port=8080

# 3. attach 后把控制台接到应用端口（脚本用 HTTP 发命令）
#    mock --serve --serve-route /arthas/** --serve-target 127.0.0.1:8563
```

`watch` 同一个方法，默认看不到 `$jacocoData`：

```text
[arthas@1234]$ watch demo.DemoApplication$OrderService load -x 3 -n 1
@Order[
    id=@Long[7],
    no=@String[REAL-7],
    amount=@Double[99.0],
]
```

临时关掉过滤就能看到它（看完记得打开）：

```text
[arthas@1234]$ options ignore-jacoco-field false
@OrderService[
    $jacocoData=@boolean[][
        @Boolean[true],
        @Boolean[true],
    ],
]
[arthas@1234]$ options ignore-jacoco-field true
```

插桩过的类照样能 mock（早期版本会报 `attempted to change the schema (add/remove fields)`）：

```text
[arthas@1234]$ mock demo.DemoApplication\$OrderService load -a '#this.returnObj=new demo.DemoApplication$Order(#this.params[0], "JACOCO-7", 1.0)'
Mock installed. Rule #1 added (method now has 1 rule).
$ curl -s localhost:8080/order/7
{"id":7,"no":"JACOCO-7","amount":1.0}
```

上面每一步（含 `jacoco.exec` 是否真生成）都由下面这条命令自动跑一遍：

```bash
python3 tools/python-mock/jacoco_field_demo.py --plugin-jar arthas-plugin/target/arthas-plugin-0.1.6.jar
```

## Full chain without building anything by hand

```bash
python3 tools/python-mock/demo_client_drives_mock.py      # mock 全链路（含 --serve + HTTP 下发）
python3 tools/python-mock/jacoco_field_demo.py            # JaCoCo 插桩下看对象 + mock 照样生效
```

That script packages the plugin and this app if needed, unpacks Arthas into `.cache/`, starts the app, attaches, injects
`/arthas/**` and `/diag/**` with `mock --serve`, then drives `mock` through the Python HTTP client and
asserts per trace id before revoking the routes and stopping Arthas.

Client details: [`tools/python-mock/arthas_http_client.py`](../tools/python-mock/arthas_http_client.py) (protocol and API are documented in the root README).
