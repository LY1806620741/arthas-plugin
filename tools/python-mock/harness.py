# -*- coding: utf-8 -*-
"""Shared harness for the python demos: build, launch, attach, HTTP.

Imported by demo_client_drives_mock.py. Nothing in here decides what a demo
asserts, it only provides processes, ports, HTTP helpers and PASS/FAIL
reporting.
"""


import glob
import hashlib
import re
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


JACOCO_VERSION = "0.8.14"
JACOCO_CLI_MAVEN = ("https://repo1.maven.org/maven2/org/jacoco/org.jacoco.cli/%s/"
                    "org.jacoco.cli-%s-nodeps.jar")
JACOCO_AGENT_MAVEN = ("https://repo1.maven.org/maven2/org/jacoco/org.jacoco.agent/%s/"
                      "org.jacoco.agent-%s-runtime.jar")


def ensure_jacoco_agent():
    """JaCoCo agent jar，用来给演示应用插桩（会往每个类里加 $jacocoData 字段）。"""
    target = os.path.join(CACHE, "jacocoagent.jar")
    if os.path.isfile(target) and os.path.getsize(target) > 100000:
        return target
    os.makedirs(CACHE, exist_ok=True)
    local = os.path.join(os.path.expanduser("~"), ".m2", "repository", "org", "jacoco", "org.jacoco.agent",
                         JACOCO_VERSION, "org.jacoco.agent-%s-runtime.jar" % JACOCO_VERSION)
    if os.path.isfile(local):
        shutil.copyfile(local, target)
        return target
    url = JACOCO_AGENT_MAVEN % (JACOCO_VERSION, JACOCO_VERSION)
    try:
        with urllib.request.urlopen(url, timeout=60) as response, open(target, "wb") as handle:
            shutil.copyfileobj(response, handle)
    except Exception as error:  # noqa: BLE001 - offline runs must fail loudly, not silently
        raise SystemExit("无法获取 jacoco agent（%s）：%r" % (url, error))
    return target


def ensure_jacoco_cli():
    """JaCoCo CLI（生成覆盖率报告用），先从本地 m2 取，取不到再下载。"""
    target = os.path.join(CACHE, "jacococli.jar")
    if os.path.isfile(target) and os.path.getsize(target) > 100000:
        return target
    os.makedirs(CACHE, exist_ok=True)
    local = os.path.join(os.path.expanduser("~"), ".m2", "repository", "org", "jacoco", "org.jacoco.cli",
                         JACOCO_VERSION, "org.jacoco.cli-%s-nodeps.jar" % JACOCO_VERSION)
    if os.path.isfile(local):
        shutil.copyfile(local, target)
        return target
    url = JACOCO_CLI_MAVEN % (JACOCO_VERSION, JACOCO_VERSION)
    try:
        with urllib.request.urlopen(url, timeout=60) as response, open(target, "wb") as handle:
            shutil.copyfileobj(response, handle)
    except Exception as error:  # noqa: BLE001 - offline runs must fail loudly, not silently
        raise SystemExit("无法获取 jacoco cli（%s）：%r" % (url, error))
    return target


def arthas_version():
    with open(os.path.join(REPO, "pom.xml"), "r", encoding="utf-8") as handle:
        for line in handle:
            if "<arthas.version>" in line:
                return line.split(">")[1].split("<")[0].strip()
    raise SystemExit("pom.xml 中找不到 arthas.version")


def _sha256(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def ensure_arthas_home(plugin_jar):
    """Unpack arthas-bin.zip and merge the plugin into arthas-core.jar, once."""
    home = os.path.join(CACHE, "arthas-home")
    marker = os.path.join(home, ".enhanced")
    fingerprint = _sha256(plugin_jar)
    if os.path.isfile(marker):
        with open(marker, "r", encoding="utf-8") as handle:
            if handle.read().strip() == fingerprint:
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
    with open(marker, "w", encoding="utf-8") as handle:
        handle.write(fingerprint)
    return home


def http_full(url, trace=None, headers=None, method="GET", data=None, timeout=15):
    request = urllib.request.Request(url, data=data, method=method)
    if trace:
        request.add_header("X-Trace-Id", trace)
    for name, value in (headers or {}).items():
        request.add_header(name, value)
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            return response.status, dict(response.headers), response.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as error:
        return error.code, dict(error.headers), error.read().decode("utf-8", "replace")


def http(url, trace=None, headers=None, method="GET", data=None, timeout=15):
    status, _headers, body = http_full(url, trace=trace, headers=headers, method=method, data=data, timeout=timeout)
    return status, body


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
    def __init__(self, jar, port, log_path, jvm_args=None):
        self.port, self.log_path = port, log_path
        command = ["java"]
        command.extend(jvm_args or [])
        command.extend(["-jar", jar, "--server.port=%d" % port])
        self.process = subprocess.Popen(command, cwd=REPO, stdout=open(log_path, "w", encoding="utf-8"),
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


def arthas(arthas_home, telnet_port, pid, command, log_path, timeout=120, http_port=-1):
    return run(["java", "-jar", os.path.join(arthas_home, "arthas-boot.jar"),
                "--target-ip", "127.0.0.1",
                "--telnet-port", str(telnet_port),
                "--http-port", str(http_port),
                "-c", command,
                str(pid)], arthas_home, timeout=timeout, log_path=log_path)


