#!/usr/bin/env python3
"""JaCoCo 覆盖跑法下的对象视图：`$jacocoData` 默认被过滤。

JaCoCo 给每个被插桩的类加一个 `private static transient boolean[] $jacocoData`
字段。Arthas 的 `watch` / `tt` 用 ObjectView 打印对象，老版本会把这个字段也列出来，
噪音很大。本插件的 arthas-core 补了一个开关 `options ignore-jacoco-field`（默认 true），
在 ObjectView 里跳过所有 `$jacoco*` 字段。

这个脚本不靠"看文档相信"，而是真的把演示应用挂在 JaCoCo agent 上跑，然后：

1. 起一个带 `-javaagent:jacocoagent.jar` 的演示应用（类被插桩）
2. 一次 attach，把控制台接到应用端口
3. `watch` 同一个方法：默认输出里没有 `$jacocoData`
4. `options ignore-jacoco-field false` 再 `watch`：`$jacocoData` 出现，证明开关真的生效
5. 再打开开关，顺手验证 mock 在插桩过的类上照样生效（JaCoCo 和插件互不影响）

    python3 tools/python-mock/jacoco_field_demo.py --plugin-jar arthas-plugin/target/arthas-plugin-0.1.x.jar
"""

import argparse
import os
import re
import sys
import threading
import time

from arthas_http_client import ArthasHttpClient
from harness import (
    CACHE, App, arthas, brief, check, ensure_arthas_home, ensure_demo_jar, ensure_jacoco_agent,
    ensure_plugin_jar, failures, free_port, http, say, step, wait_http,
)

CONSOLE_ROUTE = "/arthas/**"
CONSOLE_PREFIX = "/arthas"
TARGET = "demo.DemoApplication$OrderService"
WATCH = "watch %s load -x 3 -n 1" % TARGET


def watch_once(client, app, path="/order/7"):
    """watch 是阻塞的，所以先起一个线程去打接口，再下发命令。"""
    def trigger():
        time.sleep(2.0)
        http(app.url(path), trace="jacoco-1")

    thread = threading.Thread(target=trigger)
    thread.start()
    try:
        return client.watch_value(WATCH, timeout=90)
    finally:
        thread.join()


def main(argv=None):
    parser = argparse.ArgumentParser(description="JaCoCo 注入字段在对象视图里的过滤开关")
    parser.add_argument("--plugin-jar", help="prebuilt arthas-plugin jar (default: arthas-plugin/target)")
    parser.add_argument("--demo-jar", help="prebuilt demo jar (default: demo/springboot-demo/target)")
    parser.add_argument("--keep", action="store_true", help="leave the app running for manual poking")
    args = parser.parse_args(argv)

    os.makedirs(CACHE, exist_ok=True)
    say("repo      : %s" % os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))))

    step("0. 准备制品")
    plugin_jar = ensure_plugin_jar(args.plugin_jar)
    demo_jar = ensure_demo_jar(args.demo_jar)
    jacoco_agent = ensure_jacoco_agent()
    arthas_home = ensure_arthas_home(plugin_jar)
    say("  plugin : %s" % plugin_jar)
    say("  demo   : %s" % demo_jar)
    say("  jacoco : %s" % jacoco_agent)

    app_port, telnet_port, http_port = free_port(), free_port(), free_port()
    jacoco_exec = os.path.join(CACHE, "jacoco.exec")
    app = App(demo_jar, app_port, os.path.join(CACHE, "jacoco-app.log"),
              jvm_args=["-javaagent:%s=destfile=%s" % (jacoco_agent, jacoco_exec)])
    client = None
    try:
        step("1. 带 JaCoCo 覆盖启动演示应用（端口 %d）" % app_port)
        wait_http(app.url("/hello"), 200)
        status, body = http(app.url("/order/7"), trace="jacoco-base")
        check("基线：未装 mock 时返回真实值", status == 200 and "REAL-7" in body, body.strip())

        step("2. 一次 attach：把控制台接到应用端口")
        code, output = arthas(arthas_home, telnet_port, app.process.pid,
                              "mock --serve --serve-route %s" % CONSOLE_ROUTE,
                              os.path.join(CACHE, "jacoco-attach.log"), http_port=http_port)
        check("路由注入成功",
              "Console route ready: %s -> 127.0.0.1:%d" % (CONSOLE_ROUTE, http_port) in output,
              brief(output, "Console route ready"))

        client = ArthasHttpClient(app.url(CONSOLE_PREFIX), timeout=90)
        client.strict_off()

        step("3. 默认值：ignore-jacoco-field=true，watch 输出里没有 $jacocoData")
        current = client.option("ignore-jacoco-field")
        check("options 里有 ignore-jacoco-field", current is not None, "value=%r" % current)
        check("默认是 true（老输出保持干净）", current == "true", "value=%r" % current)

        tree, _ = watch_once(client, app)
        check("watch 真的打到了插桩过的对象", "REAL-7" in tree, brief(tree, "REAL-7"))
        check("对象视图里没有 $jacocoData", "jacoco" not in tree.lower(), brief(tree, "REAL-7"))

        step("4. 关掉开关：$jacocoData 立刻出现在同一个对象上")
        client.exec("options ignore-jacoco-field false")
        raw, _ = watch_once(client, app)
        check("关掉后能看到 $jacocoData", "$jacocoData" in raw, brief(raw, "jacoco"))
        client.exec("options ignore-jacoco-field true")
        restored, _ = watch_once(client, app)
        check("再打开后又看不见了", "$jacocoData" not in restored, brief(restored, "REAL-7"))

        step("5. JaCoCo 插桩过的类照样能 mock")
        installed = client.install_mock(TARGET, "load",
                                        after='#this.returnObj=new demo.DemoApplication$Order('
                                              '#this.params[0], "JACOCO-7", 1.0)')
        check("mock 规则装上了", "Mock installed." in installed.text, installed.text.replace("\n", " "))
        status, body = http(app.url("/order/7"), trace="jacoco-mock")
        check("接口返回被 mock 的值", status == 200 and "JACOCO-7" in body, "status=%d body=%r" % (status, body))
        client.clear_all()
        status, body = http(app.url("/order/7"), trace="jacoco-after")
        check("清空后回到真实逻辑", status == 200 and "REAL-7" in body, "status=%d body=%r" % (status, body))
        check("JaCoCo 覆盖率文件已生成", os.path.isfile(jacoco_exec) and os.path.getsize(jacoco_exec) > 0,
              jacoco_exec)
        say("  (jacoco.exec: %d bytes)" % (os.path.getsize(jacoco_exec) if os.path.isfile(jacoco_exec) else 0))
    finally:
        if client is not None:
            try:
                client.exec("mock --serve-off")
            except Exception:  # noqa: BLE001 - best effort cleanup
                pass
        if not args.keep:
            try:
                if client is not None:
                    client.exec("stop")
            except Exception:  # noqa: BLE001 - arhas may already be gone
                pass
            app.stop()

    say("\n" + "=" * 60)
    if failures:
        say("FAILED (%d): %s" % (len(failures), ", ".join(failures)))
        return 1
    say("ALL CHECKS PASSED")
    return 0


if __name__ == "__main__":
    sys.exit(main())
