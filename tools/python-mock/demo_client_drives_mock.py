#!/usr/bin/env python3
"""End-to-end demo: Python as the *client* -- install mocks over HTTP, then assert.

The chain under test:

    python client  --HTTP-->  app port  --proxy route-->  Arthas console  --mock-->  target JVM
    python client  --HTTP-->  app endpoint  -->  mocked / real behaviour per trace id

Nothing here shells out to Arthas once the routes are in place: every ``mock``
command after step 2 travels as JSON over HTTP (encrypted on the ``/diag/**``
route), and every verification is a plain HTTP request against the app.

Steps:

1. start the demo app, baseline ``/order/7`` -> ``REAL-7``
2. attach once to inject ``/arthas/**`` (plain) and ``/diag/**`` (AES) to the console
3. over plain HTTP: ``version``, ``options strict false``
4. over plain HTTP: install two rules, verify per-trace behaviour, ``mock --list``
5. over plain HTTP: ``mock --clear-all``, behaviour restored
6. over AES HTTP (``/diag/**``): same console works with ciphertext on the wire
7. revoke both routes *through the client*, then stop Arthas

    python3 tools/python-mock/demo_client_drives_mock.py
"""

import argparse
import re
import os
import sys

import aes
from arthas_http_client import ArthasHttpClient
from harness import (
    CACHE, App, arthas, brief, check, ensure_arthas_home, ensure_demo_jar, ensure_plugin_jar,
    failures, free_port, http, http_full, say, step, wait_http,
)

CONSOLE_ROUTE = "/arthas/**"
CONSOLE_PREFIX = "/arthas"
ENC_CONSOLE_ROUTE = "/diag/**"
ENC_CONSOLE_PREFIX = "/diag"
KEY, IV = "demo-key", "0123456789abcdef"
TARGET = "demo.DemoApplication$OrderService"
ANIMAL_TARGET = "demo.DemoApplication$AnimalService"
DOG_JSON = '{"@type":"demo.DemoApplication$Dog","name":"lucky","breed":"corgi"}'
ANIMAL_RESULT_JSON = ('{"@type":"demo.DemoApplication$AnimalResult","code":"MOCK","items":['
                      '{"@type":"demo.DemoApplication$Dog","name":"nested-dog","breed":"shiba"},'
                      '{"@type":"demo.DemoApplication$Cat","name":"nested-cat","indoor":true}]}')


def read_app_log():
    try:
        with open(os.path.join(CACHE, "client-app.log"), "r", encoding="utf-8", errors="replace") as handle:
            return handle.read()
    except OSError:
        return ""


def main(argv=None):
    parser = argparse.ArgumentParser(description="E2E: python client drives mock over HTTP")
    parser.add_argument("--plugin-jar", help="prebuilt arthas-plugin jar (default: arthas-plugin/target)")
    parser.add_argument("--demo-jar", help="prebuilt demo jar (default: demo/springboot-demo/target)")
    parser.add_argument("--keep", action="store_true", help="leave the app running for manual poking")
    args = parser.parse_args(argv)

    os.makedirs(CACHE, exist_ok=True)
    say("repo      : %s" % os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))))

    step("0. 准备制品")
    plugin_jar = ensure_plugin_jar(args.plugin_jar)
    demo_jar = ensure_demo_jar(args.demo_jar)
    arthas_home = ensure_arthas_home(plugin_jar)

    app_port, telnet_port, http_port = free_port(), free_port(), free_port()
    app = App(demo_jar, app_port, os.path.join(CACHE, "client-app.log"))
    try:
        step("1. 启动演示应用（端口 %d）" % app_port)
        wait_http(app.url("/hello"), 200)
        status, body = http(app.url("/order/7"), trace="whatever")
        check("基线：未装 mock 时返回真实值", status == 200 and "REAL-7" in body, body.strip())

        step("2. 一次 attach：把控制台接到应用端口（明文 + 密文两条路由，端口自动探测）")
        pid = app.process.pid
        code, output = arthas(arthas_home, telnet_port, pid,
                              "mock --serve --serve-route %s;"
                              "mock --serve --serve-route %s --encrypt --encrypt-secret %s:%s"
                              % (CONSOLE_ROUTE, ENC_CONSOLE_ROUTE, KEY, IV),
                              os.path.join(CACHE, "client-attach.log"), http_port=http_port)
        check("明文路由 %s" % CONSOLE_ROUTE,
              "Console route ready: %s -> 127.0.0.1:%d (spring-mvc, plain)" % (CONSOLE_ROUTE, http_port) in output,
              brief(output, "Console route ready"))
        encrypted_injected = ("Console route ready: %s -> 127.0.0.1:%d (spring-mvc, AES" %
                              (ENC_CONSOLE_ROUTE, http_port))
        check("密文路由 %s (AES)" % ENC_CONSOLE_ROUTE, encrypted_injected in output,
              brief(output, encrypted_injected))

        client = ArthasHttpClient(app.url(CONSOLE_PREFIX), timeout=40)
        step("3. 客户端走 HTTP 发命令：version + 关 strict")
        version = client.version()
        check("version 通过 HTTP 拿到", version.startswith("4.1."), version)
        check("options strict false", client.strict_off().ok)

        step("4. 客户端下发 mock 规则，再按 traceId 验证")
        detection = client.detect_trace_id()
        check("mock --trace-id 能探测 traceId 来源", "MDC(slf4j)" in detection.text, detection.text.replace("\n", " | "))
        installed = client.install_mock(TARGET, "load", after="#this.returnObj=null",
                                        when='#traceId.startsWith("null-")', trace_id=True)
        check("规则 1 真的装上了", "Mock installed." in installed.text, installed.text.replace("\n", " "))
        status, body = http(app.url("/order/7"), trace="null-1")
        check("trace=null-1 -> 命中规则，返回空 Order", status == 200 and "REAL-7" not in body,
              "status=%d body=%r" % (status, body.strip()))

        status, body = http(app.url("/order/7"), trace="other-1")
        check("trace=other-1 -> 不命中，仍是真实值", status == 200 and "REAL-7" in body, body.strip())

        installed = client.install_mock(TARGET, "load",
                                        exception='new java.lang.IllegalStateException("from-http-client")',
                                        when='#traceId.startsWith("boom-")', trace_id=True)
        check("规则 2 真的装上了", "Mock installed." in installed.text, installed.text.replace("\n", " "))
        status, body = http(app.url("/order/7"), trace="boom-1")
        # Spring hides the exception message behind Tomcat's error page, so read the app log for the proof
        app_log = ""
        try:
            with open(os.path.join(CACHE, "client-app.log"), "r", encoding="utf-8", errors="replace") as handle:
                app_log = handle.read()
        except OSError:
            pass
        check("trace=boom-1 -> 500，真实逻辑没跑",
              status == 500 and "REAL-7" not in body, "status=%d" % status)
        check("异常类型与 message 出现在应用日志里（来自 HTTP 下发的规则）",
              "java.lang.IllegalStateException: from-http-client" in app_log,
              "java.lang.IllegalStateException: from-http-client")

        rules = client.list_mocks()
        check("mock --list 返回 2 条规则", len(rules) == 2, " | ".join(rules))
        check("规则里带 when 条件",
              all("when=" in rule for rule in rules) and any("null-" in rule for rule in rules)
              and any("boom-" in rule for rule in rules), " | ".join(rules))
        check("规则里带 strict=false", all("strict=false" in rule for rule in rules), " | ".join(rules))
        check("只有开启的规则带 traceId=on 标记",
              all("traceId=on" in rule for rule in rules), " | ".join(rules))

        duplicate = client.install_mock(TARGET, "load", after="#this.returnObj=null",
                                        when='#traceId.startsWith("null-")', trace_id=True)
        check("同一条规则再下发一次 -> already exists（不新增）",
              "already exists" in duplicate.text, duplicate.text.replace("\n", " "))
        check("重复下发后规则仍是 2 条", len(client.list_mocks()) == 2,
              " | ".join(client.list_mocks()))

        step("4b. fat jar 下用 -j + @type 造对象（早期会因 Jackson 双加载报 500）")
        first = client.install_mock(ANIMAL_TARGET, "load",
                                    json_body=DOG_JSON, after="#this.returnObj=#json")
        check("@type 单层规则装上了", "Mock installed." in first.text, first.text.replace("\n", " "))
        status, body = http(app.url("/animal"))
        check("/animal 返回我们注入的 Dog 而不是真实值",
              status == 200 and "lucky" in body and "corgi" in body and "real-dog" not in body,
              "status=%d body=%r" % (status, body.strip()))

        second = client.install_mock(ANIMAL_TARGET, "loadAll", json_body=ANIMAL_RESULT_JSON,
                                     after="#this.returnObj=#json")
        check("@type 嵌套规则装上了", "Mock installed." in second.text, second.text.replace("\n", " "))
        status, body = http(app.url("/animal/list"))
        check("/animal/list 返回嵌套 Dog/Cat（容器元素都带 @type）",
              status == 200 and "nested-dog" in body and "nested-cat" in body and "REAL" not in body,
              "status=%d body=%r" % (status, body.strip()))

        app_log = read_app_log()
        for marker in ("VerifyError", "IllegalAccessError", "NoClassDefFoundError", "LinkageError"):
            check("应用日志里没有 %s（桥接只暴露 bootstrap 上的两个类）" % marker, marker not in app_log,
                  "%d 次出现" % app_log.count(marker))
        check("应用看不到 arthas 的实现类（只有 bridge 包对外可见）",
              "com/taobao/arthas/core/command/monitor200/MockCommand" not in app_log,
              "MockCommand 不应出现在应用侧链接错误里")

        for response in (first, second):
            matched = re.search(r"Rule #(\d+)", response.text)
            if matched:
                client.exec("mock --remove " + matched.group(1))
        check("4b 的两条规则已按 id 撤干净",
              not any("AnimalService" in line for line in client.list_mocks()), "")

        step("5. 按规则 id 关闭 / 打开 / 删除整条规则（不重装）")
        rules = client.list_rules()
        check("HTTP 返回的规则带 id", all(rule["id"] for rule in rules),
              " | ".join(str(rule["id"]) for rule in rules))
        first_id = rules[0]["id"]
        check("--disable 生效", "disabled." in client.disable_rule(first_id).text,
              client.list_rules()[0]["line"])
        status, body = http(app.url("/order/7"), trace="null-1")
        check("关闭后该规则不再命中，回真实值", status == 200 and "REAL-7" in body, body.strip())
        check("--list 里能看到 enabled=false",
              any(rule["id"] == first_id and rule["enabled"] is False for rule in client.list_rules()),
              client.list_rules()[0]["line"])
        client.enable_rule(first_id)
        status, body = http(app.url("/order/7"), trace="null-1")
        check("打开后规则重新生效", status == 200 and "REAL-7" not in body, "status=%d" % status)
        check("--remove 生效", "removed." in client.remove_rule(first_id).text,
              client.list_rules()[0]["line"] if client.list_rules() else "<empty>")
        status, body = http(app.url("/order/7"), trace="null-1")
        check("删除后该规则不再命中", status == 200 and "REAL-7" in body, body.strip())

        step("6. 客户端清理，行为回到真实逻辑")
        client.clear_all()
        check("mock --list 变空", client.list_mocks() == [])
        status, body = http(app.url("/order/7"), trace="null-1")
        check("清空后 trace=null-1 返回真实值", status == 200 and "REAL-7" in body, body.strip())
        status, body = http(app.url("/order/7"), trace="boom-1")
        check("清空后 trace=boom-1 不再抛异常", status == 200 and "REAL-7" in body, body.strip())

        step("7. 同一条链路走密文（/diag/** --encrypt）")
        encrypted_client = ArthasHttpClient(app.url(ENC_CONSOLE_PREFIX), key=KEY, iv=IV, timeout=40)
        check("密文通道 version", encrypted_client.version().startswith("4.1."), encrypted_client.version())
        check("密文通道 mock --list", encrypted_client.list_mocks() == [])

        payload = aes.encrypt_b64('{"action":"exec","command":"mock --list"}', KEY, IV).encode("ascii")
        status, headers, raw = http_full(app.url(ENC_CONSOLE_PREFIX + "/api"), method="POST",
                                         headers={"Content-Type": "text/plain;charset=UTF-8"}, data=payload)
        check("响应确实是密文（不是明文 JSON）",
              status == 200 and not raw.strip().startswith("{"), raw.strip()[:48] + "...")
        check("X-Arthas-Proxy-Encrypted 存在",
              str(headers.get("X-Arthas-Proxy-Encrypted", "")).startswith("AES"),
              str(headers.get("X-Arthas-Proxy-Encrypted")))
        check("解密后是合法 JSON",
              '"state"' in aes.decrypt_b64(raw, KEY, IV).decode("utf-8"),
              aes.decrypt_b64(raw, KEY, IV).decode("utf-8")[:80])

        step("8. 由客户端自己撤销入口（--serve-off 一次全撤），再卸载 Arthas")
        off = client.stop_serving()
        check("mock --serve-off 撤掉全部入口", "Removed 2 console route(s)." in off.text,
              off.text.replace("\n", " "))
        status, _ = http(app.url(ENC_CONSOLE_PREFIX + "/api"), method="POST", data=b"{}")
        check("撤销后密文通道 404", status == 404, "status=%d" % status)
        status, _ = http(app.url(CONSOLE_PREFIX + "/api"), method="POST", data=b"{}")
        check("撤销后明文通道 404", status == 404, "status=%d" % status)

        code, output = arthas(arthas_home, telnet_port, pid, "stop",
                              os.path.join(CACHE, "client-stop.log"), timeout=90)
        check("stop 成功", code == 0, brief(output, "arthas@") or "exit=%d" % code)
    finally:
        if args.keep:
            say("\n--keep 已开启：应用仍在 127.0.0.1:%d" % app_port)
        else:
            app.stop()

    say("\n" + "=" * 60)
    if failures:
        say("FAILED (%d): %s" % (len(failures), ", ".join(failures)))
        return 1
    say("ALL CHECKS PASSED")
    return 0


if __name__ == "__main__":
    sys.exit(main())
