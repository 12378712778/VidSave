<div align="center">

<img src="docs/assets/vidsave-hero-banner.svg" alt="VidSave — 旗舰级开源安卓视频下载引擎与 VSE3 私密空间" width="100%" />

<br />

**简体中文** · [English](README.md)

<br />

### 不妥协的安卓视频下载引擎与硬件级 VSE3 加密私密空间
**多通道自愈下载 · 动态抢单并发 · 403 会话级破锁 · 零落盘流式解密播放 · 零广告零追踪**

<p>
  <a href="https://github.com/12378712778/VidSave/releases/latest">
    <img src="https://img.shields.io/github/v/release/12378712778/VidSave?label=Release&color=2563EB&style=flat-square" alt="Latest Release v4.6.15" />
  </a>
  <a href="LICENSE">
    <img src="https://img.shields.io/badge/License-GPL--3.0-0EA5E9?style=flat-square" alt="License: GPL-3.0" />
  </a>
  <a href="https://github.com/12378712778/VidSave/actions/workflows/ci.yml">
    <img src="https://github.com/12378712778/VidSave/actions/workflows/ci.yml/badge.svg" alt="Android CI" />
  </a>
  <a href="https://kotlinlang.org/">
    <img src="https://img.shields.io/badge/Kotlin-2.3.0-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin 2.3.0" />
  </a>
  <a href="https://developer.android.com/">
    <img src="https://img.shields.io/badge/Android-7.0%2B%20%28arm64--v8a%29-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 7.0+ arm64-v8a" />
  </a>
  <img src="https://img.shields.io/badge/Ads%20%26%20Trackers-Zero-10B981?style=flat-square" alt="Zero Ads and Zero Trackers" />
</p>

<p>
  <a href="#-快速下载与-sha-256-校验"><strong>立即下载 v4.6.15 APK</strong></a> ·
  <a href="#-为什么是-vidsave">为什么是 VidSave</a> ·
  <a href="#-架构总览">架构总览</a> ·
  <a href="#-核心技术深潜">核心技术深潜</a> ·
  <a href="#-从源码构建与签名">从源码构建</a>
</p>

</div>

# VidSave — 免费无广告开源安卓视频下载器、M3U8 嗅探转 MP4 与本地加密私密视频保险箱

> [English README](README.md) · [中文官网](https://12378712778.github.io/VidSave/zh/) · **免费无广告开源安卓下载工具 / 1DM 开源替代**（与 Google Play 同名闭源应用无关，不绕过 DRM，仅用于个人合法媒体离线缓存与本地隐私保护）。

[![通过 Obtainium 一键订阅更新](https://img.shields.io/badge/Obtainium-%E4%B8%80%E9%94%AE%E8%AE%A2%E9%98%85%E6%9B%B4%E6%96%B0-7C3AED?style=for-the-badge)](https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22com.vidsave.app%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2F12378712778%2FVidSave%22%2C%22author%22%3A%2212378712778%22%2C%22name%22%3A%22VidSave%22%7D) [![中文官方网站](https://img.shields.io/badge/%E5%AE%98%E6%96%B9%E7%BD%91%E7%AB%99-12378712778.github.io%2FVidSave%2Fzh-0F766E?style=for-the-badge)](https://12378712778.github.io/VidSave/zh/)



> **当前正式版**：`v4.6.15`（`versionCode 107` · `2026-12-15`）· `VidSave-4.6.15-arm64.apk`（~54.5 MB / 57,122,014 B）· **100% 开源（GPL-3.0）**
>
> 一款**免费、无广告**的开源手机视频下载软件与网页视频嗅探器：底层融合 [yt-dlp](https://github.com/yt-dlp/yt-dlp) / [youtubedl-android](https://github.com/yausername/youtubedl-android)（`0.18.1` + `ffmpeg 0.18.1`，支持 YouTube、推特 / X 视频下载及 1,800+ 站点）、内置浏览器媒体抓包与 M3U8 下载自动合并转 MP4（`m3u8转mp4` 无损封装）、多线程后台下载与防 403 断点续传（`PagePuller` 跨通道兜底），以及严格 **Fail-Closed** 的 Android Keystore + AES-256-GCM **VSE3** 加密保险箱（隐藏私密视频、与系统相册隔离，支持离线缓存直播与 Media3 卡帧自救）。

---

## 🔥 为什么是 VidSave？

绝大多数安卓视频下载器，只做到了“能跑通理想链路”，一进真实弱网与严苛 CDN 现场就集体翻车：

- **脆弱的单通道套壳**：把 `yt-dlp` 往 Android 里一塞就叫产品——遇到单连接 HTTP/2 限速直接掉到几十 KB/s，遇到 CDN 并发 403 直接整条任务暴毙，遇到 `Origin`/`Cookie` 锁死的网页 HLS 束手无策，连 Telegram 公开频道历史批量采集都做不到。
- **黑盒闭源广告软件**：动辄塞满广告 SDK、埋点追踪、会员弹窗，所谓“私密文件夹”往往只是改个后缀或加个 `.nomedia`，明文视频依然裸奔在共享存储里，随时被其他应用扫走。

**VidSave 走的是完全不同的工程路线：把桌面级网络工程、密码学信封加密与四层自动化质量门禁，完整塞进一个 54.5 MB 的单架构开源 APK。**

1. **多通道容错，绝不单点暴毙**：直链动态抢单、原生并发 HLS、X GraphQL 快通道、Telegram `t.me/s/` 翻页采集、不可见但 DOM 可见的 `WindowSniffer`、页面内 `PagePuller` JS 桥、以及 `yt-dlp` 1,800+ 站点引擎层层接力。
2. **弱网与反爬现场自愈**：HTTP/1.1 独立连接池 + 3 池 HTTP/2 降级 + 单协程归一化 `SpeedRotationTracker` 掉速自动换池；遇到并发 403 触发带 `epoch` 防惊群的会话级 4 阶探测阶梯；即使直连彻底撞墙，切入 `PagePuller` 也能共享 `.hls_cache_*` 接着下，绝不从 0 重来。
3. **真加密，而非假隐藏**：私密空间采用 **VSE3 分块信封加密**——Android Keystore 硬件保护主密钥（KEK）包裹每文件独立随机 256-bit DEK，主体按 512 KB 分块 AES-256-GCM 认证加密；生产环境严格 **Fail-Closed**，加密失败宁可中止清理也绝不落一字节明文；播放全程零临时明文文件，Media3 ExoPlayer 直连流式解密并支持任意进度毫秒级 seek。
4. **工程洁癖拉满**：SSRF / Fake-IP / 禁止 HTTPS→HTTP 降级 / 跨域自动剥离 Cookie；全量 R8 混淆 + NDK 可复现 `libc++_shared.so` 打包 + L1–L4 四层自动化测试与发包门禁。

---

## 🔗 生态联动：SubNova-Android

VidSave 与 [**SubNova-Android**](https://github.com/12378712778/SubNova-Android)（代码 `MIT` · 模型权重 `CC-BY-NC-SA-4.0`）互为搭档，保存下来的视频可以完全在端侧变成日译中双语硬字幕：

1. 在 VidSave 中下载或保存视频。
2. 点击系统「分享」→ 选择 **SubNova**（已注册 `video/*` 的 `ACTION_SEND` 接收入口）。
3. SubNova 端侧完成 ASR（SenseVoice-Small INT8）→ 本地翻译（Sakura-1.5B + `llama.cpp`）→ Media3 GPU 硬字幕压制，全程**零 `INTERNET` 权限**，无服务器、无上传、无账号。

已签名 Lite-Compat 直装包（约 1.34 GiB，ARMv8.2+）：[SubNova-v10.0-lite-compat.apk](https://github.com/12378712778/SubNova-Android/releases/download/v10.0.0/SubNova-v10.0-lite-compat.apk) · [官网](https://12378712778.github.io/SubNova-Android/zh.html) · [Discussions](https://github.com/12378712778/SubNova-Android/discussions)

---
## ⚡ 硬核能力横向对比

| 核心维度 | **VidSave (v4.6.15)** | 通用浏览器下载器 | 普通 `yt-dlp` 套壳 App | 闭源商业/广告下载器 |
|---|---|---|---|---|
| **多连接池与掉速自愈** | ✅ 独立 HTTP/1.1 多池 + 3 池 HTTP/2 + `SpeedRotationTracker` 掉速自动轮换与 `epoch` 防惊群 | ❌ 单连接或朴素固定分片，遇限速无感知 | ❌ 依赖单通道，HTTP/2 单流限速易断崖掉速 | ⚠️ 仅基础多线程，无掉速换池 |
| **HLS 403 限流自愈与跨通道续传** | ✅ 会话级 4 阶探测阶梯 + 串行冷却 + `.seg.tmp` 破锁 + 与 `PagePuller` 共享 `.hls_cache_*` 断点 | ❌ 遇 403 直接失败，切通道需从 0 重下 | ❌ 遇 CDN `Origin`/`Cookie` 403 直接报错退出 | ❌ 失败即重来，无跨通道分片复用 |
| **直链动态抢单引擎** | ✅ `DirectDownloader` 2 MB 动态抢单（最高 256 块）+ `.part.meta` 断点 + `ETag`/`If-Range` 校验 | ⚠️ 静态均分，尾块拖慢整条任务 | ❌ 单流顺序拉取 | ⚠️ 黑盒实现，断点常损坏 |
| **多源与深度采集能力** | ✅ X GraphQL 自动学 `queryId` + Telegram 公开频道全量翻页 + `WindowSniffer` 无穿模嗅探 + 1,800+ 站点 | ⚠️ 仅依赖页面简单嗅探，不支持频道采集 | ⚠️ Telegram 仅单帖 `embed`，无内置嗅探 | ⚠️ 站点支持碎片化，频繁失效 |
| **私密空间与加密级别** | ✅ **Fail-Closed VSE3**：Keystore KEK + 每文件 256-bit DEK + 512 KB AES-256-GCM + 零临时文件流式播放 | ❌ 明文落盘或仅 `.nomedia` 隐藏 | ❌ 无私密空间 | ⚠️ 多为伪隐藏或闭源黑盒，无法审计 |
| **播放器容错与卡帧自救** | ✅ **Media3 ExoPlayer 1.5.1** + 全自动卡帧自救看门狗（0 秒卡死/中段停滞/缓冲卡死/秒退自愈） | ❌ 调用系统播放器，非标 TS 易黑屏 | ❌ 无内置播放器 | ⚠️ 播放器绑定贴片广告 |
| **网络安全与代理兼容** | ✅ SSRF 私网拦截 + `198.18.0.0/15` & `fc00::/18` Fake-IP 放行 + 禁 HTTPS 降级 + 跨域剥离 Cookie | ❌ 无 SSRF 防护，跨域重定向易泄 Cookie | ⚠️ 子进程代理/SSRF 边界弱 | ❌ 含大量第三方统计与广告请求 |
| **构建验证与开源透明度** | ✅ GPL-3.0 开源 · 零广告零追踪 · 可复现 NDK `arm64-v8a` 构建 · **L1–L4 四层自动验证** | ❌ 闭源 | ⚠️ 多数缺乏系统化 E2E 与发包门禁 | ❌ 闭源 + 广告 SDK + 追踪器 |

---

## 🏛️ 架构总览

<div align="center">
  <img src="docs/assets/vidsave-architecture.svg" alt="VidSave 系统架构图" width="100%" />
</div>

### 多通道下载与 VSE3 加密落地流水线

```mermaid
flowchart TD
    IN["入口: 粘链接 / 系统分享 / View Intent / SniffActivity"] --> PARSE["LinkParser & DomainTrustStore: 归一化 / 分类 / 信任校验"]
    PARSE --> QUEUE["DownloadQueue & DownloadService: 1-3 路并发槽位 / 断点持久化 / WakeLock"]

    QUEUE --> R1["FastExtractors & VideoJson: X GraphQL 快通道 / 自动学 queryId"]
    QUEUE --> R2["TelegramChannel: t.me/s/ 公开频道翻页采集"]
    QUEUE --> R3["DirectDownloader: OkHttp 2MB 动态抢单 / .part.meta 断点"]
    QUEUE --> R4["HlsDownloader: HTTP/1.1 & HTTP/2 多池 / SpeedRotation / 403 四阶自愈"]
    QUEUE --> R5["WebViewExtractor & WindowSniffer: 后台 DOM 可见嗅探"]
    QUEUE --> R6["YtDlpRunner: yt-dlp 0.18.1 (1,800+ 站点)"]

    R4 -->|"403 或 CDN Origin/Cookie 锁死 (共享 .hls_cache_*)"| PP["PagePuller: 页面内 fetch 桥接续传 + AES-128 / 假图头剥离"]
    R5 --> R4
    R5 --> PP

    R1 --> GUARD["NetClient 安全基座: SSRF 拦截 / Fake-IP 放行 / 禁降级 / 跨域剥 Cookie"]
    R2 --> GUARD
    R3 --> MUX["媒体校验与封装: validateMedia / FFmpeg concat 低空间转封装 / Mp4Mux"]
    R4 --> MUX
    PP --> MUX
    R6 --> MUX

    MUX -->|"公开模式"| PUB["MediaExport: MediaStore 原子导出至 Downloads/VidSave"]
    MUX -->|"私密模式 (Fail-Closed)"| VAULT["VaultStore & VaultChunked: Keystore KEK + 256-bit DEK + 512KB AES-256-GCM (.vse)"]
    VAULT --> PLAYER["VaultPlayerActivity: VaultChunkedDataSource -> Media3 ExoPlayer + 卡帧看门狗"]
```

---

## 🚀 核心技术深潜

### 1. 多通道自愈下载引擎（Engine）

#### 全场景智能路由

| 使用场景 | 实际执行通道 |
|---|---|
| **X (Twitter) 视频** | `SniffActivity` 拦截 `video.twimg.com` 真实媒体流；或粘贴链接 + 导入登录态走 `FastExtractors` GraphQL 快通道，注入 `fetch`/`XHR` 钩子从 `video_info.variants` 提取最高码率并自动学习更新 `queryId` |
| **Telegram 公开频道** | 粘贴 `t.me/<频道>`：`TelegramChannel` 翻页抓取 `t.me/s/` 服务端渲染预览页，批量提取历史视频帖并流式入队 |
| **Telegram 单条公开帖** | 粘贴 `t.me/<频道>/<帖子号>`：优先走直连快通道，失败无缝回落 `yt-dlp` `telegram:embed` |
| **复杂网页内嵌视频** | `SniffActivity` 可见嗅探（支持切桌面 UA、自动带 `Referer`/`Origin`）→ `WindowSniffer` 不可见但 DOM 可见后台挂载 → `PagePuller` 页面内 `fetch` 分片拉流 |
| **直链 `mp4` / `m3u8`** | 自动进入 `DirectDownloader` 动态抢单并发或 `HlsDownloader` 原生并发分片引擎 |
| **B 站 / YouTube / 1,800+ 站点** | `YtDlpRunner` 原生调度 `yt-dlp` + `ffmpeg` `0.18.1`（白名单 CLI 参数保护，杜绝无效参数与孤儿进程） |

#### 工业级传输与容错细节
- **动态抢单直链引擎（`DirectDownloader`）**：文件大于 2 MB 自动切分为 2 MB 动态分片（上限 256 块），多协程抢单吞吐；预分配前先落盘模式化 `.part.meta`，校验 `ETag` / `Last-Modified` / `If-Range` / `Content-Range total`；遇到 `ENOSPC` 磁盘满立即止损，绝不盲目重试。
- **多池 HTTP/1.1 & HTTP/2 掉速轮换（`HlsDownloader` + `SpeedRotationTracker`）**：每会话隔离 HTTP/1.1 短保活连接池（45s）彻底绕开 CDN/代理对 HTTP/2 单条 TCP 流的限速天花板；内置 1.5s–3s 滑动窗口 + 单协程均值归一化算法，在 15s 预热后检测到持续 12s 相对掉速或 15s 零字节停滞时，自动附加 `Connection: close` 轮换新池并施加 `20s -> 120s` 指数退避冷却；分片读超时收紧至 `15s` 快速止损卡死连接；系统切网自动异步驱逐旧空闲连接池（`evictAllIdleAsync()`）。
- **403 会话级限流自愈与跨通道断点续传**：
  - 并发分片遭遇 CDN 403/429 时，由会话级限流协调器接管：`AtomicLong` 纪元号（`epoch`）彻底杜绝在途老请求 200 误清冷却屏障引发的惊群雪崩；自动降载至 `MIN_ADAPTIVE_CONCURRENCY = 1`、180ms 错峰冷启动、执行 `3s -> 8s -> 15s` 串行冷却阶梯，并按 **4 阶探测阶梯**（`原头 → 3 池 HTTP/2 → HTTP/2+裁 Referer → HTTP/2+裁 Referer+去 Origin`）平滑探测恢复；残留 `.seg.tmp` 触发 403 时自动破锁清理。
  - 若直连仍受限于 CDN 严格 `Origin`/`Cookie` 策略，自动回退通用页面内 **`PagePuller` 兜底（`fallbackToPagePuller = true`）**，并与 `HlsDownloader` **共享同一 `.hls_cache_*` 分片目录**，直接跳过已落盘分片无缝续传。`PagePuller` 内置 `25s` `AbortController` 超时、12 MB JS/Kotlin 背压对齐、滑动窗口 `#EXT-X-KEY` 密钥轮换以及外层伪装图片头剥离。
- **低空间封装与后台保活**：支持 AES-128 与 RFC 8216 加密 `EXT-X-MAP` 解密，优先采用 FFmpeg `concat` demuxer 低空间无损转封装（无 FFmpeg 时自动切原生 `Mp4Mux` 音画合流）；前台服务 `DownloadService` 启用静音高权渠道 `vidsave_download_v2`、30 分钟 WakeLock 自动续期、Android 14+ `onTimeout()` 自动恢复、三层 OEM 电池优化白名单引导以及冷启动 `download_queue.json` 队列自动还原。

---

### 2. Fail-Closed VSE3 私密空间与零泄露安全（Vault & Privacy）

- **VSE3 分块信封加密（`VaultChunked`）**：
  - 每个入库视频独立生成随机 **256-bit DEK**，仅用 **Android Keystore 硬件保护主密钥（KEK）** 以 AES-GCM 包裹这 32 字节 DEK；视频本体在用户态以 **512 KB 分块**执行 `AES/GCM/NoPadding`（128-bit 认证标签）并发加密。
  - 密文存放于应用内部私有目录 `filesDir/vault/`（内置 `.nomedia`），磁盘文件名为随机 UUID（`${id}.vse`），**文件头不落盘任何明文标题**，原始标题仅保存在加密元数据索引中。
  - **严格 Fail-Closed**：生产构建若 Keystore 不可用或加密过程异常，立即中止并彻底清理 `.tmp` 残片，绝不静默降级为明文落盘（同时保持对历史 VSE1/VSE2 与旧明文条目的只读播放与导出兼容）。
- **军工级门禁与会话隔离（`VaultAuth` / `VaultSessionLock`）**：
  - 密码采用 **PBKDF2-HMAC-SHA256（120,000 次迭代）** 派生与恒定时间比对；连续输错 5 次冷却 30 秒、10 次冷却 5 分钟，基于系统单调时钟 + 重启次数校验防改时间绕过。
  - 支持 `BiometricPrompt` 生物识别（兼容屏下指纹，150ms 自动弹出）；切后台立即上锁并清空内存列表与缩略图任务；提供独立于密码的 **`FLAG_SECURE` 防截屏开关**（覆盖私密空间、播放器 `SurfaceView.setSecure` 与抓取历史，默认关闭按需开启）。
  - **受控外部交接**：分享至外部应用（如字幕工具）时，仅解密至隔离的 `cache/vault_handoff/` 并通过收紧后的 `FileProvider` 临时授权，返回前台或超时立即销毁；`CookieStore` 使用独立 Keystore 密钥加密并按域名合并，避免访客 Cookie 洗白登录态；`CrashLog` 落盘前自动脱敏 URL 鉴权参数、Cookie 与私有路径。
- **SSRF / Fake-IP / 防降级网络护栏（`NetClient`）**：
  - 内存 DNS 缓存 + 全链路公网地址强校验，拦截回环、内网、CGNAT（`100.64.0.0/10`）、NAT64/6to4/Teredo 及 ULA（`fc00::/7`），**同时精准放行代理软件常用的 `198.18.0.0/15`（IPv4）与 `fc00::/18`（IPv6）Fake-IP 网段**（开箱兼容 Clash / Sing-box / Mihomo 透明代理）。
  - 允许 `HTTP → HTTPS` 自动升级，**严格拒绝 `HTTPS → HTTP` 降级重定向**；跨域（host/port 变化）30x 跳转强制剥离 `Cookie`、`Authorization`、`Proxy-Authorization`、`Origin` 与 `Referer`。

---

### 3. 播放器与极致交互体验（Player & UX）

- **零临时文件流式播放 + 卡帧自救看门狗（`VaultPlayerActivity`）**：
  - `VaultChunkedDataSource` 直接接入 **Media3 ExoPlayer 1.5.1**，边解密边播放、任意位置拖拽无需解密整片；内部 LRU 预取采用 `Future<Boolean>` 锁内拷贝，根除并发 Use-After-Zero 隐患。
  - 内置**全自动卡帧自救看门狗（零新增 UI 按钮）**，覆盖第 0 秒起播卡死、播放中任意帧停滞、持续缓冲死锁与起播秒退 `STATE_ENDED`，自动触发无感恢复与静音续播；强化 `DefaultExtractorsFactory` 对非标/残缺 TS 流的容错。
  - 支持滑动进度/亮度/音量、长按倍速、`AspectSurfaceView` 比例与非方形像素比自适应、断点记忆与外部字幕交接。
- **0ms 乐观反馈与历史净化（`HistoryActivity` / `HistoryStore`）**：
  - 持久化最多 300 条抓取与下载记录，实时订阅下载进度；单条重下与顶栏批量重试实现 **0ms 乐观排队更新**并彻底消除并发 worker 写入竞态倒灌；全链路拦截 Cloudflare 拦截页与 `ERR_*` 错误页标题，拒绝脏文件名污染视频库；支持长按多选批量清理。
- **分区存储的坦诚答案**：Android 10+ 分区存储（Scoped Storage）从系统层禁止任何应用写入其他第三方浏览器的私有 `Android/data/<pkg>` 目录。VidSave 公开模式通过 `MediaStore` 零权限导出至 `Downloads/VidSave`，私密需求只需打开主页「下完直接存进私密空间」开关，即可一步落入硬件级 VSE3 加密保险库。

---

### 4. 工程纪律与 L1–L4 四层自动化验证

VidSave 拒绝“肉眼点一点就发版”。每个 Release 包都必须穿越四层自动化验证门禁，并由 GitHub Actions CI 持续护航：

| 验证层级 | 执行命令 | 覆盖范围与门禁标准 | 需要真机/模拟器 |
|---|---|---|---|
| **L1 · JVM 单元测试** | `./gradlew testDebugUnitTest --offline` | **21 个主测试类**全覆盖：`DirectDownloaderTest`、`HlsDownloaderTest`、`NetClientTest`、`VaultChunkedTest`、`VaultSecurityTest`、`PagePullerBridgeTest`、`DownloadQueueTest`、`DownloadQueuePersistenceTest`、`FastExtractorsTest`、`YtDlpRunnerTest`、`Mp4MuxPtsTest`、`HistoryOptimisticStatusTest`、`BatteryOptimizationPromptTest`、`TitleSanitizerTest` 等 | 否 |
| **L2 · 真实 Chromium JS E2E** | `python3 tools/test_js_e2e.py` | 直接从 Kotlin 源码抽取注入 JS，在 Playwright 真实 Chromium 中端到端验证 HLS / AES-128 / 滑动窗口密钥轮换 / 弹窗确认 / `fetch`-`XHR` 钩子 / `WebMessageListener` 背压通道 | 否（需本机浏览器） |
| **L3 · 真机/模拟器集成测试** | `./gradlew connectedDebugAndroidTest -Pvidsave.emu=true --offline` | 真实 Android WebView 端到端：`WindowSniffer` 无穿模挂载、页面内拉流 → 解密 → 重封装 → 媒体校验、VSE3 / Media3 ExoPlayer 真实解码播放 | 是 |
| **L4 · Release 发包门禁** | `python3 tools/verify_release.py` | 强制核验 Release APK 的 `versionName`/`versionCode`（`4.6.15` / `107`）、`arm64-v8a` 单架构 ABI、`lib/arm64-v8a/libc++_shared.so` 非空存在性、正式签名证书（支持 `VS_EXPECTED_CERT_SHA256` 指纹锁定）、DEX 探针 + R8 `mapping.txt` 映射完整性与 SHA-256 摘要 | 否 |

<details>
<summary><strong>点击展开：完整代码架构目录（39 个 Kotlin 源文件 + 3 个自动化验证工具）</strong></summary>

```text
app/src/main/java/com/vidsave/app/
├── App.kt                           全局初始化（YoutubeDL + FFmpeg + 切网自动清池）
├── MainActivity.kt                  主页：智能粘链、并发队列控制、私密空间开关
├── SniffActivity.kt                 可见 WebView 嗅探（X 双通道、抓号、自动学 GraphQL queryId）
├── HistoryActivity.kt               抓取历史（0ms 乐观重试、实时进度、长按多选）
├── VaultActivity.kt                 私密空间列表 / 密码与生物识别门禁 / 批量管理
├── VaultPlayerActivity.kt           私密播放器（Media3 ExoPlayer + 卡帧看门狗 + 手势 + 字幕交接）
├── CookieActivity.kt                内置登录导出 Netscape cookies.txt / 手动导入
├── DownloadService.kt               前台服务（vidsave_download_v2 / 30m WakeLock / onTimeout 恢复）
├── widget/
│   └── AspectSurfaceView.kt         自适应比例、旋转与 FLAG_SECURE 的 SurfaceView
└── util/
    ├── CookieStore.kt               独立 Keystore 加密 Cookie 持久化与按域名合并
    ├── CrashLog.kt                  全自动脱敏崩溃日志
    ├── DirectDownloader.kt          OkHttp 2MB 动态抢单多路并发直链引擎（.part/.part.meta）
    ├── DomainTrustStore.kt          域名信任与安全策略存储
    ├── DownloadEngine.kt            单任务多通道流水线：路由 / 校验 / 原子落地 / 清理
    ├── DownloadQueue.kt             队列状态机、1-3 并发槽位、暂停/继续/取消与异步落盘
    ├── EdgeToEdgeHelper.kt          系统栏 Edge-to-Edge 适配
    ├── FastExtractors.kt            X / Telegram 直连快通道（含登录态 GraphQL）
    ├── FfmpegCheck.kt               启动期 libffmpeg.so -version 实跑探测
    ├── FormatUtil.kt                字节格式化、Origin 提取、日志脱敏与安全原子移动
    ├── HistoryStore.kt              300 条持久化历史索引与防倒灌状态机
    ├── HlsDownloader.kt             原生 HLS 并发分片、SpeedRotation、403 四阶自愈与 concat 转封装
    ├── LinkParser.kt                URL 归一化、平台分类与媒体嗅探打分
    ├── MediaExport.kt               MediaStore 零权限导出至 Downloads/VidSave
    ├── MotionFx.kt                  界面微动效工具
    ├── Mp4Mux.kt                    无 FFmpeg 时的原生音画合流、重封装与时长读取
    ├── NetClient.kt                 OkHttp 安全基座（HTTP/1.1 & H2 池 / DNS 缓存 / SSRF / Fake-IP / 防降级）
    ├── PagePuller.kt                页面内 fetch HLS 拉流桥接（共享 .hls_cache_* 断点续传）
    ├── PageSniffer.kt               SSR 站点 HTTP HTML 直链解析
    ├── Prefs.kt                     用户偏好、并发数、画质、防截屏与播放进度持久化
    ├── SegmentedMediaDataSource.kt  分段媒体数据源适配
    ├── TelegramChannel.kt           Telegram 公开频道 t.me/s/ 翻页历史采集
    ├── VaultAuth.kt                 PBKDF2-HMAC-SHA256 (120k) + 单调时钟分级冷却
    ├── VaultChunked.kt              VSE3/VSE2 分块信封加密（512KB AES-256-GCM）与流式解密
    ├── VaultChunkedDataSource.kt    Media3 ExoPlayer 零临时文件流式解密 DataSource
    ├── VaultCrypto.kt               Android Keystore KEK 主密钥管理与遗留 VSE1 兼容
    ├── VaultSessionLock.kt          私密空间前后台会话锁定管理
    ├── VaultStore.kt                Fail-Closed VSE3 强制入库、防损索引与 handoff 隔离缓存
    ├── VideoJson.kt                 X GraphQL 响应解析 -> 最高码率 MP4
    ├── WebViewExtractor.kt          后台 WebView 嗅探引擎与反误判过滤器
    ├── WindowSniffer.kt             不可见但 DOM 可见的底层窗口挂载器
    └── YtDlpRunner.kt               yt-dlp 参数白名单构建、执行与孤儿进程防泄漏取消

tools/
├── make_android_test_assets.py      L3 instrumentation 测试素材生成脚本
├── test_js_e2e.py                   L2 Playwright 真实 Chromium JS 端到端测试套件
└── verify_release.py                L4 Release APK 版本 / ABI / 原生库 / 签名 / DEX+R8 / SHA-256 核验
```

</details>

---

## 📦 最新版本亮点（v4.6.15）

- **通用网页 HLS 页面内拉流兜底回归**：直连 `HlsDownloader` 遇 CDN 严格 `Origin`/`Cookie` 限制失败时，自动切换通用 `PagePuller` 页面内拉流兜底（`fallbackToPagePuller = true`），复用已落盘 `.hls_cache_*` 分片断点，并在全量 R8 混淆构建下自然保留 `PagePuller`。
- **可复现 NDK `arm64-v8a` `libc++_shared.so` 构建**：新增 `prepareNdkLibCppShared` Gradle 任务，在 Release 构建阶段直接从 Android NDK 自动解析 `arm64-v8a` `libc++_shared.so` 至 `build/generated/ndkJniLibs`，保障原生库打包与 L4 门禁 100% 稳定可复现。

<details>
<summary>展开查看 v4.6.11 – v4.6.14 近期演进摘要</summary>

- **v4.6.14**（`versionCode 106`）：开源发布合规清理；`tools/verify_release.py` 支持通过 `VS_EXPECTED_CERT_SHA256` 或 `--expected-cert-sha256` 按需锁定发布证书指纹。
- **v4.6.13**（`versionCode 105`）：彻底消除入队历史状态同步与并发 worker 写入的竞态倒灌；`startBatch` 返回 `Boolean` 防止批量重试按钮锁死；收紧 Cloudflare 拦截页匹配并支持中段 `ERR_*` 标题拦截。
- **v4.6.12**（`versionCode 104`）：历史页单条重下/全部重试实现 0ms 乐观排队更新并防止入队回退；全链路拦截错误页标题污染文件名。
- **v4.6.11**（`versionCode 103`）：打通启动期与下载前的电池优化白名单申请闭环，提供三层厂商 ROM 兜底跳转与防骚扰持久化标记。

</details>

查看 `v4.5.0` 至 `v4.6.15` 完整演进记录请见 [CHANGELOG.md](CHANGELOG.md)。

---

## ⬇️ 快速下载与 SHA-256 校验

前往 **[GitHub Releases 最新正式版（v4.6.15）](https://github.com/12378712778/VidSave/releases/latest)** 获取签名安装包：

| 发行文件 | 说明 |
|---|---|
| `VidSave-4.6.15-arm64.apk` | 正式签名包（~54.5 MB / 57,122,014 B，仅 `arm64-v8a` 单架构，支持 Android 7.0+ / API 24+） |
| `SHA256SUMS.txt` | 官方 SHA-256 校验清单 |

安装前强烈建议核对安装包完整性：

```bash
# Linux / macOS
sha256sum -c SHA256SUMS.txt
```

```powershell
# Windows PowerShell
Get-FileHash .\VidSave-4.6.15-arm64.apk -Algorithm SHA256
# 将输出哈希与 SHA256SUMS.txt 中记录比对
```

---

## 🛠️ 从源码构建与签名

### 工具链要求

| 组件 | 版本 |
|---|---|
| JDK | `17`（`JAVA_HOME`） |
| Android SDK Platform | `android-36`（`ANDROID_HOME`） |
| Android Build Tools | `36.0.0` |
| Android NDK | 已安装于 `ANDROID_NDK_HOME` 或 `ANDROID_HOME/ndk/`（Release 自动解析 `libc++_shared.so`） |
| Gradle / AGP | `8.13` / `8.13.2` |
| Kotlin | `2.3.0` |

### 1. Debug 构建与 L1 单元测试（无需正式签名）

```bash
export JAVA_HOME="<path-to-jdk-17>"
export ANDROID_HOME="<path-to-android-sdk>"

./gradlew testDebugUnitTest --console=plain
./gradlew assembleDebug --console=plain
```

<details>
<summary>Windows PowerShell 命令</summary>

```powershell
$env:JAVA_HOME = "<path-to-jdk-17>"
$env:ANDROID_HOME = "<path-to-android-sdk>"

.\gradlew.bat testDebugUnitTest --console=plain
.\gradlew.bat assembleDebug --console=plain
```

</details>

### 2. Release 正式构建（Fail-Fast 签名门禁 + L4 核验）

Release 构建强制开启 **Fail-Fast 签名门禁**，绝不静默回退 debug 证书。通过以下任一方式提供签名凭据（切勿提交密钥文件或 `keystore.properties`）：

- **方式 A**：在仓库根目录创建 `keystore.properties`：
  ```properties
  storeFile=/path/to/release.keystore
  storePassword=your_store_password
  keyAlias=your_key_alias
  keyPassword=your_key_password
  ```
- **方式 B**：通过环境变量注入：
  ```bash
  export VS_STORE_FILE="/path/to/release.keystore"
  export VS_STORE_PASSWORD="your_store_password"
  export VS_KEY_ALIAS="your_key_alias"
  export VS_KEY_PASSWORD="your_key_password"
  # 可选：在 L4 核验中锁定预期证书指纹
  export VS_EXPECTED_CERT_SHA256="<expected-64-hex-sha256>"
  ```

执行构建与 L4 自动化验包：

```bash
./gradlew assembleRelease --console=plain
python3 tools/verify_release.py
```

签名产物输出至 `app/build/outputs/apk/release/app-release.apk`，R8 混淆映射位于 `app/build/outputs/mapping/release/mapping.txt`；L4 门禁全部通过后自动在仓库根目录生成 `VidSave-4.6.15-arm64.apk`。

---

## ⚠️ 已知限制与合规声明

- **Telegram 范围**：支持公开频道历史翻页与单条公开帖；私密频道与群组需 MTProto 协议凭据，未内置。
- **DRM 内容**：不支持 Widevine 等受 DRM 保护的加密媒体流。
- **X 高清与网络环境**：部分高码率推文需在 `CookieActivity` 导入登录态；受限网络环境需配合全局代理（原生兼容 Fake-IP）。
- **设备架构**：最低要求 Android 7.0（API 24），正式发行包仅包含 `arm64-v8a` 单架构。
- **私密空间卸载即丢**：VSE3 密文与 Android Keystore 主密钥强绑定本机应用数据，卸载应用或清除数据后密文永久不可恢复，请提前按需导出。
- **合规声明**：VidSave 仅用于下载与保存你有合法权利获取的媒体内容，请勿用于未经授权的二次分发或任何违反适用法律与平台条款的行为。

---

<div align="center">

## ⭐ 开源共建 · GPL-3.0

本项目基于 **[GNU General Public License v3.0 (GPL-3.0)](LICENSE)** 协议完全开源。

如果 VidSave 帮你在弱网、403 限流和隐私保护上省下了无数折腾时间，欢迎点亮一颗 **Star ⭐** 支持项目持续迭代！
欢迎提交 [Issue](https://github.com/12378712778/VidSave/issues) 反馈站点适配与体验问题，或直接发起 Pull Request 参与共建。

</div>
---

## 常见问题（M3U8 转 MP4、1DM / Seal / YTDLnis 对比与私密视频加密保险箱）

### 1. VidSave 和 Seal、YTDLnis、1DM 有什么区别？能当 1DM 平替或手机版猫抓用吗？
- **Seal / YTDLnis（GPL-3.0 开源）**：非常适合粘贴 YouTube 等 `yt-dlp` 支持的链接下载，但没有内置浏览器网页视频嗅探，也只以明文保存在相册目录。
- **1DM / 1DM+（闭源）**：有内置浏览器嗅探和多线程，但闭源且免费版含广告/付费解锁。
- **VidSave（GPL-3.0 免费无广告）**：同时结合 `yt-dlp`（支持 YouTube、推特 / X Cookie 登录后下载高码率视频）与内置 WebView 网页视频嗅探（类似手机版猫抓），遇到 HLS 403 限流自动防 403 断点续传，并自带真正本地 AES-256-GCM 加密保险箱。

### 2. 安卓下载 M3U8 视频怎么自动合并转 MP4？支持后台下载和断点续传吗？
支持。VidSave 内置 `HlsDownloader` 多线程分片拉取与 `FFmpeg` 无损转封装引擎，M3U8 / TS 分片下载完成后自动合并转 MP4（`m3u8转mp4`，不重编码、不损画质）；同时通过前台服务支持后台下载、断点续传与 403 跨通道兜底（复用 `.hls_cache_*` 缓存目录，不从 0 重下）。

### 3. 本地加密保险箱和普通“隐藏相册 / 隐私相册”软件有什么区别？
市面上很多隐私相册或隐藏视频软件只是改文件后缀或放一个 `.nomedia` 文件，明文视频仍暴露在存储里。VidSave 的 **VSE3 加密保险箱** 专用于隐藏和保护**私密视频**：通过 Android Keystore 硬件主密钥 + 每文件独立随机 256-bit 密钥做 512 KB 分块 AES-256-GCM 真加密，与系统相册彻底隔离，且在内置 Media3 播放器中直接流式解密播放，全程零明文临时文件落盘。

### 4. 如何自动追踪最新版 APK 更新？
除了在 [GitHub Releases](https://github.com/12378712778/VidSave/releases/latest) 手动下载并核对 `SHA256SUMS.txt`，也可以点击页顶的 **Obtainium** 按钮一键订阅，新版本发布后自动提示更新。
