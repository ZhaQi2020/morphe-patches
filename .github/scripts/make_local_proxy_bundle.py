#!/usr/bin/env python3
"""把构建产物整理成 Morphe Manager 能读的在线补丁源。

产出两个文件，都放在仓库根目录（同时复制一份到 dist/ 供 Release 上传）：

  patches-bundle.json  Manager「添加补丁源」要读的就是它
  patches-list.json    gradlew generatePatchesList 生成，列出每个补丁支持哪些 App 版本

环境变量（由 workflow 注入）：
  VERSION   发布版本号，形如 2.5.137
  UPSTREAM  本次同步的上游 main commit 短 SHA
  MERGED    上游是否成功合并（true / false）
"""

import glob
import json
import os
import re
import shutil
import subprocess
from datetime import datetime, timezone

REPO = os.environ["GITHUB_REPOSITORY"]
VERSION = os.environ["VERSION"]
UPSTREAM = os.environ.get("UPSTREAM", "")
MERGED = os.environ.get("MERGED", "false")

TAG = "lp-latest"
DIST = "dist"


def find_bundle():
    """取 buildAndroid 产出的 mpp，排除 sources / javadoc。"""
    candidates = [
        p for p in glob.glob("patches/build/libs/*.mpp")
        if "sources" not in p and "javadoc" not in p
    ]
    if not candidates:
        raise SystemExit("找不到 .mpp 产物，先确认 buildAndroid 成功")
    return max(candidates, key=os.path.getmtime)


def read_upstream_version():
    with open("gradle.properties", encoding="utf-8") as f:
        for line in f:
            if line.strip().startswith("version"):
                return line.split("=", 1)[1].strip()
    return "0.0.0"


def patch_names():
    """从 patches-list.json 里取补丁名，用来判断内置代理补丁在不在。"""
    try:
        with open("patches-list.json", encoding="utf-8") as f:
            data = json.load(f)
    except Exception:
        return []
    names = []
    for entry in data.get("patches", []) if isinstance(data.get("patches"), list) else []:
        if isinstance(entry, dict) and entry.get("name"):
            names.append(entry["name"])
    return names


def main():
    os.makedirs(DIST, exist_ok=True)

    src = find_bundle()
    mpp_name = f"patches-{VERSION}-lp.mpp"
    mpp_path = os.path.join(DIST, mpp_name)
    shutil.copyfile(src, mpp_path)
    print(f"产物 {src} -> {mpp_path} ({os.path.getsize(mpp_path) / 1048576:.1f} MB)")

    upstream_version = read_upstream_version()
    download_url = f"https://github.com/{REPO}/releases/download/{TAG}/{mpp_name}"

    sync_line = (
        f"* 上游 MorpheApp/morphe-patches @ `{UPSTREAM}`"
        if MERGED == "true"
        else f"* 上游 @ `{UPSTREAM}` 合并冲突，本次按分支现有代码构建"
    )

    description = "\n".join([
        f"## LP Patches {VERSION}",
        "",
        sync_line,
        f"* 基于上游版本 `{upstream_version}`",
        "* 内置补丁：`Local proxy host`（进程内 VLESS 客户端 + 本地 HTTP 代理）",
        "",
        "首次打开 YouTube Music 会弹框要求填写订阅链接，不再内置任何地址。",
    ])

    bundle = {
        "created_at": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%S"),
        "description": description,
        "download_url": download_url,
        # 我们不做签名，Manager 会跳过签名校验。
        "signature_download_url": "",
        "version": VERSION,
        "public_key": "",
    }

    for target in ("patches-bundle.json", os.path.join(DIST, "patches-bundle.json")):
        with open(target, "w", encoding="utf-8") as f:
            json.dump(bundle, f, ensure_ascii=False, indent=2)
            f.write("\n")

    if os.path.exists("patches-list.json"):
        shutil.copyfile("patches-list.json", os.path.join(DIST, "patches-list.json"))
        # generatePatchesList 产出的版本号是 gradle.properties 里的原值，统一改成发布版本，
        # 避免 Manager 里显示两个版本号。
        with open("patches-list.json", encoding="utf-8") as f:
            listing = json.load(f)
        listing["version"] = VERSION
        with open("patches-list.json", "w", encoding="utf-8") as f:
            json.dump(listing, f, ensure_ascii=False, indent=2)
            f.write("\n")
        shutil.copyfile("patches-list.json", os.path.join(DIST, "patches-list.json"))
    else:
        print("警告：没有 patches-list.json，Manager 里补丁的适用范围可能显示不出来")

    names = patch_names()
    if names:
        has_proxy = any("Local proxy host" in n for n in names)
        print(f"补丁总数 {len(names)}，内置代理补丁存在：{has_proxy}")
        if not has_proxy:
            print("::warning::补丁清单里没有 Local proxy host，检查补丁是否被打包")

    print(json.dumps(bundle, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()