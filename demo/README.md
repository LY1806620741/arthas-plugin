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

`OrderService.save(Order)` takes an object argument, so the `-j`/`#json` argument-rewrite demos have something real
to patch — the endpoint echoes whatever `save` returns:

```bash
curl -s 'localhost:8080/order/save?id=1&no=X&amount=2.5'      # {"id":1,"no":"X-saved","amount":2.5}
```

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

## JaCoCo：覆盖率插桩下看对象

JaCoCo 会给每个类加 `$jacocoData` 字段，`watch` / `tt` 默认不显示它。想亲手验一遍（不依赖脚本）：

```bash
# 1. 拿 JaCoCo agent（只需要这一个 jar）
curl -sL -o jacocoagent.jar \
  https://repo1.maven.org/maven2/org/jacoco/org.jacoco.agent/0.8.14/org.jacoco.agent-0.8.14-runtime.jar

# 2. 带覆盖率跑演示应用
java -javaagent:jacocoagent.jar=destfile=/tmp/demo-jacoco.exec \
     -jar demo/springboot-demo/target/arthas-plugin-demo-0.0.1.jar --server.port=8080

# 3. 另开一个终端 attach，观察对象
curl -s localhost:8080/order/7                     # 先打一次，让方法真的执行
# [arthas@1234]$ watch demo.DemoApplication$OrderService load -x 3 -n 1
```

默认输出里没有 `$jacocoData`：

```text
@Order[
    id=@Long[7],
    no=@String[REAL-7],
    amount=@Double[99.0],
]
```

临时关掉过滤就能看到它（看完记得打开）：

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

上面的动作都由下面这条命令自动跑一遍（真挂 agent、真 attach、断言字段出现/消失、在插桩类上装 mock、最后出覆盖率报告）：

```bash
python3 tools/python-mock/jacoco_field_demo.py --plugin-jar arthas-plugin/target/arthas-plugin-0.1.8.jar
```

> 同一个 JVM 挂着 JaCoCo agent 时也能直接 `mock`：织入以"当前生效的字节"为基底，agent 注入的
> `$jacocoData` 与覆盖率探针都原样保留，重定义合法、覆盖率统计也不受影响。手验时可以照下面做：
>
> ```text
> [arthas@1234]$ mock demo.DemoApplication$OrderService load -a '#this.returnObj=new demo.DemoApplication$Order(7L,"MOCK-JACOCO",0.5)'
> Mock installed.
> [arthas@1234]$ # 再 curl 一次 /order/7
> {"id":7,"no":"MOCK-JACOCO","amount":0.5}
> ```
>
> `-a` 不短路方法体，所以 `jacoco.exec` 里这个方法仍然算已覆盖；想验证就 `mock --clear-all` 后停掉应用，
> 再用 `jacococli report <exec> --classfiles <解出的 BOOT-INF/classes> --xml r.xml` 看 `OrderService#load`。

## Full chain without building anything by hand

```bash
python3 tools/python-mock/demo_client_drives_mock.py      # mock 全链路（含 --serve + HTTP 下发）
python3 tools/python-mock/jacoco_field_demo.py            # JaCoCo 插桩下看对象 + mock 照样生效
```

That script packages the plugin and this app if needed, unpacks Arthas into `.cache/`, starts the app, attaches, injects
`/arthas/**` and `/diag/**` with `mock --serve`, then drives `mock` through the Python HTTP client and
asserts per trace id before revoking the routes and stopping Arthas.

Client details: [`tools/python-mock/arthas_http_client.py`](../tools/python-mock/arthas_http_client.py) (protocol and API are documented in the root README).
