# VidSave · 安卓视频下载器

[![Latest Release](https://img.shields.io/github/v/release/12378712778/VidSave)](https://github.com/12378712778/VidSave/releases/latest)
[![License: GPL-3.0](https://img.shields.io/badge/License-GPL--3.0-blue.svg)](LICENSE)
[![Android 7.0+ (API 24)](https://img.shields.io/badge/Android-7.0%2B%20%28API%2024%29-3DDC84?logo=android&logoColor=white)](https://developer.android.com/)
[![Kotlin 2.3.0](https://img.shields.io/badge/Kotlin-2.3.0-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org/)
[![CI](https://github.com/12378712778/VidSave/actions/workflows/ci.yml/badge.svg)](https://github.com/12378712778/VidSave/actions/workflows/ci.yml)

简体中文 | [English](README_EN.md)

> 当前版本 **v4.6.15**（`versionCode 107`）
>
> 自研安卓视频下载与私密播放器，底层下载引擎集成 [yt-dlp](https://github.com/yt-dlp/yt-dlp) 与 [youtubedl-android](https://github.com/yausername/youtubedl-android)（`io.github.junkfood02.youtubedl-android:library` / `ffmpeg` 均为 `0.18.1`），配合自研 OkHttp HTTP/2 多路动态抢单直链引擎、原生 HLS 并发引擎、WebView 页面内拉流与 VSE3 信封加密私密空间。

## 快速下载

前往 [GitHub Releases 最新版本](https://github.com/12378712778/VidSave/releases/latest) 下载正式安装包：

- **安装包**：`VidSave-4.6.15-arm64.apk`（仅 `arm64-v8a` 单架构，支持 Android 7.0+ / API 24+）
- **完整性校验**：下载同目录下的 `SHA256SUMS.txt`，安装前核对 APK 的 SHA-256 哈希值：
  ```bash
  sha256sum -c SHA256SUMS.txt
  ```

## 它解决什么

| 场景 | 走哪条路 |
|---|---|
| X (Twitter) 视频 | 内置浏览器嗅探（抓 `video.twimg.com` 直链）；或粘链接 + 导入登录态走 GraphQL 快通道 |
| Telegram 公开频道 | 粘 `t.me/<频道>`：扒 `t.me/s/` 列出历史带视频帖子，逐条流式排队下载 |
| Telegram 单条公开帖 | 粘 `t.me/<频道>/<帖子号>`，走直连快通道或 yt-dlp `telegram:embed` |
| 网页里的视频 | 内置浏览器嗅探 / 后台可见窗口无穿模嗅探 / 页面内 `fetch` 分片拉流 |
| 直接拿到 m3u8 / mp4 地址 | 粘进主页输入框，自动走 `DirectDownloader` 多路并发或 `HlsDownloader` 并发拉流 |
| B 站 / YouTube / 1800+ 站点 | 主页粘链接，yt-dlp 原生支持 |

**为什么不用单一开源项目**：`yt-dlp` 的 Telegram extractor 只有 `telegram:embed`，只能下 `t.me` 单条公开帖；公开频道历史通过服务端渲染预览页 `t.me/s/<频道>` 翻页采集后逐条入队。私密频道 / 群组需要 MTProto（API 凭据），未内置。

## 近期更新（v4.6.15）

- **恢复通用网页 HLS 页面内拉流兜底**：当直连 `HlsDownloader` 因 CDN 的 `Origin`/`Cookie` 限制失败时，恢复通用页面内 HLS `PagePuller` 兜底路径（`fallbackToPagePuller = true`），并在 R8 混淆构建下自然保留 `PagePuller`。
- **Release 构建可复现解析 `libc++_shared.so`**：在 Release 构建期间从 Android NDK 自动解析 `arm64-v8a` 架构的 `libc++_shared.so` 至 `build/generated/ndkJniLibs`，保障原生库打包与 L4 门禁校验稳定可复现；版本号升级至 `4.6.15`（`versionCode = 107`）。

<details>
<summary>展开查看 v4.6.11–v4.6.14 更新摘要</summary>

- **v4.6.14**（`versionCode 106`）：开源发布合规清理（清理冗余注释、非通用过滤词条与单元测试占位数据，泛化通用弹窗处理）；`tools/verify_release.py` 移除硬编码证书指纹并支持通过 `VS_EXPECTED_CERT_SHA256` 或 `--expected-cert-sha256` 按需锁定。

- **v4.6.13**（`versionCode 105`）：修复入队历史状态同步与并发 worker 写入之间的竞态倒灌；`startBatch` 改为返回 `Boolean` 防止批量重试启动失败锁死按钮；收紧 Cloudflare 拦截页匹配规则并支持标题中段 `ERR_*` 错误码拦截。
- **v4.6.12**（`versionCode 104`）：历史页单条重下/全部重试支持 0ms 乐观更新排队状态并在入队落盘阶段防状态回退；全链路拦截「网页无法打开」等错误页与拦截页标题污染视频文件名。
- **v4.6.11**（`versionCode 103`）：打通启动阶段与下载前的电池优化白名单自动申请闭环（带 `Prefs` 防骚扰标记与测试环境守卫）；提供厂商 ROM 三级兜底跳转与下载前非阻塞引导提示。

</details>

查看所有历史版本变更请见 [完整更新日志 (CHANGELOG.md)](CHANGELOG.md)。

## 核心功能模块

### 1. 主页（粘链接下载 & 并发队列）
- 粘贴链接 → 自动识别 X / Telegram / 网页 / 直链 → 交前台服务调度（支持 1~3 路并发）
- 支持从其他 App「分享」文本进来自动提取 URL，支持 http/https `VIEW` Intent
- 单任务独立暂停 / 继续 / 取消：暂停保留 `.part` 断点，继续接着下，取消才清理残片
- 公开模式下载落到 `下载/VidSave`（走 MediaStore，无需旧版存储权限）

### 2. 浏览器嗅探 & 抓账号历史
- `SniffActivity` 通过 `WebViewClient.shouldInterceptRequest` 拦截页面真实媒体请求，支持切桌面版 UA，自动带 `Referer` / `Origin`
- 抓账号历史注入 JS 钩住 `fetch` / `XMLHttpRequest`，从 X GraphQL 响应体提取 `video_info.variants` 最高码率直链，并自动学习更新 `queryId`

### 3. 抓取历史与 X 登录态
- `HistoryStore` 持久化记录嗅探与下载状态（上限 300 条），支持一键重试与单条/批量清理
- `CookieActivity` 支持内置 WebView 登录 X 后一键导出 Netscape 格式 `cookies.txt` 或手动粘贴导入

### 4. 私密空间（VSE3 信封加密）

应用自带独立私密空间，不依赖任何第三方浏览器：

- **存储与加密（VSE3 信封加密）**：
  - 新入库视频统一存入应用内部私有目录 `filesDir/vault/`（自动写入 `.nomedia`），磁盘文件名为随机 UUID（`${id}.vse`），原始标题仅存内部元数据索引。
  - 采用 **VSE3 分块信封加密**（`VaultChunked`）：每个文件生成独立随机 256-bit DEK，DEK 由 Android Keystore 硬件保护主密钥包裹，视频主体按块进行 AES-256-GCM 认证加密；`VaultChunkedDataSource` 对接 Media3 ExoPlayer 实现零临时文件流式解密与任意进度 seek。
  - **严格 Fail-Closed**：生产环境若 Keystore 不可用或加密失败，直接中止并清理残片，绝不退回明文落盘；同时保留对历史 VSE1/VSE2 与旧明文文件的只读播放与导出兼容。
  - **外部交接隔离**：发送到外部应用（如 SubNova 导字幕）时仅解密到独立 `cache/vault_handoff/` 目录并通过收紧后的 FileProvider 临时授权，返回前台或超时后立即销毁。
- **门禁（密码 / 指纹）**：
  - 密码采用 PBKDF2-HMAC-SHA256（12 万次迭代）派生 + 恒定时间比对，支持 5 次/10 次连续输错分级退避冷却（单调时钟 + 重启检测）。
  - 支持系统 `BiometricPrompt` 生物识别解锁；切后台自动上锁（`VaultSessionLock`）。

## 关于 QQ 浏览器私密空间

**做不到直接写入，这是 Android 系统分区存储限制。**
Android 10+ 禁止应用读写其他应用的 `Android/data/<pkg>` 专属目录，且 QQ 浏览器私密目录有独立密钥索引。
如需避免被相册和普通文件管理器扫描到，请直接开启 VidSave 主页的「下完直接存进私密空间」开关。

## 代码结构

```text
app/src/main/java/com/vidsave/app/
├── App.kt                           引擎初始化（YoutubeDL + FFmpeg + 全局协程作用域）
├── MainActivity.kt                  主页：粘链接下载、任务队列（暂停/继续/取消）、私密空间开关
├── SniffActivity.kt                 可见 WebView 嗅探（X 双通道 + 抓号 + 学习 GraphQL queryId）
├── HistoryActivity.kt               抓取历史（订阅事件实时刷新进度）
├── VaultActivity.kt                 私密空间列表 / 门禁 / 批量管理
├── VaultPlayerActivity.kt           私密播放器（Media3 ExoPlayer + 手势 + 字幕交接）
├── CookieActivity.kt                X 登录态导出与导入
├── DownloadService.kt               前台服务：生命周期 / 通知 / 唤醒锁 / 超时恢复 / 调度
├── widget/
│   └── AspectSurfaceView.kt         按比例 + 旋转的 SurfaceView
└── util/
    ├── CookieStore.kt               Netscape cookies.txt 持久化、按域名合并与独立 Keystore 密钥迁移
    ├── CrashLog.kt                  崩溃日志记录
    ├── DirectDownloader.kt          OkHttp HTTP/2 动态抢单多路并发直链引擎（.part/.part.meta 断点）
    ├── DomainTrustStore.kt          域名信任与安全策略存储
    ├── DownloadEngine.kt            单任务流水线：多通道调度 / 校验 / 落地 / 清理
    ├── DownloadQueue.kt             队列状态机 + 并发槽位 + 单任务暂停/继续/取消
    ├── EdgeToEdgeHelper.kt          系统栏 Edge-to-Edge 适配
    ├── FastExtractors.kt            X / Telegram 直连快通道（含登录态 GraphQL）
    ├── FfmpegCheck.kt               启动时实跑 libffmpeg.so -version 探测
    ├── FormatUtil.kt                通用字节格式化、URL origin 提取、日志脱敏与原子移动
    ├── HistoryStore.kt              抓取历史持久化
    ├── HlsDownloader.kt             原生 HLS 并发分片下载、AES-128 解密与 concat 低空间转封装
    ├── LinkParser.kt                URL 归一化、分类与嗅探打分
    ├── MediaExport.kt               MediaStore 导出到 下载/VidSave
    ├── MotionFx.kt                  界面微动效工具
    ├── Mp4Mux.kt                    无 ffmpeg 时的本机音画合流 + 重封装 + 时长读取
    ├── NetClient.kt                 全局 OkHttp 基座（连接池 / DNS 缓存 / Fake-IP 放行 / 安全重定向）
    ├── PagePuller.kt                页面内 fetch 拉取 HLS 分片（JS 桥兜底）
    ├── PageSniffer.kt               HTTP 扒 HTML 找直链（SSR 站点）
    ├── Prefs.kt                     用户偏好、并发数、画质与播放进度持久化
    ├── SegmentedMediaDataSource.kt  分段媒体数据源适配
    ├── TelegramChannel.kt           Telegram 公开频道历史采集
    ├── VaultAuth.kt                 密码派生与冷却退避校验
    ├── VaultChunked.kt              VSE2/VSE3 分块信封加密与流式解密
    ├── VaultChunkedDataSource.kt    Media3 DataSource 适配（ExoPlayer 流式解密）
    ├── VaultCrypto.kt               Android Keystore 主密钥管理与遗留 VSE1 兼容
    ├── VaultSessionLock.kt          私密空间前后台会话锁定管理
    ├── VaultStore.kt                私密空间元数据 / VSE3 强制入库 / 索引防损 / 交接缓存管理
    ├── VideoJson.kt                 X GraphQL 响应解析 → 最高码率 mp4
    ├── WebViewExtractor.kt          后台 WebView 嗅探引擎
    ├── WindowSniffer.kt             不可见但 DOM 可见的底层窗口挂载器
    └── YtDlpRunner.kt               yt-dlp 请求构建 / 执行 / 进程取消管理

tools/
├── make_android_test_assets.py      L3 instrumentation 测试素材生成脚本
├── test_js_e2e.py                   L2 Playwright 真实 Chromium JS 端到端测试
└── verify_release.py                L4 Release APK 版本/ABI/DEX 探针与哈希核验
```

## 构建与签名

工具链要求（通过环境变量 `JAVA_HOME`、`ANDROID_HOME` 指定）：

| 组件 | 版本 |
|---|---|
| JDK | 17 |
| Android SDK Platform | android-36 |
| Build Tools | 36.0.0 |
| Gradle | 8.13 |
| AGP | 8.13.2 |
| Kotlin | 2.3.0 |

### 1. Debug 构建与单测（无需正式签名）

```bash
export JAVA_HOME="<path-to-jdk-17>"
export ANDROID_HOME="<path-to-android-sdk>"

./gradlew testDebugUnitTest --console=plain
./gradlew assembleDebug --console=plain
```

Windows PowerShell 使用 `.\gradlew.bat`：

```powershell
$env:JAVA_HOME = "<path-to-jdk-17>"
$env:ANDROID_HOME = "<path-to-android-sdk>"

.\gradlew.bat testDebugUnitTest --console=plain
.\gradlew.bat assembleDebug --console=plain
```

### 2. Release 正式发包（强制正式签名）

Release 构建已启用 **fail-fast 签名门禁**，禁止静默回退 debug 签名。请任选以下一种方式提供正式签名凭据（勿将密钥文件与密码提交至版本库）：

- 方式 A：在仓库根目录创建 `keystore.properties`：
  ```properties
  storeFile=/path/to/release.keystore
  storePassword=your_store_password
  keyAlias=your_key_alias
  keyPassword=your_key_password
  ```
- 方式 B：通过环境变量注入：
  ```bash
  export VS_STORE_FILE="/path/to/release.keystore"
  export VS_STORE_PASSWORD="your_store_password"
  export VS_KEY_ALIAS="your_key_alias"
  export VS_KEY_PASSWORD="your_key_password"
  ```

随后执行：

```bash
./gradlew assembleRelease --console=plain
python3 tools/verify_release.py
```

产物位于 `app/build/outputs/apk/release/app-release.apk`，R8 混淆映射位于 `app/build/outputs/mapping/release/mapping.txt`，核验通过后自动在根目录生成 `VidSave-4.6.15-arm64.apk`。

## 自动化验证（四层）

| 层 | 命令 | 覆盖什么 | 要不要设备 |
|---|---|---|---|
| L1 | `./gradlew testDebugUnitTest --offline` | 21 个主测试类：`AppNetworkCallbackTest` / `BatteryOptimizationPromptTest` / `DirectDownloaderTest` / `DownloadQueuePersistenceTest` / `DownloadQueueTest` / `FastExtractorsTest` / `HistoryOptimisticStatusTest` / `HlsDownloaderTest` / `LinkClassifierTest` / `LinkParserTest` / `Mp4MuxPtsTest` / `NetClientTest` / `PagePullerBridgeTest` / `PageSnifferTest` / `StoresTest` / `TelegramChannelTest` / `TitleSanitizerTest` / `VaultChunkedTest` / `VaultSecurityTest` / `VideoJsonTest` / `YtDlpRunnerTest` | 不要 |
| L2 | `python3 tools/test_js_e2e.py` | 直接从 Kotlin 源码抽取注入 JS，在真实 Chromium（Playwright）中验证 HLS/AES-128/滑动窗口/遮罩确认/fetch-XHR 钩子 | 不要（需本机浏览器） |
| L3 | `./gradlew connectedDebugAndroidTest -Pvidsave.emu=true --offline` | 真 Android WebView 端到端：不可见挂载无穿模、页面内拉流→解密→重封装→校验、VSE3/ExoPlayer 播放 | 要模拟器/真机 |
| L4 | `python3 tools/verify_release.py` | Release 包 versionCode/versionName（4.6.15 / 107）、arm64-v8a 单架构 ABI 与 `lib/arm64-v8a/libc++_shared.so` 原生库门禁、签名证书校验（支持 `VS_EXPECTED_CERT_SHA256` 指纹锁定）、DEX 探针 + R8 `mapping.txt` 映射核验、SHA-256 | 不要 |

## 已知限制

- **Telegram**：公开频道 / 公开单条帖走网页预览通道；私密频道与群组需要 MTProto，未内置。
- **DRM 内容**：Widevine 等 DRM 加密流不支持下载。
- **X 高清与网络环境**：部分高码率推文需导入登录态；受限网络环境需配合全局代理。
- **系统要求**：`minSdk 24`（Android 7.0+），正式包仅包含 `arm64-v8a` 单架构。
- **私密空间卸载即丢**：加密文件与 Keystore 密钥均绑定本机应用数据，卸载应用或清除数据后无法恢复。

## 合规与开源协议

- **合规声明**：仅用于下载与保存你有合法权利获取的媒体内容，请勿用于未经授权的二次分发。
- **开源协议**：本项目基于 [GNU General Public License v3.0 (GPL-3.0)](LICENSE) 协议开源。
