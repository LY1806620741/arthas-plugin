# Python client: install `mock` rules over HTTP, then assert the app

> 中文: [README.zh-CN.md](README.zh-CN.md)

A test script should not have to speak telnet to install one mock. Once
`springboot --proxy-http --route /arthas/**` maps the Arthas HTTP console onto the application port, one base URL
serves both the app and Arthas, and a case is three steps: install, hit the app, assert.

Standard library only — nothing to `pip install`.

## Protocol

```text
POST http://127.0.0.1:8080/arthas/api
{"action":"exec","command":"mock --list"}
-> {"body":{"jobStatus":"TERMINATED","results":[{"message":"No active mocks."}]},"state":"SUCCEEDED","sessionId":"..."}
```

| Detail | Meaning |
| --- | --- |
| Success signal | `state == "SUCCEEDED"`; the text lives in `results[*].message` (the whole `mock --list` table arrives as one message) |
| Sessions | every exec gets a fresh `sessionId`; the client can pin one with `session_id=`; rules live in the target JVM and survive across sessions |
| strict | `options strict` is a global option — send it once before installing OGNL mocks (client: `strict_off()`) |
| Failures | a non-`SUCCEEDED` state raises `ArthasCommandError` (state, console text, raw JSON); a non-2xx HTTP status raises `RuntimeError`; a busy session (`someone else is enhancing classes`) is retried 3x at 0.2s, then raised |
| Encryption | with `--encrypt` the wire carries Base64 `AES/CBC/PKCS5Padding` only; pass key/iv to the client |

## Usage

```python
from arthas_http_client import ArthasHttpClient

client = ArthasHttpClient("http://127.0.0.1:8080/arthas")   # route injected by springboot
client.strict_off()

# one method, two rules, routed by trace id
client.install_mock("demo.DemoApplication$OrderService", "load",
                    after="#this.returnObj=null", when='#traceId.startsWith("null-")', trace_id=True)
client.install_mock("demo.DemoApplication$OrderService", "load",
                    exception='new java.lang.IllegalStateException("from-http-client")',
                    when='#traceId.startsWith("boom-")', trace_id=True)

for rule in client.list_rules():   # structured: id / target / enabled / when / trace_id
    print(rule["id"], rule["enabled"], rule["when"])
client.disable_rule(client.list_rules()[0]["id"])   # whole rule off
client.enable_rule(client.list_rules()[0]["id"])    # back on
client.remove_rule(client.list_rules()[0]["id"])    # delete the rule
client.clear_all()                # drop the rules, behaviour is real again
```

The encrypted route is the same class with a key:

```python
enc = ArthasHttpClient("http://127.0.0.1:8080/diag", key="demo-key", iv="0123456789abcdef")
enc.exec("mock --list")
```

## Files

| File | Purpose |
| --- | --- |
| `arthas_http_client.py` | The client: `exec` / `version` / `strict_off` / `install_mock` / `list_mocks` / `clear` / `clear_all` / `list_proxy_routes` / `remove_proxy_route` |
| `demo_client_drives_mock.py` | End-to-end: attach and inject plain + encrypted console routes, install two trace-routed rules over HTTP, assert hit / miss / exception, `--list`, `--clear-all`, encrypted console, revoke routes through the client, `stop` |
| `test_arthas_http_client.py` | 14 contract tests against a fake console, no JVM involved |
| `aes.py` | Pure-stdlib AES-128-CBC (PKCS#5 + Base64) matching the plugin's `--encrypt` wire format, with FIPS-197 / NIST self-checks |
| `harness.py` | Plumbing for the demo: build helpers, ports, HTTP requests, the `App` wrapper, the `arthas()` runner |

## End-to-end demo (really runs)

```bash
python3 tools/python-mock/demo_client_drives_mock.py     # needs maven + a JDK on PATH
```

The first run builds the plugin and the demo app and unpacks Arthas into `.cache/python-mock-demo/` (gitignored),
then reuses it. Real output, excerpted:

```text
[PASS] baseline: no mock yet, real value  -> {"id":7,"no":"REAL-7","amount":99.0}
[PASS] plain route /arthas/**  -> Route injected successfully: /arthas/** -> 127.0.0.1:50149
[PASS] version over HTTP  -> 4.1.7
[PASS] trace=null-1 hits the rule, empty Order  -> status=200 body=''
[PASS] trace=other-1 misses, still real  -> {"id":7,"no":"REAL-7","amount":99.0}
[PASS] trace=boom-1 -> 500, real logic never ran  -> status=500
[PASS] mock --list returns 2 rules  -> ...#load[rule 1/2] [when=#traceId.startsWith("null-"), ...] | ...[rule 2/2]
[PASS] after clear, trace=null-1 returns the real value  -> {"id":7,"no":"REAL-7","amount":99.0}
[PASS] the response really is ciphertext  -> Z2dvs8Z7iqtgO4QsP6zQN5vwxBQU4E3osIHAp8ckk5T...
[PASS] plain route is 404 after removal  -> status=404
ALL CHECKS PASSED
```

## Optional encryption (`--encrypt`)

The plugin uses `AES/CBC/PKCS5Padding` + Base64: key/iv are UTF-8, zero-padded or truncated to 16 bytes, default key
`arthas`, default iv `0123456789abcdef`. Responses carry `X-Arthas-Proxy-Encrypted: AES/CBC/PKCS5Padding` and
`Content-Type: text/plain;charset=UTF-8`; the request body must be ciphertext too. Test environments rarely have
pycryptodome, so a stdlib implementation ships here:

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

## Contract tests

```bash
python3 tools/python-mock/test_arthas_http_client.py -v
```

16 cases cover: the request envelope and `/api` path, `sessionId` pass-through, joining several messages, an empty rule
list, `FAILED` state with the console's wording, HTTP 502, the command strings `install_mock` builds (`--when` /
`--regex` / `-e` / `-j` / `-b` combinations), refusing expressions that mix quote styles, `clear` / `clear_all` /
`springboot --list` parsing and `--remove`, and the encryption round trip (including a wrong key answered with 400).
