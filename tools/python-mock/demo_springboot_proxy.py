#!/usr/bin/env python3
"""End-to-end demo: Spring Boot + ``springboot --proxy-http`` + the Python mock.

What it proves, in one run:

1. ``/ext/**`` does not exist in the app before injection      -> 404
2. ``springboot --proxy-http --route /ext/**`` forwards it     -> hits python mock
3. the same endpoint returns different behaviour per trace id  -> case switching
4. ``springboot --remove --route /ext/**`` withdraws it cleanly -> 404 again
5. the app's own endpoints keep working the whole time         -> /hello 200

Requirements: JDK 11+, Maven, Python 3.8+. First run builds the plugin jar and
the demo jar if they are missing, and unpacks Arthas into ``.cache/``.

    python3 tools/python-mock/demo_springboot_proxy.py
    python3 tools/python-mock/demo_springboot_proxy.py --keep   # leave the app running
"""

import argparse
import glob
import re
import json
import os
import shutil
import socket
import subprocess
import sys
import time
import urllib.error
import urllib.request
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(HERE))
MODULE = os.path.join(REPO, "arthas-plugin")
DEMO = os.path.join(REPO, "demo", "springboot-demo")
CACHE = os.path.join(REPO, ".cache", "python-mock-demo")
CASES = os.path.join(HERE, "cases.json")
ROUTE = "/ext/**"
PREFIX = "/ext"

failures = []


def say(message=""):
    print(message, flush=True)


def step(title):
    say("\n=== %s" % title)


def check(name, condition, detail=""):
    status = "PASS" if condition else "FAIL"
    say("  [%s] %s%s" % (status, name, ("  -> " + detail) if detail else ""))
    if not condition:
        failures.append(name)
    return condition


ANSI = re.compile(r"\x1b\[[0-9;]*m")


def brief(output, needle=None, limit=180):
    """One useful line out of a noisy arthas transcript, for PASS/FAIL details."""
    lines = [line.strip() for line in ANSI.sub("", output or "").splitlines() if line.strip()]
    if needle:
        for line in lines:
            if needle in line:
                return line[:limit]
    return (lines[-1] if lines else "")[:limit]


def free_port():
    sock = socket.socket()
    try:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]
    finally:
        sock.close()


def exists(pattern):
    # absolute paths matter: java -jar / java -cp run with cwd set to the arthas home
    matches = [os.path.abspath(path) for path in glob.glob(pattern) if "original-" not in os.path.basename(path)]
    return matches[0] if matches else None


def run(command, cwd, timeout=900, log_path=None):
    say("  $ " + " ".join(command))
    handle = open(log_path, "w", encoding="utf-8") if log_path else subprocess.PIPE
    try:
        completed = subprocess.run(command, cwd=cwd, stdout=handle if log_path else subprocess.PIPE,
                                   stderr=subprocess.STDOUT if log_path else subprocess.STDOUT,
                                   timeout=timeout)
    finally:
        if log_path:
            handle.close()
    output = ""
    if log_path:
        with open(log_path, "r", encoding="utf-8", errors="replace") as reader:
            output = reader.read()
    elif completed.stdout:
        output = completed.stdout.decode("utf-8", "replace")
    return completed.returncode, output


def maven():
    return shutil.which("mvn") or "/home/user/tools/apache-maven-3.9.9/bin/mvn"


def ensure_plugin_jar(explicit=None):
    if explicit:
        if not os.path.isfile(explicit):
            raise SystemExit("指定的插件制品不存在: " + explicit)
        return os.path.abspath(explicit)
    jar = exists(os.path.join(MODULE, "target", "arthas-plugin-*.jar"))
    if jar:
        return jar
    code, output = run([maven(), "-q", "-B", "-ntp", "-DskipTests", "-pl", "arthas-plugin", "-am", "package"],
                       REPO, log_path=os.path.join(CACHE, "package-plugin.log"))
    jar = exists(os.path.join(MODULE, "target", "arthas-plugin-*.jar"))
    if code != 0 or not jar:
        raise SystemExit("无法构建插件制品，见 %s\n%s" % (os.path.join(CACHE, "package-plugin.log"), output[-2000:]))
    return jar


def ensure_demo_jar(explicit=None):
    if explicit:
        if not os.path.isfile(explicit):
            raise SystemExit("指定的演示制品不存在: " + explicit)
        return os.path.abspath(explicit)
    jar = exists(os.path.join(DEMO, "target", "*.jar"))
    if jar:
        return jar
    code, output = run([maven(), "-q", "-B", "-ntp", "-DskipTests", "package"], DEMO,
                       log_path=os.path.join(CACHE, "package-demo.log"))
    jar = exists(os.path.join(DEMO, "target", "*.jar"))
    if code != 0 or not jar:
        raise SystemExit("无法构建演示应用，见 %s" % os.path.join(CACHE, "package-demo.log"))
    return jar


def arthas_version():
    with open(os.path.join(REPO, "pom.xml"), "r", encoding="utf-8") as handle:
        for line in handle:
            if "<arthas.version>" in line:
                return line.split(">")[1].split("<")[0].strip()
    raise SystemExit("pom.xml 中找不到 arthas.version")


def ensure_arthas_home(plugin_jar):
    """Unpack arthas-bin.zip and merge the plugin into arthas-core.jar, once."""
    home = os.path.join(CACHE, "arthas-home")
    marker = os.path.join(home, ".enhanced")
    if os.path.isfile(marker):
        return home

    zip_candidates = [os.path.join(MODULE, "target", "arthas-bin.zip")]
    version = arthas_version()
    zip_candidates.append(os.path.join(os.path.expanduser("~"), ".m2", "repository", "com", "taobao", "arthas",
                                       "arthas-packaging", version, "arthas-packaging-%s-bin.zip" % version))
    bin_zip = next((path for path in zip_candidates if os.path.isfile(path)), None)
    if bin_zip is None:
        run([maven(), "-q", "-B", "-ntp", "dependency:get",
             "-Dartifact=com.taobao.arthas:arthas-packaging:%s:zip:bin" % version], REPO,
            log_path=os.path.join(CACHE, "fetch-arthas.log"))
        bin_zip = next((path for path in zip_candidates if os.path.isfile(path)), None)
    if bin_zip is None:
        raise SystemExit("找不到 arthas-bin.zip，请先执行 mvn package 或在模块 target 下放置该文件")

    shutil.rmtree(home, ignore_errors=True)
    os.makedirs(home, exist_ok=True)
    with zipfile.ZipFile(bin_zip) as archive:
        archive.extractall(home)

    code, output = run(["java", "-jar", plugin_jar], home, timeout=120,
                       log_path=os.path.join(CACHE, "merge.log"))
    if code != 0:
        raise SystemExit("增强 arthas-core.jar 失败，见 %s\n%s" % (os.path.join(CACHE, "merge.log"), output[-2000:]))
    open(marker, "w").close()
    return home


def http(url, trace=None, headers=None, method="GET", timeout=15):
    request = urllib.request.Request(url, method=method)
    if trace:
        request.add_header("X-Trace-Id", trace)
    for name, value in (headers or {}).items():
        request.add_header(name, value)
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            return response.status, response.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as error:
        return error.code, error.read().decode("utf-8", "replace")


def wait_http(url, expected_status, timeout=60):
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        try:
            status, body = http(url, timeout=3)
            if status == expected_status:
                return body
            last = "%s %s" % (status, body[:200])
        except Exception as error:  # noqa: BLE001 - startup races are expected
            last = repr(error)
        time.sleep(0.5)
    raise SystemExit("等待 %s 就绪超时（最后结果: %s）" % (url, last))


class App(object):
    def __init__(self, jar, port, log_path):
        self.port, self.log_path = port, log_path
        self.process = subprocess.Popen(["java", "-jar", jar, "--server.port=%d" % port],
                                        cwd=REPO, stdout=open(log_path, "w", encoding="utf-8"),
                                        stderr=subprocess.STDOUT)

    def url(self, path):
        return "http://127.0.0.1:%d%s" % (self.port, path)

    def stop(self):
        if self.process.poll() is None:
            self.process.terminate()
            try:
                self.process.wait(timeout=15)
            except subprocess.TimeoutExpired:
                self.process.kill()


class Mock(object):
    def __init__(self, log_path):
        self.log_path = log_path
        handle = open(log_path, "w", encoding="utf-8")
        self.process = subprocess.Popen([sys.executable, os.path.join(HERE, "mock_server.py"),
                                         "--port", "0", "--cases", CASES],
                                        cwd=REPO, stdout=subprocess.PIPE, stderr=handle, text=True)
        self.port = None
        deadline = time.time() + 20
        while time.time() < deadline:
            line = self.process.stdout.readline()
            if not line:
                break
            say("  " + line.strip())
            if "LISTENING" in line:
                self.port = int(line.strip().split(":")[-1])
                break
        if self.port is None:
            raise SystemExit("python mock 未启动，见 " + log_path)

    def stop(self):
        if self.process.poll() is None:
            self.process.terminate()
            try:
                self.process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                self.process.kill()


def arthas(arthas_home, telnet_port, pid, command, log_path, timeout=120):
    return run(["java", "-jar", os.path.join(arthas_home, "arthas-boot.jar"),
                "--target-ip", "127.0.0.1",
                "--telnet-port", str(telnet_port),
                "--http-port", "-1",
                "-c", command,
                str(pid)], arthas_home, timeout=timeout, log_path=log_path)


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

        step("5. 路由台账")
        code, output = arthas(arthas_home, telnet_port, pid, "springboot --list",
                              os.path.join(CACHE, "attach-list.log"))
        listed = "%s -> 127.0.0.1:%d" % (ROUTE, mock.port)
        check("springboot --list 显示 %s" % ROUTE, listed in output, brief(output, listed))

        step("6. 撤离：--remove 后 /ext/** 立即消失")
        code, output = arthas(arthas_home, telnet_port, pid, "springboot --remove --route " + ROUTE,
                              os.path.join(CACHE, "attach-remove.log"))
        check("remove 成功", "Removed 1 proxy route(s) for %s" % ROUTE in output,
              brief(output, "Removed"))

        status, _ = http(app.url(PREFIX + "/order/7"), trace="demo-1")
        check("撤离后 /ext/order/7 -> 404", status == 404, "status=%d" % status)

        status, body = http(app.url("/hello"))
        check("应用自身接口未受影响", "hello from arthas-plugin demo" in body, body.strip())

        step("7. 卸载 Arthas")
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
