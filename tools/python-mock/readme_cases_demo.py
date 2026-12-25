#!/usr/bin/env python3
"""Run every ``mock`` / ``options`` line in README.zh-CN.md against the real demo app.

Why
---
The README is full of copy-paste commands. Nothing stops an example from drifting into a class that does not
exist, so this script **reads the commands out of the README itself** and executes them one by one against the
built plugin jar, the real demo app, and a real attach. If somebody edits a sample into something unrunnable,
CI fails on the sample, not six weeks later in somebody's cluster.

What it asserts
---------------
* every README command comes back ``SUCCEEDED`` — except the two deliberately-failing ``-c`` samples, which must
  fail *with* the "No class matched ... Loaders that do have it" hint
* rule ids from ``mock --list`` really toggle: ``--disable`` flips enabled=false, ``--enable`` back, ``--remove`` deletes
* ``mock --clear-all`` puts the app back on real behaviour
* the ``mock --serve``/``--serve-off`` block injects the routes and revokes them, and the app keeps running

How commands are extracted
--------------------------
Only fenced blocks are read; a line is a case when it starts with ``mock `` or ``options ``. Trailing ``\\`` is
joined, ``\\$`` is unescaped for the shell-free console, and a trailing ``# comment`` outside quotes is dropped.
``--serve`` cases run last, because ``--serve-off`` takes every route away.

    python3 tools/python-mock/readme_cases_demo.py --plugin-jar arthas-plugin/target/arthas-plugin-0.1.8.jar
"""

import argparse
import os
import re
import sys

from arthas_http_client import ArthasHttpClient
from harness import (
    CACHE, REPO, App, arthas, brief, check, ensure_arthas_home, ensure_demo_jar, ensure_plugin_jar,
    failures, free_port, http, say, step, wait_http,
)

README = os.path.join(REPO, "README.zh-CN.md")
BOOTSTRAP_ROUTE = "/cases/**"
BOOTSTRAP_PREFIX = "/cases"
ORDER_SAVE = "/order/save?id=1&no=X&amount=2.5"


def readme_cases(path=README):
    """Pull ``mock`` / ``options`` commands out of the README fenced blocks, in document order."""
    with open(path, "r", encoding="utf-8") as handle:
        lines = handle.read().splitlines()

    cases, fence, pending = [], False, ""
    for raw in lines:
        if raw.startswith("```"):
            fence, pending = not fence, ""
            continue
        if not fence:
            continue
        line = raw.strip()
        if pending:
            line = pending + " " + line
            pending = ""
        if not line.startswith(("mock ", "options ")):
            continue
        if line.endswith("\\"):
            pending = line[:-1].strip()
            continue
        case = _clean(line)
        if case:
            cases.append(case)
    return cases


def _clean(command):
    """Drop a trailing ``# comment`` that sits outside quotes, then unescape ``\\$``."""
    out, quote = [], None
    for index, char in enumerate(command):
        if quote:
            if char == quote:
                quote = None
            out.append(char)
            continue
        if char in ("'", '"'):
            quote = char
            out.append(char)
            continue
        if char == "#" and index and command[index - 1] in " \t":
            break
        out.append(char)
    return "".join(out).replace("\\$", "$").strip()


def expected_outcome(command):
    """The two ``-c`` samples carry a placeholder hash on purpose: they must fail with the loader hint."""
    if "-c " in command and command.split("-c ", 1)[1].split()[0] in ("deadbeef", "2b71fc7e"):
        return "loader-hint"
    return "ok"


def main(argv=None):
    parser = argparse.ArgumentParser(description="E2E: run the README's own command samples")
    parser.add_argument("--plugin-jar", help="prebuilt arthas-plugin jar (default: arthas-plugin/target)")
    parser.add_argument("--demo-jar", help="prebuilt demo jar (default: demo/springboot-demo/target)")
    parser.add_argument("--readme", default=README, help="README to read the cases from")
    args = parser.parse_args(argv)

    os.makedirs(CACHE, exist_ok=True)
    cases = readme_cases(args.readme)
    rule_cases = [c for c in cases if "--serve" not in c]
    serve_cases = [c for c in cases if "--serve" in c]
    say("README    : %s" % args.readme)
    say("用例      : %d 条规则/选项 + %d 条 serve = %d" % (len(rule_cases), len(serve_cases), len(cases)))
    if not rule_cases:
        say("README 里没抓到可用命令，检查代码块格式")
        return 2

    step("0. 准备制品")
    plugin_jar = ensure_plugin_jar(args.plugin_jar)
    demo_jar = ensure_demo_jar(args.demo_jar)
    arthas_home = ensure_arthas_home(plugin_jar)

    app_port, telnet_port, http_port = free_port(), free_port(), free_port()
    app = App(demo_jar, app_port, os.path.join(CACHE, "readme-app.log"))
    try:
        wait_http(app.url("/hello"), 200, 90)
        status, body = http(app.url("/order/7"), trace="whatever")
        check("基线：未装 mock 时 /order/7 返回真实值", status == 200 and "REAL-7" in body, body.strip())

        step("1. 一次 attach：先把控制台接到 %s，供本脚本下发命令" % BOOTSTRAP_ROUTE)
        code, output = arthas(arthas_home, telnet_port, app.process.pid,
                              "mock --serve --serve-route %s" % BOOTSTRAP_ROUTE,
                              os.path.join(CACHE, "readme-attach.log"), http_port=http_port)
        check("引导路由可用", "Console route ready: %s" % BOOTSTRAP_ROUTE in output,
              brief(output, "Console route ready"))

        client = ArthasHttpClient(app.url(BOOTSTRAP_PREFIX), timeout=60)
        check("options strict false（装规则前必须先关）", client.strict_off().ok)
        real_hash = _hash_from_hint(client)
        say("从错 hash 的提示里拿到真实 classLoaderHash: %s" % real_hash)

        step("2. 逐条执行 README 的命令（%d 条）" % len(rule_cases))
        for index, command in enumerate(rule_cases, 1):
            kind = expected_outcome(command)
            if re.match(r"^mock --(disable|enable|remove) \d+$", command):
                _check_rule_id_case(client, command, index)
                continue
            result = client.exec(command.replace("<hash>", real_hash))
            shown = command if len(command) <= 96 else command[:93] + "..."
            if kind == "loader-hint":
                ok = "No class matched" in result.text and "Loaders that do have it" in result.text
                check("[%02d] 写错 hash 会报错并提示可用 loader: %s" % (index, shown), ok,
                      brief(result.text, "No class matched") or ("state=%s" % result.state))
            else:
                ok = _ok(result, command)
                check("[%02d] %s" % (index, shown), ok,
                      "" if ok else brief(result.text, "Error"))

        step("3. 行为断言：README 里的例子真的改了返回值")
        status, body = http(app.url("/order/7"))
        check("/order/7 命中最后一条 load 规则（不是 REAL-7）", status == 200 and "REAL-7" not in body,
              body.strip())
        status, body = http(app.url(ORDER_SAVE))
        check("/order/save 的入参被 -j 那个 Order 顶掉，方法体照跑",
              status == 200 and "JSON-NO-saved" in body, body.strip())

        step("4. mock --clear-all 回到真实逻辑")
        cleared = client.clear_all()
        check("clear-all 成功", _ok(cleared, "mock --clear-all"), cleared.text.replace("\n", " | ")[:160])
        status, body = http(app.url("/order/7"))
        check("/order/7 又变回 REAL-7", status == 200 and "REAL-7" in body, body.strip())
        status, body = http(app.url(ORDER_SAVE))
        check("/order/save 又变回 X-saved", status == 200 and "X-saved" in body and "JSON-NO" not in body,
              body.strip())

        step("5. README 里的 --serve 块（%d 条，最后一条会撤掉所有路由，所以放最后）" % len(serve_cases))
        for index, command in enumerate(serve_cases, 1):
            result = client.exec(command)
            ok = _ok(result, command)
            check("[serve %d] %s" % (index, command), ok,
                  "" if ok else result.text.replace("\n", " | ")[:160])

        step("6. 撤完之后：路由没了，应用还活着")
        status, _ = http(app.url("/hello"))
        check("应用仍在服务", status == 200, "status=%s" % status)
        status, _ = http(app.url("%s/api" % BOOTSTRAP_PREFIX))
        check("引导路由已随之撤销", status == 404, "status=%s" % status)
        status, body = http(app.url("/order/7"))
        check("行为仍是真实值", status == 200 and "REAL-7" in body, body.strip())
    finally:
        app.stop()

    if failures:
        say("\n失败 %d 项" % len(failures))
        return 1
    say("\nREADME 全部用例通过")
    return 0


def _ok(result, command):
    """``mock`` reports state SUCCEEDED even when the message body is an error, so assert on the message.

    Every branch below is a marker the command itself prints on success: ``mock --list`` always starts with
    ``Active mocks:``, an install always prints ``Mock installed.``, and so on. A warning (for example the
    ``options strict false`` reminder) therefore fails the case instead of slipping through.
    """
    if result.state != "SUCCEEDED":
        return False
    text = result.text
    if "--list" in command:
        return "Active mocks:" in text or "No mocks" in text
    if "--serve-off" in command:
        return "Removed" in text
    if "--serve" in command:
        return "Console route ready" in text
    if re.search(r"--(disable|enable|remove) \d+", command):
        return any(word in text for word in ("disabled", "enabled", "removed"))
    if "--clear" in command:
        return "cleared" in text
    if command.startswith("options "):
        return "Unknown option" not in text and "not found" not in text
    return "Mock installed." in text


def _hash_from_hint(client):
    """The wrong-hash sample already prints the loaders that *do* have the class — reuse that as the real hash."""
    result = client.exec("mock -c deadbeef demo.DemoApplication$AnimalService load -a '#this.returnObj=null'")
    match = re.search(r"\{([0-9a-f]+)\s*\(", result.text)
    if not match:
        check("错 hash 会把可用 loader 列出来", False, result.text.replace("\n", " | ")[:200])
        return "deadbeef"
    return match.group(1)


def _check_rule_id_case(client, command, index):
    """``mock --disable/--enable/--remove N`` from the README: swap in a real id, then assert the effect."""
    listing = "\n".join(client.list_mocks())
    # Prefer a rule on #load, so the object-argument rule installed earlier keeps its effect for step 3.
    ordered = re.findall(r"^#(\d+)\s+(\S+)", listing, re.M)
    load_ids = [rid for rid, target in ordered if target.endswith("#load")]
    ids = load_ids or [rid for rid, _ in ordered]
    if not ids:
        check("[%02d] %s（先要有规则可管）" % (index, command), False, "mock --list 里没有规则")
        return
    rule_id = ids[0]
    actual = re.sub(r"\d+$", rule_id, command)
    result = client.exec(actual)
    good = _ok(result, actual)
    check("[%02d] %s（真实 id=%s）" % (index, command, rule_id), good,
          "" if good else result.text.replace("\n", " | ")[:160])

    after = "\n".join(client.list_mocks())
    line = next((l for l in after.splitlines() if l.startswith("#%s " % rule_id)), "")
    if "--disable" in command:
        check("  规则 #%s 变成 enabled=false" % rule_id, "enabled=false" in line, line[:160])
    elif "--enable" in command:
        check("  规则 #%s 恢复 enabled=true" % rule_id, "enabled=true" in line, line[:160])
    elif "--remove" in command:
        check("  规则 #%s 已从列表消失" % rule_id, not line, brief(after, "#%s" % rule_id))


if __name__ == "__main__":
    sys.exit(main())
