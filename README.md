# VidSave · 安卓视频下载器

> 当前版本 **4.6.14**（versionCode 106）
>
> 自研安卓视频下载与私密播放器，底层下载引擎集成 [yt-dlp](https://github.com/yt-dlp/yt-dlp) 与
> [youtubedl-android](https://github.com/yausername/youtubedl-android)（`io.github.junkfood02.youtubedl-android:library` / `ffmpeg` 均为 `0.18.1`），
> 配合自研 OkHttp HTTP/2 多路动态抢单直链引擎、原生 HLS 并发引擎、WebView 页面内拉流与 VSE3 信封加密私密空间。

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

## v4.6.14 开源发布合规清理与验签配置化亮点

- **开源发布合规清理**：清理冗余注释与非通用过滤词条，将前置遮罩自动确认逻辑泛化为通用弹窗处理，并规范化单元测试占位数据。
- **签名证书指纹校验配置化**：`tools/verify_release.py` 移除硬编码个人发布证书 SHA-256 指纹，改为支持通过环境变量 `VS_EXPECTED_CERT_SHA256` 或 `--expected-cert-sha256` 参数按需锁定；版本号升级至 `4.6.14`（`versionCode = 106`）。

## v4.6.13 并发状态同步防倒灌、批量重试修复与错误页拦截加固亮点

- **消除入队历史状态同步与并发 worker 写入竞态倒灌**：修复入队历史状态同步与并发 worker 写入之间的竞态倒灌，防止任务状态被旧写入覆写回退。
- **批量重试启动失败防按钮锁死**：`startBatch` 改为返回 `Boolean`，修复批量重试启动失败时按钮状态被锁死的问题。
- **收紧 Cloudflare 拦截页匹配与 `ERR_*` 标题拦截**：收紧 Cloudflare 拦截页匹配规则防止正常页面误伤，并支持标题中段 `ERR_*` 错误码拦截；版本号升级至 `4.6.13`（`versionCode = 105`）。

## v4.6.12 历史页重下即时排队与错误页标题拦截亮点

- **历史页重下/全部重试 0ms 乐观更新排队状态与入队落盘防回退**：点击历史页单条重下或顶栏全部重试后立即以 0ms 乐观更新排队状态，并在入队落盘阶段防状态回退，消除交互延迟与状态闪回。
- **全链路拦截错误页/拦截页标题污染文件名**：全链路识别并拦截「网页无法打开」等错误页与拦截页标题，防止异常页面标题污染最终导出的视频文件名；版本号升级至 `4.6.12`（`versionCode = 104`）。

## v4.6.11 后台电池优化自动权限申请闭环亮点

- **忽略电池优化 / 允许后台耗电自动权限申请**：打通启动阶段与下载前的电池优化白名单自动引导闭环；通过 `Prefs` 持久化防骚扰标记避免反复弹窗打扰，启动权限链按序串联触发，并内置自动化测试环境守卫避免干扰 L3/UI 自动化测试。
- **三级 ROM 兜底跳转与下载前非阻塞提示**：针对各厂商定制 ROM 的权限页面差异提供三级兜底跳转策略确保可达，并在发起下载前提供非阻塞提示引导开启后台白名单；版本号升级至 `4.6.11`（`versionCode = 103`）。

## v4.6.10 下载引擎稳速与后台保活加固亮点

- **HTTP/2 多连接池+掉速轮换与 epoch 防惊群**：优化下载连接池策略，支持 HTTP/2 多连接池及掉速自动轮换，并引入 epoch 版本号防惊群，避免并发协程在切换连接池时同时重连抖动；收紧分片读超时至 `15s` 以更快止损卡死连接。
- **后台保活与系统省电协同**：启用静音高权通知渠道 `vidsave_download_v2` 并配合 WakeLock 30 分钟自动续期保障长任务后台稳定运行；新增网络回调防抖减少切网抖动干扰，并提供电池优化白名单原生引导；版本号升级至 `4.6.10`（`versionCode = 102`）。

## v4.6.9 缓存防误清与 403 限流破锁加固亮点

- **PagePuller 缓存续传防误清与延迟重置**：`PagePuller` 剥离 `manifest.meta` 中的 `@-1:-1` 后缀，避免清单指纹误判导致已落盘分片缓存被误清空，并延迟 `cacheReset` 时机保护有效断点。
- **HlsDownloader 并发 403 串行冷却与残片破锁**：`HlsDownloader` 针对并发 403 引入串行冷却与探测阶梯门控以平滑退避试探，同时在残留 `.seg.tmp` 触发 403 时自动破锁清理，消除续传死锁；版本号升级至 `4.6.9`（`versionCode = 101`）。

## v4.6.8 HLS 分片 403 限流自愈与跨通道断点续传亮点

- **直连 HLS 分片 403 会话级限流自愈与保守续传**：`HlsDownloader` 针对并发分片触发 CDN 403 限流的场景引入会话级自愈机制，支持 `MIN_ADAPTIVE_CONCURRENCY = 1` 降载、错峰冷启动、冷却阶梯退避与降级探测，平滑恢复拉流并避免雪崩重试。
- **PagePuller 共享 `.hls_cache_*` 断点续传打破 403 死锁**：`PagePuller` 与 `HlsDownloader` 共享 `.hls_cache_*` 分片缓存目录实现跨通道断点续传，回退页面内拉流后直接跳过已落盘分片，打破 403 断点死锁；版本号升级至 `4.6.8`（`versionCode = 100`）。

## v4.6.7 稳定性修复与发布门禁加固亮点

- **P0/P1 运行稳定性与构建收口**：同步推进 4.6.7 核心缺陷修复与版本升级，保持 `youtubedl-android`（`library` / `ffmpeg` `0.18.1`）与 `useLegacyPackaging = true` 原生库打包配置一致，确保运行期依赖完整可用。
- **L4 发布门禁新增 `libc++_shared.so` 强校验**：`tools/verify_release.py` 在 `lib/arm64-v8a/` 单架构核验基础上，新增 `lib/arm64-v8a/libc++_shared.so` 非空存在性门禁（缺失或空文件直接阻断发包），并延续锁定签名证书 SHA-256 指纹与 R8 `mapping.txt` 核心类映射校验；版本号升级至 `4.6.7`（`versionCode = 99`）。

## v4.6.6 弱网播表重试、yt-dlp 修复与 PagePuller 进度/超时加固亮点

- **HLS 播放列表 4 次重试 + HTTP/1.1 独立连接兜底**：`HlsDownloader.fetchPlaylistText` 遇到瞬时 `SSLHandshakeException` / 断连不再一次弃权，自动退避并切换干净的 HTTP/1.1 独立连接池重试 4 次，同时跳过 401/403/404 等确定性错误。
- **彻底修复 `yt-dlp` 无效 `--proto` 致命参数**：移除 `YtDlpRunner.applyCommonOptions` 中不存在的 `--proto http,https`（并将废弃 `--hls-prefer-native` 升级为 `--downloader m3u8:native`），新增 `YtDlpRunnerTest` 白名单单测杜绝无效 CLI 参数回归。
- **冷启动/重试断点续传闭环**：`DownloadQueue.enqueue`、`DownloadService.start` 与 `MainActivity.retryQueueEntry` 保留原任务 `vaultId`，`HlsDownloader.hasSavedProgress` 支持按 `playlistUrl` 直接校验硬盘 `.hls_cache_*` 缓存，杀后台重进重试也能直接续传已下分片，不再误掉入 `PagePuller` 从 0 重下。
- **PagePuller 进度显示与弱网卡死修复**：`PagePuller.Bridge` 进度行统一补齐 `[download]` 前缀、已下体积与实时速度（卡片完整展示且不再刷屏日志）；JS 侧为单分片拉取加入 `25s` `AbortController` 超时、4 次退避重试与 CORS 凭据模式缓存（消除双发请求），空闲超时放宽至 `150s` 并设置 `RENDERER_PRIORITY_IMPORTANT` 防后台限速；同步合入 4.6.5 本地 3 项测试修复，版本号升级至 `4.6.6`（`versionCode = 98`）。

## v4.6.5 HLS 并发提速与防衰减修复亮点
- **HLS / 直链独立 HTTP/1.1 多连接池与会话级轮换（零新增 UI 按钮）**：`NetClient` 新增 `http1Client`、`withHttp1Timeouts()`、`newHttp1Pool()` 与 `withHttp1Pool()`（45s 短保活，保留安全重定向拦截器与全局 DNS 缓存）；`HlsDownloader` 改为每会话隔离 HTTP/1.1 连接池，`DirectDownloader` 同步切齐 HTTP/1.1 多路并发，解决 OkHttp 默认 HTTP/2 把并发分片挤在单条 TCP 连接上导致 CDN/代理单连接限速、速度断崖下跌的问题。
- **单协程归一化防衰减轮换与弱网退避/停滞保护**：`HlsDownloader` 重试自动附加 `Connection: close` 走新连接；内置 `SpeedRotationTracker` 采用 1.5s~3s 滑动窗口实时网速与单协程均值归一化（过滤前 4s 突发峰值与尾片并发下降误判），在 15s 预热后持续 12s 相对掉速或 15s 零字节停滞时自动轮换会话级 HTTP/1.1 连接池并施加 `20s -> 40s` 指数退避冷却，防止弱网反复换池抖动。
- **切网自动清池、单测补齐与 L4 探针同步**：`App.kt` 监听系统网络切换自动异步驱逐旧空闲连接池（`evictAllIdleAsync()`）；`NetClientTest` 与 `HlsDownloaderTest` 新增 HTTP/1.1 隔离池、假时钟 `SpeedRotationTracker` 与 503 重试 `Connection: close` 单元测试，`tools/verify_release.py` 补充 L4 DEX 探针，版本号升级至 `4.6.5`（`versionCode = 97`）。

## v4.6.4 播放器卡帧自救与合片修复亮点
- **播放器卡帧自救看门狗（零新增 UI 按钮）**：新增全自动卡帧检测与自救机制，覆盖第 0 秒起播卡死、播放中任意帧停滞、持续缓冲卡死以及起播秒退 `STATE_ENDED` 场景，自动触发无感恢复与静音续播，全程零新增界面按钮。
- **TS 解封装与转封装容错加固**：加强 `DefaultExtractorsFactory` 对非标/残缺 TS 流的容错能力；`YtDlpRunner.maybeRemuxTs` 优先调用 `ffmpeg` 执行无损转封装，提升网页 HLS 等站点成片兼容性。
- **反伪装头剥离、HLS 超时与站点补全**：`PagePuller` 在解密前自动剥离外层假图片头与 m3u8 假头；`HlsDownloader` 将 ffmpeg 就绪等待超时放宽至 `12s`，版本号升级至 `4.6.4`（`versionCode = 96`）。

## v4.6.3 体验升级、合片提速与单架构瘦身亮点
- **防截屏保护独立开关（默认关闭，无密码也可控）**：在「私密空间 → 设置」提供独立「防截屏保护：已开启 / 已关闭」开关（默认关闭），彻底解绑密码状态，统一控制 `VaultActivity`、`VaultPlayerActivity`（含 `SurfaceView.setSecure`）与 `HistoryActivity` 的 `FLAG_SECURE`。
- **历史页多选重构与重试状态修复**：移除统计栏多余提示小字与顶栏「清空」按钮，将「重试失败」移至顶栏最右侧；新增类似私密空间的长按多选模式（支持全选/取消全选、批量删除、返回键退出）；通过 `HistoryStore.markStatusIfExists()` 修复私密空间重试失败下载完成后历史页仍显示失败的 Bug（仅更新已有条目，绝不新建或泄露私密文件名）。
- **私密空间指纹自动弹出与安全防误删**：`VaultActivity` 放宽兼容 `BIOMETRIC_STRONG | BIOMETRIC_WEAK`（适配屏下指纹）、缩短自动触发延迟至 `150ms` 并在 `onWindowFocusChanged(true)` 补触发；彻底移除锁屏页底部「忘记密码？清空重来」入口防止误删视频。
- **私密空间合片提速 + 单架构瘦身 + 构建闭环同步**：私密空间 HLS 下载跳过无用的 `-movflags +faststart` 二次整片重写，显著缩短大视频收尾耗时；Release 包收紧为 `arm64-v8a` 单架构（包体由 ~95MB 瘦回 ~50MB）；`tools/verify_release.py` 锁定沿用现有签名证书 SHA-256 指纹保障原地升级不丢视频，并同步合入全部 Windows/JVM 单测与 L2/L3 兼容修复，版本号升级至 `4.6.3`（`versionCode = 95`）。

## v4.6.2 终版安全、并发与测试闭环亮点
- **私密认证、交付与防泄露闭环**：`VaultAuth` 持久化 `K_KDF_ALG` 并在 API 26+ 兼容回退 `PBKDF2WithHmacSHA1` 后自动平滑迁移至 `SHA256`，彻底消除 OTA 升级后密码锁死；`VaultActivity` 将 `registerMany()` 成功后置位 `AtomicBoolean` 纳入不可取消域防止误删已入库 `.vse`，锁屏同步清空适配器并取消在途缩略图任务；`VaultStore.exportToDownloads()` 透传 `shouldContinue` 至解密与导出前复检并按 UTF-8 截断长临时文件名；`CrashLog` 落盘前统一脱敏 URL 鉴权参数、Cookie/凭据及私密空间路径；`VaultChunked` 与 `VaultPlayerActivity` 优化预览预取深度、进度条复位、播完回拖、缓冲切倍速与非方形像素比。
- **跨模块 SSRF、Cookie 与下载引擎加固**：`HlsDownloader` 抛出 `SecurityBlockedException` 阻断 `DownloadEngine` 盲目回退 yt-dlp，补齐开放式 `Range: bytes=offset-` 分块限流接力防尾部截断及 `manifest.meta` 变体/BYTERANGE 指纹；`DirectDownloader` 预分配 `.part` 前先落盘模式化 `.part.meta`、失败清零并校验 `If-Range` 与 `Content-Range total`；`YtDlpRunner` 收紧 `--proto http,https` 并修复 `kill()`/`killAll()` 建连期孤儿进程竞态；`CookieStore` 修复 `#HttpOnly_` 前缀被当注释跳过导致 X `auth_token` 丢失，区分旧 Keystore 瞬态异常与无旧密钥避免误删 `cookies.enc`；`NetClient` 拦截 NAT64/6to4/Teredo/IPv4-translated 网段且取消回调改用 `call.cancel()`；`Mp4Mux` 为预扫缓冲加 16MB 上限。
- **服务生命周期、WebView 与假绿测试清零**：`DownloadEngine` / `DownloadService` 实现原子交付防取消误删与历史覆写，修复 `startBatch()` 与旧实例 `onDestroy()` 竞态、全取消后常驻通知残留及暂停→继续→取消串行清盘；`WebViewExtractor` 校验公网 URL 并取消主世界 `force = 120` 伪造通道；`PagePuller` 对齐 JS/Kotlin 背压口径并支持滑动窗口 `#EXT-X-KEY` 密钥轮换；`CookieActivity` / `SniffActivity` / `MainActivity` / `HistoryActivity` 补齐清空 WebStorage、弹窗托管、Intent 防崩、URL 升级容错与状态栏主题极性；同步修复 `DownloadQueueTest`、`NetClientTest`、`StoresTest`、`VaultChunkedTest`、`VaultSecurityTest`、`VidSaveE2ETest`、`VaultExoPlayerTest` 与 `tools/test_js_e2e.py` 的全部假绿与脆弱用例，版本号升级至 `4.6.2`（`versionCode = 94`）。

## v4.6.1 全库深度审计收口亮点
- **私密空间与播放器闭环**：`VaultStore.wipeEverything()` 加 `@Synchronized` 并在销毁旧 KEK 后同步删除旧加密索引与内存缓存，彻底消除重置后冷启动永久写锁死；`VaultActivity` 补齐旧版纯指纹保险库升级前强制生物识别/设备凭据校验、自动指纹弹窗生命周期清理、导入/导字幕取消时的 `.vse` 与 `handoffDir` 同步清理及指纹解锁清零密码失败计数；`VaultPlayerActivity` 为 `AspectSurfaceView` 同步设置 `setSecure(...)` 并保护未就绪态进度手势；`VaultChunked.MediaSource` 修复初始化异常时的 FD 泄漏。
- **调度、兼容性与媒体质量守门**：`DownloadEngine.validateMedia()` 拆分单文件直链短视频放宽开关，常规 HLS/PagePuller/yt-dlp 统一走 300KB / 4.0s 红线；多视频 X 推文恢复入队前查重；`expandTelegramChannel()` 失败正确标为 `FAILED`；`DownloadService` 在 `onTimeout()` / `onDestroy()` 统一调用 `queue.pauseAllActive()` 并直接发送非常驻超时提示消除幽灵通知；`MotionFx.animEnabled()` 补齐 API 26 守卫修复 Android 7.x 闪退；`HistoryActivity` 节流未命中进度重载风暴；`HistoryStore` 对称匹配 `pageUrl` 查重；`MediaExport` 放行含合法省略号 `...` 文件名；`CookieActivity` 保留导出/粘贴结果提示。
- **HLS、FFmpeg 与 yt-dlp 引擎加固**：`HlsDownloader` 拦截多 `EXT-X-MAP` 合流失败落入裸字节拼接、支持 RFC 8216 加密 `EXT-X-MAP` 解密与 `.mp4` 改名前验真、`concatMp4Files()` 改用统一段基准 PTS 平移、引用计数保护 `cacheDirLocks` 驱逐并增强 `resolve()` 相对路径容错；`FfmpegCheck` 显式处理 `InterruptedException` 强杀子进程并排除冷启动瞬态缺库负缓存；`YtDlpRunner` 补齐子进程 SSRF 公网/DNS 校验、取消竞态传播与私密回落残片清理。
- **WebView 嗅探与 Telegram 解析**：`PagePuller` / `WebViewExtractor` 按 `Sec-Fetch-Dest` 避免误拦伪图后缀 HLS 分片，`PagePuller.pull()` 失败/取消同步完成清理并在收到 `#EXT-X-ENDLIST` 无新分片时提前收尾；`WebViewExtractor` 拆分广告与预览词黑名单、`HOOK_JS` 归一化相对路径并隔离销毁异常；`SniffActivity` 移除 `currentPageUrl` 跨站 Cookie 串扰、放宽非 X HLS/MPD Cookie 携带、移除旧 WebView `addJavascriptInterface` 回退并修复首跳 HTTPS 降级与自动滚动状态复位；`TelegramChannel` 放宽内联 `<video src>` 窗口并过滤 `@` 保留词，版本号升级至 `4.6.1`（`versionCode = 93`）。

## v4.6.0 安全加固与下载引擎升级亮点
- **私密空间与播放器闭环**：`VaultActivity` 统一托管全部 6 处弹窗并在锁屏/销毁时关闭、同步取消导入导出协程并清空内存列表与搜索框；`VaultPlayerActivity` 将 `FLAG_SECURE` 提前至 `setContentView` 之前，修复异常/取消路径 VSE1 临时明文与预览解码器残留、复位手势与预览帧状态；`VaultStore` 保护 `.enc_<id>.vse.tmp` 并自动清理过期 `.vault_index.*.enc.tmp` 与 `handoff` 明文；`VaultAuth` 为失败计数与冷却读写加锁并清理过期冷却键。
- **下载服务、队列与导出可靠性**：`DownloadQueue.restorePersisted()` 将重启后未完成任务统一恢复为 `PAUSED` 避免卡死；`DownloadService` 修正 `CancellationException` 传播、增加 `updateNotification()` 生命周期守卫防僵尸通知、在 `workerLock` 下安全销毁并防止 `activeWorkers` 归负；`FormatUtil.atomicMove()` 失败不再误删原文件；`file_paths.xml` 收窄至 `Download/VidSave/`；`MediaExport` 强化文件名清洗与 `IS_PENDING = 0` 路径穿越校验。
- **HLS 引擎安全与防 OOM 升级**：`HlsDownloader` 统一派生 URL 的公网校验、防 HTTPS 降级与跨域清 Cookie；为播放列表分片数（10,000）、密钥数（64）与 `initMapCache`（32MB）加上限；修正 `BANDWIDTH_RE` 与非 `identity` `KEYFORMAT` 覆盖问题；同步保护 `cacheDirLocks` 驱逐与 `clearCache`；补齐 `EXT-X-BYTERANGE` 截断兜底、`concatMp4Files` 异构校验与段首 PTS 平移、低空间按需省略 `+faststart`。
- **WebView/解析器防 SSRF 与直链/封装加固**：`WebViewExtractor` / `SniffActivity` 拦截私网 HTTP(S) 子请求并收紧重定向与 HTTPS 降级；`WindowSniffer` 增加无障碍/自动填充隔离与触摸穿透容器；`VideoJson` / `FastExtractors` / `PageSniffer` / `TelegramChannel` 统一收紧出口 URL 与参数校验；`CookieStore` / `YtDlpRunner` 先设 `0600` 再写临时 Cookie；`DirectDownloader` 持久化并校验 `ETag`/`Last-Modified`；`Mp4Mux` 收紧 Annex-B IDR 扫描并隔离音频微抖动；`FfmpegCheck` 校验 `usr/lib/*.so` 并缓存确定性不兼容；`tools/test_js_e2e.py` 补齐 `WebMessageListener` 主通道覆盖，版本号升级至 `4.6.0`（`versionCode = 92`）。

## v4.5.10 安全与稳定性收口亮点
- **私密播放器并发与内存安全**：`VaultChunked.MediaSource` 预取通道改为 `Future<Boolean>` 并在 `cacheLock` 内重新命中拷贝，消除 LRU 淘汰明文清零与预取引用逃逸引发的并发 Use-After-Zero 风险，并校验 `cacheSlots >= 1`。
- **抓流背压与协议升级闭环**：`PagePuller` 将 JS 侧 `MAX_UNACKED_BYTES` 收紧至 12MB 以对齐 Kotlin 侧 Base64 UTF-16 48MB 上限，并补齐同站 `http -> https` 协议升级时的 `WebMessageListener` 重绑。
- **网络与状态同步收口**：`NetClient` 修正 IPv6 Fake-IP 放行掩码为精确 `fc00::/18`；`CookieStore` 写入合并路径遇瞬态密钥异常直接拒绝覆盖旧库；`DownloadService` 清理 `startForegroundCompat` 异常分支遗留 `taskJobs.clear()`；`HistoryActivity` 统一使用 `inFlightUrls()` 并在进度回调中校验下载态，版本号升级至 `4.5.10`（`versionCode = 91`）。

## v4.5.9 安全与稳定性加固亮点
- **并发与取消竞态修复**：`DownloadService` 暂停/恢复改为值比对移除 `taskJobs` 并串行等待旧协程退场；`NetClient` 取消回调派发至 OkHttp 线程池避免主线程 `NetworkOnMainThreadException` 被吞。
- **播放器与私密安全闭环**：修复 `VaultPlayerActivity` 缓冲期切后台自动出声问题，统一 `VaultActivity` / `VaultPlayerActivity` 强制 `FLAG_SECURE`，`FLAG_KEEP_SCREEN_ON` 随播放态动态开关；`VaultSessionLock` 统一前后台会话锁定；`VaultAuth` 失败计数改同步 `commit()` 且重启后按单调时钟重锚冷却期；冷启动不再未解锁预热私密索引并清理崩溃残留缩略图/临时 Cookie。
- **抓流与下载质量守门**：`PagePuller` / `WebViewExtractor` 封堵主帧重定向绕过 HTTPS 降级与非镜像域重绑 `WebMessageListener`，修复 0 字节空闲超时与取消竞态；`YtDlpRunner` 拒绝非零退出码残片并补齐 `DownloadEngine.validateMedia`；`HlsDownloader` 限制播放列表（4MB）与 AES 密钥（64B）防 OOM；`MediaExport` 基于 `displayName` 推导 MIME 并校验拷贝字节数；`HistoryActivity` 修复筛选态进度重载风暴。
- **发布门禁与 R8 修正**：`proguard-rules.pro` 修正 `-keep,allowobfuscation` 语义误用；`tools/verify_release.py` 增加 APK 签名/非调试证书核验并强制要求 `mapping.txt` 存在，版本号升级至 `4.5.9`（`versionCode = 90`）。

## v4.5.7–4.5.8 更新亮点

- **BOM m3u8 检出**：兼容带 UTF-8 BOM 的 `#EXTM3U` 播放列表头部识别，避免含 BOM 的 HLS 清单被漏判。
- **重定向后 Referer/Cookie 同步**：30x 重定向后按最终落地 URL 同步更新 `Referer` 与对应域名 `Cookie`，保障跨跳媒体流鉴权一致。
- **fMP4 音轨探测与兜底后缀**：补齐 fMP4 分片流音轨探测与容器兜底后缀逻辑，提升非 TS 封装 HLS 的合流与导出可靠性。
- **零风险死代码与样板精简**：清理冗余死代码与重复样板逻辑；修复 `tools/verify_release.py` 显式传入不存在 `--mapping` 路径时的报错退出行为，版本号升级至 `4.5.8`（`versionCode = 89`）。

## v4.5.6 更新亮点

- **Fake-IP `198.18.0.0/15` 放行**：`NetClient` 在私网/SSRF 防护中放行代理软件常见的 `198.18.0.0/15`（RFC 2544）Fake-IP 地址段，避免透明代理或 TUN 环境下直链与嗅探请求被误拦截。
- **CookieStore 独立 Keystore 密钥平滑迁移**：`CookieStore` 启用独立 Android Keystore 密钥加密持久化登录态，并与旧密钥加密数据自动平滑迁移，消除与私密空间共用密钥的耦合风险。
- **HLS 低空间转封装与音轨健康校验**：`HlsDownloader` 引入基于 FFmpeg `concat` demuxer 的低空间转封装路径，减少大体积 HLS 视频中转合并的额外磁盘占用，并增加音轨健康校验防止无声成片。
- **私密空间索引防损与防崩溃**：`VaultStore` 强化索引加载与写入的容错保护，在索引解密失败时严格拒绝覆盖已有元数据并防止异常崩溃；`DownloadService` 保持局部唤醒锁（`VidSave:DownloadWakeLock`）提升熄屏长任务稳定性。
- **跨模块安全去重精简与测试类整合**：抽离公共工具类 `FormatUtil.kt`（字节体积格式化、URL origin 提取、日志 URL 脱敏、原子替换），清理冗余历史脚本与基线文件，并将单元测试按业务域整合为 16 个主测试类；版本号升级至 `4.5.6`（`versionCode = 87`）。

## v4.5.5 更新亮点

- **HLS 非 Range CDN 续传防死锁与磁盘满止损**：`HlsDownloader` 在缓存目录已有 `.seg.tmp` 残片但服务端忽略 `Range` 头返回 HTTP 200 时，自动清理残片并从头拉取完整分片，消除续传死锁；`DirectDownloader` 识别 `ENOSPC` / 磁盘空间不足错误并立即停止无效重试。
- **Cookie 按域名合并与私密索引防覆盖**：`CookieStore` 导入 Cookie 改为按域名合并，避免访客 Cookie 覆盖洗白已有 `auth_token`、`ct0` 及其他域名登录态；`VaultStore` 在 `.vault_index.enc` 损坏无法解密时严格抛出 `IOException` 且拒绝覆盖原索引文件。
- **嗅探过滤与工程规范加固**：`WebViewExtractor.mediaScore` 拒绝 `manifest.json` 与 `.webmanifest` 等非媒体清单误判；`.gitignore` 补充忽略 `keystore.properties`、`*.jks`、`*.keystore`、`*.p12` 防止误提交签名密钥。

## v4.5.4 更新亮点

- **冷启动队列恢复与非阻塞持久化**：`App.onCreate()` 提前挂载并恢复 `download_queue.json`，冷启动打开主页即可见上次暂停的任务，且 `HistoryStore.resetStaleDownloading()` 不会误标待恢复任务为失败；`DownloadQueue` 改为锁内仅序列化 JSON、单线程 IO 执行器异步原子落盘，消除主线程写盘卡顿。
- **历史迁移与索引口径修复**：`HistoryStore` 仅在旧 `SharedPreferences` 数据成功落盘 `history_v1.json` 后才清理旧键，消除异步丢数竞态；统一 `record()` / `recordMany()` / `markStatus()` / `resetStaleDownloading()` / `delete()` 与 `byDedupKey`（含 `pageUrl`）的匹配口径。
- **构建门禁与脚本清理**：Release 签名门禁排除 `lintRelease`、`lintVital*`、`compileRelease*` 等非签名任务；清理 `tools/` 辅助脚本中的硬编码本机路径。

## v4.5.0 更新亮点

- **安全与隐私加固**：
  - **私密空间严格 Fail-Closed VSE3 信封加密**：`VaultStore` 在生产环境强制使用 Android Keystore 主密钥包裹每文件独立随机 DEK（AES-256-GCM 分块加密），Keystore 不可用时严格失败、绝不退回明文落盘。
  - **最小化 FileProvider 暴露面**：`file_paths.xml` 收紧为仅暴露 `cache/vault_handoff/`（外部字幕交接）与 `Download/`，移除 `vault/` 与 `vault_tmp/`。
  - **网络安全策略收敛**：`NetClient` 允许 `HTTP → HTTPS` 协议升级、拒绝 `HTTPS → HTTP` 降级，跨域 302 重定向自动剥离 `Cookie`。
- **稳定性与断点修复**：
  - `DownloadService` 在 Android 14+ 触发 `onTimeout()` 后再次收到 `onStartCommand()` 时自动重置 `destroyed = false` 并恢复正常调度。
  - `DirectDownloader` 在并发分片遇到弱网失败（`RetryFallback(rangeUnsupported = false)`）时保留 `.part` 与 `.part.meta` 断点进度，不再误删。
- **构建与发布门禁升级**：
  - 开启 `buildConfig = true`；引入 `androidx.webkit:webkit:1.12.1`，统一 `youtubedl-android:library` 与 `ffmpeg` 版本为 `0.18.1`。
  - Release 构建缺失正式签名配置时 fail-fast 报错（禁止静默回退 debug 签名）；开启全量 R8 混淆并移除 `-dontobfuscate`；收紧 Lint 门禁（`abortOnError = true`、`checkReleaseBuilds = true`）。
  - `tools/verify_release.py` 支持可选读取 `app/build/outputs/mapping/release/mapping.txt` 配合 DEX 探针核验混淆后的 Release 包。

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

产物位于 `app/build/outputs/apk/release/app-release.apk`，R8 混淆映射位于 `app/build/outputs/mapping/release/mapping.txt`，核验通过后自动在根目录生成 `VidSave-4.6.14-arm64.apk`。


## 自动化验证（四层）

| 层 | 命令 | 覆盖什么 | 要不要设备 |
|---|---|---|---|
| L1 | `./gradlew testDebugUnitTest --offline` | 21 个主测试类：`AppNetworkCallbackTest` / `BatteryOptimizationPromptTest` / `DirectDownloaderTest` / `DownloadQueuePersistenceTest` / `DownloadQueueTest` / `FastExtractorsTest` / `HistoryOptimisticStatusTest` / `HlsDownloaderTest` / `LinkClassifierTest` / `LinkParserTest` / `Mp4MuxPtsTest` / `NetClientTest` / `PagePullerBridgeTest` / `PageSnifferTest` / `StoresTest` / `TelegramChannelTest` / `TitleSanitizerTest` / `VaultChunkedTest` / `VaultSecurityTest` / `VideoJsonTest` / `YtDlpRunnerTest` | 不要 |
| L2 | `python3 tools/test_js_e2e.py` | 直接从 Kotlin 源码抽取注入 JS，在真实 Chromium（Playwright）中验证 HLS/AES-128/滑动窗口/遮罩确认/fetch-XHR 钩子 | 不要（需本机浏览器） |
| L3 | `./gradlew connectedDebugAndroidTest -Pvidsave.emu=true --offline` | 真 Android WebView 端到端：不可见挂载无穿模、页面内拉流→解密→重封装→校验、VSE3/ExoPlayer 播放 | 要模拟器/真机 |
| L4 | `python3 tools/verify_release.py` | Release 包 versionCode/versionName（4.6.14 / 106）、arm64-v8a 单架构 ABI 与 `lib/arm64-v8a/libc++_shared.so` 原生库门禁、签名证书校验（支持 `VS_EXPECTED_CERT_SHA256` 指纹锁定）、DEX 探针 + R8 `mapping.txt` 映射核验、SHA-256 | 不要 |

## 已知限制

- **Telegram**：公开频道 / 公开单条帖走网页预览通道；私密频道与群组需要 MTProto，未内置。
- **DRM 内容**：Widevine 等 DRM 加密流不支持下载。
- **X 高清与网络环境**：部分高码率推文需导入登录态；受限网络环境需配合全局代理。
- **系统要求**：`minSdk 24`（Android 7.0+），正式包仅包含 `arm64-v8a` 单架构。
- **私密空间卸载即丢**：加密文件与 Keystore 密钥均绑定本机应用数据，卸载应用或清除数据后无法恢复。

## 合规

仅用于下载与保存你有合法权利获取的媒体内容，请勿用于未经授权的二次分发。
