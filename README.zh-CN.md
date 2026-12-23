# arthas-plugin

[![构建与集成测试](https://github.com/LY1806620741/arthas-plugin/actions/workflows/build-arthas-plugin.yml/badge.svg)](https://github.com/LY1806620741/arthas-plugin/actions/workflows/build-arthas-plugin.yml)
[![Release](https://img.shields.io/github/v/release/LY1806620741/arthas-plugin?display_name=tag&sort=semver)](https://github.com/LY1806620741/arthas-plugin/releases)
[![Java](https://img.shields.io/badge/Java-8%2B-blue.svg)](#环境要求)
[![Arthas](https://img.shields.io/badge/Arthas-4.1.7-orange.svg)](#环境要求)
[![测试](https://img.shields.io/badge/tests-56%20%E5%8D%95%E6%B5%8B%20%2B%2014%20%E9%9B%86%E6%88%90%20%2B%2033%20py-brightgreen.svg)](#回归测试)
[![English](https://img.shields.io/badge/README-English-blue.svg)](README.md)

给 [Arthas](https://github.com/alibaba/arthas) 加几个"开箱即用"命令的 **Arthas 4.1.7 增强包**：

- **`mock`**：运行时改方法返回值 / 抛异常 / 改入参，**不重启、不改代码、不发版**。支持**按 case 分流**：同一个方法，不同调用方（按 traceId 或任意 OGNL 条件匹配）拿到不同的 mock 结果。
- **`v-trace`**：探测当前线程的链路上下文，并把它暴露成 `mock` 的 `#trace` 变量。自动适配 **OpenTelemetry**、**SkyWalking**、**SLF4J MDC**。
- **`springboot`**：把 Arthas 的 HTTP 控制台通过 Spring MVC 应用自己的端口代理出来，可选 AES 加密；路由可运行时列出 / 撤销，且不会静默覆盖应用自己的映射。

交付物只有一个 jar：`arthas-plugin-0.0.1.jar`，作用是**增强官方 `arthas-core.jar`**。

> English version: [README.md](README.md) · **文档站：<https://ly1806620741.github.io/arthas-plugin/zh.html>** · **可运行的演示工程：[`demo/springboot-demo`](demo/springboot-demo)**

## 目录

- [环境要求](#环境要求)
- [30 秒上手](#30-秒上手)
- [mock：给方法造假数据](#mock给方法造假数据)
- [按 case 分流：`--when` + `#trace`](#按-case-分流when--trace)
- [springboot：把控制台代理出来](#springboot把控制台代理出来)
- [JVM 增强不可用时：HTTP 层临时方案](#jvm-增强不可用时http-层临时方案)
- [回归测试](#回归测试)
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
java -jar /path/to/arthas-plugin-0.0.1.jar

# 3. 照常启动 Arthas，attach 到你的应用
./as.sh          # 或 java -jar arthas-boot.jar
```

连上之后先看一眼 banner，`plugin_version` 有值就说明增强成功：

```text
version        4.1.7
plugin_version 0.0.1-SNAPSHOT (2026-12-22 12:54:00 +08:00)
```

`mock` 走 OGNL 求值，先关掉 strict（每个会话关一次即可）：

```text
options strict false
```

### 只想快点用：按目标选命令

| 你想做的事 | 一条命令 |
| --- | --- |
| 不改代码就让某个方法返回假数据 | `mock com.demo.OrderService load -b '#this.returnObj=@{...}'` |
| 同一个方法，不同 case 返回不同结果 | `mock ... --when '#trace.startsWith("aaaa")' -b '...'` |
| 让某个方法抛异常，验证降级/重试 | `mock com.demo.OrderService load -e 'new java.lang.IllegalStateException("boom")'` |
| 看清 traceId 到底藏在哪 | `v-trace --detect` |
| 撤销全部 mock | `mock --clear-all` |
| 把 Arthas 控制台从应用端口暴露出去 | `springboot --proxy-http --route /arthas/**` |
| 撤销注入的路由 | `springboot --remove-all` |
| 用 Python 脚本下发 mock 并回归 | `python3 tools/python-mock/demo_client_drives_mock.py` |
| 环境不让 attach / 改不动字节码 | 看 [HTTP 层临时方案](#jvm-增强不可用时http-层临时方案) |

想先看一遍真实链路再动手，可以直接跑现成的演示（会自己打包、解压 Arthas、起应用、attach、验证 7 步）：

```bash
python3 tools/python-mock/demo_springboot_proxy.py
```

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
需要多态时加 `@type`：

```text
mock com.demo.AnimalService load -j '{"@type":"com.demo.Dog","name":"lucky","breed":"corgi"}' -a '#this.returnObj=#json'
```

嵌套泛型（外层容器 + 内层元素都指定类型）：

```text
mock com.demo.AnimalService save -j '{"@type":"com.demo.GenericListResult","items":[{"@type":"com.demo.Dog","name":"lucky"}]}' -b '#json.items[0].name="patched",#this.params[0]=#json,#this.skip=false'
```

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

> 小坑：`--regex` 同时作用于类名，内部类名里的 `$` 需要转义。

## 按 case 分流：`--when` + `#trace`

同一个方法可以同时挂**多条 mock 规则**。每条规则带一个 `--when` 条件，**按注册顺序匹配，第一个命中的生效**；
不带 `--when` 的规则相当于兜底。

### 一、先问应用：traceId 到底在哪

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

取值顺序：显式覆盖（`v-trace --override <id>`）→ **MDC**（依次尝试 `traceId`、`trace_id`、`traceid`、`tid`、
`trace-id`、`X-B3-TraceId`、`otelTraceId` …）→ **OpenTelemetry**（`Span.current().getSpanContext().getTraceId()`）→
**SkyWalking**（`TraceContext.traceId()`）。第一个非空值就是 `#trace`。

覆盖值是 ThreadLocal 的：只影响执行该命令的线程，业务线程仍然读自己的 MDC / OTel / SkyWalking 上下文。

常用参数：

```text
v-trace                                 # 打印变量说明与用法
v-trace --detect                        # 额外输出各组件探测结果
v-trace --detect --mdc-key requestId    # 你的应用把 traceId 存在自定义 MDC key 下
v-trace --override demo-1234            # 只对当前线程强制一个值（本地调试 / 自测）
v-trace --clear-override
v-trace --disable / --enable            # 关闭 / 打开解析
```

### 二、给同一个方法写多条规则

```text
# traceId 以 aaaa 开头 -> 固定的 VIP 返回
mock com.demo.OrderService getOrder --when '#trace.startsWith("aaaa")' -a '#this.returnObj=new com.demo.Order("VIP", 0.01)'

# traceId 以 bbbb 开头 -> 空数据
mock com.demo.OrderService getOrder --when '#trace.startsWith("bbbb")' -a '#this.returnObj=new com.demo.Order("EMPTY", 0)'

# 其余情况 -> 兜底：真实逻辑照跑，但把 traceId 塞进返回值
mock com.demo.OrderService getOrder -a '#this.returnObj=new com.demo.Order("trace=" + #this.traceId, 0)'
```

```text
mock --list
# Active mocks:
# com.demo.OrderService#getOrder [rule 1/3, when=#trace.startsWith("aaaa"), ...]
# com.demo.OrderService#getOrder [rule 2/3, when=#trace.startsWith("bbbb"), ...]
# com.demo.OrderService#getOrder [rule 3/3, when=<always>, ...]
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

### 三、任何条件都行，trace 只是最常用的一种

```text
# 按入参分流
mock com.demo.OrderService getOrder --when '#this.params[0] == 42L' -e 'new java.lang.IllegalStateException("boom")'

# 按调用方类名分流
mock com.demo.OrderService getOrder --when '#this.clazz.name.contains("Admin")' -a '#this.returnObj=null'

# 按 traceId 形态分流
mock com.demo.OrderService getOrder --when '#trace != null && #trace.length() == 32' -a '#this.json={"id":1}'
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
mock com.demo.OrderService getOrder --when '#trace.startsWith("kkkk")' -b '#this.returnObj=new com.demo.Order("BEFORE-CASE", 0)'

# 只对某一批调用方改入参，改完继续执行真实方法体
mock com.demo.UserService save --when '#this.params[0].name.startsWith("test-")' \
     -b '#this.params[0].name="arthas",#this.skip=false'
```

`--when` / `-b` / `-a` 里可用的别名：`#trace` 与 `#traceId`（都指向 `#this.traceId`）、`#json`（指向 `#this.json`），
另外 `startswith` / `endswith` 是 `startsWith` / `endsWith` 的宽松写法。
`#this` 上可用：`params`、`clazz`、`method`、`returnObj`、`throwExp`、`json`、`skip`、`traceId`。

## springboot：把控制台代理出来

```text
springboot --proxy-http
# Route injected successfully: /arthas/** -> 127.0.0.1:8563

springboot --proxy-http --route /debug/arthas/** --target-host 127.0.0.1 --target-port 8563
springboot --proxy-http --encrypt --encrypt-key arthas --encrypt-iv 0123456789abcdef
```

```bash
curl http://127.0.0.1:8080/arthas/
```

重复注入同一条路由是安全的：会先反注册旧路由再注入，不会报 `Ambiguous mapping`。

### 路由生命周期

```text
springboot --list                       # 当前由本插件注入的路由
# Injected proxy routes:
#   /arthas/** -> 127.0.0.1:8563 (plain)

springboot --remove --route /arthas/**  # Removed 1 proxy route(s) for /arthas/**.
springboot --remove-all                 # Removed 2 proxy route(s).
```

- **注入是幂等的**：同一 `--route` 重复执行会先反注册旧映射再注册新的（所以永远不会出现 `Ambiguous mapping`），
  旧路由也会从 `--list` 里消失。
- **撤离是校验过的，不是"发了就算"**：调完 `unregisterMapping` 会重新读 `getHandlerMethods()`，只有映射真的不在了
  才报 `Removed`；撤销之后该路径回落到应用自己的处理逻辑（通常是 404）。
- **冲突是提前检查的**：注册前会把这个路径和目标 `RequestMappingHandlerMapping` 上所有已有 `RequestMappingInfo`
  逐一比对。如果应用自己已经占用 `/arthas/**`，会直接返回：

  ```text
  Route /conflict/** conflicts with an existing Spring MVC mapping (/conflict/**). Choose another --route, or remove the application mapping first.
  ```

  这种情况下一律不注册，应用原有 handler 继续正常工作。（Spring 自己允许注册重复模式并静默覆盖你的 handler，
  这个前置检查就是为了堵住这个坑。）
- **部分失败会明说**：一个 JVM 里有多个 Spring 上下文时，若其中一个冲突，其余仍会注入，并把这句冲突信息附在成功行后面。

### Python 客户端：用 HTTP 下发 mock 并回归

`springboot --proxy-http --route /arthas/**` 把 Arthas 的 HTTP 控制台接到应用端口后，测试脚本就不需要 telnet 了：
`POST /arthas/api`，body 是 `{"action":"exec","command":"..."}`，响应里的 `state` 是成功信号，`results[*].message`
就是控制台里看到的文本（`mock --list` 的整张表都在一条 message 里）。仓库里的 `tools/python-mock/arthas_http_client.py`
把这个协议包了一层：

```python
from arthas_http_client import ArthasHttpClient

client = ArthasHttpClient("http://127.0.0.1:8080/arthas")   # 路由已由 springboot 注入
client.strict_off()
client.install_mock("demo.DemoApplication$OrderService", "load",
                    after="#this.returnObj=null",
                    when='#trace.startsWith("null-")')
print(client.list_mocks())        # -> 规则行，含 when / strict
client.clear_all()                # 用完清掉，行为回到真实逻辑
```

写用例时就是"下发 → 请求应用 → 断言"三步，失败信息直接来自 `CommandResult`（`state`、原始 JSON、行文本）。
密文通道一样用，把 key/iv 传进去即可；`ArthasCommandError` 会带出控制台的原话，不会静默失败：

```python
enc = ArthasHttpClient("http://127.0.0.1:8080/diag", key="demo-key", iv="0123456789abcdef")
enc.exec("mock --list")
```

完整流程（下发两条按 traceId 分流的规则 → 断言命中/不命中 → `--list` → `--clear-all` → 密文通道 → 客户端自己撤销路由）：

```bash
python3 tools/python-mock/demo_client_drives_mock.py
```

一个必须说明的边界：路由台账保存在 Arthas 插件自己的 ClassLoader 里。如果没执行 `--remove` 就 `stop`/断开 Arthas，
映射仍留在应用里，而新起的 Arthas 会话台账是空的，也就无法再撤掉它——退出前先 `--remove`，或者重启 JVM。

`--encrypt` 模式下**请求体必须是密文，响应体也会加密**，`Content-Type` 被改成 `text/plain;charset=UTF-8`，
浏览器直接打开不可用，需要自己的客户端加解密：

```python
# 仓库自带的纯标准库实现，不需要 pycryptodome
import sys; sys.path.insert(0, "tools/python-mock")
import aes

KEY, IV = "arthas", "0123456789abcdef"        # 插件会 UTF-8 编码后补零/截断到 16 字节
body = aes.encrypt_b64('{"id": 1}', KEY, IV)  # 当作请求体发出去
plain = aes.decrypt_b64(response_text, KEY, IV)  # 解响应，得到原始 JSON
```

填充是 **PKCS#5**（`N` 个值为 `N` 的字节），不是空格填充；`tools/python-mock/aes.py` 自带
FIPS-197 与 NIST SP 800-38A 向量自检，端到端 demo 里还用它解真实插件的加密响应，等于互相验证了一遍。

已知边界：只支持 Spring MVC（不支持 WebFlux）；转发是整包缓冲（非流式）；对称加密适合内部工具，
不适合当公网网关；如果插件台账丢失（没 `--remove` 就断开 Arthas），残留映射只能靠重启 JVM 清除。

## JVM 增强不可用时：HTTP 层临时方案

`mock` 靠**改字节码**生效，前提是有可用的 attach + retransform 通道。测试环境里这条通道会以几种方式断掉，先按症状对号入座：

| 症状 | 典型原因 | 还能用什么 |
| --- | --- | --- |
| `AttachNotSupportedException` / `No such process` | 容器缺 `perf_event_paranoid` / ptrace 权限，或不同用户、不同 PID namespace | 只能用下面的 HTTP 层方案（完全不需要 Arthas） |
| `-XX:+DisableAttachMechanism` | JVM 启动参数禁用了 attach | 同上 |
| native image / GraalVM（没有 JVM 字节码） | 根本不是 HotSpot | 同上 |
| 能 attach，但 `mock` 装了规则返回值没变 | 目标 `final`、被 JIT 内联、构造器、接口 default、`static` 初始化 | 退到 HTTP 层（方案 B），或换一个可增强的方法 |
| 能 attach，但只想替掉整个下游依赖 | 下游有几十个接口，一个个打桩不现实 | HTTP 层替身，一次替掉整条链路 |

临时方案把造假位置从「方法」上移一层到「HTTP」，仓库里给了零依赖实现（只用 Python 标准库）：

```bash
# 1. 起 mock 服务（cases.json 决定命中哪条返回什么）
python3 tools/python-mock/mock_server.py --port 19090

# 2A. 方案 A：应用配置把下游地址指过去（不需要 Arthas）
java -jar app.jar -Ddownstream.base-url=http://127.0.0.1:19090

# 2B. 方案 B：应用不动，把某个前缀整体转给 mock（只需要 attach）
#     /ext/order/7 -> mock 侧收到 /order/7（前缀被剥掉）
java -jar arthas-boot.jar -c 'springboot --proxy-http --route /ext/** --target-port 19090'

# 2C. 需要密文就走 --encrypt（客户端用 tools/python-mock/aes.py 解密）
java -jar arthas-boot.jar -c 'springboot --proxy-http --route /enc/** --target-port 19090 --encrypt'
```

case 写在 `cases.json` 里，按顺序匹配、第一条命中即返回，没命中走 `default`（默认 404，避免"意外调用被静默假装成功"）：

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

真实效果（同一接口，靠 traceId 切 case）：

```text
GET /ext/order/7  X-Trace-Id: demo-1         -> 200 {"no": "MOCK-demo-1", "amount": 0.01, "source": "python-mock"}
GET /ext/order/7  X-Trace-Id: regression-abc -> 503 {"code": "DOWNSTREAM_UNAVAILABLE", "traceId": "regression-abc"}
GET /ext/order/7  （无 trace）                -> 404 {"code": "PY_MOCK_NO_CASE", "path": "/order/7"}
GET /ext/anything X-Case: fail               -> 500 {"code": "FORCED_FAILURE"}
```

`when` 支持 `path_regex` / `methods` / `trace_prefix` / `trace_regex` / `headers`；traceId 默认取 `X-Trace-Id`，也认 W3C `traceparent` 和 B3 `X-B3-TraceId`。完整用法见 [`tools/python-mock/README.zh-CN.md`](tools/python-mock/README.zh-CN.md)。

和 `mock` 的选择口径：**能改字节码就用 `mock`（更精确，能改私有/静态方法）；改不动、或者要替掉整个下游，就用 HTTP 替身**。两者可以同时用。

## 回归测试

```bash
mvn -pl arthas-plugin test      # 单测
mvn -pl arthas-plugin verify    # 制品级集成测试（真实 arthas-bin、真实 attach、真实 HTTP）
```

当前规模：**56 个单测 + 14 个集成测试 + 33 个 Python 契约测试**，全部通过。

```bash
python3 tools/python-mock/test_mock_server.py -v          # mock 替身 19 个契约测试
python3 tools/python-mock/test_arthas_http_client.py -v   # HTTP 客户端 14 个契约测试
python3 tools/python-mock/demo_client_drives_mock.py      # 客户端：HTTP 下发 mock + 断言（真实 attach）
python3 tools/python-mock/demo_springboot_proxy.py        # 替身：注入路由 -> python mock 端到端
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
| `springboot --list` / `--remove` / `--remove-all` | ✓ | ✓ 撤销后该路径回落 404 |
| 代理路由与应用既有映射冲突 | ✓ | ✓ 明确报错，应用 handler 不受影响 |
| `mock` + 原生 `watch` / `trace` 同会话串联 | - | ✓ `watch` 打印 `@String[mocked]`，`trace` 出现 `OgnlMockAdvice` |
| `#trace` / `#this.traceId` 参与 OGNL | ✓ | ✓ traceId 被写进返回值 |
| 条件全部不命中回真实逻辑 | ✓ | ✓ 未匹配时返回 `origin` |
| `v-trace` 命令可用性与 `--detect` | ✓ | ✓ 真实 attach，输出变量与探测结果 |
| strict 未关闭时拒绝安装 | ✓ | ✓ 提示 `options strict false` |
| `springboot --proxy-http`（默认 / 自定义路由） | ✓ | ✓ 真实转发到后端 |
| 同一路由重复注入 | ✓ | ✓ 不报 `Ambiguous mapping`，转发仍可用 |
| `--encrypt` AES 转发 | ✓ | ✓ 客户端解密响应 |
| jar 合并 / 版本校验 | ✓ | ✓ 真实 `arthas-bin.zip` |
| Python mock 分流规则（前缀/正则/header/兜底/`traceparent`/`${body}`） | - | -（19 个纯 Python 契约测试） |
| `springboot` 注入（明文 + `--encrypt`）-> python mock 派发 -> `--remove` 撤离 | - | -（8 步端到端，真实 attach + 真实 HTTP + 真实解密） |
| Python 客户端经 HTTP 下发 `mock` 并按 traceId 回归 | - | -（真实控制台：install / list / clear-all / 撤销路由） |

GitHub Actions 分三层跑，且**集成测试与 python mock 回归用的都是构建出来的 jar 制品本身**：

1. `build` job：`mvn clean package`（含单测）→ 产出 `arthas-plugin-*.jar` + sha256，上传为 artifact；
2. `integration-test` job：下载上一步的 jar → 放进 `arthas-plugin/target/` → 重算并比对 sha256 →
   `test-compile` + `failsafe:integration-test`（真实增强 `arthas-core.jar`、真实 attach、真实 HTTP 断言）→
   解析 `failsafe-reports` 并**强制校验至少 14 个用例、0 失败 0 跳过**，报告作为 artifact 上传；
3. `python-mock` job：拿上一步的 jar 制品，跑 33 个契约测试 + 两个端到端（客户端下发 / 替身派发）（真实注入路由、真实按 traceId 切 case、真实撤离）；
4. `release` job 依赖以上 job 全部成功才会发布。

## 排错表

| 现象 | 原因 | 处理 |
| --- | --- | --- |
| `mock requires \`options strict false\` ...` | Arthas 默认开启 strict | 先执行 `options strict false` |
| `No class matched: xxx` | 类名不对 / 类还没加载 / 正则没转义 | 用 `sc xxx` 确认真实类名 |
| `No method matched: xxx` | 方法名不对，或方法是 `abstract` / `native` / 构造器 | 用 `sm com.demo.Foo bar` 确认方法 |
| `mock --exception expression must evaluate to java.lang.Throwable` | `-e` 写成了普通值 | 用 `new java.lang.IllegalStateException("boom")` |
| `--list` 里有规则但返回值没变 | attach 的 PID 与实际调用方不一致，或规则已被 `--clear` | 确认 PID，重新装一次 |
| `--when` 规则一直不命中 | 那个线程里 `#trace` 是空的（没有 MDC / OTel / SkyWalking） | `v-trace --detect`，必要时设 `--mdc-key` |
| 所有请求都命中同一条规则 | 最后装了一条不带 `--when` 的规则 | 只重装条件规则（或先 `--clear`） |
| `command not found: v-trace` | 这份 `arthas-core.jar` 没被增强包打过 | 重新执行 `java -jar arthas-plugin-*.jar` |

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
