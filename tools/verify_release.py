#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
L4：正式发布包的二进制核验。

不改包、不猜，全部按字节查：
  1. output-metadata.json 的 versionCode / versionName（与 app/build.gradle.kts 对齐）
  2. `lib/` 下只允许 arm64-v8a 与 armeabi-v7a（出现 x86_64 直接判死）
  3. `classes*.dex` 里能搜到本轮/上轮的关键中文字符串（说明新代码真的打进去了）
  4. 算 SHA-256，并把包复制成工作区根目录的 `VidSave-<version>-arm64.apk`

跑法：python tools/verify_release.py [版本号]
"""

from __future__ import annotations

import hashlib
import json
import os
import re
import shutil
import sys
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
GRADLE_FILE = os.path.join(ROOT, "app", "build.gradle.kts")
APK = os.path.join(ROOT, "app", "build", "outputs", "apk", "release", "app-release.apk")
META = os.path.join(ROOT, "app", "build", "outputs", "apk", "release", "output-metadata.json")

DEFAULT_VERSION_NAME = "4.4.9"
DEFAULT_VERSION_CODE = 80
ALLOWED_ABI = {"arm64-v8a", "armeabi-v7a"}

# 这些字符串必须能在 dex 里找到：既证明「新代码打进去了」，也证明没被打包流程吃掉
PROBES = [
    "直连快通道命中",               # 2.4.6：X/Telegram 纯 Kotlin 直连快通道
    "播放列表里有多个不同的密钥",   # 2.4.5：EXT-X-KEY 重复声明容错
    "已删除未完成的临时文件",       # 2.4.4：失败清残片
    "滑动窗口新增",                 # 2.4.4：无 ENDLIST 追片
    "分片序号不连续",               # 2.4.4：序号连续性校验
    "已暂停，断点已保留",           # 3.2.0：单任务暂停/继续（DownloadEngine）
    "TweetResultByRestId",          # 3.2.0：X 登录态 GraphQL 直连
    "vse2://vault/",                # 3.2.0：Media3 VaultChunkedDataSource
    "导字幕（发送到 SubNova）",       # 4.4.4：私密空间一键发往 SubNova 导字幕
    "com.subnova.app",              # 4.4.4：SubNova 目标包名
    "VSE3",                         # 4.4.7/4.4.8：私密空间 VSE3 加密格式
    "前台下载已达系统时长上限",       # 4.4.8：Android 14+ 前台服务超时处理
]

fails: list[str] = []


def ok(cond: bool, msg: str, detail: str = ""):
    print(("  [PASS] " if cond else "  [FAIL] ") + msg + (f" -> {detail}" if detail and not cond else ""))
    if not cond:
        fails.append(msg)


def read_expected_version_code() -> int:
    if os.path.isfile(GRADLE_FILE):
        with open(GRADLE_FILE, "r", encoding="utf-8") as f:
            text = f.read()
        m = re.search(r"\bversionCode\s*=\s*(\d+)", text)
        if m:
            return int(m.group(1))
    return DEFAULT_VERSION_CODE


def main() -> int:
    want = sys.argv[1] if len(sys.argv) > 1 else DEFAULT_VERSION_NAME
    want_code = read_expected_version_code()
    print("=" * 72)
    print(f"VidSave L4 · 正式包二进制核验（期望 {want} / versionCode {want_code}）")
    print("=" * 72)

    ok(os.path.isfile(APK), "release APK 存在", APK)
    if not os.path.isfile(APK):
        return 1

    # ---------- 1. 版本
    with open(META, "r", encoding="utf-8") as f:
        meta = json.load(f)
    el = meta["elements"][0]
    code = int(el["versionCode"])
    name = str(el["versionName"])
    print(f"  output-metadata: versionCode={code} versionName={name}")
    ok(code == want_code, f"versionCode == {want_code}", str(code))
    ok(name == want, f"versionName == {want}", name)

    # ---------- 2. ABI
    with zipfile.ZipFile(APK) as z:
        names = z.namelist()
        abis = sorted({n.split("/")[1] for n in names if n.startswith("lib/") and n.count("/") >= 2})
        print(f"  lib/ 下的 ABI：{abis}")
        ok(set(abis) == ALLOWED_ABI, f"lib/ 只含 {sorted(ALLOWED_ABI)}", str(abis))
        ok("x86_64" not in abis, "绝无 x86_64", str(abis))

        dexes = [n for n in names if n.startswith("classes") and n.endswith(".dex")]
        ok(len(dexes) > 0, "APK 里有 dex", str(dexes))
        blob = b"".join(z.read(d) for d in dexes)

    for p in PROBES:
        ok(p.encode("utf-8") in blob, f"dex 里含「{p}」")

    # ---------- 3. SHA-256 + 交付名
    h = hashlib.sha256()
    with open(APK, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    digest = h.hexdigest()
    size_mb = os.path.getsize(APK) / 1048576
    print(f"  SHA-256 = {digest}")
    print(f"  体积 = {size_mb:.1f} MB")

    dst = os.path.join(ROOT, f"VidSave-{want}-arm64.apk")
    shutil.copyfile(APK, dst)
    ok(os.path.isfile(dst), "已复制到工作区根目录", dst)
    # 复制完再核一遍哈希，确保交付的那份和核验的那份是同一个
    h2 = hashlib.sha256()
    with open(dst, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h2.update(chunk)
    ok(h2.hexdigest() == digest, "交付副本哈希与核验包一致")

    print(f"  安装包：{dst}")
    print("\n" + "=" * 72)
    if fails:
        print(f"L4 结果：FAIL（{len(fails)} 项）")
        for x in fails:
            print("  · " + x)
        return 1
    print("L4 结果：PASS")
    print("=" * 72)
    return 0


if __name__ == "__main__":
    sys.exit(main())
