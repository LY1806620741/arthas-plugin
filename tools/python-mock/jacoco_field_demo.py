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
5. 在**插桩过的类**上装 `-a` 的 mock：装上就生效，返回被打桩成 MOCK-JACOCO，
   且 `$jacocoData` 仍在（探针数组没被丢掉，覆盖率继续可用）
6. `mock --clear-all` 之后恢复真实返回值
7. 断言 JaCoCo agent 真的挂上了（jacoco.exec 已被创建；覆盖率数据在 JVM 退出时才落盘）
8. 停掉应用后用 `jacococli report` 出覆盖率报告，断言 `OrderService#load` 仍是"已覆盖"
   （探针与 class id 都没被 mock 破坏）

这一步能成立的前提是织入以"当前生效的字节"为基底：JVMTI 重定义不允许增删字段/方法，
拿 classpath 上的干净字节重写会少掉 `$jacocoData` / `$jacocoInit`，JVM 直接拒绝
（class redefinition failed: attempted to change the schema）。以插桩后的字节为基底时，
agent 注入的成员和覆盖率探针都原样保留，所以 mock 与覆盖率可以同时在线。

    python3 tools/python-mock/jacoco_field_demo.py --plugin-jar arthas-plugin/target/arthas-plugin-0.1.x.jar
"""

import argparse
import os
import re
import shutil
import sys
import threading
import time
import xml.etree.ElementTree as ET
import zipfile

from arthas_http_client import ArthasHttpClient
from harness import (
    CACHE, App, arthas, brief, check, ensure_arthas_home, ensure_demo_jar, ensure_jacoco_agent,
    ensure_jacoco_cli, ensure_plugin_jar, failures, free_port, http, run, say, step, wait_http,
)

CONSOLE_ROUTE = "/arthas/**"
CONSOLE_PREFIX = "/arthas"
TARGET = "demo.DemoApplication$OrderService"
WATCH = "watch %s load -x 3 -n 1" % TARGET


def extract_boot_classes(demo_jar, target_dir):
    """从 Spring Boot fat jar 里解出 BOOT-INF/classes，jacoco report 需要 classfile 目录。"""
    if os.path.isdir(target_dir):
        shutil.rmtree(target_dir)
    os.makedirs(target_dir)
    with zipfile.ZipFile(demo_jar) as archive:
        for entry in archive.namelist():
            if entry.startswith("BOOT-INF/classes/") and entry.endswith(".class"):
                out = os.path.join(target_dir, entry[len("BOOT-INF/classes/"):])
                os.makedirs(os.path.dirname(out), exist_ok=True)
                with open(out, "wb") as handle:
                    handle.write(archive.read(entry))


def method_line_counter(report_xml, class_suffix, method_name):
    """报告里某个方法（按类名后缀 + 方法名找）的行覆盖：(covered, missed)。"""
    root = ET.parse(report_xml).getroot()
    for cls in root.iter("class"):
        if not (cls.get("name") or "").endswith(class_suffix):
            continue
        for method in cls.findall("method"):
            if method.get("name") != method_name:
                continue
            counter = method.find('counter[@type="LINE"]')
            if counter is not None:
                return int(counter.get("covered")), int(counter.get("missed"))
    return None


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

        step("5. 插桩类上装 mock：能装上、能生效、不丢 $jacocoData")
        client.install_mock(TARGET, "load",
                            after='#this.returnObj=new demo.DemoApplication$Order(7L,"MOCK-JACOCO",0.5)')
        listed = client.list_mocks()
        check("规则已登记到插桩过的类上", bool(listed), brief("\n".join(listed), "load"))
        status, body = http(app.url("/order/7"), trace="jacoco-mock")
        check("mock 生效：接口返回被打桩的值",
              status == 200 and "MOCK-JACOCO" in body and "REAL-7" not in body, body.strip())
        client.exec("options ignore-jacoco-field false")
        after_mock, _ = watch_once(client, app)
        check("重定义之后 $jacocoData 仍在（覆盖率探针数组没被丢掉）",
              "$jacocoData" in after_mock, brief(after_mock, "jacoco"))
        client.exec("options ignore-jacoco-field true")

        step("6. 撤掉 mock：恢复真实返回值")
        client.exec("mock --clear-all")
        status, body = http(app.url("/order/7"), trace="jacoco-clear")
        check("撤掉后回到真实值", status == 200 and "REAL-7" in body and "MOCK-JACOCO" not in body,
              body.strip())

        step("7. agent 真的挂上了：jacoco.exec 已创建（数据在 JVM 退出时落盘）")
        check("JaCoCo agent 已挂上（jacoco.exec 存在）", os.path.isfile(jacoco_exec), jacoco_exec)
        say("  (jacoco.exec: %d bytes，JVM 退出后才写入覆盖率数据)"
            % (os.path.getsize(jacoco_exec) if os.path.isfile(jacoco_exec) else -1))
        step("8. 覆盖率报告：mock 之后 load 仍被统计为已覆盖（探针与 class id 都没变）")
        app.stop()
        cli = ensure_jacoco_cli()
        classes_dir = os.path.join(CACHE, "jacoco-classes")
        extract_boot_classes(demo_jar, classes_dir)
        report_xml = os.path.join(CACHE, "jacoco-report.xml")
        if os.path.isfile(report_xml):
            os.remove(report_xml)
        code, output = run(["java", "-jar", cli, "report", jacoco_exec, "--classfiles", classes_dir,
                            "--xml", report_xml], os.path.dirname(CACHE))
        check("jacoco report 生成成功", code == 0 and os.path.isfile(report_xml), brief(output, "report"))
        counter = method_line_counter(report_xml, "$OrderService", "load") if os.path.isfile(report_xml) else None
        check("OrderService#load 的行覆盖仍然存在（mock 没把探针毁掉）",
              counter is not None and counter[0] >= 1 and counter[1] == 0, "line covered/missed=%r" % (counter,))

        log_text = open(os.path.join(CACHE, "jacoco-app.log"), encoding="utf-8", errors="ignore").read()
        for marker in ("VerifyError", "NoClassDefFoundError", "LinkageError", "IllegalAccessError",
                       "attempted to change the schema"):
            check("应用日志无 %s" % marker, marker not in log_text, marker)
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
