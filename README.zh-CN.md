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

> English: [README.md](README.md) · 文档站：<https://ly1806620741.github.io/arthas-plugin/zh.html> · 可跑示例：[`demo/springboot-demo`](demo/springboot-demo)（MVC）、[`demo/webflux-demo`](demo/webflux-demo)（WebFlux）

## 为什么要做这些增强

`watch` / `trace` / `stack` 回答"发生了什么"，但排障和联调常缺另一半能力——"我想让它是另一个值"。

| 痛点 | 原生命令的边界 | 这个插件的做法 |
| --- | --- | --- |
| 想验证"下游返回某个值时，我的降级分支对不对" | `watch` / `trace` 只能看，改不了返回值，只能改代码重发或临时起一个 mock 服务 | `mock` 在运行时把这个方法的返回值 / 异常 / 入参换掉 |
| 同一个方法，不同请求要拿到不同结果 | 只能反复改规则再改回来 | 一条规则一个 `--when` 条件，按 traceId、入参、调用方分流 |
| 跳板机或容器里 telnet 端口不通 | 只能自己开隧道 | `mock --serve` 把控制台挂到应用自己的 HTTP 端口，MVC / WebFlux 都支持，可选 AES |

**为什么要过滤 `$jacocoData`。** JaCoCo 的 `-javaagent` 会往每个被插桩的类里塞一个
`private static transient boolean[] $jacocoData`。Arthas 打印对象时连静态字段一起列，
于是每一条 `watch` / `tt` 输出后面都拖着一串 `@boolean[][]`，真正的业务字段被挤到下面。
这部分是 Arthas 本体的渲染逻辑，想改就得 fork。所以补丁在 `GlobalOptions` 上加了一个
`volatile` 开关 `ignore-jacoco-field`（**默认 true**），渲染对象视图时跳过所有 `$jacoco*` 字段：
只影响显示，不影响覆盖率采集，也不影响 `watch` 的其它输出。

**为什么不直接改 Arthas 本体。** 改动都以补丁形式落在 `arthas-core.jar` 上，合并时校验目标版本必须是
4.1.7，原文件备份成 `.bak`，回退就是删文件。业务类只会多出对 bootstrap 里两个零依赖类
（`MockBridge` / `MockResult`，共几 KB）的调用，OGNL 求值和规则表都留在 Arthas 自己的加载器里：

```text
应用类 ──直接调用──▶ MockBridge (bootstrap) ──反射──▶ OgnlMockAdvice (Arthas 加载器)
```

这样 fat jar / Spring Boot 应用不会出现"两份 Jackson"之类的 `VerifyError`，业务侧的类加载器也看不到
任何 Arthas 实现类。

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
mock com.demo.OrderService getOrder -b '#this.returnObj=new com.demo.Order("MOCK-1", 0.01)'

# 真实逻辑照跑，只换结果（-a 不短路方法体，覆盖率统计也不受影响）
mock com.demo.OrderService getOrder -a '#this.returnObj=null'

# 造异常，验证降级/重试
mock com.demo.PayService pay -e 'new java.lang.IllegalStateException("支付失败")'

# 用 JSON 造对象；返回类型是接口时用 @type 指定实现
mock demo.DemoApplication\$AnimalService load \
  -j '{"@type":"demo.DemoApplication$Dog","name":"lucky","breed":"corgi"}' -a '#this.returnObj=#json'
```

```bash
curl localhost:8080/animal
# {"name":"lucky","breed":"corgi"}      # 原文 {"name":"real-dog","breed":"unknown"}
```

改入参但继续执行真实逻辑，靠 `#this.skip=false`：

```text
mock com.demo.UserService save -j '{"name":"arthas"}' -b '#this.params[0]=#json,#this.skip=false'
```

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
sc -d demo.DemoApplication\$AnimalService | grep classLoaderHash
#  classLoaderHash   2b71fc7e

mock -c 2b71fc7e demo.DemoApplication\$AnimalService load -a '#this.returnObj=null'

mock -c deadbeef demo.DemoApplication\$AnimalService load -a '#this.returnObj=null'
# No class matched in classloader deadbeef: demo.DemoApplication$AnimalService.
# Loaders that do have it: {2b71fc7e (org.springframework.boot.loader.LaunchedURLClassLoader)=1}
```

## 按 case 分流：`--when` 与 `#traceId`

同一个方法挂多条规则，按注册顺序匹配，第一条命中的生效；不带 `--when` 的就是兜底。
`#traceId` 默认**不解析**（零开销），哪条规则要用就给它加 `--trace-id`：

```text
mock com.demo.OrderService getOrder --trace-id --when '#traceId.startsWith("aaaa")' -a '#this.returnObj=new com.demo.Order("VIP", 0.01)'
mock com.demo.OrderService getOrder --trace-id --when '#traceId.startsWith("bbbb")' -a '#this.returnObj=null'
mock com.demo.OrderService getOrder -a '#this.returnObj=null'      # 其余情况
```

`--when` 不限于 traceId，入参、调用方、任何 OGNL 条件都行：

```text
mock com.demo.OrderService getOrder --when '#this.params[0] == 42L' -e 'new java.lang.IllegalStateException("boom")'
```

按 id 管整条规则，被关掉的那条不再参与匹配：

```text
mock --list
# 1 com.demo.OrderService#getOrder [enabled=true, when=#traceId.startsWith("aaaa"), ...]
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
python3 tools/python-mock/jacoco_field_demo.py           # 5. JaCoCo 共存 + 覆盖率报告
```

| CI job | 做什么 | 输入 |
| --- | --- | --- |
| `build` | 打包，出 jar + sha256 | 源码 |
| `unit-test` | 75 单测 + `tools/docs/check_site.py` | 源码 |
| `integration-test` | 校验 artifact sha256，真 attach 跑 19 个 IT | 制品 |
| `python-mock` | 20 项契约 + mock 全链路 e2e + JaCoCo e2e | 制品 |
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
