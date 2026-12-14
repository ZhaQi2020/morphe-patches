#!/usr/bin/env python3
"""自动解决与上游 MorpheApp/morphe-patches 合并时的「已知冲突」。

上游每次发版几乎都会动这几类文件，人工解一次、下次又冲突：

  README.md / CHANGELOG.md        自动生成的文档与变更记录，取上游即可
  patches-bundle.json             我们的在线源清单，必须保留自己的（否则 Manager
  patches-list.json               会读到上游的下载地址与版本号）
  addresources/values*/<app>/strings.xml
                                  Crowdin 每次都在末尾追加翻译，和我们的
                                  morphe_local_proxy_* 文案撞在同一处

只处理「冲突块里我们这侧除内置代理字符串外没有别的内容」的情况；一旦发现
我们这侧还夹着别的改动，说明上游真的重构了，这时直接失败，让 workflow 退回
「放弃合并、按现有代码构建」，不冒险。

退出码：0 全部解决并已 git add；1 有无法自动处理的冲突。
"""

import os
import re
import subprocess
import sys
import xml.etree.ElementTree as ET

OURS_ONLY = (
    "patches-bundle.json",
    "patches-list.json",
    # 官方 semantic-release 流程已由 local-proxy-release.yml 取代，保留我们的停用版
    ".github/workflows/release.yml",
)
THEIRS_ONLY = ("README.md", "CHANGELOG.md")

# 只匹配由本仓库字符串资源引起的冲突，且我们这侧仅新增 morphe_local_proxy_* 行。
CONFLICT_BLOCK = re.compile(
    r"<<<<<<< [^\n]*\n(.*?)\n?=======\n(.*?)>>>>>>> [^\n]*\n",
    re.S,
)
STRING_LINE = re.compile(r'^\s*<string name="([^"]+)">')
COMMENT_LINE = re.compile(r'^\s*<!--.*-->\s*$')


def run(*args, check=True):
    return subprocess.run(args, check=check, capture_output=True, text=True)


def conflicted_files():
    out = run("git", "diff", "--name-only", "--diff-filter=U").stdout
    return [line.strip() for line in out.splitlines() if line.strip()]


def is_strings_file(path):
    return path.startswith("patches/src/main/resources/addresources/") and path.endswith("strings.xml")


def merge_strings(path):
    """上游块全保留，把我方新增的 morphe_local_proxy_* 行追加在后面。"""
    with open(path, encoding="utf-8") as f:
        content = f.read()

    blocks = list(CONFLICT_BLOCK.finditer(content))
    if len(blocks) != 1:
        return False, f"{len(blocks)} 个冲突块，先不自动处理"

    block = blocks[0]
    ours, theirs = block.group(1), block.group(2)

    # 上游块的 key 集合：我方块里同名但非代理的字符串一律让位给上游版本
    theirs_keys = set(re.findall(r'<string name="([^"]+)">', theirs))

    proxy_lines = []
    for line in ours.splitlines():
        stripped = line.strip()
        if not stripped or COMMENT_LINE.match(stripped):
            continue
        match = STRING_LINE.match(line)
        if not match:
            return False, f"我方冲突块里还有别的内容：{stripped[:60]}"
        if match.group(1).startswith("morphe_local_proxy_"):
            # 只保留 _title / _summary：早期版本还有一批无后缀的旧 key，
            # 它们没有被任何偏好项引用，留着只会拖大资源表。
            if match.group(1).endswith(("_title", "_summary")):
                proxy_lines.append(line)
        elif match.group(1) not in theirs_keys:
            # 上游没有这个 key，说明是我方独有改动，自动合并会丢内容
            return False, f"我方独有字符串 {match.group(1)} 落在冲突块里"

    if not proxy_lines:
        return False, "我方冲突块里没有内置代理字符串"

    # 同一个 key 只保留第一次出现
    seen, kept = set(), []
    for line in proxy_lines:
        key = STRING_LINE.match(line).group(1)
        if key in seen:
            continue
        seen.add(key)
        kept.append(line)

    merged = theirs.rstrip("\n") + "\n" + "\n".join(kept) + "\n"
    content = content[: block.start()] + merged + content[block.end():]

    try:
        ET.fromstring(content)
    except ET.ParseError as e:
        return False, f"合并后 XML 不合法：{e}"

    keys = re.findall(r'<string name="([^"]+)">', content)
    dup = {k for k in keys if keys.count(k) > 1 and k.startswith("morphe_local_proxy")}
    if dup:
        return False, f"合并后仍有重复的代理 key：{sorted(dup)}"

    with open(path, "w", encoding="utf-8") as f:
        f.write(content)
    return True, f"追加 {len(kept)} 条内置代理字符串"


def take(path, side):
    run("git", "checkout", f"--{side}", "--", path)


def main():
    files = conflicted_files()
    if not files:
        print("没有冲突")
        return 0

    unresolved = []
    for path in files:
        if path in OURS_ONLY:
            take(path, "ours")
            print(f"{path}：保留本仓库版本")
        elif path in THEIRS_ONLY:
            take(path, "theirs")
            print(f"{path}：取上游版本")
        elif is_strings_file(path):
            ok, message = merge_strings(path)
            print(f"{path}：{message}")
            if not ok:
                unresolved.append(path)
                continue
        else:
            print(f"{path}：未知冲突，需人工处理")
            unresolved.append(path)
            continue
        run("git", "add", "--", path)

    if unresolved:
        print("无法自动解决：" + ", ".join(unresolved))
        return 1

    print("全部冲突已自动解决")
    return 0


if __name__ == "__main__":
    sys.exit(main())