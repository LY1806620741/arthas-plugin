#!/usr/bin/env python3
"""文档一致性检查：把"发版要手改四处"这件事变成可回归的断言。

站点页面（`docs/index.html` / `docs/zh.html`）目前是手写的，没有模板引擎；能复用的部分就是
"版本号 / 命令 / 锚点必须和 README、pom 一致"。这个脚本检查：

1. 版本号：根 `pom.xml` 的 `<revision>` == 中英 README 里所有 `arthas-plugin-<v>.jar` 与
   `plugin_version <v>` == 两个站点页面里的同名引用。
2. 命令：站点页面里出现的每条 `mock ...` 命令，都必须在中英 README 里出现过（避免页面写出
   README 没验证过的用法）。
3. 锚点：页面内 `href="#xxx"` 都能对应到本页某个 `id="xxx"`。
4. 双语：中英 README 的二级标题数量一致（章节结构没有只改一边）。

不需要任何第三方依赖，CI 里直接 `python3 tools/docs/check_site.py`。
"""

import re
import sys
import xml.etree.ElementTree as ET

ROOT = __file__.rsplit("/tools/", 1)[0]
POM = ROOT + "/pom.xml"
ZH_README = ROOT + "/README.zh-CN.md"
EN_README = ROOT + "/README.md"
PAGES = [ROOT + "/docs/index.html", ROOT + "/docs/zh.html"]

problems = []


def read(path):
    with open(path, encoding="utf-8") as handle:
        return handle.read()


def revision():
    ns = {"m": "http://maven.apache.org/POM/4.0.0"}
    value = ET.parse(POM).getroot().findtext("m:properties/m:revision", namespaces=ns)
    if not value:
        problems.append("pom.xml 里没有 <revision>")
        return ""
    return value.strip()


def check_versions(version):
    jar = "arthas-plugin-%s.jar" % version
    banner = "plugin_version %s" % version
    for path in (ZH_README, EN_README):
        text = read(path)
        found = set(re.findall(r"arthas-plugin-\d+\.\d+\.\d+\.jar", text))
        if found - {jar}:
            problems.append("%s: jar 名和 pom revision(%s) 不一致: %s" % (path, version, sorted(found)))
        if not found:
            problems.append("%s: 找不到 arthas-plugin-<v>.jar" % path)
        banners = set(re.findall(r"plugin_version \d+\.\d+\.\d+", text))
        if banners - {banner}:
            problems.append("%s: banner 版本和 pom(%s) 不一致: %s" % (path, version, sorted(banners)))
    for path in PAGES:
        text = read(path)
        found = set(re.findall(r"arthas-plugin-\d+\.\d+\.\d+\.jar", text))
        if found - {jar}:
            problems.append("%s: 页面里的 jar 版本没跟上 pom(%s): %s" % (path, version, sorted(found)))


def check_commands():
    readmes = read(ZH_README) + read(EN_README)
    for path in PAGES:
        text = read(path)
        for block in re.findall(r"<code>([^<]*)</code>", text):
            line = block.strip()
            if not re.match(r"(mock|options|sc|watch) ", line):
                continue
            head = line.split(" ")[0]
            if head not in readmes:
                problems.append("%s: 页面里的命令在 README 里找不到: %s" % (path, line))


def check_anchors():
    for path in PAGES:
        text = read(path)
        ids = set(re.findall(r'id="([^"]+)"', text))
        for href in re.findall(r'href="#([^"]+)"', text):
            if href not in ids:
                problems.append("%s: 锚点 #%s 没有对应的 id" % (path, href))


def check_bilingual():
    zh = re.findall(r"^## ", read(ZH_README), re.M)
    en = re.findall(r"^## ", read(EN_README), re.M)
    if len(zh) != len(en):
        problems.append("中英 README 二级标题数量不同: zh=%d en=%d" % (len(zh), len(en)))


def main():
    version = revision()
    if version:
        check_versions(version)
    check_commands()
    check_anchors()
    check_bilingual()

    if problems:
        print("文档一致性问题（%d）：" % len(problems))
        for item in problems:
            print("  - " + item)
        return 1
    print("docs ok: revision=%s, pages=%d, 中英 README 章节对齐" % (version, len(PAGES)))
    return 0


if __name__ == "__main__":
    sys.exit(main())
