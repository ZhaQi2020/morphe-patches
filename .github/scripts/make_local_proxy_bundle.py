#!/usr/bin/env python3
"""把构建产物整理成 Morphe Manager 能读的在线补丁源。

产出两个文件，都放在仓库根目录（同时复制一份到 dist/ 供 Release 上传）：

  patches-bundle.json  Manager「添加补丁源」要读的就是它
  patches-list.json    gradlew generatePatchesList 生成，列出每个补丁支持哪些 App 版本

环境变量（由 workflow 注入）：
  VERSION   发布版本号，形如 2.5.137
  UPSTREAM  本次同步的上游 main commit 短 SHA
  MERGED    上游是否成功合并（true / false）
  LP_SIGNING_KEY  Base64 编码的 32 字节 Ed25519 私钥，存 GitHub Actions Secret
"""

import base64
import glob
import hashlib
import json
import os
import shutil
import struct
import zipfile
from datetime import datetime, timezone

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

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


def sign_bundle(path):
    """按 Morphe 的 MorpheSig1 格式给 mpp 的 ZIP comment 签名，并返回 Base64 公钥。

    签名内容是 ASCII ``MorpheSig1`` + 未签名 ZIP 的 SHA-256；ZIP comment 本身
    不参与摘要。密钥与官方无关，只用于这个 fork，Manager 第一次安装后固定它。
    """
    encoded_key = os.environ.get("LP_SIGNING_KEY", "").strip()
    if not encoded_key:
        raise SystemExit("缺少 LP_SIGNING_KEY Actions Secret，拒绝发布未签名补丁包")

    seed = base64.b64decode(encoded_key, validate=True)
    if len(seed) != 32:
        raise SystemExit("LP_SIGNING_KEY 必须是 Base64 编码的 32 字节 Ed25519 私钥")
    private_key = Ed25519PrivateKey.from_private_bytes(seed)
    public_raw = private_key.public_key().public_bytes(
        encoding=serialization.Encoding.Raw,
        format=serialization.PublicFormat.Raw,
    )
    public_key = base64.b64encode(public_raw).decode("ascii")

    with open(path, "rb") as f:
        data = f.read()
    eocd = data.rfind(b"PK\x05\x06")
    if eocd < 0 or eocd + 22 > len(data):
        raise SystemExit(f"{path} 不是完整 ZIP，不能签名")
    comment_length = struct.unpack_from("<H", data, eocd + 20)[0]
    if eocd + 22 + comment_length != len(data):
        raise SystemExit(f"{path} 的 ZIP 尾部结构异常，不能签名")
    if comment_length:
        raise SystemExit(f"{path} 已有 ZIP comment；请先使用未签名产物")

    signature = private_key.sign(b"MorpheSig1" + hashlib.sha256(data).digest())
    comment = b"MorpheSig1 " + base64.b64encode(public_raw) + b" " + base64.b64encode(signature)
    signed = data[:eocd + 20] + struct.pack("<H", len(comment)) + comment
    with open(path, "wb") as f:
        f.write(signed)

    # 发布前独立验证一遍，避免密钥、EOCD 偏移或编码错误把坏包发出去。
    actual_comment = signed[eocd + 22:]
    parts = actual_comment.split(b" ")
    if len(parts) != 3 or parts[0] != b"MorpheSig1":
        raise SystemExit("写入签名 comment 失败")
    unsigned = signed[:eocd + 20] + b"\x00\x00"
    private_key.public_key().verify(
        base64.b64decode(parts[2]),
        b"MorpheSig1" + hashlib.sha256(unsigned).digest(),
    )
    if base64.b64decode(parts[1]) != public_raw:
        raise SystemExit("签名中的公钥不匹配")
    print(f"签名完成并验证通过，公钥指纹 {hashlib.sha256(public_raw).hexdigest()[:16]}")

    # CI 顺序错了时，generatePatchesList 会把 classes.dex 从 mpp 里覆盖掉；
    # 这种包 ZIP/签名都正常，却在 Manager 里显示 0 个补丁。发布前直接拦住。
    with zipfile.ZipFile(path) as archive:
        names = set(archive.namelist())
        if "classes.dex" not in names:
            raise SystemExit("产物缺少 classes.dex；buildAndroid 必须是最后一个 Gradle 任务")
        for module in ("music", "youtube", "shared"):
            if f"extensions/{module}.mpe" not in names:
                raise SystemExit(f"产物缺少 extensions/{module}.mpe")
        # 内置代理已整体迁到 microG（127.0.0.1:12310），App 侧必须干净：
        # 补丁、桥接类、首启弹窗都不该再被打进包里，否则用户会看到两套入口。
        if b"Local proxy host" in archive.read("classes.dex"):
            raise SystemExit("classes.dex 里仍残留 Local proxy host 补丁")
        if b"ProxySetupPrompt" in archive.read("extensions/shared.mpe"):
            raise SystemExit("shared.mpe 里仍残留首启订阅弹窗实现")
        if b"ProxyBridge" in archive.read("extensions/youtube.mpe") or b"ProxyBridge" in archive.read("extensions/music.mpe"):
            raise SystemExit("youtube/music.mpe 里仍残留代理桥接类")
        if archive.testzip() is not None:
            raise SystemExit("签名后的 ZIP 完整性校验失败")
    print("产物自检通过：classes.dex 完整且 App 侧已无内置代理残留")
    return public_key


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
    public_key = sign_bundle(mpp_path)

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
        "* 内置代理已从 App 侧移除：代理改由 LP microG 提供，监听 `127.0.0.1:12310`",
        "* MicroG 内「内置代理」可填订阅链接、选节点、设置节点更新周期与健康检查周期，节点不可用时自动切换",
        "",
        "使用方式：MicroG 中填好订阅并选节点后，在 YouTube / YouTube Music 原版 Network proxy 里填 `127.0.0.1` 和 `12310`。",
    ])

    bundle = {
        "created_at": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%S"),
        "description": description,
        "download_url": download_url,
        # 签名内嵌在 mpp 的 ZIP comment 中，不需要额外的 .asc 文件。
        "signature_download_url": "",
        "version": VERSION,
        "public_key": public_key,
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
        print(f"补丁总数 {len(names)}，内置代理补丁残留：{has_proxy}")
        if has_proxy:
            print("::warning::补丁清单里仍有 Local proxy host（可能是 build/libs 下的旧产物），请确认 classes.dex 自检已通过")

    print(json.dumps(bundle, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()