# arthas-plugin

[![构建与集成测试](https://github.com/LY1806620741/arthas-plugin/actions/workflows/build-arthas-plugin.yml/badge.svg)](https://github.com/LY1806620741/arthas-plugin/actions/workflows/build-arthas-plugin.yml)
[![Release](https://img.shields.io/github/v/release/LY1806620741/arthas-plugin?display_name=tag&sort=semver)](https://github.com/LY1806620741/arthas-plugin/releases)
[![Java](https://img.shields.io/badge/Java-8%2B-blue.svg)](#环境要求)
[![Arthas](https://img.shields.io/badge/Arthas-4.1.7-orange.svg)](#环境要求)
[![测试](https://img.shields.io/badge/tests-75%20%E5%8D%95%E6%B5%8B%20%2B%2019%20%E9%9B%86%E6%88%90%20%2B%2020%20py-brightgreen.svg)](#构建与验证分开)
[![English](https://img.shields.io/badge/README-English-blue.svg)](README.md)

给 [Arthas](https://github.com/alibaba/arthas) 4.1.7 的增强包：一个 `mock` 命令 + 两个默认开关。
用途是**在运行中的 JVM 上造可控的假数据**，并让对象视图在 JaCoCo 插桩下保持干净——
不改业务代码、不重启、不发版。

交付物只有一个 jar：`arthas-plugin-0.1.8.jar`。它不替换 Arthas，而是把补丁和命令**合进你现有的
`arthas-core.jar`**（原文件自动备份为 `arthas-core.jar.bak`，删掉备份即回退）。

> **适用范围：联调 / 测试环境，不建议用到生产。** 它是"注入型增强"——改的是你自己的那份 `arthas-core.jar`，
> 还会织入业务类。生产环境请用官方 Arthas 和既有变更流程，这里要的是联调时能随手造场景。

> English: [README.md](README.md) · 文档站：<https://ly1806620741.github.io/arthas-plugin/zh.html> · 可跑示例：[`demo/springboot-demo`](demo/springboot-demo)（MVC）、[`demo/webflux-demo`](demo/webflux-demo)（WebFlux）

## 为什么做这些增强

起因是两个联调时反复撞上的场景。

**一、JaCoCo 的变量把关键输出挤没了。** 环境里挂着 JaCoCo agent 采覆盖率，它给每个插桩类加一个
`private static transient boolean[] $jacocoData`。Arthas 打印对象时连静态字段一起列，于是每条
`watch` / `tt` 输出后面都拖着几行 `@boolean[][]`，真正想看的那几个业务字段得往下翻。
这是 Arthas 自己的渲染逻辑，而官方出于设计理念（对象视图就是如实把字段列出来）并不打算对 agent 注入的字段做特判；
改它就得 fork，于是在本项目里打了补丁：`GlobalOptions` 上加一个 `volatile` 开关 `ignore-jacoco-field`（默认 true），
渲染对象视图时跳过 `$jacoco*` 字段。只影响显示，不影响覆盖率采集。

**二、要做故障注入，但环境里搭不了 ChaosBlade / JVM-Sandbox。** 联调经常需要"让这个下游返回超时、返回 500，
或者直接抛异常"，以及下游还没 ready 时先把上层分支跑通。正规做法是装 ChaosBlade 或 JVM-Sandbox，但客户现场、
容器里、只放行应用端口的环境往往装不了，也不该为了验证一条分支去动基础设施。Arthas 反正已经在进程里，
而 `watch` / `trace` 只能看不能改，那就补一个能改的：`mock` 让方法在运行期返回假值、抛指定异常、改掉入参，
不重启、不改代码、不发版。

顺带一个环境约束：这类机器通常 telnet 不通，只能访问应用自己的端口，所以 `mock --serve` 把控制台挂到应用端口上，
脚本用普通 HTTP 下发命令（MVC / WebFlux 都支持，可选 AES）。

**为什么是"注入型增强"，而不是插件。** Arthas 新架构里没有给第三方挂命令的插件机制，`mock` 这种新命令没法以插件形式注册；
所以做法只能是"补丁 + 合并 jar"：构建期把补丁打进 `arthas-core.jar`，运行时就是你自己那份增强版 Arthas。
代价是绑死 4.1.7 的具体实现，也正因为如此，**这份东西的定位是联调 / 测试环境，不建议上生产**。
合并时校验版本必须是 4.1.7，原文件备份成 `.bak`，回退就是删文件。业务类只多出对 bootstrap 里两个零依赖类
（`MockBridge` / `MockResult`）的调用，OGNL 求值和规则表都留在 Arthas 自己的加载器里：

```text
应用类 ──直接调用──▶ MockBridge (bootstrap) ──反射──▶ OgnlMockAdvice (Arthas 加载器)
```

这样 fat jar / Spring Boot 应用不会出现"两份 Jackson"式的 `VerifyError`，业务侧也看不到任何 Arthas 实现类。

## 主要增强点

| 能力 | 用法 | 说明 |
| --- | --- | --- |
| 造假返回值 | `mock <class> <method> -b '#this.returnObj=...'` | 方法体不执行 |
| 只换结果，逻辑照跑 | `mock <class> <method> -a '#this.returnObj=...'` | 方法体执行，副作用真实 |
| 造异常 | `mock <class> <method> -e 'new java.lang.IllegalStateException("boom")'` | 入口抛出，方法体不执行 |
| JSON 造对象 | `-j '{"@type":"...Dog","name":"lucky"}' -a '#this.returnObj=#json'` | 按签名（含泛型、多态）转到 `#json` |
| 按 case 分流 | `--when '#traceId.startsWith("aaaa")'` | 一个方法多条规则，先命中先生效 |
| traceId 来源 | `--trace-id` / `--trace-id-key` | 默认关闭、按条开启；自动适配 MDC / OpenTelemetry / SkyWalking |
| 规则管理 | `--list` / `--enable` / `--disable` / `--remove <id>` / `--clear-all` | 每条规则有稳定 id |
| 控制台挂应用端口 | `mock --serve --serve-route /arthas/**`、`mock --serve-off` | 可选 `--encrypt`；退出即复原，不覆盖应用已有映射 |
| ClassLoader 绑定 | `-c <hash>` | 同名类被多个加载器加载时只装其中一份 |
| JaCoCo 视图过滤 | `options ignore-jacoco-field false` | 全局开关，默认 true |

## 环境要求

| 项 | 版本 |
| --- | --- |
| JDK | 8+（集成测试跑在 11 上） |
| Arthas | 必须是 4.1.7（合并前校验，不匹配直接拒绝） |
| Maven（仅构建需要） | 3.6+ |

## 快速开始

```bash
# 1. 准备官方 arthas-bin.zip，解压后进入目录
unzip arthas-bin.zip -d arthas && cd arthas

# 2. 合入增强包
java -jar /path/to/arthas-plugin-0.1.8.jar
# 📥 已写入新类(覆盖/新增)
# ✅ 执行完成，Class已合并至原jar包

# 3. 照常启动，attach 到你的应用
./as.sh
```

连上后看一眼 banner，`plugin_version` 有值就说明生效了：

```text
version        4.1.7
plugin_version 0.1.8
```

`mock` 走 OGNL 求值，先关掉 strict（每个会话一次）：

```text
options strict false
```

## mock：常用玩法

```text
# 直接返回假对象（方法体不执行）
mock demo.DemoApplication\$OrderService load -b '#this.returnObj=new demo.DemoApplication$Order(0L,"MOCK-1",0.01)'

# 真实逻辑照跑，只换结果（-a 不短路方法体，覆盖率统计也不受影响）
mock demo.DemoApplication\$OrderService load -a '#this.returnObj=null'

# 造异常，验证降级/重试
mock demo.DemoApplication\$OrderService load -e 'new java.lang.IllegalStateException("支付失败")'

# 用 JSON 造对象；返回类型是接口时用 @type 指定实现
mock demo.DemoApplication\$AnimalService load \
  -j '{"@type":"demo.DemoApplication$Dog","name":"lucky","breed":"corgi"}' -a '#this.returnObj=#json'
```

```bash
curl localhost:8080/animal
# {"name":"lucky","breed":"corgi"}      # 原文 {"name":"real-dog","breed":"unknown"}
```

改入参但继续执行真实逻辑，靠 `#this.skip=false`。`#json` 会按目标方法的签名转成参数类型，
所以这里给的是 `Order` 的字段：

```text
mock demo.DemoApplication\$OrderService save \
  -j '{"id":9,"no":"JSON-NO","amount":1.5}' -b '#this.params[0]=#json,#this.skip=false'
```

```bash
curl 'localhost:8080/order/save?id=1&no=X&amount=2.5'
# {"id":9,"no":"JSON-NO-saved","amount":1.5}    # 入参被换成 JSON 那个 Order，save 的方法体照跑
```

同一个方法上不带 `--when` 的规则是互斥的（后装的会顶掉前面那条 `没有 --when` 的），
换着试的时候先 `mock ... --clear` 或 `mock --clear-all`。

装完看一眼，每条规则带 id、条件、开关状态：

```text
mock --list
# Active mocks:
# 1 demo.DemoApplication$OrderService#load [enabled=true, when=<always>, before=null, after=#this.returnObj=..., json=null, exception=null, strict=false]
```

选项一览：

| 选项 | 作用 | 方法体 |
| --- | --- | --- |
| `-b, --beforeOgnl` | 执行前跑 OGNL，可改入参或直接返回 | 默认不执行（`#this.skip=false` 才继续） |
| `-a, --afterOgnl` | 执行后跑 OGNL，可换返回值或抛异常 | 执行 |
| `-e, --exception` | 抛异常，表达式结果必须是 `Throwable` | 不执行 |
| `-j, --json` | 预载 JSON 到 `#json` / `#this.json` | 取决于 `-b` / `-a` |
| `-w, --when` | 条件成立这条规则才生效 | 取决于 `-b` / `-a` |
| `-c, --classloader` | 只对该 ClassLoader hash 里的类生效（同 `ognl -c`） | - |
| `--regex` | 类名、方法名按正则匹配（默认通配符 `*` `?`） | - |
| `-v, --verbose` | 打印增强后的字节码反编译结果 | - |
| `--list` / `--clear` / `--clear-all` | 列出 / 清掉一层 / 清掉全部 | - |
| `--enable` / `--disable` / `--remove <id>` | 按 id 开、关、删单条规则 | - |

同一类名被多个 ClassLoader 加载（fat jar、热部署、插件框架）时用 `-c`；写错会告诉你有哪些可用：

```text
sc -d demo.DemoApplication\$AnimalService
# classLoaderHash   2b71fc7e        # 每次启动都可能不同，以你这条输出为准

mock -c <hash> demo.DemoApplication\$AnimalService load -a '#this.returnObj=null'

mock -c deadbeef demo.DemoApplication\$AnimalService load -a '#this.returnObj=null'
# No class matched in classloader deadbeef: demo.DemoApplication$AnimalService.
# Loaders that do have it: {2b71fc7e (org.springframework.boot.loader.LaunchedURLClassLoader)=1}
```

## 按 case 分流：`--when` 与 `#traceId`

同一个方法挂多条规则，按注册顺序匹配，第一条命中的生效；不带 `--when` 的就是兜底。
`#traceId` 默认**不解析**（零开销），哪条规则要用就给它加 `--trace-id`：

```text
mock demo.DemoApplication\$OrderService load --trace-id --when '#traceId.startsWith("aaaa")' -a '#this.returnObj=new demo.DemoApplication$Order(0L,"VIP",0.01)'
mock demo.DemoApplication\$OrderService load --trace-id --when '#traceId.startsWith("bbbb")' -a '#this.returnObj=null'
mock demo.DemoApplication\$OrderService load -a '#this.returnObj=null'      # 其余情况
```

`--when` 不限于 traceId，入参、调用方、任何 OGNL 条件都行：

```text
mock demo.DemoApplication\$OrderService load --when '#this.params[0] == 42L' -e 'new java.lang.IllegalStateException("boom")'
```

按 id 管整条规则，被关掉的那条不再参与匹配：

```text
mock --list
# 1 demo.DemoApplication$OrderService#load [enabled=true, when=#traceId.startsWith("aaaa"), ...]
mock --disable 1
mock --enable 1
mock --remove 1
```

## 把控制台暴露到应用端口：`mock --serve`

跳板机只放行应用端口时，把 Arthas 的 HTTP 控制台挂上去，脚本用普通 HTTP 下发命令：

```text
mock --serve --serve-route /arthas/**
# Console route ready: /arthas/** -> 127.0.0.1:8563 (spring-mvc, plain). Scripts can POST {"action":"exec","command":"mock --list"} to /arthas/api

mock --serve --serve-route /diag/** --encrypt
# Console route ready: /diag/** -> 127.0.0.1:8563 (spring-mvc, AES/CBC/PKCS5Padding). ...

mock --serve-off
# Removed 1 console route(s).
```

- 支持 Spring MVC 与 WebFlux；Arthas 退出时自动复原。
- 与应用已有映射冲突时直接报错，不会静默覆盖。`--serve-off` 不带路径，一次全撤。
- 密文通道的密钥可用 `--encrypt-secret` 指定，Python 客户端已实现。
- `tools/python-mock/` 就是这样一个客户端：HTTP 下发命令并断言，不做替身服务。

## JaCoCo 插桩下照样 mock

`$jacocoData` 只是显示过滤；真正的麻烦在类重定义——JVMTI 不允许增删字段/方法，而 JaCoCo 会往类里加
`$jacocoData` 和 `$jacocoInit`。所以织入以**当前生效的字节**为基底：先抓一份 agent 插桩后的定义，
再在它上面加钩子，字段/方法集合天然一致：

```text
mock demo.DemoApplication\$OrderService load -a '#this.returnObj=new demo.DemoApplication$Order(7L,"MOCK-JACOCO",0.5)'
# Mock installed.

curl localhost:8080/order/7
# {"id":7,"no":"MOCK-JACOCO","amount":0.5}
```

覆盖率统计也不受影响：JaCoCo 的 transformer 注册时 `canRetransform=false`，我们的重定义不会让它重跑，
class id 与探针下标都不变；基底里保留了探针写入指令，方法体执行时照常点亮。同一轮跑出的真实报告：

```text
demo/DemoApplication$OrderService load  LINE covered=1 missed=0
```

想确认插桩还在，把过滤器关掉再 `watch`：

```text
options ignore-jacoco-field false     # 输出里出现 $jacocoData=@boolean[][
options ignore-jacoco-field true      # 恢复干净
```

一条命令跑完整条链路（真挂 agent、真 attach、装 mock、出覆盖率报告）：

```bash
python3 tools/python-mock/jacoco_field_demo.py --plugin-jar arthas-plugin/target/arthas-plugin-0.1.8.jar
```

> `-a` 只在返回值上做二次加工，原方法体照常执行，行覆盖与真跑一致；`-b`、纯返回值 mock、`-e`
> 会跳过方法体，那几行就是未覆盖——这是 mock 的语义，不是统计错误。

## 构建与验证分开

先出制品，再拿制品验证。CI 也这么切：`build` 只打包并上传 jar + sha256，后面每个 job 都消费同一份 artifact。

```bash
mvn -pl arthas-plugin clean package -DskipTests          # 1. 出制品
mvn -pl arthas-plugin test                               # 2. 单测（含文档一致性校验）
mvn -pl arthas-plugin verify                             # 3. 制品级集成测试（真 attach）
python3 tools/python-mock/demo_client_drives_mock.py     # 4. HTTP 全链路
python3 tools/python-mock/readme_cases_demo.py           # 5. 把 README 里的每条示例真跑一遍
python3 tools/python-mock/jacoco_field_demo.py           # 6. JaCoCo 共存 + 覆盖率报告
```

| CI job | 做什么 | 输入 |
| --- | --- | --- |
| `build` | 打包，出 jar + sha256 | 源码 |
| `unit-test` | 75 单测 + `tools/docs/check_site.py` | 源码 |
| `integration-test` | 校验 artifact sha256，真 attach 跑 19 个 IT | 制品 |
| `python-mock` | 20 项契约 + mock 全链路 e2e + README 示例 e2e + JaCoCo e2e | 制品 |
| `release` | 建 Release、传资产（仅 tag 或手动触发） | 制品 |

## 排错表

| 现象 | 原因 | 怎么办 |
| --- | --- | --- |
| 合并时报 Arthas 版本不匹配 | 增强包只支持 4.1.7 | 换对应版本的 arthas-packaging |
| `mock requires options strict false` | OGNL 被 strict 拦住 | 先 `options strict false` |
| `No class matched` / 匹配到多个类 | 类名写错，或同名类被多个 ClassLoader 加载 | `sc -d` 看类名与 `classLoaderHash`，必要时加 `-c` |
| `class redefinition failed: attempted to change the schema` | 织入基底与 JVM 里的定义不一致（0.1.8 之前，或别的 agent 在 retransform 阶段又加了成员） | 升到 0.1.8+；仍出现就让冲突 agent 别插桩该包 |
| `-j` 造对象时报 `No suitable ObjectReader` | `@type` 指向的类不存在或不可实例化 | 检查类名（内部类要带 `$`） |
| `--serve` 报路由冲突 | 应用自己已经占了这个路径 | 换一个 `--serve-route` |
| `watch` 输出里全是 `$jacocoData` | `ignore-jacoco-field` 被关掉了 | `options ignore-jacoco-field true` |
