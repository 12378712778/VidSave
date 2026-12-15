#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
L4：正式发布包的二进制核验。

不改包、不猜，全部按字节查：
  1. output-metadata.json 的 versionCode / versionName（与 app/build.gradle.kts 对齐）
  2. `lib/` 下只允许 arm64-v8a（出现 x86_64 或 armeabi-v7a 直接判死），且必须包含非空 `lib/arm64-v8a/libc++_shared.so`
  3. 签名证书 SHA-256 指纹锁定（防止误换签名导致无法原地覆盖升级）
  4. `classes*.dex` 里能搜到本轮/上轮的关键字符串探针，并支持可选读取 R8 `mapping.txt`
     配合核验混淆后的核心类符号（兼容开启全量混淆的 Release APK）
  5. 算 SHA-256，并把包复制成工作区根目录的 `VidSave-<version>-arm64.apk`

跑法：python tools/verify_release.py [版本号] [--mapping <mapping.txt路径>]
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
GRADLE_FILE = os.path.join(ROOT, "app", "build.gradle.kts")
APK = os.path.join(ROOT, "app", "build", "outputs", "apk", "release", "app-release.apk")
META = os.path.join(ROOT, "app", "build", "outputs", "apk", "release", "output-metadata.json")
DEFAULT_MAPPING = os.path.join(ROOT, "app", "build", "outputs", "mapping", "release", "mapping.txt")

DEFAULT_VERSION_NAME = "4.6.15"
DEFAULT_VERSION_CODE = 107
ALLOWED_ABI = {"arm64-v8a"}
REQUIRED_NATIVE_LIBS = [
    "lib/arm64-v8a/libc++_shared.so",
]
EXPECTED_CERT_SHA256 = os.environ.get("VS_EXPECTED_CERT_SHA256", "").strip().lower()

# 这些字符串必须能在 dex 里找到：既证明「新代码打进去了」，也证明没被打包流程吃掉
PROBES = [
    "直连快通道命中",               # 2.4.6：X/Telegram 纯 Kotlin 直连快通道
    "直连 HLS 密钥数超过上限",       # 4.6.3：EXT-X-KEY 密钥数上限校验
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
    "磁盘空间不足，无法继续写入",     # 4.5.5：直链下载磁盘满止损（DirectDownloader）
    "私密索引解密失败",               # 4.5.5/4.5.6：私密空间索引防损防覆盖（VaultStore）
    "VidSave:DownloadWakeLock",      # 4.5.6：前台下载局部唤醒锁（DownloadService）
    "速率持续衰减，已轮换 HTTP/1.1 连接池",  # 4.6.5：HLS 会话级 HTTP/1.1 连接池衰减轮换（HlsDownloader）
    "切换 HTTP/1.1 独立连接",              # 4.6.6：HLS 播放列表弱网重试与 HTTP/1.1 兜底（HlsDownloader）
    "m3u8:native",                         # 4.6.7：YtDlpRunner HLS 强制原生拉流防 .jpeg 伪装分片被拒
    "探测被中断",                           # 4.6.7：FfmpegCheck 可中断 ReentrantLock 锁保护
    "页内共享缓存续传",                     # 4.6.8：PagePuller 共享 .hls_cache_* 打破 403 断点死锁
]

# 当提供 R8 mapping.txt 时，额外核验核心业务类已编译进混淆后的 DEX
MAPPING_SYMBOL_PROBES = [
    "com.vidsave.app.DownloadService",
    "com.vidsave.app.util.DownloadEngine",
    "com.vidsave.app.util.HlsDownloader",
    "com.vidsave.app.util.FastExtractors",
    "com.vidsave.app.util.VaultChunked",
    "com.vidsave.app.util.VaultChunkedDataSource",
]

CLASS_MAP_RE = re.compile(r"^([A-Za-z0-9_.$]+)\s+->\s+([A-Za-z0-9_.$]+):$")
CERT_SHA256_RE = re.compile(r"certificate\s+SHA-256\s+digest:\s*([0-9a-fA-F:]+)", re.IGNORECASE)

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


def read_expected_version_name() -> str:
    if os.path.isfile(GRADLE_FILE):
        with open(GRADLE_FILE, "r", encoding="utf-8") as f:
            text = f.read()
        m = re.search(r'\bversionName\s*=\s*"([^"]+)"', text)
        if m:
            return m.group(1)
    return DEFAULT_VERSION_NAME


def parse_mapping(mapping_path: str) -> dict[str, str]:
    """解析 R8 mapping.txt，返回 {原类名: 混淆后类名}。"""
    class_map: dict[str, str] = {}
    with open(mapping_path, "r", encoding="utf-8", errors="replace") as f:
        for raw_line in f:
            line = raw_line.strip()
            if not line or line.startswith("#") or raw_line.startswith(" "):
                continue
            m = CLASS_MAP_RE.match(line)
            if m:
                class_map[m.group(1)] = m.group(2)
    return class_map


def class_to_dex_descriptor(class_name: str) -> bytes:
    return ("L" + class_name.replace(".", "/") + ";").encode("utf-8")


def find_apksigner() -> str | None:
    """按 PATH -> ANDROID_HOME/ANDROID_SDK_ROOT 下最新 build-tools 顺序查找 apksigner。"""
    direct = shutil.which("apksigner") or shutil.which("apksigner.bat")
    if direct:
        return direct
    candidates: list[tuple[tuple[int, ...], str]] = []
    for env_key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        sdk_root = os.environ.get(env_key, "").strip()
        if not sdk_root:
            continue
        bt_dir = os.path.join(sdk_root, "build-tools")
        if not os.path.isdir(bt_dir):
            continue
        for entry in os.listdir(bt_dir):
            ver_dir = os.path.join(bt_dir, entry)
            if not os.path.isdir(ver_dir):
                continue
            for bin_name in ("apksigner", "apksigner.bat"):
                bin_path = os.path.join(ver_dir, bin_name)
                if os.path.isfile(bin_path):
                    nums = tuple(int(x) for x in re.findall(r"\d+", entry))
                    candidates.append((nums, bin_path))
                    break
    if not candidates:
        return None
    candidates.sort(key=lambda item: item[0], reverse=True)
    return candidates[0][1]


def verify_apk_signature(apk_path: str, zip_names: list[str] | None = None, expected_cert_sha256: str = "") -> None:
    """核验 Release APK 签名完整性，并在配置了期望指纹时校验证书 SHA-256（fail-closed，必须通过 apksigner）。"""
    apksigner = find_apksigner()
    if not apksigner:
        ok(
            False,
            "apksigner 可用并完成密码学验签（fail-closed）",
            "未在 PATH 或 ANDROID_HOME/ANDROID_SDK_ROOT/build-tools 中找到 apksigner，拒绝跳过密码学验签",
        )
        return

    proc = subprocess.run(
        [apksigner, "verify", "--verbose", "--print-certs", apk_path],
        capture_output=True,
        text=True,
    )
    output = (proc.stdout or "") + "\n" + (proc.stderr or "")
    ok(proc.returncode == 0, "apksigner 签名完整性校验通过", output.strip().splitlines()[-1] if output.strip() else "exit != 0")
    digests = [m.replace(":", "").lower() for m in CERT_SHA256_RE.findall(output)]
    expected = (expected_cert_sha256 or EXPECTED_CERT_SHA256).replace(":", "").strip().lower()
    if expected:
        cert_matched = bool(digests) and all(d == expected for d in digests)
        detail = (
            f"实际={digests} 期望={expected}"
            if digests
            else "未从 apksigner 输出中解析到证书 SHA-256 指纹"
        )
        ok(cert_matched, f"Release APK 证书 SHA-256 指纹锁定匹配 ({expected[:12]}...)", detail)
    else:
        ok(
            bool(digests),
            f"Release APK 证书 SHA-256 已解析（未设置 VS_EXPECTED_CERT_SHA256，跳过严格指纹锁定；当前={digests[0][:12] + '...' if digests else '无'}）",
            "未从 apksigner 输出中解析到证书 SHA-256 指纹",
        )


def parse_args(argv: list[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="VidSave L4 正式包二进制核验")
    parser.add_argument("version", nargs="?", default=None, help="期望的 versionName（默认从 app/build.gradle.kts 读取）")
    parser.add_argument(
        "--mapping",
        default=None,
        help="可选 R8 mapping.txt 路径（未指定时默认检测 app/build/outputs/mapping/release/mapping.txt）",
    )
    parser.add_argument(
        "--expected-cert-sha256",
        default=None,
        help="可选期望的签名证书 SHA-256 指纹（也可通过环境变量 VS_EXPECTED_CERT_SHA256 指定）",
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    fails.clear()
    args = parse_args(sys.argv[1:] if argv is None else argv)
    want = args.version or read_expected_version_name()
    explicit_mapping = args.mapping is not None
    mapping_path = args.mapping if explicit_mapping else DEFAULT_MAPPING
    want_code = read_expected_version_code()

    print("=" * 72)
    print(f"VidSave L4 · 正式包二进制核验（期望 {want} / versionCode {want_code}）")
    print("=" * 72)

    ok(os.path.isfile(APK), "release APK 存在", APK)
    if not os.path.isfile(APK):
        return 1

    # ---------- 1. 版本
    ok(os.path.isfile(META), "output-metadata.json 存在", META)
    if os.path.isfile(META):
        with open(META, "r", encoding="utf-8") as f:
            meta = json.load(f)
        el = meta["elements"][0]
        code = int(el["versionCode"])
        name = str(el["versionName"])
        print(f"  output-metadata: versionCode={code} versionName={name}")
        ok(code == want_code, f"versionCode == {want_code}", str(code))
        ok(name == want, f"versionName == {want}", name)

    # ---------- 2. ABI & DEX
    with zipfile.ZipFile(APK) as z:
        names = z.namelist()
        abis = sorted({n.split("/")[1] for n in names if n.startswith("lib/") and n.count("/") >= 2})
        print(f"  lib/ 下的 ABI：{abis}")
        ok(set(abis) == ALLOWED_ABI, f"lib/ 只含 {sorted(ALLOWED_ABI)}", str(abis))
        ok("x86_64" not in abis, "绝无 x86_64", str(abis))

        name_set = set(names)
        arm64_libs = sorted(n for n in names if n.startswith("lib/arm64-v8a/"))
        for req_lib in REQUIRED_NATIVE_LIBS:
            present = req_lib in name_set and z.getinfo(req_lib).file_size > 0
            detail = (
                "文件大小为 0 字节"
                if req_lib in name_set
                else f"缺失 {req_lib}；lib/arm64-v8a/ 实际包含 {len(arm64_libs)} 个文件: {arm64_libs}"
            )
            ok(present, f"APK 包含必需原生库「{req_lib}」", detail)

        dexes = [n for n in names if n.startswith("classes") and n.endswith(".dex")]
        ok(len(dexes) > 0, "APK 里有 dex", str(dexes))
        blob = b"".join(z.read(d) for d in dexes)

    # ---------- 2.5 签名与证书 SHA-256 指纹锁定核验
    verify_apk_signature(APK, names, args.expected_cert_sha256 or EXPECTED_CERT_SHA256)

    # ---------- 3. 强制读取 R8 mapping.txt 辅助核验混淆后的核心类
    class_map: dict[str, str] = {}
    if mapping_path and os.path.isfile(mapping_path):
        class_map = parse_mapping(mapping_path)
        print(f"  已加载 R8 mapping.txt（共映射 {len(class_map)} 个类）：{mapping_path}")
        for orig_cls in MAPPING_SYMBOL_PROBES:
            obf_cls = class_map.get(orig_cls)
            if obf_cls is None:
                ok(False, f"mapping.txt 包含核心类「{orig_cls}」", "未在 mapping.txt 中找到")
            else:
                desc = class_to_dex_descriptor(obf_cls)
                ok(
                    desc in blob,
                    f"dex 含映射类「{orig_cls}」->「{obf_cls}」",
                    f"未找到 DEX 描述符 {desc.decode('utf-8')}",
                )
    else:
        ok(False, "R8 mapping.txt 存在", mapping_path)

    for p in PROBES:
        found = p.encode("utf-8") in blob
        if not found and p in class_map:
            found = class_to_dex_descriptor(class_map[p]) in blob
        ok(found, f"dex 里含「{p}」")

    # ---------- 4. SHA-256 + 交付名
    h = hashlib.sha256()
    with open(APK, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    digest = h.hexdigest()
    size_mb = os.path.getsize(APK) / 1048576
    print(f"  SHA-256 = {digest}")
    print(f"  体积 = {size_mb:.1f} MB")

    if fails:
        print("\n" + "=" * 72)
        print(f"L4 结果：FAIL（{len(fails)} 项），已跳过复制坏包到工作区根目录")
        for x in fails:
            print("  · " + x)
        print("=" * 72)
        return 1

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
        print("=" * 72)
        return 1
    print("L4 结果：PASS")
    print("=" * 72)
    return 0


if __name__ == "__main__":
    sys.exit(main())
