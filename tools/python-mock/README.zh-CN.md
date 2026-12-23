# Python mock：JVM 增强不可用时的 HTTP 层兜底

> English: [README.md](README.md)

`mock` 命令靠**改字节码**生效，所以它必须有一条能用的 attach + retransform 通道。当这条通道在测试环境里不可用时（容器没有 attach 权限、`-XX:+DisableAttachMechanism`、native image、目标方法 `final`/被内联/构造器/接口 default 改不动），本目录提供一个**零依赖**的替身：把造假数据的位置从「方法」上移一层，挪到「HTTP」。

只用 Python 标准库，不需要 pip 装任何东西。

## 两个脚本

| 文件 | 作用 |
| --- | --- |
| `mock_server.py` | 独立可运行的 mock HTTP 服务，按路径 / 方法 / traceId / header 分流，改 `cases.json` 即时生效 |
| `cases.json` | 用例定义：命中哪条返回什么，未命中给什么 |
| `demo_springboot_proxy.py` | 端到端演示：起演示应用 → 起 mock → `springboot --proxy-http` 注入 `/ext/**` → 按 trace 验证 → `--remove` 撤离 → `stop` |
| `test_mock_server.py` | 契约测试（11 个用例，纯 Python，不碰 JVM）——JVM 完全不可用时，这是你还能留住的那部分回归 |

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

## 端到端演示（真跑）

```bash
python3 tools/python-mock/demo_springboot_proxy.py
```

它会依次打印 7 步，全部真实请求：

```text
=== 1. 启动演示应用（端口 42689）
  [PASS] /hello 可用  -> hello from arthas-plugin demo
=== 2. 未注入时 /ext/** 不存在（应用自己的 404）
  [PASS] 注入前 /ext/order/7 -> 404  -> status=404
=== 3. 注入转发路由 /ext/** -> python mock
  [PASS] 注入命令成功  -> Route injected successfully: /ext/** -> 127.0.0.1:38073
=== 4. 同一个接口，按 trace id 切换 case
  [PASS] trace=demo-1 -> 200 MOCK-demo-1  -> {"id": 7, "no": "MOCK-demo-1", "amount": 0.01, "source": "python-mock"}
  [PASS] trace=regression-abc -> 503 DOWNSTREAM_UNAVAILABLE
  [PASS] trace=slow-1 -> SLOW-slow-1
  [PASS] 无 trace -> 404 兜底（不会假成功）
  [PASS] header X-Case: fail -> 500 FORCED_FAILURE
=== 5. 路由台账
  [PASS] springboot --list 显示 /ext/**
=== 6. 撤离：--remove 后 /ext/** 立即消失
  [PASS] remove 成功  -> Removed 1 proxy route(s) for /ext/**.
  [PASS] 撤离后 /ext/order/7 -> 404
  [PASS] 应用自身接口未受影响
=== 7. 卸载 Arthas
  [PASS] stop 成功
ALL CHECKS PASSED
```

首次运行会自己打包插件与演示应用、把 Arthas 解压到 `.cache/python-mock-demo/`（已 gitignore），之后复用。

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

11 个用例覆盖：前缀分流、正则分流、未命中兜底、header 强制失败、`traceparent` 解析、方法白名单、`HEAD` 无 body、非法 `status`/正则的加载期校验、用例顺序稳定性。
