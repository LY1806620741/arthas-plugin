# arthas-plugin

[![构建与集成测试](https://github.com/LY1806620741/arthas-plugin/actions/workflows/build-arthas-plugin.yml/badge.svg)](https://github.com/LY1806620741/arthas-plugin/actions/workflows/build-arthas-plugin.yml)
[![Release](https://img.shields.io/github/v/release/LY1806620741/arthas-plugin?display_name=tag&sort=semver)](https://github.com/LY1806620741/arthas-plugin/releases)
[![Java](https://img.shields.io/badge/Java-8%2B-blue.svg)](#环境要求)
[![Arthas](https://img.shields.io/badge/Arthas-4.1.7-orange.svg)](#环境要求)
[![测试](https://img.shields.io/badge/tests-75%20%E5%8D%95%E6%B5%8B%20%2B%2019%20%E9%9B%86%E6%88%90%20%2B%2020%20py-brightgreen.svg)](#构建与验证分开先出制品再验证制品)
[![English](https://img.shields.io/badge/README-English-blue.svg)](README.md)

给 [Arthas](https://github.com/alibaba/arthas) 加几个"开箱即用"命令的 **Arthas 4.1.7 增强包**：

- **`mock`**：运行时改方法返回值 / 抛异常 / 改入参，**不重启、不改代码、不发版**。支持**按 case 分流**：同一个方法，不同调用方（按 traceId 或任意 OGNL 条件匹配）拿到不同的 mock 结果。表达式里可用 `#traceId`（**默认关闭**，某条规则加 `--trace-id` 才解析，不影响其它规则性能），来源自动适配 **SLF4J MDC**、**OpenTelemetry**、**SkyWalking**。
- **`mock --serve`**：把 Arthas 的 HTTP 控制台通过 **Spring MVC 或 WebFlux** 应用自己的端口暴露出来，可选 AES 加密；路由可运行时列出 / 撤销，Arthas 退出时自动复原，且不会静默覆盖应用自己的映射。

交付物只有一个 jar：`arthas-plugin-0.1.8.jar`，作用是**增强官方 `arthas-core.jar`**。

> English version: [README.md](README.md) · **文档站：<https://ly1806620741.github.io/arthas-plugin/zh.html>** · **可运行的演示工程：[`demo/springboot-demo`](demo/springboot-demo)（MVC）、[`demo/webflux-demo`](demo/webflux-demo)（响应式）**

## 目录

- [环境要求](#环境要求)
- [30 秒上手](#30-秒上手)
- [mock：给方法造假数据](#mock给方法造假数据)
- [按 case 分流：`--when` + `#traceId`](#按-case-分流when--traceid默认关闭按条开启)
- [把控制台暴露到应用端口：`mock --serve`](#把控制台暴露到应用端口mock---servespring-mvc--webflux)
- [JaCoCo 插桩：对象视图过滤 `$jacocoData`](#jacoco-覆盖率插桩对象视图默认不显示-jacocodata)
- [构建与验证分开](#构建与验证分开先出制品再验证制品)
- [排错表](#排错表)
- [常见问题](#常见问题)

## 环境要求

| 项 | 版本 |
| --- | --- |
| JDK | 8+（集成测试跑在 11 上） |
| Arthas | 必须是 4.1.7（合并前会校验，不匹配直接拒绝） |
| Maven（仅构建需要） | 3.6+ |

## 30 秒上手

```bash
# 1. 准备一份官方 arthas-bin.zip，解压后进入目录
unzip arthas-bin.zip -d arthas && cd arthas

# 2. 执行增强包（替换 arthas-core.jar，原文件备份为 arthas-core.jar.bak）
java -jar /path/to/arthas-plugin-0.1.8.jar

# 3. 照常启动 Arthas，attach 到你的应用
./as.sh          # 或 java -jar arthas-boot.jar
```

连上之后先看一眼 banner，`plugin_version` 有值就说明增强成功：

```text
version        4.1.7
plugin_version 0.1.8 (2026-12-24 14:05:11 +08:00)
```

`mock` 走 OGNL 求值，先关掉 strict（每个会话关一次即可）：

```text
options strict false
```

### 原理：Spy 式桥接，业务侧看不到 Arthas

增强后的方法只多出对 `io.github.ly1806620741.arthas.bridge.MockBridge` 的调用。插件把 `bridge` 包（`MockBridge` + `MockResult`，两个零依赖类，几 KB）单独打成一个小 jar 追加到 **bootstrap** classpath，所以任何类加载器都能看见它；OGNL 求值、规则表等实现类仍留在 Arthas 自己的 `ArthasClassloader` 里，应用的类加载器一个都看不到：

```text
应用类 ──直接调用──▶ MockBridge (bootstrap) ──反射──▶ MockCommand.OgnlMockAdvice (Arthas 加载器)
```

好处很直接：不再往系统 ClassLoader 追加任何 Arthas 类，fat jar / Spring Boot 应用不会出现"两份 Jackson"导致的 `VerifyError`；`-b / -a / -e / -j / -w / -c` 的行为完全不变。

### 只想快点用：按目标选命令

| 你想做的事 | 一条命令 |
| --- | --- |
| 不改代码就让某个方法返回假数据 | `mock com.demo.OrderService load -b '#this.returnObj=@{...}'` |
| 同一个方法，不同 case 返回不同结果 | `mock ... --trace-id --when '#traceId.startsWith("aaaa")' -b '...'` |
| 让某个方法抛异常，验证降级/重试 | `mock com.demo.OrderService load -e 'new java.lang.IllegalStateException("boom")'` |
| 看清 traceId 到底藏在哪（只读探测） | `mock --trace-id` |
| 撤销全部 mock | `mock --clear-all` |
| 把 Arthas 控制台从应用端口暴露出去 | `mock --serve --serve-route /arthas/**` |
| 撤销注入的路由 | `mock --serve-off` |
| 用 Python 脚本下发 mock 并回归 | `python3 tools/python-mock/demo_client_drives_mock.py` |

想先看真实链路：`python3 tools/python-mock/demo_client_drives_mock.py`（自己打包、解压 Arthas、起应用、attach、
通过 HTTP 下发 mock 并逐步断言）。

## mock：给方法造假数据

假设线上代码是这样：

```java
public class OrderService {
    public Order getOrder(long id) {
        return orderMapper.selectById(id);   // 想绕开这一步
    }
}
```

### 直接返回假对象，方法体不执行

```text
mock com.demo.OrderService getOrder -b '#this.returnObj=new com.demo.Order("MOCK-1", 0.01)'
```

`-b` 是"方法执行前"，`#this.skip` 默认 `true`，所以真实方法体完全不会跑。

### 真实逻辑照跑，只替换结果

```text
mock com.demo.OrderService getOrder -a '#this.returnObj=null'
```

`-a` 是"方法执行后"，方法体正常执行（副作用、耗时都真实），退出前把返回值换掉。

### 模拟下游失败，验证降级 / 重试

```text
mock com.demo.PayService pay -e 'new java.lang.IllegalStateException("支付失败")'
```

`-e` 的表达式结果必须是 `Throwable`，异常在方法入口抛出，方法体不执行。
如果要"真实逻辑跑完再抛"：

```text
mock com.demo.PayService pay -a '#this.throwExp=new java.lang.IllegalStateException("支付失败")'
```

### 用 JSON 造对象，不用手写构造器

```text
mock com.demo.OrderService getOrder -j '{"id":100,"no":"MOCK-100","amount":0.01}' -a '#this.returnObj=#json'
```

`-j` 会把 JSON 预解析成**方法返回值 / 入参的真实类型**（泛型也按签名转换），绑到 `#json`（即 `#this.json`）。
返回类型是接口 / 抽象类时，用 `@type` 指定真正要造的实现类（demo 里的 `AnimalService#load()` 声明返回 `Animal`）：

```text
mock demo.DemoApplication\$AnimalService load -j '{"@type":"demo.DemoApplication$Dog","name":"lucky","breed":"corgi"}' -a '#this.returnObj=#json'
```

```bash
curl localhost:8080/animal
# {"name":"lucky","breed":"corgi"}      原文 {"name":"real-dog","breed":"unknown"}
```

外层容器和内层元素**各写一次** `@type`，两层多态都生效：

```text
mock demo.DemoApplication\$AnimalService loadAll \
  -j '{"@type":"demo.DemoApplication$AnimalResult","code":"MOCK","items":[{"@type":"demo.DemoApplication$Dog","name":"nested-dog","breed":"shiba"},{"@type":"demo.DemoApplication$Cat","name":"nested-cat","indoor":true}]}' \
  -a '#this.returnObj=#json'
```

```bash
curl localhost:8080/animal/list
# {"code":"MOCK","items":[{"name":"nested-dog","breed":"shiba"},{"name":"nested-cat","indoor":true}]}
```

`@type` 写错不会在装规则时就报（JSON 是**调用时**解析的），第一次请求会拿到一条能看懂的错误：

```text
mock demo.DemoApplication\$AnimalService load -j '{"@type":"demo.NoSuchDog","name":"x"}' -a '#this.returnObj=#json'
curl localhost:8080/animal
# fastjson2.JSONException: No suitable ObjectReader found for demo.NoSuchDog ...
```

> 这也是上面那条回退规则的边界：payload 里写了 `@type` 就是**显式声明类型**，转不过去照旧报错，不会悄悄退化成原始结构。

### 改入参，但让方法继续执行

```text
mock com.demo.UserService save -j '{"name":"arthas"}' -b '#this.params[0]=#json,#this.skip=false'
```

`#this.skip=false` 是关键：改了参数之后继续走真实逻辑。

### 查看和清理

```text
mock --list
# Active mocks:
# com.demo.OrderService#getOrder [before=null, after=#this.returnObj=null, json=null, exception=null, strict=false]

mock com.demo.OrderService getOrder --clear
mock --clear-all
```

### 选项一览

| 选项 | 作用 | 方法体 |
| --- | --- | --- |
| `-b, --beforeOgnl` | 执行前跑 OGNL，可改入参或直接返回 | 默认不执行（`#this.skip=false` 才继续） |
| `-a, --afterOgnl` | 执行后跑 OGNL，可换返回值或抛异常 | 执行 |
| `-e, --exception` | 抛异常，表达式结果必须是 `Throwable` | 不执行 |
| `-j, --json` | 预载 JSON 到 `#json` / `#this.json` | 取决于 `-b` / `-a` |
| `-w, --when` | 只有 OGNL 条件成立时这条规则才生效 | 取决于 `-b` / `-a` |
| `--list` | 列出当前生效的 mock | - |
| `--clear` | 清除指定"类 + 方法"的 mock | - |
| `--clear-all` | 清除全部 mock | - |
| `--regex` | 类名、方法名按正则匹配（默认通配符 `*` `?`） | - |
| `-v, --verbose` | 打印增强后的字节码反编译结果 | - |
| `-c, --classloader` | 只对这个 ClassLoader hash 里的类生效（同 `ognl -c` / `sc -c`） | - |

> 小坑：`--regex` 同时作用于类名，内部类名里的 `$` 需要转义。

### 同一个类名被多个 ClassLoader 加载：`-c`

Spring Boot fat jar、插件化框架、热部署场景里，同一个类名可能被多个 ClassLoader 各加载一份。先拿到目标类所在加载器的 hash：

```text
sc -d demo.DemoApplication\$AnimalService | grep classLoaderHash
#  classLoaderHash   2b71fc7e
```

再把这个 hash 传给 `mock`，规则只装在那一份类上：

```text
mock -c 2b71fc7e demo.DemoApplication\$AnimalService loadAll -j '{"@type":"demo.DemoApplication$AnimalResult","code":"MOCK","items":[...]}' -a '#this.returnObj=#json'
```

hash 写错、或那个加载器里没有这个类时会直接告诉你有哪些可用：

```text
mock -c deadbeef demo.DemoApplication\$AnimalService load -a '#this.returnObj=null'
# No class matched in classloader deadbeef: demo.DemoApplication$AnimalService.
# Loaders that do have it: {2b71fc7e (org.springframework.boot.loader.LaunchedURLClassLoader)=1}
```

不写 `-c` 时按类名匹配，OGNL 求值绑定**目标类自己的 ClassLoader**（不是线程上下文加载器），
所以 `new com.foo.Bar(...)`、静态引用在 fat jar 里也能解析到同一份类，不会出现 `ClassNotFoundException`。

## 按 case 分流：`--when` + `#traceId`（默认关闭，按条开启）

同一个方法可以同时挂**多条 mock 规则**。每条规则带一个 `--when` 条件，**按注册顺序匹配，第一个命中的生效**；
不带 `--when` 的规则相当于兜底。

### 一、默认关闭：不开启就完全不花性能

`#traceId` 只是规则上的一个可选变量，**默认关闭**。没写 `--trace-id` 的规则，
插件连一次 MDC / OpenTelemetry / SkyWalking 查找都不会做，和不用这个功能完全一样。

先看看这个 JVM 里 traceId 到底在哪（只读探测：不带 class/method 的 `mock --trace-id` 就是探测，不改任何状态）：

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

取值顺序：**MDC**（依次尝试 `traceId`、`trace_id`、`traceid`、`tid`、`trace-id`、`X-B3-TraceId`、`otelTraceId` …）→
**OpenTelemetry**（`Span.current().getSpanContext().getTraceId()`）→ **SkyWalking**（`TraceContext.traceId()`）。
第一个非空值就是 `#traceId`；都没有时它是 null，带 `#traceId` 的 `--when` 自然不命中，逻辑按原样执行。

装规则时加一个开关就行：

```text
mock <class> <method> --trace-id --when '#traceId.startsWith("aaaa")' -a '...'   # 只有这条规则解析 #traceId
mock <class> <method> --trace-id-key requestId --trace-id -a '...'              # traceId 存在自定义 MDC key 下
```

### 二、按 id 管理整条规则：关、开、删

`mock --list` 每行开头的 `#N` 就是规则 id，后面能看到它是否生效：

```text
mock --list
# Active mocks:
# 1 com.demo.OrderService#getOrder[rule 1/2] [enabled=true, when=#traceId.startsWith("aaaa"), ..., traceId=on]
# 2 com.demo.OrderService#getOrder[rule 2/2] [enabled=true, when=#traceId.startsWith("bbbb"), ..., traceId=on]
```

拿到 id 之后不用重装，直接对整条规则操作：

```text
mock --disable 1     # 关闭：规则还在列表里（enabled=false），但不再命中
mock --enable 1      # 打开：立刻恢复命中
mock --remove 1      # 删除：整条规则消失
```

三条命令都只影响这一条规则，其它规则照常；返回 `Rule #1 disabled.` / `enabled.` / `removed.`，id 不存在时提示去 `mock --list` 看 id。

### 三、给同一个方法写多条规则


```text
# traceId 以 aaaa 开头 -> 固定的 VIP 返回
mock com.demo.OrderService getOrder --trace-id --when '#traceId.startsWith("aaaa")' -a '#this.returnObj=new com.demo.Order("VIP", 0.01)'

# traceId 以 bbbb 开头 -> 空数据
mock com.demo.OrderService getOrder --trace-id --when '#traceId.startsWith("bbbb")' -a '#this.returnObj=new com.demo.Order("EMPTY", 0)'

# 其余情况 -> 兜底：真实逻辑照跑，但把 traceId 塞进返回值
mock com.demo.OrderService getOrder --trace-id -a '#this.returnObj=new com.demo.Order("trace=" + #traceId, 0)'
```

```text
mock --list
# Active mocks:
# 1 com.demo.OrderService#getOrder[rule 1/3] [enabled=true, when=#traceId.startsWith("aaaa"), ..., traceId=on]
# 2 com.demo.OrderService#getOrder[rule 2/3] [enabled=true, when=#traceId.startsWith("bbbb"), ..., traceId=on]
# 3 com.demo.OrderService#getOrder[rule 3/3] [enabled=true, when=<always>, ..., traceId=on]
```

这样，一个运行中的 JVM 就能对不同请求返回不同结果（任何能把 traceId 放进 MDC 的链路透传方式都可以，
最简单的就是一个 Header 过滤器）：

```bash
curl -H 'X-Trace-Id: aaaa1111' localhost:8080/order/1   # -> Order("VIP")
curl -H 'X-Trace-Id: bbbb2222' localhost:8080/order/1   # -> Order("EMPTY")
curl localhost:8080/order/1                            # -> Order("trace=")
```

规则可以多次写入：**同一条 `--when` 再写一次是替换**，不同条件则累积。**不带 `--when` 重新 mock 会重置该方法**，
只保留一条默认规则 —— 这样保持了"最后一次 mock 覆盖之前"的老语义。

重复写入不会悄悄堆规则，每次安装都会回一行结果，四种情况一眼能分开：

```text
Rule #1 added (method now has 1 rule).
Rule #1 already exists (same --when, identical action, id kept) (method now has 1 rule).
Rule #1 replaced (same --when, action updated) (method now has 1 rule).
Rule #7 added (method now has 1 rule); cleared 2 previous rule(s) of this method, because no --when means catch-all.
```

判定规则：

| 情况 | 行为 | 回显 |
| --- | --- | --- |
| 条件与动作都一样 | 不新增，沿用原 id（脚本重跑安全） | `already exists (... id kept)` |
| 条件一样、动作不同 | 替换这条，id 不变 | `replaced (... action updated)` |
| 只差写法（多空格、`startswith`/`startsWith`、`#traceId`/`#this.traceId`） | 归一化后视为同一条 | `replaced (same --when after normalization, ...)` |
| 不带 `--when` 的兜底规则 | 清掉该方法的其它规则 | `cleared N previous rule(s) ... catch-all` |

所以"同一个脚本跑两遍"是幂等的；想同时存在两个效果，就给它们不同的 `--when`。想看当前到底有几条，
`mock --list` 每行都带 id，`mock --remove <id>` 可以逐条删。

### 四、任何条件都行，traceId 只是最常用的一种


```text
# 按入参分流
mock com.demo.OrderService getOrder --when '#this.params[0] == 42L' -e 'new java.lang.IllegalStateException("boom")'

# 按调用方类名分流
mock com.demo.OrderService getOrder --when '#this.clazz.name.contains("Admin")' -a '#this.returnObj=null'

# 按 traceId 形态分流
mock com.demo.OrderService getOrder --trace-id --when '#traceId != null && #traceId.length() == 32' -a '#this.json={"id":1}'
```

`--when` 是**整条规则的门禁**，所以和任何选项都能组合：

| 组合 | 条件命中时 | 条件不命中时 |
| --- | --- | --- |
| `--when` + `-b` | 执行前表达式；除非 `#this.skip=false`，否则跳过方法体 | 方法体原样执行 |
| `--when` + `-a` | 方法体执行，之后改返回值 | 方法体原样执行 |
| `--when` + `-e` | 入口抛异常，方法体不执行 | 方法体原样执行 |
| `--when` + `-j` | 只有命中的规则才解析 JSON | 不产生 JSON 解析开销 |

```text
# 只有 traceId 以 kkkk 开头的请求才命中这条覆盖
mock com.demo.OrderService getOrder --trace-id --when '#traceId.startsWith("kkkk")' -b '#this.returnObj=new com.demo.Order("BEFORE-CASE", 0)'

# 只对某一批调用方改入参，改完继续执行真实方法体
mock com.demo.UserService save --when '#this.params[0].name.startsWith("test-")' \
     -b '#this.params[0].name="arthas",#this.skip=false'
```

`--when` / `-b` / `-a` 里可用的别名：`#traceId`（指向 `#this.traceId`，需要这条规则带 `--trace-id`）、`#json`（指向 `#this.json`），
另外 `startswith` / `endswith` 是 `startsWith` / `endsWith` 的宽松写法。
`#this` 上可用：`params`、`clazz`、`method`、`returnObj`、`throwExp`、`json`、`skip`、`traceId`。

### 五、用 `--json` 当"配置对象"：入参参与计算，再拼出返回值

真实场景：联调 / 压测想让同一个接口按一份配置返回不同结果，不想改代码也不想重启。

demo 里的方法（`demo/springboot-demo`，`GET /order/{id}`）：

```java
public Order load(long id) { return new Order(id, "REAL-" + id, 99.0); }
```

一条命令把配置塞进 OGNL，用配置和方法入参一起算出返回值：

```text
mock demo.DemoApplication\$OrderService load \
  -j '{"profile":{"rate":0.75,"fee":12.5,"tag":"VIP"},"items":[{"qty":2,"price":30},{"qty":1,"price":40}]}' \
  -b '#total=0, #json.items.{ #total = #total + (#this.qty * #this.price) }, #this.returnObj=new demo.DemoApplication$Order(#this.params[0], #json.profile.tag+"-"+#this.params[0]+"-"+#total, #total * #json.profile.rate + #json.profile.fee)'
```

```bash
curl localhost:8080/order/7
# {"id":7,"no":"VIP-7-100","amount":87.5}      # 原文是 {"id":7,"no":"REAL-7","amount":99.0}
```

拆开看：

| 片段 | 含义 |
| --- | --- |
| `-j '{...}'` | JSON 预载成 `#json`（= `#this.json`），整份配置随手可用 |
| `#json.items.{ ... }` | OGNL 投影：对每个元素求值，`#total` 累加 → 2×30 + 1×40 = 100 |
| `#this.params[0]` | 方法真实入参（这里是 `7`），可以和配置一起参与计算 |
| `new demo.DemoApplication$Order(...)` | 组装新对象赋给 `#this.returnObj`；`-b` 命中后**方法体不再执行** |

多 case 同理：同一个方法挂几条规则，靠 traceId 分流，各用各的配置：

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
curl localhost:8080/order/7                           # {"id":7,"no":"REAL-7","amount":99.0}  真实逻辑
```

> `-j` 除了当 `#json`，默认还会尝试按入参 / 返回值声明类型转换（"JSON 当入参模板"的用法）。
> `load(long)` 这种标量入参当然转不过去，插件会**退回原始 JSON 结构**继续给 OGNL 用，请求不会报错；
> 只有 payload 里写了 `@type`（显式声明类型）时转换失败才报错。

## 把控制台暴露到应用端口：`mock --serve`（Spring MVC + WebFlux）

`mock --serve` 把**应用自己的端口**变成 Arthas HTTP 控制台入口，测试脚本或调试面板用最普通的 HTTP 就能下发命令：
不用 telnet、不用额外开端口、不用改防火墙。**Spring MVC** 和 **WebFlux（响应式）** 两套栈都支持，命中哪套会直接告诉你。

```text
mock --serve
# Console route ready: /arthas/** -> 127.0.0.1:8563 (spring-mvc, plain). Scripts can POST {"action":"exec","command":"mock --list"} to /arthas/api

mock --serve --serve-route /debug/arthas/**
# Console route ready: /debug/arthas/** -> 127.0.0.1:8563 (spring-mvc, plain). ... /debug/arthas/api

mock --serve --serve-route /diag/** --encrypt --encrypt-secret demo-key:0123456789abcdef
# Console route ready: /diag/** -> 127.0.0.1:8563 (spring-mvc, AES/CBC/PKCS5Padding). ...
```

```bash
curl -s http://127.0.0.1:8080/arthas/api \
  -H 'Content-Type: application/json' \
  -d '{"action":"exec","command":"version"}'
```

| 参数 | 默认 | 作用 |
| --- | --- | --- |
| `--serve` | 关 | 注入控制台路由（唯一的开启开关） |
| `--serve-route` | `/arthas/**` | 应用对外暴露的路径前缀 |
| `--encrypt` + `--encrypt-secret key:iv` | 关 / `arthas:0123456789abcdef` | 请求体、响应体走 AES/CBC/PKCS5Padding + Base64 |
| `--serve-target host:port` | 自动探测 | 覆盖控制台地址（代理别的端口 / sidecar） |
| `--serve-off` | — | 一次性撤销**全部**路由，不带路径参数 |

控制台端口不用手写：插件从运行中的 `ArthasBootstrap` 读 `getHttpPort()`，所以 `mock --serve` 自己就知道往哪转发。
如果 attach 时没开 HTTP 端口，它当场拒绝，绝不会注入一条只能 502 的死路由：

```text
mock --serve
# Arthas HTTP console is off in this JVM (attach with --http-port <port> first), so there is nothing to proxy. Nothing was injected.
```

### 生命周期

```text
mock --list
# No active mocks.
# Proxy routes:
#   /arthas/** -> 127.0.0.1:8563 (spring-mvc, plain)

mock --serve-off
# Removed 1 console route(s).
```

- **幂等**：同一条路由重复 `--serve` 不会重复注入，直接回 `Console route already served: ...`，脚本可以放心重试。
- **撤销是全量且校验过的**：`mock --serve-off` 之后会重新读 `getHandlerMethods()`（MVC）/ `DispatcherHandler` 链（WebFlux），
  只有映射真的没了才回 `Removed`；该路径随即回落到应用自己的处理（通常是 404）。不接受路径参数 —— 一条命令一个状态，不会写错。
- **Arthas 退出自动复原**：`stop`（以及 JVM 关闭）通过打在 Arthas `StopCommand` 上的补丁执行同一套撤销，
  不会留下一条指向已关闭端口的幽灵路由。
- **冲突在注入前就拒绝**：如果应用已经占了这个前缀（或前缀下的某个接口），插件一条都不注册，并给出可操作的提示：

  ```text
  Route /sample/** conflicts with an existing Spring MVC mapping (/sample/list). Choose another --serve-route, or remove the application mapping first.
  ```

  Spring 自己会允许重复注册，然后静默遮蔽你的 handler —— 这个检查就是防它。把 `--serve-route` 选在业务接口之外
  （默认 `/arthas/**`）两者就能共存。
- **部分失败会报，不会瞒**：一个 JVM 里有多个 Spring 上下文时，能注入的先注入，冲突信息追加在成功行后面。


### Python 客户端：用 HTTP 下发 mock

`mock --serve` 把控制台接到应用端口后，测试脚本完全不需要 telnet：`POST <prefix>/api`，body 是
`{"action":"exec","command":"..."}`，看 `state` 判断成败，命令输出在 `results[*].message` 里（整个 `mock --list`
表格作为一条 message 返回）。`tools/python-mock/arthas_http_client.py` 就是这个协议的封装：

```python
from arthas_http_client import ArthasHttpClient

client = ArthasHttpClient("http://127.0.0.1:8080/arthas")   # 路由由 `mock --serve` 打开
client.strict_off()
client.install_mock("demo.DemoApplication$OrderService", "load",
                    after="#this.returnObj=null",
                    when='#traceId.startsWith("null-")',
                    trace_id=True)                          # 只让这一条规则解析 #traceId
rules = client.list_rules()       # 结构化：id / target / enabled / when / trace_id
rule_id = rules[0]["id"]          # 就是 --list 每行开头的 #N
client.disable_rule(rule_id)      # 整条规则停止匹配
client.enable_rule(rule_id)       # 再恢复匹配
client.remove_rule(rule_id)       # 整条规则消失
print(client.list_mocks())        # 原始规则行
client.clear_all()                # 清掉规则，行为回到真实逻辑
```

关键点：Python 侧只负责说 HTTP，mock 本身跑在 JVM 里。整条链路 —— 起应用、attach、`mock --serve`、装规则、按 traceId
断言、`mock --serve-off`、断言 404 —— 一条命令即可：

```bash
python3 tools/python-mock/demo_client_drives_mock.py --plugin-jar arthas-plugin/target/arthas-plugin-0.1.8.jar
```

加密路由就是同一个客户端带上 key/iv：

```python
enc = ArthasHttpClient("http://127.0.0.1:8080/diag", key="demo-key", iv="0123456789abcdef")
enc.exec("mock --list")
```

## JaCoCo 覆盖率插桩：对象视图默认不显示 `$jacocoData`

JaCoCo 用 `-javaagent` 给类插桩时会往每个类里加一个 `private static transient boolean[] $jacocoData`。
`watch` / `tt` 展开对象走的是 Arthas 的 ObjectView，这个字段纯属噪音，所以打了补丁的 `arthas-core`
带一个开关 `options ignore-jacoco-field`，**默认 `true`**，直接把所有 `$jacoco*` 字段跳过。

默认就是干净输出（演示应用真的挂在 JaCoCo agent 上跑）：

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

要看它（比如确认覆盖率数组真被采集）就临时关掉，看完再打开：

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

它是全局开关（`GlobalOptions` 里的 `volatile` 字段），设一次对本 JVM 之后所有 `watch` / `tt` 都生效，
只影响对象视图怎么渲染，不影响覆盖率采集本身。

一条命令把上面这些跑一遍（真的挂 JaCoCo agent、真的 attach、真的装 mock、真的生成覆盖率报告）：

```bash
python3 tools/python-mock/jacoco_field_demo.py --plugin-jar arthas-plugin/target/arthas-plugin-0.1.8.jar
```

执行完会看到 `ALL CHECKS PASSED`。8 步里既有"开关来回切换 `$jacocoData` 的可见性"（这本身就是类真被插桩的证据），
也有"在插桩过的类上装 mock 并生效"，最后用 `jacococli` 生成报告断言 `OrderService#load` 仍是已覆盖。

### 和 JaCoCo 一起 mock：可以同时在线

织入用的基底是**当前生效的字节**——先在 retransform 里抓一份 agent 插桩后的定义，再在它上面加钩子。
字段/方法集合与 JVM 里的定义完全一致，重定义不会被拒绝（改动前报的是
`class redefinition failed: attempted to change the schema (add/remove fields)`）：

```text
[arthas@1234]$ mock demo.DemoApplication$OrderService load -a '#this.returnObj=new demo.DemoApplication$Order(7L,"MOCK-JACOCO",0.5)'
Mock installed.
[arthas@1234]$ # 再打一次接口
{"id":7,"no":"MOCK-JACOCO","amount":0.5}
```

覆盖率统计也不受影响，原因有两条：

- JaCoCo 的 transformer 注册时 `canRetransform=false`，我们的重定义不会让它重跑，**class id 与探针下标原样不变**；
- 基底里保留了 `$jacocoData` 字段和探针写入指令，方法体执行时探针照常点亮。

同一轮里（mock 装着）用 `jacococli report` 出的真实报告：

```text
demo/DemoApplication$OrderService load  LINE covered=1 missed=0
```

> `-a` 与 `-b` 对覆盖率的影响不同：`-a` 只在返回值上做二次加工，**原方法体照常执行**，行覆盖与真跑一致；
> `-b '#this.returnObj=...'`、纯返回值 mock、`-e` 会跳过方法体，那几行自然显示未覆盖——这是 mock 的语义，
> 不是统计错误。既要假数据又不想丢覆盖率，就用 `-a`。

## 构建与验证分开：先出制品，再验证制品

本地和 CI 都按"两步"走：验证的输入永远是构建出来的 jar，而不是源码目录。

```bash
mvn -pl arthas-plugin clean package -DskipTests   # 1. 只构建：产出 jar + sha256
mvn -pl arthas-plugin test                        # 2. 单测：不需要制品，可与构建并行
mvn -pl arthas-plugin verify                      # 3. 制品级集成测试：真实 arthas-bin、真实 attach、真实 HTTP
```

CI 上对应四个 job，依赖关系是"制品单向流动"：

| job | 做什么 | 用什么 |
| --- | --- | --- |
| `build` | 只打包，跑完上传 `arthas-plugin-*.jar` + `.sha256` | 源码 |
| `unit-test` | 72 个单测 + 文档一致性检查，不碰制品 | 源码 |
| `integration-test` | 下载 `build` 的 artifact，放进 arthas 目录增强、真 attach、真 HTTP 断言 | 制品 |
| `python-mock` | 同样用 artifact 跑 HTTP 端到端（mock / serve / JaCoCo 字段过滤） | 制品 |

当前规模：**72 个单测 + 19 个集成测试 + 20 个 Python 契约测试 + 2 条纯 Python 端到端脚本**，全部通过。

站点页面（`docs/index.html` / `docs/zh.html`）是手写的，没有模板引擎；发版前跑一条命令，把"版本号 / 命令 /
锚点 / 中英章节"四处的一致性变成断言，避免只改一半：

```bash
python3 tools/docs/check_site.py     # CI 的 unit-test job 里也会跑
```

```bash
python3 tools/python-mock/test_arthas_http_client.py -v   # HTTP 客户端契约测试（20 个）
python3 tools/python-mock/demo_client_drives_mock.py      # 真实 attach：HTTP 下发 mock + 断言
python3 tools/python-mock/jacoco_field_demo.py            # 真实 attach + JaCoCo agent：$jacocoData 过滤开关
```

集成测试不是打桩：每个用例都会真的下载官方 `arthas-bin.zip`、真实合并 `arthas-core.jar`、真实 attach 到
运行中的 Spring Boot / 普通 Java 进程，再用真实 HTTP 响应或命令输出做断言。

| 场景 | 单测 | 真实 attach 回归 |
| --- | --- | --- |
| `-b` 覆盖返回值（方法体不执行） | ✓ | ✓ 响应变 `mock-before` |
| `-a` 覆盖返回值 | ✓ | ✓ Spring CGLIB 代理方法 |
| `-e` 抛异常 | ✓ | ✓ HTTP 500 + 异常类名与 message |
| `-a '#this.throwExp=...'` | ✓ | - |
| `-j` + `#json`（含嵌套泛型） | ✓ | ✓ Controller `List<T>` / `GenericListResult<T>` |
| `@type` 多态返回 | ✓ | ✓ 声明 `Animal`，返回 `Dog` |
| 改入参 + `#this.skip=false` | ✓ | ✓ 回显变成 `hello:patched` |
| `--list` / `--clear` / `--clear-all` | ✓ | ✓ 清理后行为还原 |
| `--regex` | ✓ | ✓ 正则批量命中 |
| `-v` 打印增强字节码 | ✓ | ✓ 反编译内容出现在命令输出里 |
| `--when` 多规则分流 | ✓ | ✓ 同一方法两条条件规则 + 兜底 |
| `--when` + `-b`（直接返回 / 改入参） | ✓ | ✓ 只有命中 traceId 时才返回 `before-case` |
| `mock --serve` / `mock --list` / `mock --serve-off`（MVC） | ✓ | ✓ 撤销后该路径回落 404 |
| `mock --serve` 打在 WebFlux 应用上 | - | ✓ 真实响应式转发，标 `(webflux, plain)` |
| 控制台没开时 `mock --serve` | ✓ | ✓ 当场拒绝，一条都不注入 |
| `stop` 之后路由复原 | - | ✓ 真机 attach：attach 中 200，退出后 404 |
| 代理路由与应用既有映射冲突 | ✓ | ✓ 明确报错，应用 handler 不受影响 |
| `mock` + 原生 `watch` / `trace` 同会话串联 | - | ✓ `watch` 打印 `@String[mocked]`，`trace` 出现 `OgnlMockAdvice` |
| `#traceId` / `#this.traceId` 参与 OGNL（仅带 `--trace-id` 的规则） | ✓ | ✓ traceId 被写进返回值 |
| 条件全部不命中回真实逻辑 | ✓ | ✓ 未匹配时返回 `origin` |
| `mock --trace-id` 探测 / `--list` 的 `#N` 与 `traceId=on` 标记 | ✓ | ✓ 真实 attach，输出组件探测与解析结果 |
| `--disable` / `--enable` / `--remove` 按 id 管理整条规则 | ✓ | ✓ 真实 attach：关闭后回真实值，打开后重新命中，删除后规则消失 |
| strict 未关闭时拒绝安装 | ✓ | ✓ 提示 `options strict false` |
| `mock --serve`（默认 / 自定义路由） | ✓ | ✓ 真实转发到后端 |
| 同一路由重复注入 | ✓ | ✓ 不报 `Ambiguous mapping`，转发仍可用 |
| `--encrypt` AES 转发 | ✓ | ✓ 客户端解密响应 |
| jar 合并 / 版本校验 | ✓ | ✓ 真实 `arthas-bin.zip` |
| Python 客户端经 HTTP 下发 `mock` 并按 traceId 回归 | - | -（真实 attach + 真实控制台：install / list / clear-all / 撤销路由） |

GitHub Actions 分三层跑，且**集成测试与 Python 客户端回归用的都是构建出来的 jar 制品本身**：

1. `build` job：`mvn clean package`（含单测）→ 产出 `arthas-plugin-*.jar` + sha256，上传为 artifact；
2. `integration-test` job：下载上一步的 jar → 放进 `arthas-plugin/target/` → 重算并比对 sha256 →
   `test-compile` + `failsafe:integration-test`（真实增强 `arthas-core.jar`、真实 attach、真实 HTTP 断言）→
   解析 `failsafe-reports` 并**强制校验至少 16 个用例、0 失败 0 跳过**，报告作为 artifact 上传；
3. `python-mock` job：拿上一步的 jar 制品，跑 20 个客户端契约测试 + 客户端端到端（真实 attach、真实注入路由、真实下发规则并断言）；
4. `release` job 依赖以上 job 全部成功才会发布。

## 排错表

| 现象 | 原因 | 处理 |
| --- | --- | --- |
| `class redefinition failed: attempted to change the schema (add/remove fields)` | 织入基底与 JVM 里的定义不一致，字段/方法集合变了（0.1.8 之前用 classpath 干净字节；或别的 agent 在 retransform 阶段又加了成员） | 升到 0.1.8+（改为以当前生效字节为基底）；仍出现时让冲突 agent 别插桩该包（`includes` / `excludes`），只想观察对象则用 `options ignore-jacoco-field`（默认 true） |
| `NoClassDefFoundError: io/github/ly1806620741/arthas/bridge/MockBridge` | 桥接类没进 bootstrap（应用自己的加载器看不到它） | 0.1.4 起会自动把只有两个类的 bridge jar 追加到 bootstrap；确认 Arthas 有 attach 权限，`unzip -l arthas-core.jar | grep bridge/` 能看到 `MockBridge.class` |
| `VerifyError: Bad return type` / `IllegalAccessError ... loader 'app'` | 0.1.3 及更早会往系统 ClassLoader 追加 `arthas-core.jar` 的副本（含未重定位 Jackson），fat jar 下 Jackson 被加载两份 | 0.1.4 起已改为 Spy 式桥接：业务侧只看到 `bridge` 包里两个零依赖类，不再追加任何 Arthas 类，此问题不再出现 |
| `mock requires \`options strict false\` ...` | Arthas 默认开启 strict | 先执行 `options strict false` |
| `No class matched: xxx` | 类名不对 / 类还没加载 / 正则没转义 | 用 `sc xxx` 确认真实类名 |
| `No method matched: xxx` | 方法名不对，或方法是 `abstract` / `native` / 构造器 | 用 `sm com.demo.Foo bar` 确认方法 |
| `mock --exception expression must evaluate to java.lang.Throwable` | `-e` 写成了普通值 | 用 `new java.lang.IllegalStateException("boom")` |
| `--list` 里有规则但返回值没变 | attach 的 PID 与实际调用方不一致，或规则已被 `--clear` | 确认 PID，重新装一次 |
| `--when` 规则一直不命中 | 规则没加 `--trace-id`，或那个线程里 `#traceId` 是 null（没有 MDC / OTel / SkyWalking），或这条规则被 `--disable` 了 | `mock --trace-id` 探测；`mock --list` 看 `enabled=`；必要时 `--trace-id-key tid` |
| 所有请求都命中同一条规则 | 最后装了一条不带 `--when` 的规则 | 只重装条件规则（或先 `--clear`） |
| `command not found: mock` | 这份 `arthas-core.jar` 没被增强包打过 | 重新执行 `java -jar arthas-plugin-*.jar` |

## 常见问题

**`mock` 和官方 `watch` / `tt` 冲突吗？**
不冲突，`mock` 走独立的 ASM 增强 + retransform，不占用 `watch` 的 observer。

**升级 Arthas 怎么办？**
`version.properties` 锁定了 `arthas.spec.version`，合并前会校验目标 `arthas-core.jar` 的
`Specification-Version`，不匹配会直接拒绝，避免塞入不兼容的类。

**已经增强过一次，能重复执行吗？**
可以。第二次会基于 `arthas-core.jar.bak` 合并，不会在增强版上反复叠加。

**分流规则在不命中时有额外开销吗？**
每条条件规则多一次 OGNL 求值；完全没装规则的方法走的还是原始字节码路径。

**不重启能撤掉 mock 吗？**
可以，`mock <class> <method> --clear` 或 `mock --clear-all`。
