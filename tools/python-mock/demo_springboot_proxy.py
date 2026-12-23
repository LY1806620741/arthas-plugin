#!/usr/bin/env python3
"""End-to-end demo: Spring Boot + ``springboot --proxy-http`` + the Python mock.

What it proves, in one run:

1. ``/ext/**`` does not exist in the app before injection      -> 404
2. ``springboot --proxy-http --route /ext/**`` forwards it     -> hits python mock
3. the same endpoint returns different behaviour per trace id  -> case switching
4. an ``--encrypt`` route returns ciphertext                   -> client decrypts
5. ``springboot --remove`` withdraws both routes cleanly        -> 404 again
6. the app's own endpoints keep working the whole time         -> /hello 200

This is the *stand-in* role: the python process is the fake HTTP dependency.
For the *client* role -- driving ``mock`` over the HTTP console -- see
``demo_client_drives_mock.py``.
"""

import argparse
import os
import sys

import aes
from harness import (
    CACHE, ENC_IV, ENC_KEY, ENC_PREFIX, ENC_ROUTE, HERE, PREFIX, REPO, ROUTE,
    App, Mock, arthas, brief, check, ensure_arthas_home, ensure_demo_jar, ensure_plugin_jar,
    failures, free_port, http, http_full, say, step, wait_http,
)

def main(argv=None):
    parser = argparse.ArgumentParser(description="E2E: springboot proxy route -> python mock")
    parser.add_argument("--keep", action="store_true", help="leave the app and mock running for manual poking")
    parser.add_argument("--plugin-jar", help="prebuilt arthas-plugin jar (default: arthas-plugin/target)")
    parser.add_argument("--demo-jar", help="prebuilt demo jar (default: demo/springboot-demo/target)")
    args = parser.parse_args(argv)

    os.makedirs(CACHE, exist_ok=True)
    say("repo      : %s" % REPO)
    say("cache     : %s" % CACHE)

    step("0. 准备制品（首次运行会打包 + 解压 Arthas）")
    plugin_jar = ensure_plugin_jar(args.plugin_jar)
    demo_jar = ensure_demo_jar(args.demo_jar)
    arthas_home = ensure_arthas_home(plugin_jar)
    say("  plugin : %s" % os.path.basename(plugin_jar))
    say("  demo   : %s" % os.path.basename(demo_jar))
    say("  arthas : %s" % arthas_home)

    app_port = free_port()
    telnet_port = free_port()
    app = App(demo_jar, app_port, os.path.join(CACHE, "app.log"))
    mock = None
    try:
        step("1. 启动演示应用（端口 %d）" % app_port)
        body = wait_http(app.url("/hello"), 200)
        check("/hello 可用", "hello from arthas-plugin demo" in body, body.strip())

        step("2. 未注入时 /ext/** 不存在（应用自己的 404）")
        status, _ = http(app.url(PREFIX + "/order/7"), trace="demo-1")
        check("注入前 /ext/order/7 -> 404", status == 404, "status=%d" % status)

        mock = Mock(os.path.join(CACHE, "py-mock.log"))
        say("  python mock 监听 127.0.0.1:%d" % mock.port)

        step("3. 注入转发路由 %s -> python mock" % ROUTE)
        pid = app.process.pid
        code, output = arthas(arthas_home, telnet_port, pid,
                              "springboot --proxy-http --route %s --target-host 127.0.0.1 --target-port %d"
                              % (ROUTE, mock.port),
                              os.path.join(CACHE, "attach-inject.log"))
        injected = "Route injected successfully: %s -> 127.0.0.1:%d" % (ROUTE, mock.port)
        check("注入命令成功", injected in output, brief(output, "Route injected successfully"))

        step("4. 同一个接口，按 trace id 切换 case")
        status, body = http(app.url(PREFIX + "/order/7"), trace="demo-1")
        confirm = status == 200 and "MOCK-demo-1" in body and "REAL-" not in body
        check("trace=demo-1 -> 200 MOCK-demo-1", confirm, body.strip())

        status, body = http(app.url(PREFIX + "/order/7"), trace="regression-abc")
        check("trace=regression-abc -> 503 DOWNSTREAM_UNAVAILABLE",
              status == 503 and "DOWNSTREAM_UNAVAILABLE" in body, "%d %s" % (status, body.strip()))

        status, body = http(app.url(PREFIX + "/order/7"), trace="slow-1")
        check("trace=slow-1 -> SLOW-slow-1", status == 200 and "SLOW-slow-1" in body, body.strip())

        status, body = http(app.url(PREFIX + "/order/7"))
        check("无 trace -> 404 兜底（不会假成功）",
              status == 404 and "PY_MOCK_NO_CASE" in body, "%d %s" % (status, body.strip()))

        status, body = http(app.url(PREFIX + "/anything"), trace="demo-1", headers={"X-Case": "fail"})
        check("header X-Case: fail -> 500 FORCED_FAILURE",
              status == 500 and "FORCED_FAILURE" in body, "%d %s" % (status, body.strip()))

        step("5. 同一套 mock，再挂一条 --encrypt 路由（可选加密）")
        code, output = arthas(arthas_home, telnet_port, pid,
                              "springboot --proxy-http --route %s --target-host 127.0.0.1 --target-port %d"
                              " --encrypt --encrypt-key %s --encrypt-iv %s"
                              % (ENC_ROUTE, mock.port, ENC_KEY, ENC_IV),
                              os.path.join(CACHE, "attach-inject-enc.log"))
        check("注入加密路由 %s" % ENC_ROUTE,
              "Route injected successfully: %s -> 127.0.0.1:%d" % (ENC_ROUTE, mock.port) in output,
              brief(output, "Route injected successfully"))

        status, headers, raw = http_full(app.url(ENC_PREFIX + "/order/7"), trace="demo-1")
        try:
            plain = aes.decrypt_b64(raw, ENC_KEY, ENC_IV).decode("utf-8")
        except Exception as error:  # noqa: BLE001 - surfaced as a failed check
            plain = "解密失败: %r" % (error,)
        looks_base64 = raw.strip() and len(raw.strip()) % 4 == 0 and len(raw.strip()) >= 24
        check("响应体是密文（明文不可见，Base64 形态）",
              "MOCK-demo-1" not in raw and bool(looks_base64),
              raw.strip()[:48] + ("..." if len(raw.strip()) > 48 else ""))
        encryption = str(headers.get("X-Arthas-Proxy-Encrypted", ""))
        check("X-Arthas-Proxy-Encrypted 标出 AES/CBC/PKCS5Padding",
              encryption.startswith("AES"), encryption or "<missing>")
        check("Content-Type 变成 text/plain",
              "text/plain" in str(headers.get("Content-Type", "")), str(headers.get("Content-Type")))
        check("客户端解密后拿到 mock JSON",
              status == 200 and "MOCK-demo-1" in plain, plain.strip())

        payload = '{"pay": "enc-demo"}'
        status, headers, raw = http_full(app.url(ENC_PREFIX + "/echo"), trace="demo-1",
                                        method="POST", headers={"Content-Type": "text/plain"},
                                        data=aes.encrypt_b64(payload, ENC_KEY, ENC_IV).encode("ascii"))
        try:
            plain = aes.decrypt_b64(raw, ENC_KEY, ENC_IV).decode("utf-8")
        except Exception as error:  # noqa: BLE001
            plain = "解密失败: %r" % (error,)
        check("请求体加密 -> mock 收到明文并回显",
              status == 200 and "enc-demo" in plain, plain.strip())

        step("6. 路由台账（两条路由，一明文一密文）")
        code, output = arthas(arthas_home, telnet_port, pid, "springboot --list",
                              os.path.join(CACHE, "attach-list.log"))
        listed = "%s -> 127.0.0.1:%d" % (ROUTE, mock.port)
        check("springboot --list 显示 %s" % ROUTE, listed in output, brief(output, listed))
        listed_enc = "%s -> 127.0.0.1:%d (AES)" % (ENC_ROUTE, mock.port)
        check("springboot --list 标注 (AES)", listed_enc in output, brief(output, listed_enc))
        check("Total: 2", "Total: 2" in output, brief(output, "Total:"))

        step("7. 撤离：--remove 后路由立即消失")
        code, output = arthas(arthas_home, telnet_port, pid, "springboot --remove --route " + ENC_ROUTE,
                              os.path.join(CACHE, "attach-remove-enc.log"))
        check("移除加密路由", "Removed 1 proxy route(s) for %s" % ENC_ROUTE in output, brief(output, "Removed"))
        status, _ = http(app.url(ENC_PREFIX + "/order/7"), trace="demo-1")
        check("撤离后 %s/order/7 -> 404" % ENC_PREFIX, status == 404, "status=%d" % status)

        code, output = arthas(arthas_home, telnet_port, pid, "springboot --remove --route " + ROUTE,
                              os.path.join(CACHE, "attach-remove.log"))
        check("移除明文路由", "Removed 1 proxy route(s) for %s" % ROUTE in output,
              brief(output, "Removed"))

        status, _ = http(app.url(PREFIX + "/order/7"), trace="demo-1")
        check("撤离后 /ext/order/7 -> 404", status == 404, "status=%d" % status)

        status, body = http(app.url("/hello"))
        check("应用自身接口未受影响", "hello from arthas-plugin demo" in body, body.strip())

        step("8. 卸载 Arthas")
        code, output = arthas(arthas_home, telnet_port, pid, "stop", os.path.join(CACHE, "attach-stop.log"), timeout=90)
        check("stop 成功", code == 0, brief(output, "arthas@") or "exit=%d" % code)
    finally:
        if args.keep:
            say("\n--keep 已开启：应用端口 %d，mock 端口 %s 保留运行" % (app_port, mock.port if mock else "-"))
        else:
            if mock:
                mock.stop()
            app.stop()

    say("\n" + "=" * 60)
    if failures:
        say("FAILED (%d): %s" % (len(failures), ", ".join(failures)))
        return 1
    say("ALL CHECKS PASSED")
    return 0


if __name__ == "__main__":
    sys.exit(main())
