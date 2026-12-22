# arthas-plugin

给 Arthas 加两个"开箱即用"命令的 **Arthas 4.1.7 增强包**：`mock`、`springboot`，并顺带让 `ObjectView` 忽略 Jacoco 注入字段。

- `mock`：运行时改方法返回值 / 抛异常 / 改入参，**不重启、不改代码**。
- `springboot`：把 Arthas 的 HTTP 控制台通过 Spring MVC 应用的端口代理出来，可选 AES 加密。
- 交付物只有一个：`arthas-plugin-0.0.1.jar`，它的作用是**增强官方 `arthas-core.jar`**。

> English version: [jump to English](#english)

---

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

用 OGNL 改值前先关掉 strict（不关 `mock` 会直接提示）：

```text
options strict false
```

---

## mock 命令

### 场景一：让查询方法直接返回假数据（方法体不执行）

线上代码可能是这样：

```java
public class OrderService {
    public Order getOrder(long id) {
        return orderMapper.selectById(id);   // 想绕开这一步
    }
}
```

```text
mock com.demo.OrderService getOrder -b '#this.returnObj=new com.demo.Order("MOCK-1", 0.01)'
```

`-b` 是"方法执行前"，`#this.skip` 默认 `true`，所以方法体完全不会跑，直接返回你给的对象。

### 场景二：真实逻辑照跑，只替换结果

```text
mock com.demo.OrderService getOrder -a '#this.returnObj=null'
```

`-a` 是"方法执行后"，方法体正常执行（能看到副作用和耗时），退出前把返回值换成 `null`。

### 场景三：模拟下游失败，验证降级 / 重试

```text
mock com.demo.PayService pay -e 'new java.lang.IllegalStateException("支付失败")'
```

`-e` 的表达式结果必须是 `Throwable`，异常在方法入口抛出，**方法体不执行**。
如果要在真实逻辑执行之后再抛：

```text
mock com.demo.PayService pay -a '#this.throwExp=new java.lang.IllegalStateException("支付失败")'
```

### 场景四：用 JSON 造对象，不用手写构造

```text
mock com.demo.OrderService getOrder -j '{"id":100,"no":"MOCK-100","amount":0.01}' -a '#this.returnObj=#json'
```

- `-j` 会把 JSON 预解析成**方法返回值 / 入参的真实类型**（泛型也按签名转换）。
- `#json` 是 `#this.json` 的简写。
- 需要多态时加 `@type`：

```text
mock com.demo.AnimalService load -j '{"@type":"com.demo.Dog","name":"lucky","breed":"corgi"}' -a '#this.returnObj=#json'
```

- 嵌套泛型（外层容器 + 内层元素都指定类型）：

```text
mock com.demo.AnimalService save -j '{"@type":"com.demo.GenericListResult","items":[{"@type":"com.demo.Dog","name":"lucky"}]}' -b '#json.items[0].name="patched",#this.params[0]=#json,#this.skip=false'
```

### 场景五：改入参，但让方法继续执行

```text
mock com.demo.UserService save -j '{"name":"arthas"}' -b '#this.params[0]=#json,#this.skip=false'
```

`#this.skip=false` 是关键：改了参数之后继续走真实逻辑。

### 场景六：查看和清理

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
| `--list` | 列出当前生效的 mock | - |
| `--clear` | 清除指定"类 + 方法"的 mock | - |
| `--clear-all` | 清除全部 mock | - |
| `--regex` | 类名、方法名按正则匹配（默认通配符，`*` `?`） | - |
| `-v, --verbose` | 打印增强后的字节码反编译结果 | - |

> 小坑：`--regex` 同时作用于类名，内部类名里的 `$` 需要转义。

### mock 排错

| 现象 | 原因 | 处理 |
| --- | --- | --- |
| `mock requires \`options strict false\` ...` | Arthas 默认开启 strict | 先执行 `options strict false` |
| `No class matched: xxx` | 类名不对 / 类还没加载 / 正则没转义 | 用 `sc xxx` 确认真实类名 |
| `No method matched: xxx` | 方法名不对，或方法是 `abstract` / `native` / 构造器 | 用 `sm com.demo.Foo bar` 确认方法 |
| `mock --exception expression must evaluate to java.lang.Throwable` | `-e` 写成了普通值 | 用 `new java.lang.IllegalStateException("boom")` 这类表达式 |
| `--list` 里有规则但返回值没变 | attach 的 PID 与实际调用方不一致，或规则已被 `--clear` | 确认 PID，重新装一次 |

---

## springboot 命令

### 场景：应用只开了 8080，想用浏览器看 Arthas

```text
springboot --proxy-http
# Route injected successfully: /arthas/** -> 127.0.0.1:8563
```

之后直接访问应用端口（要求应用有可发现的 Controller，且 `--target-port` 对上 Arthas 的 http 端口）：

```bash
curl http://127.0.0.1:8080/arthas/
```

自定义路由和目标端口：

```text
springboot --proxy-http --route /debug/arthas/** --target-host 127.0.0.1 --target-port 8563
```

重复执行同一条路由是安全的：会先反注册旧路由再注入，不会报 `Ambiguous mapping`。

### 场景：不想让明文命令走内网

```text
springboot --proxy-http --encrypt --encrypt-key arthas --encrypt-iv 0123456789abcdef
```

- 对称加密 `AES/CBC/PKCS5Padding`，key / iv 会补齐或截断到 16 字节。
- **请求体必须是密文；响应体也会加密**，并把 `Content-Type` 改成 `text/plain;charset=UTF-8`。
- 浏览器直接打开不可用，需要自己的客户端加解密，例如：

```python
import base64
from Crypto.Cipher import AES

key, iv = b"arthas".ljust(16, b"\0"), b"0123456789abcdef"

def enc(text: bytes) -> bytes:
    return base64.b64encode(AES.new(key, AES.MODE_CBC, iv).encrypt(text + b" " * (-len(text) % 16)))

def dec(data: bytes) -> bytes:
    raw = AES.new(key, AES.MODE_CBC, iv).decrypt(base64.b64decode(data))
    return raw.rstrip(b" ")
```

### 已知边界

- 只支持 Spring MVC（`RequestMappingHandlerMapping`），**不支持 WebFlux**。
- 还没有 `--remove` / `--list`：注入的路由只能靠重启 JVM 撤销。
- 转发是整包缓冲（非流式），超大上传 / 下载注意内存。
- 对称加密模式适合内部工具，不适合当公网网关。

---

## 构建与回归测试

```bash
# 只跑单元测试
mvn -pl arthas-plugin test

# 制品级集成测试：用官方 arthas-bin 真实增强 arthas-core.jar 并 attach 到真实进程
mvn -pl arthas-plugin verify
```

测试覆盖：strict 拦截、`mock --list`、`mock -e` 抛异常、Spring CGLIB mock、Controller 泛型返回 mock、
`springboot --proxy-http` 注入 / 重复注入替换、AES 加解密转发、jar 合并与版本校验、ObjectView Jacoco 过滤。

### 哪些用例是真机回归过的

`verify` 里的集成测试不是打桩：它会真的下载官方 `arthas-bin.zip`、真实合并 `arthas-core.jar`、
真实 attach 到 JVM、真实发 HTTP 请求来验收结果。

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
| strict 未关闭时拒绝安装 | ✓ | ✓ 提示 `options strict false` |
| `springboot --proxy-http`（默认 / 自定义路由） | ✓ | ✓ 真实转发到后端 |
| 同一路由重复注入 | ✓ | ✓ 不报 `Ambiguous mapping`，转发仍可用 |
| `--encrypt` AES 转发 | ✓ | ✓ 客户端解密响应 |
| jar 合并 / 版本校验 | ✓ | ✓ 真实 `arthas-bin.zip` |

当前规模：`mvn -pl arthas-plugin verify` 共 **48 个单测 + 11 个集成测试**，全部通过。

GitHub Actions 也分两层跑，且**集成测试用的是构建出来的 jar 制品本身**：

1. `build` job：`mvn clean package`（含单测）→ 产出 `arthas-plugin-*.jar` + sha256，上传为 artifact；
2. `integration-test` job：下载上一步的 jar → 放进 `arthas-plugin/target/` → `test-compile` → `failsafe:integration-test`
   （真实增强 `arthas-core.jar`、真实 attach、真实 HTTP 断言）→ 解析 `failsafe-reports` 并**强制校验至少 11 个用例、
   0 失败 0 跳过**，报告作为 artifact 上传；
3. `release` job 依赖前两个 job 成功才会发布。


## 常见问题

**`mock` 和官方 `watch` / `tt` 冲突吗？**
不冲突，`mock` 走独立的 ASM 增强 + retransform，不占用 `watch` 的 observer。

**升级 Arthas 怎么办？**
`version.properties` 锁定了 `arthas.spec.version`，合并前会校验目标 `arthas-core.jar` 的
`Specification-Version`，不匹配会直接拒绝，避免塞入不兼容的类。

**已经增强过一次，能重复执行吗？**
可以。第二次会基于 `arthas-core.jar.bak` 合并，不会在增强版上反复叠加。

---

<a id="english"></a>
# English

An **Arthas 4.1.7 extension pack** that ships two pragmatic commands — `mock` and `springboot` — plus an
`ObjectView` tweak that hides Jacoco-injected fields.

- `mock`: change a method's return value, throw an exception, or rewrite its arguments at runtime — no restart, no code change.
- `springboot`: expose the Arthas HTTP console through your Spring MVC app's own port, optionally AES-encrypted.
- Single artifact: `arthas-plugin-0.0.1.jar`. It **patches the official `arthas-core.jar`**.

## Quick start

```bash
unzip arthas-bin.zip -d arthas && cd arthas
java -jar /path/to/arthas-plugin-0.0.1.jar   # replaces arthas-core.jar, keeps arthas-core.jar.bak
./as.sh                                       # or: java -jar arthas-boot.jar
```

Check the banner — `plugin_version` means the patch is live — then disable strict mode for OGNL mocking:

```text
version        4.1.7
plugin_version 0.0.1-SNAPSHOT (2026-12-22 12:54:00 +08:00)

options strict false
```

## mock

Given:

```java
public class OrderService {
    public Order getOrder(long id) { return orderMapper.selectById(id); }
}
```

| Goal | Command |
| --- | --- |
| Return a fake object, skip the body | `mock com.demo.OrderService getOrder -b '#this.returnObj=new com.demo.Order("MOCK-1", 0.01)'` |
| Run the real logic, then replace the result | `mock com.demo.OrderService getOrder -a '#this.returnObj=null'` |
| Fail fast with an exception (body skipped) | `mock com.demo.PayService pay -e 'new java.lang.IllegalStateException("payment failed")'` |
| Throw after the real call | `mock com.demo.PayService pay -a '#this.throwExp=new java.lang.IllegalStateException("failed")'` |
| Build the value from JSON | `mock com.demo.OrderService getOrder -j '{"id":100,"no":"MOCK-100"}' -a '#this.returnObj=#json'` |
| Polymorphic JSON | `mock com.demo.AnimalService load -j '{"@type":"com.demo.Dog","name":"lucky","breed":"corgi"}' -a '#this.returnObj=#json'` |
| Rewrite an argument, keep executing | `mock com.demo.UserService save -j '{"name":"arthas"}' -b '#this.params[0]=#json,#this.skip=false'` |
| Inspect installed rules | `mock --list` |
| Remove one rule | `mock com.demo.OrderService getOrder --clear` |
| Remove everything | `mock --clear-all` |

Notes:

- `-b` runs **before** the method; `#this.skip` defaults to `true`, so the body is skipped unless you set `#this.skip=false`.
- `-a` runs **after** the body; it can replace the return value (`#this.returnObj`) or throw (`#this.throwExp`).
- `-e` must evaluate to a `Throwable`, otherwise you get `mock --exception expression must evaluate to java.lang.Throwable`.
- `-j` converts JSON to the **declared parameter / return type** (generics included) and binds it to `#json` / `#this.json`.
- `--regex` matches both class and method names; escape `$` in nested class names.

Troubleshooting: `No class matched` → verify the class name with `sc`; `No method matched` → verify with `sm`
(abstract/native methods and constructors cannot be mocked); strict errors → run `options strict false` first.

## springboot

```text
springboot --proxy-http
# Route injected successfully: /arthas/** -> 127.0.0.1:8563

springboot --proxy-http --route /debug/arthas/** --target-host 127.0.0.1 --target-port 8563
springboot --proxy-http --encrypt --encrypt-key arthas --encrypt-iv 0123456789abcdef
```

```bash
curl http://127.0.0.1:8080/arthas/
```

Re-injecting the same route is safe: the old mapping is unregistered first, so no `Ambiguous mapping` error.

With `--encrypt`, requests must be AES/CBC/PKCS5Padding ciphertext and responses come back encrypted
(`Content-Type: text/plain;charset=UTF-8`), so a plain browser will not work — bring your own client-side crypto.

Known limits: Spring MVC only (no WebFlux), no `--remove` / `--list` yet (restart the JVM to undo),
buffered (non-streaming) proxying, and symmetric crypto suited to internal tooling rather than a public gateway.

## Build & test

```bash
mvn -pl arthas-plugin test      # unit tests
mvn -pl arthas-plugin verify    # artifact-level integration tests (real arthas-bin, real attach)
```

Coverage: strict-mode rejection, `mock --list`, `mock -e`, Spring CGLIB mocking, generic controller returns,
`springboot --proxy-http` injection & re-injection, AES proxy, jar merge / version checks, ObjectView Jacoco filter.

The integration tests are not stubs: they download the real `arthas-bin.zip`, merge the real `arthas-core.jar`,
attach to a live JVM, and verify behaviour over real HTTP.

CI mirrors this in two stages, and the integration stage runs against **the built jar itself**:

1. `build`: `mvn clean package` (unit tests included) → uploads `arthas-plugin-*.jar` + sha256 as an artifact;
2. `integration-test`: downloads that artifact into `arthas-plugin/target/`, compiles test sources, runs
   `failsafe:integration-test`, then parses `failsafe-reports` and fails unless there are **≥ 11 test cases,
   0 failures, 0 skipped**; reports are uploaded as an artifact;
3. `release` only runs when both jobs succeed. Covered there: `-b`, `-a`, `-e`, `-j` with nested
generics, `@type` polymorphism, argument rewriting with `#this.skip=false`, `--list` / `--clear` / `--clear-all`,
`--regex`, `-v`, strict-mode rejection, `springboot --proxy-http` (default and custom route, re-injection),
`--encrypt` AES round-trip, and jar merge / version validation.

## FAQ

- **Does `mock` conflict with `watch` / `tt`?** No — it does its own ASM enhancement plus retransform.
- **What happens on an Arthas upgrade?** The merger validates `Specification-Version` against
  `version.properties` and refuses to patch a mismatched `arthas-core.jar`.
- **Can I run the jar twice?** Yes — the second run merges from `arthas-core.jar.bak`, never stacking patches.
