# Python 工具：用 HTTP 客户端下发 `mock`，以及 JVM 改不动时的 HTTP 替身

> English: [README.md](README.md)

同一个目录，两个互不依赖的角色：

| 角色 | 什么时候用 | 入口 |
| --- | --- | --- |
| **客户端（主用）** | 想让测试脚本通过 HTTP 下发 `mock` 规则、再断言应用行为——不用 telnet，不用脚本化 CLI | `arthas_http_client.py` / `demo_client_drives_mock.py` |
| **替身** | 那个环境根本改不了字节码，只能把造假数据从「方法」上移到「HTTP」 | `mock_server.py` / `demo_springboot_proxy.py` |

## 角色一：客户端——通过 HTTP 下发 mock

`springboot --proxy-http --route /arthas/**` 把 Arthas 的 HTTP 控制台映射到应用端口，于是测试脚本用一个 base URL
就能同时访问应用和 Arthas：

```text
POST http://127.0.0.1:8080/arthas/api
{"action":"exec","command":"mock --list"}
-> {"body":{"jobStatus":"TERMINATED","results":[{"message":"No active mocks."}]},"state":"SUCCEEDED"}
```

`state == "SUCCEEDED"` 是成功信号，`results[*].message` 是控制台原文，每次 `exec` 都会拿到新的 `sessionId`
（客户端可用 `session_id=` 固定一个；不过 `mock` 规则存在目标 JVM 里，跨会话依然生效；`options strict` 是全局
选项，装 OGNL 规则前要先发一次）。

```python
from arthas_http_client import ArthasHttpClient

client = ArthasHttpClient("http://127.0.0.1:8080/arthas")
client.strict_off()
client.install_mock("demo.DemoApplication$OrderService", "load",
                    after="#this.returnObj=null", when='#trace.startsWith("null-")')
assert client.list_mocks()                     # 规则行，含 when / strict
client.clear_all()
```

| 文件 | 作用 |
| --- | --- |
| `arthas_http_client.py` | 客户端本体：`exec` / `version` / `strict_off` / `install_mock` / `list_mocks` / `clear` / `clear_all` / `list_proxy_routes` / `remove_proxy_route`，支持线上加密 |
| `demo_client_drives_mock.py` | 端到端：attach 并注入明文 + 密文两条控制台路由 → 通过 HTTP 装两条按 traceId 的规则 → 断言命中/不命中/异常 → `--list` → `--clear-all` → 走密文通道 → 由客户端自己撤销路由 → `stop` |
| `test_arthas_http_client.py` | 契约测试 14 个（对着假控制台）：请求信封、固定 session、多段 message 拼接、`FAILED` 状态、HTTP 502、生成的命令串、加密往返 |

加密通道（`/diag/** --encrypt`）用同一个客户端，传 key 即可，线上全部是 `AES/CBC/PKCS5Padding` 的 Base64 密文，
详见[可选加密](#可选加密-encrypt)。

```bash
python3 tools/python-mock/test_arthas_http_client.py -v
python3 tools/python-mock/demo_client_drives_mock.py      # 需要 PATH 里有 maven 和 JDK
```

## 角色二：替身——在 HTTP 边界造假

`mock` 命令靠**改字节码**生效，所以它必须有一条能用的 attach + retransform 通道。当这条通道在测试环境里不可用时（容器没有 attach 权限、`-XX:+DisableAttachMechanism`、native image、目标方法 `final`/被内联/构造器/接口 default 改不动），本目录提供一个**零依赖**的替身：把造假数据的位置从「方法」上移一层，挪到「HTTP」。

只用 Python 标准库，不需要 pip 装任何东西。

## 两个脚本

| 文件 | 作用 |
| --- | --- |
| `mock_server.py` | 独立可运行的 mock HTTP 服务，按路径 / 方法 / traceId / header 分流，改 `cases.json` 即时生效 |
| `cases.json` | 用例定义：命中哪条返回什么，未命中给什么 |
| `demo_springboot_proxy.py` | 端到端演示：起演示应用 → 起 mock → `springboot --proxy-http` 注入 `/ext/**` → 按 trace 验证 → `--remove` 撤离 → `stop` |
| `aes.py` | 纯标准库 AES-128-CBC（PKCS#5 + Base64），对齐插件 `--encrypt` 的线格式，自带 FIPS-197 / NIST 向量自检 |
| `test_mock_server.py` | 契约测试（19 个用例，纯 Python，不碰 JVM）——JVM 完全不可用时，这是你还能留住的那部分回归 |
| `harness.py` | 两个演示共用的底座：构建、HTTP 请求、`App` / `Mock` 封装、`arthas()` 执行器 |

## 用法一：独立跑 mock 服务

```bash
python3 tools/python-mock/mock_server.py --port 19090
# cases: demo-order-ok, regression-downstream-503, slow-downstream, case-header-forced-failure
# LISTENING 127.0.0.1:19090

curl -s 'http://127.0.0.1:19090/order/7' -H 'X-Trace-Id: demo-1'
# {"id": 7, "no": "MOCK-demo-1", "amount": 0.01, "source": "python-mock"}

curl -s -o /dev/null -w '%{http_code}\n' 'http://127.0.0.1:19090/order/7' -H 'X-Trace-Id: regression-abc'
# 503
```

## 用法二：接到 Spring Boot 上（两种接法）

**A. 配置外置（完全不需要 Arthas）**：把应用的下游地址指向 mock。

```bash
java -jar app.jar -Ddownstream.base-url=http://127.0.0.1:19090
```

**B. 路由注入（能 attach，但 `mock` 改不动目标方法）**：应用代码不动，用 `springboot` 命令把某个前缀整体转给 mock。

```bash
java -jar arthas-boot.jar --telnet-port 3658 -c \
  'springboot --proxy-http --route /ext/** --target-host 127.0.0.1 --target-port 19090'
```

注意：`--route /ext/**` 会**剥掉前缀**，所以 `GET /ext/order/7` 到 mock 这边是 `GET /order/7`。

## 用例文件怎么写

规则按文件顺序匹配，**第一条命中就返回**，都没命中走 `default`（默认 404，让"意外的调用"直接暴露而不是假装成功）。

```json
{
  "cases": [
    {
      "name": "demo-order-ok",
      "when": {
        "path_regex": "^/order/\\d+$",
        "methods": ["GET"],
        "trace_prefix": "demo-"
      },
      "response": {
        "status": 200,
        "json": { "no": "MOCK-${traceId}", "amount": 0.01 }
      }
    }
  ],
  "default": { "name": "no-case-matched", "response": { "status": 404, "json": { "code": "PY_MOCK_NO_CASE" } } }
}
```

`when` 支持的字段：

| 字段 | 含义 |
| --- | --- |
| `path_regex` | 对 path（不含 query）做 `re.search` |
| `methods` | 方法白名单，如 `["GET","POST"]` |
| `trace_prefix` | traceId 前缀匹配，空 traceId 不会命中 |
| `trace_regex` | traceId 正则匹配 |
| `headers` | 精确 header 匹配，如 `{"X-Case":"fail"}` |

`response` 支持 `status` / `json` / `text` / `headers` / `delay_ms`；文本和 json 里可用 `${traceId}` `${path}` `${method}` `${query}` 占位符回显。

traceId 默认取 `X-Trace-Id`，也认 W3C 的 `traceparent` 和 B3 的 `X-B3-TraceId`；换 header 名用 `--trace-header`。
请求体也能用：`${body}` 会展开成收到的明文 body（POST/PUT 都有，JSON 里会被正确转义）。

## 端到端演示（真跑）

```bash
python3 tools/python-mock/demo_springboot_proxy.py
```

它会依次打印 8 步，全部真实请求：

```text
=== 1. 启动演示应用（端口 48973）
  [PASS] /hello 可用  -> hello from arthas-plugin demo
=== 2. 未注入时 /ext/** 不存在（应用自己的 404）
  [PASS] 注入前 /ext/order/7 -> 404  -> status=404
=== 3. 注入转发路由 /ext/** -> python mock
  [PASS] 注入命令成功  -> Route injected successfully: /ext/** -> 127.0.0.1:42537
=== 4. 同一个接口，按 trace id 切换 case
  [PASS] trace=demo-1 -> 200 MOCK-demo-1  -> {"id": 7, "no": "MOCK-demo-1", "amount": 0.01, "source": "python-mock"}
  [PASS] trace=regression-abc -> 503 DOWNSTREAM_UNAVAILABLE
  [PASS] trace=slow-1 -> SLOW-slow-1
  [PASS] 无 trace -> 404 兜底（不会假成功）
  [PASS] header X-Case: fail -> 500 FORCED_FAILURE
=== 5. 同一套 mock，再挂一条 --encrypt 路由（可选加密）
  [PASS] 注入加密路由 /enc/**  -> Route injected successfully: /enc/** -> 127.0.0.1:42537
  [PASS] 响应体是密文（明文不可见，Base64 形态）  -> ZjFNms0xDpfG5SGM9suF1kBFoSfWztSx+lJM6q/nLsDbXX1J...
  [PASS] X-Arthas-Proxy-Encrypted 标出 AES/CBC/PKCS5Padding  -> AES/CBC/PKCS5Padding
  [PASS] Content-Type 变成 text/plain  -> text/plain;charset=UTF-8
  [PASS] 客户端解密后拿到 mock JSON  -> {"id": 7, "no": "MOCK-demo-1", "amount": 0.01, "source": "python-mock"}
  [PASS] 请求体加密 -> mock 收到明文并回显  -> {"echo": "{\"pay\": \"enc-demo\"}", "traceId": "demo-1", "source": "python-mock"}
=== 6. 路由台账（两条路由，一明文一密文）
  [PASS] springboot --list 显示 /ext/**  -> /ext/** -> 127.0.0.1:42537 (plain)
  [PASS] springboot --list 标注 (AES)  -> /enc/** -> 127.0.0.1:42537 (AES)
  [PASS] Total: 2
=== 7. 撤离：--remove 后路由立即消失
  [PASS] 移除加密路由  -> Removed 1 proxy route(s) for /enc/**.
  [PASS] 撤离后 /enc/order/7 -> 404
  [PASS] 移除明文路由  -> Removed 1 proxy route(s) for /ext/**.
  [PASS] 撤离后 /ext/order/7 -> 404
  [PASS] 应用自身接口未受影响
=== 8. 卸载 Arthas
  [PASS] stop 成功
ALL CHECKS PASSED
```

首次运行会自己打包插件与演示应用、把 Arthas 解压到 `.cache/python-mock-demo/`（已 gitignore），之后复用。

## 可选加密（`--encrypt`）

插件的加密模式是 `AES/CBC/PKCS5Padding` + Base64：key/iv 按 UTF-8 编码后补零/截断到 16 字节，默认 key `arthas`、
默认 iv `0123456789abcdef`；响应头带 `X-Arthas-Proxy-Encrypted: AES/CBC/PKCS5Padding`，`Content-Type` 变成
`text/plain;charset=UTF-8`。**请求体也必须是密文**，代理会先解开再转发。

`aes.py` 是配套的纯标准库实现（测试环境通常没有 pycryptodome）：

```python
import sys; sys.path.insert(0, "tools/python-mock")
import aes

KEY, IV = "demo-key", "0123456789abcdef"
cipher_text = aes.encrypt_b64('{"pay": "enc-demo"}', KEY, IV)   # 作为请求体
plain = aes.decrypt_b64(response_text, KEY, IV)                # 解响应
```

自己先验证一遍算法实现（不需要 JVM）：

```bash
python3 tools/python-mock/aes.py
# aes self-check ok (FIPS-197 + NIST SP 800-38A + base64 round trip)
```

端到端 demo 会额外注入一条 `/enc/**` 加密路由，用上面这套代码解真实插件的响应——两侧互通是被真实跑过的，不是推断。

## 和 `mock` 命令怎么选

| | `mock` 命令 | Python mock |
| --- | --- | --- |
| 生效层级 | 方法调用（OGNL 改返回值/入参/异常） | HTTP 边界 |
| 需要 attach + retransform | 需要 | 接法 A 不需要，接法 B 只需要 attach |
| 能改的东西 | 任意 Java 方法，含私有/静态 | 只影响走 HTTP 的调用 |
| case 分流 | `--when` + `#trace`（OGNL 表达式） | JSON 里的 prefix / regex / header |
| 改一条规则的成本 | 敲一条命令，即时生效 | 改 `cases.json`（热加载）或重启进程 |
| 典型适用 | 单测式的精确打桩、验证降级分支 | 依赖服务整体替身、JVM 改不动时 |

判断口径：**能改字节码就用 `mock`（更精确）；改不动或者要替掉整个下游，就用这里的 HTTP 替身**。两者不冲突，也可以同时用。

## 契约测试

```bash
python3 tools/python-mock/test_mock_server.py -v
```

19 个用例覆盖：前缀分流、正则分流、未命中兜底、header 强制失败、`traceparent` 解析、方法白名单、`HEAD` 无 body、`${body}` 回显（含引号转义）、非法 `status`/正则的加载期校验、用例顺序稳定性，以及 AES 的 FIPS-197 / NIST SP 800-38A 向量、16 字节 key 归一化、PKCS#5 填充与错误 key 的显式报错。
