# Python 客户端：通过 HTTP 下发 `mock`，再断言应用行为

> English: [README.md](README.md)

测试脚本不该为了装一条 mock 去写 telnet 交互。`springboot --proxy-http --route /arthas/**` 把 Arthas 的 HTTP 控制台
映射到应用端口之后，脚本用一个 base URL 就能同时访问应用和 Arthas，一条用例三步：装规则 → 打应用 → 断言。

只用 Python 标准库，不需要 pip 装任何东西。

## 协议

```text
POST http://127.0.0.1:8080/arthas/api
{"action":"exec","command":"mock --list"}
-> {"body":{"jobStatus":"TERMINATED","results":[{"message":"No active mocks."}]},"state":"SUCCEEDED","sessionId":"..."}
```

| 细节 | 说明 |
| --- | --- |
| 成功信号 | `state == "SUCCEEDED"`；文本在 `results[*].message`（`mock --list` 的整张表在一条 message 里） |
| 会话 | 每次 exec 都是新 `sessionId`，客户端可用 `session_id=` 固定；规则存在目标 JVM，跨会话仍生效 |
| strict | `options strict` 是全局选项，装 OGNL 规则前先发一次（客户端 `strict_off()`） |
| 失败 | 非 `SUCCEEDED` 抛 `ArthasCommandError`（带 state、控制台原文、原始 JSON），HTTP 非 2xx 抛 `RuntimeError`；`someone else is enhancing classes` 自动重试 3 次（每条 0.2s），仍忙才抛 |
| 加密 | 路由带 `--encrypt` 时线上全是 `AES/CBC/PKCS5Padding` 的 Base64 密文，客户端传 key/iv 即可 |

## 用法

```python
from arthas_http_client import ArthasHttpClient

client = ArthasHttpClient("http://127.0.0.1:8080/arthas")   # 路由由 springboot 注入
client.strict_off()

# 同一个方法两条规则，按 traceId 分流
client.install_mock("demo.DemoApplication$OrderService", "load",
                    after="#this.returnObj=null", when='#traceId.startsWith("null-")', trace_id=True)
client.install_mock("demo.DemoApplication$OrderService", "load",
                    exception='new java.lang.IllegalStateException("from-http-client")',
                    when='#traceId.startsWith("boom-")', trace_id=True)

for rule in client.list_rules():      # 结构化：id / target / enabled / when / trace_id
    print(rule["id"], rule["enabled"], rule["when"])
client.disable_rule(client.list_rules()[0]["id"])   # 按 id 关闭整条规则
client.enable_rule(client.list_rules()[0]["id"])    # 再打开
client.remove_rule(client.list_rules()[0]["id"])    # 删除整条规则
client.clear_all()                    # 用完清掉，行为回到真实逻辑
```

加密通道用同一个类，把 key/iv 传进去：

```python
enc = ArthasHttpClient("http://127.0.0.1:8080/diag", key="demo-key", iv="0123456789abcdef")
enc.exec("mock --list")
```

## 文件

| 文件 | 作用 |
| --- | --- |
| `arthas_http_client.py` | 客户端本体：`exec` / `version` / `strict_off` / `install_mock` / `list_mocks` / `clear` / `clear_all` / `list_proxy_routes` / `remove_proxy_route` |
| `demo_client_drives_mock.py` | 端到端：attach 并注入明文 + 密文两条控制台路由 → 通过 HTTP 装两条按 traceId 的规则 → 断言命中/不命中/异常 → `--list` → `--clear-all` → 密文通道 → 由客户端自己撤销路由 → `stop` |
| `test_arthas_http_client.py` | 契约测试 16 个（对着假控制台，不碰 JVM） |
| `aes.py` | 纯标准库 AES-128-CBC（PKCS#5 + Base64），对齐插件 `--encrypt` 的线格式，自带 FIPS-197 / NIST 向量自检 |
| `harness.py` | 演示用的底座：构建、端口、HTTP 请求、`App` 封装、`arthas()` 执行器 |

## 端到端演示（真跑）

```bash
python3 tools/python-mock/demo_client_drives_mock.py     # 需要 PATH 里有 maven 和 JDK
```

首次运行会自己打包插件与演示应用、把 Arthas 解压到 `.cache/python-mock-demo/`（已 gitignore），之后复用。
真实输出摘录：

```text
[PASS] 基线：未装 mock 时返回真实值  -> {"id":7,"no":"REAL-7","amount":99.0}
[PASS] 明文路由 /arthas/**  -> Route injected successfully: /arthas/** -> 127.0.0.1:50149
[PASS] version 通过 HTTP 拿到  -> 4.1.7
[PASS] trace=null-1 -> 命中规则，返回空 Order  -> status=200 body=''
[PASS] trace=other-1 -> 不命中，仍是真实值  -> {"id":7,"no":"REAL-7","amount":99.0}
[PASS] trace=boom-1 -> 500，真实逻辑没跑  -> status=500
[PASS] mock --list 返回 2 条规则  -> ...#load[rule 1/2] [when=#traceId.startsWith("null-"), ...] | ...[rule 2/2]
[PASS] 清空后 trace=null-1 返回真实值  -> {"id":7,"no":"REAL-7","amount":99.0}
[PASS] 响应确实是密文（不是明文 JSON）  -> Z2dvs8Z7iqtgO4QsP6zQN5vwxBQU4E3osIHAp8ckk5T...
[PASS] 撤销后明文通道 404  -> status=404
ALL CHECKS PASSED
```

## 可选加密（`--encrypt`）

插件的加密模式是 `AES/CBC/PKCS5Padding` + Base64：key/iv 按 UTF-8 编码后补零/截断到 16 字节，默认 key `arthas`、
默认 iv `0123456789abcdef`；响应头带 `X-Arthas-Proxy-Encrypted: AES/CBC/PKCS5Padding`，`Content-Type` 变成
`text/plain;charset=UTF-8`，请求体也必须是密文。测试环境通常没有 pycryptodome，所以仓库里带了一份纯标准库实现：

```python
import sys; sys.path.insert(0, "tools/python-mock")
import aes

plain = aes.decrypt_b64(cipher_text, "demo-key", "0123456789abcdef")
cipher_text = aes.encrypt_b64('{"action":"exec","command":"mock --list"}', "demo-key", "0123456789abcdef")
```

```bash
python3 tools/python-mock/aes.py
# aes self-check ok (FIPS-197 + NIST SP 800-38A + base64 round trip)
```

## 契约测试

```bash
python3 tools/python-mock/test_arthas_http_client.py -v
```

16 个用例覆盖：请求信封与 `/api` 路径、`sessionId` 透传、多段 message 拼接、空规则列表、`FAILED` 状态抛错文案、
HTTP 502、`install_mock` 生成的命令行（`--when` / `--regex` / `-e` / `-j` / `-b` 组合）、表达式混用引号时拒绝拼接、
`clear` / `clear_all` / `springboot --list` 解析与 `--remove`、加密往返（含错 key 时 400 显式报错）。
