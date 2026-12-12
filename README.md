# VidSave · 安卓视频下载器

> 当前版本 **3.2.0**（versionCode 46）
>
> 自己编译的安卓 App，内核是 [yt-dlp](https://github.com/yt-dlp/yt-dlp)（199k stars），
Android 运行时封装用 [youtubedl-android](https://github.com/yausername/youtubedl-android) 的
Maven Central 发布版（`io.github.junkfood02.youtubedl-android`，Seal 作者维护的 fork）。

## 它解决什么

| 场景 | 走哪条路 |
|---|---|
| X (Twitter) 视频 | 内置浏览器嗅探（抓 `video.twimg.com` 直链）；或粘链接 + 导入登录态 |
| Telegram 公开频道 | 粘 `t.me/<频道>`：先扒 `t.me/s/` 把历史帖子列出来，带视频的逐条排队下载 |
| Telegram 单条公开帖 | 粘 `t.me/<频道>/<帖子号>`，交给 yt-dlp 的 `telegram:embed` |
| 网页里的视频 | 内置浏览器嗅探，页面播放时拦截 m3u8 / mp4 请求 |
| 直接拿到 m3u8 / mp4 地址 | 粘进主页输入框，交给 yt-dlp |
| B 站 / YouTube / 1800+ 站点 | 主页粘链接，yt-dlp 原生支持 |

**为什么不用单一开源项目**：`yt-dlp` 的 Telegram extractor 只有 `telegram:embed`，
只能下 `t.me` 单条公开帖。频道历史不靠 tdl —— 公开频道有服务端渲染的网页预览
`t.me/s/<频道>`，v2.4.3 起直接扒它列帖子，再逐条交给 yt-dlp（见下文 v2.4.3）。
私密频道 / 群组仍然要 MTProto（tdl + API 凭据），没做。

## v3.2.0 更新

- **调度解耦**：`DownloadService` 从 1436 行瘦到 414 行，拆出 `DownloadQueue`（队列状态机 + 2 路并发槽位）
  和 `YtDlpRunner`（yt-dlp 封装）；单任务下载流水线独立成 `DownloadEngine`。
- **单任务暂停 / 继续 / 取消**：主页队列区每条任务都有独立按钮。暂停保留 `.part` 断点，继续接着下，
  取消才清残片；私密模式按随机 id 前缀清，绝不碰公开目录。
- **X 登录态 GraphQL**：`FastExtractors` 新增带认证头的 `TweetResultByRestId`，
  复用 `VideoJson.extract()` 挑最高码率；`queryId` 存 `Prefs`，在内置浏览器里拦截到真实请求时自动更新，
  400/404 时静默回落 v1.1 / yt-dlp。多视频推文仍然并发展开。
- **播放器升级 Media3**：`VaultPlayerActivity` 从 `MediaPlayer` 换成 `androidx.media3:media3-exoplayer`；
  新增 `VaultChunkedDataSource` 把 VSE2 分块解密接到 ExoPlayer，拖进度仍只解一块、不落临时文件。
  双击 / 长按 2 倍速 / 水平滑动缩略图预览等手势全部保留。
- **测试**：L1 95 例、L2 37 项、L3 6 例（新增 VSE2→ExoPlayer 真机播放用例）。

## 两个核心页面

### 1. 主页（粘链接下载）
- 粘贴链接 → 自动识别 X / 网页 / 直链 → 交前台服务跑 yt-dlp
- 支持从其他 App「分享」文本进来，自动抠出第一个 URL
- 也注册了 http/https 的 VIEW intent，浏览器里点链接可以直接选 VidSave
- 支持排队：多个链接连续提交，一个下完自动接下一个
- 下载完自动存到 `下载/VidSave`（走 MediaStore，不用存储权限）

### 2. 浏览器嗅探
思路跟「猫抓」一样：视频是浏览器自己请求的，我们在
`WebViewClient.shouldInterceptRequest` 里把这些请求拦下来。

- 打开任意页面，底部实时列出抓到的媒体地址
- 点「下载」→ 带上当前页面的 `Referer` 和 `Origin` 交给 yt-dlp（防盗链）
- 顶部可切「桌面版 UA」：X 用桌面 UA 更容易抓到 progressive mp4

**这个页面完全不需要 cookies** —— 这是它能搞定 X 的原因。

### 3. 抓账号历史（v1.1.0 新增）

时间线里的视频是懒加载的，不点开播就不会产生 `video.twimg.com` 请求，
所以纯滚动嗅探抓不到历史视频。这里走第二条通道：

**注入 JS 钩住页面的 `fetch` / `XMLHttpRequest`，把 X 的 GraphQL 响应体捞出来**，
从里面递归找所有 `video_info.variants`，按 bitrate 取最高的 mp4 直链。
这样时间线上**没点开过的视频也能拿到地址**。

操作：
1. 「抓号」→ 填 `@用户名` 或 `x.com/用户名`
2. 自动跳到该账号的 `/media` 页并开始滚动（每 1.4 秒往下拉一屏）
3. 底部数字实时上涨，`接口` 标记的来自 GraphQL 解析，`请求` 标记的来自网络拦截
4. 滚够了点「停止滚动」→「全部下载」

前提是 WebView 里已登录 X，否则时间线深度很浅。

### 4. 抓取历史（v1.2.0 新增）

X 官方没有通用的观看历史（iOS 的 History 页只收 10 分钟以上长视频，Android 和网页版都没有），
所以应用自己留一份。

- 嗅探到任何媒体地址就落盘：标题、来源页、类型、host、时间、下载状态，上限 300 条
- 主页左下「历史」进入，点右侧按钮重新排队，长按删单条，右上角清空
- 清空只删记录，不动已经落在 `下载/VidSave` 的文件
- 批量抓号时边滚边记，一次读写落盘（`HistoryStore.recordMany`），不会因为抓几十条就卡

### 5. X 登录状态（可选）
主页下方「Cookies」入口：
- 内置 WebView 登录 X → 点「导出登录状态」→ 写 `cookies.txt`（Netscape 格式）
- 也支持手动粘贴 cookie 串

用于需要登录才给高清的推文。

### 6. 私密空间（v1.3.0 新增，v2.0.0 起改为「只藏不加密」）

应用自带的私密空间，不依赖任何第三方浏览器。

**存法（v2.0.0 起）**
- 文件**原样**落在 `Android/data/com.vidsave.app/files/vault/` —— 应用专属外部目录，
  Android 11+ 其他应用（含文件管理器、相册）连列目录都做不到
- 文件名是随机 id，从名字看不出内容
- **不加密**：要的是「别人看不见」，不是「抗取证」。换来的是导入是纯 rename（瞬间完成）、
  播放零解密、大文件不占内存
- 1.x 时代加密过的文件（`.vse`）仍然能播、能导出，走的是遗留解密路径

**门禁（密码 / 指纹，任选其一，也可以不设）**
- 密码用 PBKDF2-HMAC-SHA256（12 万次迭代）派生，只存 salt + 校验值，恒定时间比较
- 指纹走系统 BiometricPrompt；两条路任选其一，弹窗上就有「用密码」按钮
- 不设密码也能用，只是别人拿到手机点开就能看
- 切后台自动上锁；跳去播放页不算，否则每看一个都要重新验一次

**使用**
- 主页打开「下完直接存进私密空间」开关，之后下载的文件**直接写进私密目录**，
  中间不经过 `下载/VidSave` —— 隐私路径没有 fallback，绝不退回公开位置
- 列表里点条目播放；长按可「导出到下载目录」或「删除」
- 清空 = 删全部文件 + 重置门禁

**和 QQ 浏览器私密空间的区别**：QQ 那个是浏览器内部的加密沙盒，第三方应用写不进去；
这个是 VidSave 自己的目录，完全自主，但只能在 VidSave 里打开。

## 关于 QQ 浏览器私密空间

**做不到直接写入，这是系统限制，不是没实现。**

私密空间的实际位置是 `内部存储/Android/data/com.tencent.mtt/files/.private/`：

1. 这是 QQ 浏览器的 **app 专属目录**。Android 10 起启用分区存储，`targetSdk` 29+ 的应用
   无法读写其他应用的专属目录，`MANAGE_EXTERNAL_STORAGE` 也覆盖不到 `Android/data`
2. 就算用 root / Shizuku 强行写进去，里面的文件是 QQ 浏览器**用自己的密钥加密**的，
   明文 mp4 放进去它既解不开，还会破坏它的索引

所以 VidSave 的做法是：落到 `下载/VidSave`，这是 QQ 浏览器文件管理器能扫到的公共位置。
最后一步「迁入私密空间」由你在浏览器里点一下，官方路径是：

> QQ 浏览器 → 底部「文件」 → 我的文件 → 找到 `下载/VidSave` 里的视频
> → 长按 → 迁入私密空间（部分版本在「左滑第二屏」进私密空间，再从里面「添加文件」）

如果你要的是「别让相册和普通文件管理器看到」，直接用 VidSave 自己的私密空间
（见上面第 6 节），完全不依赖 QQ 浏览器。

## 代码结构

```
app/src/main/java/com/vidsave/app/
├── App.kt                 引擎初始化（YoutubeDL + FFmpeg）
├── MainActivity.kt        粘链接下载、任务队列（暂停/继续/取消）、私密空间开关
├── SniffActivity.kt       可见 WebView 嗅探（X 双通道 + 当前页链接直达 + 学习 GraphQL queryId）
├── HistoryActivity.kt     抓取历史（订阅事件实时刷新进度）
├── VaultActivity.kt       私密空间列表 / 门禁
├── VaultPlayerActivity.kt 播放（Media3 ExoPlayer + SurfaceView + 手势）
├── CookieActivity.kt      X 登录态导出
├── DownloadService.kt     前台服务：生命周期 / 通知 / 调度（只留壳）
└── util/
    ├── DownloadQueue.kt   队列状态机 + 并发槽位 + 单任务暂停/继续/取消
    ├── DownloadEngine.kt  单任务流水线：四条通道 / 校验 / 落地 / 清理
    ├── YtDlpRunner.kt     yt-dlp 请求构建 / 执行 / HLS 回落 / 音画合流
    ├── LinkParser.kt      URL 识别与嗅探打分
    ├── FastExtractors.kt  X / Telegram 直连快通道（含登录态 GraphQL）
    ├── VideoJson.kt       X GraphQL → 最高码率 mp4
    ├── PageSniffer.kt     HTTP 扒 HTML 找直链（SSR 站点）
    ├── WebViewExtractor.kt 不可见 WebView 嗅探（页面型站点）
    ├── PagePuller.kt      页面内取 HLS 分片（外部下载器拿不到分片时的兜底）
    ├── TelegramChannel.kt Telegram 公开频道历史（边翻页边流式入队）
    ├── WindowSniffer.kt   把嗅探 WebView 挂到可见 Activity 最底层
    ├── FfmpegCheck.kt     启动时实跑 libffmpeg.so -version
    ├── Mp4Mux.kt          无 ffmpeg 的本机合流 + 重封装 + 时长读取
    ├── HistoryStore.kt    抓取历史持久化
    ├── VaultStore.kt      私密空间元数据 / 导入导出 / 播放路径判定
    ├── VaultCrypto.kt     遗留 VSE1 整文件加解密（已非主路径）
    ├── VaultAuth.kt       密码派生与校验
    ├── VaultChunked.kt    VSE2 分块加密 + 流式 MediaDataSource
    ├── VaultChunkedDataSource.kt  Media3 DataSource 适配（ExoPlayer 流式解密）
    ├── MediaExport.kt     落到 下载/VidSave
    ├── Prefs.kt / CookieStore.kt / CrashLog.kt
    └── widget/AspectSurfaceView.kt  按比例 + 旋转的 SurfaceView
```

## 构建

工具链（放在 ASCII 路径下，避免中文路径导致 Gradle 读 properties 乱码）：

| 组件 | 版本 |
|---|---|
| JDK | 17.0.20.1 (Microsoft OpenJDK) |
| Android SDK Platform | android-36 |
| Build Tools | 36.0.0 |
| Gradle | 8.13 |
| AGP | 8.13.2 |
| Kotlin | 2.3.0 |

```powershell
$env:JAVA_HOME = "C:<LOCAL_PATH>"
$env:ANDROID_HOME = "C:<LOCAL_PATH>"
cd "C:<LOCAL_PATH>"
& "C:<LOCAL_PATH>" assembleRelease --offline --console=plain
```

> Windows 下必须调 `gradle.bat`。直接调无扩展名的 `gradle`（POSIX 脚本）在 PowerShell 里会
> 静默退出 0 且什么都不构建。

产物：`app/build/outputs/apk/release/app-release.apk`（release 用 debug keystore 签名，
同机构建可以直接覆盖安装）。

**注意 Gradle 缓存会被自动清理**：Gradle 默认 30 天没访问过的依赖会从
`~/.gradle/caches/modules-2` 里删掉。2026-12-08 就遇到过 —— 一个月没构建，
`--offline` 直接报 `could not resolve plugin artifact 'com.android.application:8.13.2'`。
第一次重新构建去掉 `--offline` 让它把依赖拉回来（代理关着也能直连 Google Maven /
Maven Central），之后 `--offline` 就能一直用。

- `local.properties` 已指向 SDK；`android.overridePathCheck=true` 已开
  （若项目路径含中文字符，AGP 默认拒绝）
- Kotlin 2.3 用 `kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }`，
  旧的 `kotlinOptions` 已移除
- 校验产物：读 `build/outputs/apk/release/output-metadata.json` 看版本；
  用 Python `zipfile` 查 dex 里是否含新字符串；SHA-256 用 `hashlib`

## 自动化验证（四层，不用手机）

改完代码不必靠肉眼试。四层验证按「从便宜到贵」排，改到哪一层就跑哪一层：

| 层 | 命令 | 覆盖什么 | 要不要设备 |
|---|---|---|---|
| L1 | `gradle.bat testDebugUnitTest --offline` | LinkParser / VideoJson / FastExtractors GraphQL / TelegramChannel / CustomAdapter / PageSniffer / DownloadQueue / PagePuller.Bridge（真 AES）/ VaultStore·VaultAuth·HistoryStore·CookieStore | 不要 |
| L2 | `python tools/test_js_e2e.py` | 从 Kotlin 源码里抽出注入 JS，在真 Chromium 里跑：主列表选码率、AES-128 + EXT-X-MAP、无 ENDLIST 滑动窗口追片、序号断号、前置遮罩 + fetch/XHR 钩子、跨域 CORS | 不要（用本机 Chrome） |
| L3 | `gradle.bat connectedDebugAndroidTest -Pvidsave.emu=true --offline` | 真 Android WebView 跑整条链路：不可见挂载不穿模、页面内取分片→解密→重封装→三道校验、失败清残片、私密空间回环、VSE2→ExoPlayer 播放 | 要模拟器/真机 |
| L4 | `python tools/verify_release.py` | 正式包的 versionCode/versionName、`lib/` 只有 arm64-v8a + armeabi-v7a、dex 里含本轮关键字符串、SHA-256 | 不要 |

几条硬规矩：

- **L2 不许另写一份 JS**。`tools/test_js_e2e.py` 直接从 `PagePuller.kt` / `WebViewExtractor.kt` /
  `SniffActivity.kt` 里按函数名抽当前字符串，改源码就等于改测试，避免测试和线上跑的不是同一份。
- **L3 的 `-Pvidsave.emu=true` 只放开 debug 的 x86_64**，release 永远只有 ARM 两个 ABI。
  测试素材 `app/src/androidTest/assets/sample.ts` 由 `tools/make_android_test_assets.py` 现编，
  1.7 MB / 5 秒 / H.264，够过 `validateMedia` 的 300 KB + 4 秒两条线；
  `sample.mp4` 是给 Media3 用例准备的小样片（H.264/AAC，约 27 KB）。
- **L3 起模拟器**（一次性，装完就不用再管）：

  ```powershell
  python tools/fetch_sysimage_parallel.py          # 下 android-34 google_apis x86_64 镜像（1.5 GB，断点续传）
  & "$env:ANDROID_HOME\emulator\emulator.exe" -avd vidsave_api34 -no-window -no-audio `
      -no-boot-anim -gpu swiftshader_indirect -no-snapshot-save
  ```

  跑完 `adb emu kill` 关掉，别让它常驻吃内存。
- L1/L2/L3 全绿之前不要发包；L4 只核验二进制，不替代前三层。

## 合并音视频的两条路（v2.3.2）

youtube-dl-android 把 ffmpeg 拆成两半打包：可执行文件 `lib/<abi>/libffmpeg.so`（装包时由系统解到
`nativeLibraryDir`），依赖库 `libffmpeg.zip.so`（由 `FFmpeg.init()` 解到
`noBackupFilesDir/youtubedl-android/packages/ffmpeg/usr/lib`）。yt-dlp 执行时会收到
`--ffmpeg-location <nativeLibraryDir>/libffmpeg.so`，并且 `LD_LIBRARY_PATH` 指向那个 `usr/lib`。

这条链任何一环断了，yt-dlp 只会丢一句 `ffmpeg not found`，表现就是「音视频合并不了」。
所以 v2.3.2 起启动时自己跑一次 `libffmpeg.so -version`（`util/FfmpegCheck.kt`），把
页大小、退出码、链接器原文都记下来，主页引擎那行末尾会显示 `合并✓` / `合并✗`。

`合并✗` 时下载不再硬着头皮让 yt-dlp 合并，而是改走第二条路：

1. `-f bv*[protocol^=http]/bv*` 下一遍画面
2. 如果画面文件里没有音轨，再 `-f ba[protocol^=http]/ba` 下一遍声音
3. `util/Mp4Mux.kt` 用 `MediaExtractor` + `MediaMuxer` 把两条轨原样拼进一个 mp4 —— 只换容器，
   不解码不重编码，秒级完成、画质零损失
4. 合并失败就退回 `-f b` 下带声音的单文件（画质低一档，但一定能播）

代价：没有 ffmpeg 时 HLS-only 的最高画质拿不到，只能拿 progressive mp4 那一档。

## 页面型站点：自动嗅探兜底（v2.3.3）

video.example.com 这类站点的 HTML 里没有任何直链 —— 视频地址是 JS 运行时拼出来的，
yt-dlp 的 generic 提取器只能报 `Unsupported URL`。v2.3.3 起遇到这种「没产出文件」的情况会自动再试一次：

1. `util/WebViewExtractor.kt` 在后台起一个**看不见的 WebView**（不加载图片、不走缓存），
   把页面真跑起来
2. 先注入脚本点掉「确认继续」这类前置遮罩，再每 1.2s 扫一遍
   `document.querySelectorAll('video,source')` + `performance.getEntriesByType('resource')`，
   并让 `<video>` 静音自动播，逼它去请求媒体流
3. `shouldInterceptRequest` 里按 `LinkParser.sniffPriority` 打分，mp4(95/100) 优先于 m3u8(90)，
   分片 .ts/.m4s 丢弃
4. 拿到地址后：
   - 直链 mp4 → 自己用 `HttpURLConnection` 下，**UA / Referer / Origin / Cookie 全部照抄浏览器**
     （CDN 防盗链主要就卡这几个头，yt-dlp 的默认头很容易 403）
   - m3u8 → 交给 yt-dlp 拼分片；没有 ffmpeg 时加 `--hls-prefer-native`，落的 `.ts`
     再用 `Mp4Mux.remuxToMp4()` 重封装成 mp4
5. 全程不打扰用户：只往日志里写「嗅到媒体地址：…」

顺带修了协议相对地址：`//video.example.com/v/xxx` 这种（从网页源码/嗅探记录里来的）现在会自动补成 `https://`。

### v2.3.4：两级兜底 + 一个致命 bug

v2.3.3 上线后日志显示「嗅探只跑了 1 秒就返回空」，追下去发现根本不是嗅探的问题：

> **`YoutubeDL.execute()` 在退出码 > 0 时会直接抛 `YoutubeDLException`。**

也就是说 `Unsupported URL` 一抛，`runOne` 立刻跳到 `catch` → `friendlyError` → `Event.Failed`，
后面所有兜底（换单文件、扒页面、WebView 嗅探、本机合并）**一行都不会执行**，
日志里那句「ffmpeg 不可用」之前的「yt-dlp 退出码 = N」也从来没打印过 —— 都是同一个原因。

v2.3.4 的修法：

1. `runYtDlp()` 把 execute 包起来，异常收成 `YtRun(exitCode, error)`，只有用户主动取消
   （`CancellationException` / `CanceledException`）继续往上抛
2. 兜底改成两级：
   - `util/PageSniffer.kt`：HTTP 拉 HTML，正则扫 `mp4/m3u8`（含 `\/` 反转义、配置字段），
     适合 SSR 站点，几十毫秒出结果
   - `util/WebViewExtractor.kt`：页面纯 CSR 才起不可见 WebView；失败时把原因写进日志
     （`WebView 起不来：xxx` / `页面打不开：xxx` / `页面加载完了，Ns 内没出现 mp4/m3u8 请求`）
3. WebView 改用 `ContextThemeWrapper(context, Theme_DeviceDefault)` 创建 ——
   Service 的裸 context 建 WebView 在部分 ROM 上会抛 `Resources$NotFoundException`

### v2.3.5：把「准备中」变成看得见的阶段

v2.3.4 之后通知栏仍可能长时间停在「准备中…」—— 不是卡死，而是**嗅探那几十秒没有任何反馈**，
而且嗅探链路没有总超时。现在每个阶段都会写一行日志（带秒数）并同步刷新通知：

```
[0 s] 探测 ffmpeg
[1 s] 下载画面流
[3 s] 扒页面源码找流地址
[4 s] 内置浏览器嗅探中
[31 s] 本机合并中
```

超时保护：`ffmpeg 探测 12s`、`嗅探 90s`（超时直接放弃这一条，不再无限等），
直链下载仍是 `connect 20s / read 30s`。

## 已知限制

- **Telegram**：公开频道 / 公开单条帖走网页预览那条路；私密频道、群组要 MTProto
  （tdl + API 凭据），没做。频道历史只能往回翻到网页预览允许的深度（几百条）
- **DRM 内容**：Netflix / Disney+ 这类 Widevine 加密的，下不了，也不该下
- **X 高清**：不导入登录态时，通常只能拿到较低码率的版本
- **国内下 X 要代理**：分流模式下 yt-dlp 的流量可能漏掉，代码层面无法自动解决，得让 VPN 走全局
- **minSdk 24**：Android 7.0 及以上；正式包只含 `arm64-v8a` 和 `armeabi-v7a`。
  本地跑 x86_64 模拟器联调要显式加 `-Pvidsave.emu=true`（只影响 debug），release 永远只带 ARM
- **QQ 浏览器私密空间**：无法直接写入，见上文专门章节
- **私密空间卸载即丢**：文件在应用专属目录里，卸载应用或清数据后一起被系统清掉
- **外部真站仍然只能靠日志**：本机现在有 adb + 无头模拟器，端内链路（WebView / 分片 / 解密 /
  重封装 / 私密空间）已经全部自动跑通；但 video.example.com、t.me、x.com 的**实网**请求要代理和
  真实登录态，机器上过不去，那部分仍然要看用户手机上的日志
- 首次启动要解压 Python 运行时，会有几秒等待

## 合规

只用于下载你有权保存的内容。别拿去做二次分发。

### v2.3.6：把「HTML 当成视频」挡住

v2.3.5 的产物里出现过一个 77KB 的 "mp4"，头部是 `3C 21 44 4F 43 54 59 50 45`（`<!DOCTYPE`）——
整页 HTML 被当视频存进了私密空间，播放器报「解密失败」。两个原因：

1. `PageSniffer` 的 `"url":"…"` 正则没做媒体过滤，页面自身的地址（canonical / 分享链接）
   也被当成候选；站点没有真直链时，它就下了个网页回来
2. `httpFetch` 只看状态码和 `content-type`，不看内容；CDN 用 200 返回拦截页时照样写盘

现在三道关：

- `PageSniffer` 候选必须像媒体地址（`.mp4/.m3u8/.webm/.mov/.ts` 或含 `/hls/`）
- `httpFetch` 读前 64 字节：`#EXTM3U` → 自动改走 HLS；`<`/`{`/`[`/`#` 开头 → 判为网页，删文件报错；
  不认识的文件头（不是 ftyp/EBML/FLV/TS/OggS）→ 删文件报错
- `validateMedia()`：下完用 `MediaExtractor` 验一遍，没有音视频轨就删掉

顺带：WebView 嗅探不再接受单个 `.ts` 分片（分数下限从 10 提到 50），避免存下一段 0.5 秒的片子。
页面源码没扒到时，日志会给出 `源码 92KB｜http 37 个｜媒体候选 0｜NEXT,player` 这种诊断行。

### video.example.com 逆向结论（v2.3.7）

站点结构（通过公共 CORS 代理拿到 HTML，本机直连被 Cloudflare/网络策略挡住）：

- 前端是 React Router 7（RSC），页面 HTML 里只有 `sources:[{resolution:720}]` 这类**元数据**，
  **没有播放地址**
- 封面图走 `cdn.example.net/m/<签名>/rs:fit:…/<base64url s3key>.jpg`，解出来是
  `s3://rouv/hls/<videoId>/cover.jpg` —— 说明 HLS 就放在 `hls/<videoId>/` 下
- 播放列表是播放器运行时用 XHR/fetch 取的，URL 常带签名、**不一定有 `.m3u8` 后缀**
  → 按扩展名过滤的嗅探（QQ 浏览器）自然什么都抓不到

v2.3.7 的应对：

1. `WebViewExtractor` 注入 `HOOK_JS`：包装 `window.fetch` 和 `XMLHttpRequest.open`，
   把所有请求记进 `__vsUrls`，并把**响应体以 `#EXTM3U` 开头**的请求存进 `__vsPl`
2. 钩子在 `onPageStarted` 就装（播放器的 XHR 常常比 `onPageFinished` 早），每轮 tick 幂等重装
3. 播放列表命中直接给 100 分，优先于任何按扩展名的猜测
4. `probePlaylist()`：只嗅到分片/裸地址时，拿同目录（和上一级目录）试
   `index.m3u8 / playlist.m3u8 / video.m3u8 / master.m3u8 / manifest.m3u8`，
   谁的响应体以 `#EXTM3U` 开头就用谁，并保留原 query 签名
5. 只拿到单个分片且推不出播放列表 → 直接放弃，不再存一段 0.5 秒的片子

### v2.3.8：video.example.com 专用通道

实测（本机可直连 `cdn.example.net`，video.example.com 主站被墙）：

| 请求 | 结果 | 结论 |
|---|---|---|
| `/hls/<id>/index.m3u8` | **401 not authorized** | 路径存在，缺签名 |
| `/hls/<id>/playlist.m3u8` | 404 | 名字不对 |
| `/hls/<id>/video.m3u8` | 404 | 名字不对 |
| `/hls/<id>/720p/index.m3u8` | 401 | 存在，同样要签名 |
| 带 `Referer: video.example.com` | 还是 401 | 不是防盗链，是签名/Cookie |


1. `videoId()` 从 `/v/<id>` 取 id；`fetchPage()` 用 HTTP 拉页面，解析
   `og:title`、页面 Cookie、以及从封面 URL 反推的 CDN 域名（正则 `https://(v\.[\w\-]+\.\w+)/m/`）
2. `probePlaylist()` 并行直连试 `index.m3u8 / 720p/index.m3u8 / 1080p/index.m3u8`，
   **判据只有一条：响应体以 `#EXTM3U` 开头**。命中就完全不需要 WebView（约 0.5 秒）
3. 没命中才起 WebView 钩子（上限 18s），抓播放器真正请求的带签名地址

`DownloadService` 命中专用流媒体通道时**跳过 yt-dlp**
（它对这类站只会 `Unsupported URL`，白等 3 秒），下完 `.ts` 照旧用 `Mp4Mux.remuxToMp4()` 转 mp4。

### v2.3.9：WebView 必须挂在可见窗口上

v2.3.8 的日志暴露了一个根本问题：`页面加载完了，18s 内没出现 mp4/m3u8 请求`。
HTML 里也确认**没有前置遮罩**（`滿 18`、`成年` 各 0 次），所以不是点不到确认按钮。

真正原因：Service 里 `new WebView()` 没有挂到任何窗口 —— 页面认为自己是 hidden，
`document.visibilityState === "hidden"`、`IntersectionObserver` 不触发、`rAF` 被节流，
播放器自然不会初始化，于是一个媒体请求都不会发出。

修法（`util/WindowSniffer.kt`）：把抓流 WebView `addView` 到当前 Activity
`android.R.id.content` 的**最底层（index 0）**，参数 `MATCH_PARENT`。
上层是不透明的应用界面，用户看不见，但 Android 认为它在正常显示、有真实布局尺寸。
Activity 不可用（后台排队）时自动退回 detached 模式。

另外：
- 前置遮罩脚本重写：从最内层元素往上找，不再限制 14 个字（rou 的提示是一整段话）
- `video.example.com` 失败后不再重复跑通用嗅探（省 70 秒）
- 失败信息补 `video 元素 N 个，页面请求 M 个`，能一眼区分「播放器没建」和「建了没请求」

### v2.4.0：真凶是 WebViewClient 被二次赋值覆盖

日志一直报 `嗅探失败：页面加载完了，18s 内没出现 mp4/m3u8 请求（video 元素0个，页面请求0个）`，
真凶是 `WebViewExtractor` 里的代码顺序：

```kotlin
val created = runCatching { buildWebView(..., ::pick, onError) }  // 里面装了带 shouldInterceptRequest 的 client
...
wv.webViewClient = object : WebViewClient() { onPageStarted / onPageFinished / onReceivedError }  // 整个覆盖掉
```

**给同一个 WebView 赋两次 `webViewClient`，后者静默覆盖前者** —— 通道一（网络请求拦截）
从来没生效过。日志里那句「页面请求 N 个」统计的其实是 JS 钩子数，不是拦截数，文案本身也在误导。

修法：只设一个 client，所有回调（含 `shouldInterceptRequest`）集中在一个对象里；
失败时把真实抓到的请求（媒体类优先，最多 14 条）打进日志，下次截图就能直接定位。

### v2.4.1：6KB 残片被当成成品写进了私密空间

2.4.0 修好后 m3u8 拿到了，但 yt-dlp 只下到一个分片就断；`downloadHls()` 不看退出码直接
`pickNew()`，`validateMedia()` 只查「有没有音视频轨」—— 6KB 的残片就这么入库了。

三道关 + 一个硬规则：

- `downloadHls()` 先看退出码：非 0 且残留 < 300 KB → 直接删，日志写「下载没走完，丢弃残片」
- `validateMedia()`：音视频轨 → 体积 ≥ 300 KB → 时长读得出时 ≥ 4 秒
- `browserize()` 补齐 `Sec-Fetch-Site/Mode/Dest` + `Accept-Language`（CDN 前面是 Cloudflare）

### v2.4.2：页面内取分片（video.example.com 分片鉴权）

v2.4.1 只是止血。已确认的事实：CDN `cdn.example.net` 本机可直连，但 `/hls/<id>/index.m3u8`
和 `/hls/<id>/720p/index.m3u8` 一律 **401 not authorized**，而响应头写着
`access-control-allow-origin: https://video.example.com` —— 它认的是「来自页面的请求」，
外部下载器（yt-dlp / HttpURLConnection）再怎么补 Referer / Cookie 也拿不到分片。

`util/PagePuller.kt` 的做法：起一个 WebView 把页面真跑起来，然后**让页面自己用它的身份
把分片一个个 fetch 回来**，通过 JS 桥（`@JavascriptInterface`）交给本机落盘：

1. 页面里 `fetch(播放列表, {credentials:'include'})` —— Cookie / Origin / Sec-Fetch-* 由浏览器自动带上
2. 解析播放列表：主列表取最高码率的子列表；`#EXT-X-KEY`（AES-128）连密钥一起在页面里取；
   `#EXT-X-MAP` 初始化段先落盘
3. 逐个分片 fetch → base64 → 桥 → 本机按序追加写入 `.ts`
4. AES-128 分片在本机解密（`AES/CBC/PKCS5Padding`；没写 IV 时用媒体序号当 IV）
5. `Mp4Mux.remuxToMp4()` 重封装成 mp4，再走 `validateMedia()` 三道关

只在现有通道（CDN 直连 → WebView 嗅探 → yt-dlp 拼分片）全部失败后才启用，
不影响已经能下的站点。日志会写清「播放列表共 N 个分片，未加密 / 加密方式 AES-128」，
失败时带 HTTP 状态码 —— 下一版就能直接回答「6KB 残片到底是不是加密分片」这个悬案。

Telegram 频道历史仍未集成（yt-dlp 只有 `telegram:embed`），需要另配 `iyear/tdl` 与
Telegram API 凭据，属于独立的一块，不在本次改动范围内。

### v2.4.3：Telegram 公开频道历史

yt-dlp 的 `telegram:embed` 只能下 `t.me/<频道>/<帖子号>` 这一条公开帖（它取 `?embed=1`
页面里的 `<video src>`）。缺的是「把帖子号列出来」这一步 —— 公开频道有服务端渲染的
网页预览 `https://t.me/s/<频道>`，不用登录、不用 API 凭据。

`util/TelegramChannel.kt`：

1. `channelOf()` 认出「频道本身」的链接（`t.me/<频道>`、`t.me/s/<频道>`、`@频道`），
   单条帖子 / 私密邀请 / 功能路径（`joinchat`、`c/`、`+xxx`…）都返回 null，交给原来的路径
2. `collect()` 扒 `t.me/s/<频道>`：HTML 里每条消息带 `data-post="频道/号"`，
   从这条 `data-post` 到下一条之间如果出现 `tgme_widget_message_video` 就算带视频
3. 往前翻页用 `?before=<本页最小的号>`，页间停 1.2s；没有新帖子 / 拉不到 / 到上限就停
4. 带视频的帖子逐条 `queue.add()`，走原有的队列 + yt-dlp 通道

日志会写清每页多少条、其中多少条带视频；列不出东西时明确说
「私密频道、关了网页预览，或者没挂代理」，不会静默失败。

边界：只支持开着网页预览的公开频道，私密频道和群组仍然要 MTProto（tdl + API 凭据）。
**这条同样没有实机验证**（本机连不上 t.me），第一次用请把主页日志截图发回来。

### v2.4.4：挂载 WebView 改不可见 + 失败清理 + 滑动窗口播放列表

2.4.2 的「页面内取分片」在真机上暴露两个问题：抓下来只有 134 KB；抓流用的 WebView
会透过界面露出来（穿模）。本轮只修这两件事，其余通道一律没动。

**1. 挂载的 WebView 不可见**
`WindowSniffer.mount()` 给塞进 Activity 的 WebView 设 `alpha = 0f`、
`isFocusable = false`、`isClickable = false`。`alpha` 不参与 visibility 判定 ——
`document.visibilityState` / `IntersectionObserver` 照常认为页面可见，播放器照常初始化。
仍然保持 `index 0` + `MATCH_PARENT`，**没有**改成 `GONE` / `INVISIBLE`（那会回到 v2.4.0
「页面加载完了却零媒体请求」的老问题）。

**2. 失败必须清理**
`PagePuller` 的失败分支（`Bridge.fail()`、超时、卡住、页面没加载完、空文件、
WebView 起不来、协程取消）现在都会关流并删掉写了一半的临时 `.ts`，
不再把残片留在私密目录里；删除时会记一行「已删除未完成的临时文件（N KB）」。

**3. 诊断补全（回答「为什么只有 134 KB」）**
`Bridge.start()` 现在会把页面解析到的元信息打进日志：播放列表地址（截 130 字符）、
播放列表前 300 字符、`#EXT-X-ENDLIST` / `PLAYLIST-TYPE` / `MEDIA-SEQUENCE` /
`TARGETDURATION`、分片个数与 `#EXTINF` 合计时长、主列表选中的 variant 与 `BANDWIDTH`；
每个分片前 3 个各记一行「状态码 + 字节数」，结束时记总字节 / 总分片数 / 单分片最小-最大字节。
分片数少于 8 或总时长不足 10 秒时明确告警「可能是预览或滑动窗口」，不再静默当完整视频。

**4. 滑动窗口播放列表**
播放列表没有 `#EXT-X-ENDLIST` 时，页面 JS 每 4 秒重取一次，按分片序号去重、
只补新出现的分片并按序追加，直到出现 ENDLIST、连续 6 轮没有新分片、或累计 25 分钟。
`Bridge.seg()` 增加了序号连续性校验：`seq` 不等于上一段 + 1（初始化段除外）就
`fail("分片序号不连续：期望 a 实际 b")`，不会静默拼出一个漏段的视频。

### v2.4.5：四层自动验证跑通，顺手揪出两个真 bug

这一版没有加新功能，做的是「以后不用拿手机试」：把单元测试、浏览器级端到端、无头模拟器
真机级、发布包核验四层补齐，并且真的在本机全绿跑完。

**L3 在真 WebView 里抓出来的两个 bug**（都属于「平时看不出来，一播就废」）

1. **没有 `#EXT-X-MAP` 的播放列表，`.ts` 开头会多 3 个垃圾字节。**
   JS 传的是 `"init": null`，Kotlin 这边 `optString("init")` 把 JSON 的 null 读成了
   字符串 `"null"`，`Base64.decode("null")` 正好解出 `9e e9 65` 三个字节，直接写在
   文件最前面。整条流因此错位，`MediaExtractor` 认不出画面轨，`validateMedia` 判死。
   现在只认真正的字符串（`o.opt("init") is String`）。fMP4（有 `EXT-X-MAP`）本来就没问题，
   出问题的全是普通 TS 分片 —— 也就是绝大多数站点。
2. **播放列表没写 IV 时直接崩。**
   同上，`"iv": null` 被读成 `"null"`，丢进 `hexToIv()` 就是 `NumberFormatException`，
   整条通道失败。HLS 规范里「不写 IV 就用分片序号当 IV」是常态写法，这一条等于把
   一大类源全挡在门外。现在 `iv` 不是字符串就按空处理，走序号推 IV 的老路。

**四个测试（`app/src/androidTest/.../VidSaveE2ETest.kt`）**

| 测试 | 守什么 |
|---|---|
| `windowSniffer_invisibleAndVisibleToDom` | 挂上去的 WebView 页面仍是 `visible`、`alpha=0`、`VISIBLE`、index 0、不吃焦点不吃触摸；满屏纯红的探测页一个像素都不许透出来（截图算红色占比） |
| `pagePuller_realWebView_remuxesAndPassesValidate` | 端内自建 HTTP 服务，真 WebView 跑「页面 → 页面内 fetch → JS 桥 → AES-128 解密 → 落盘 → 重封装 → 三道校验」，滑动窗口两轮取满 3 片 |
| `pagePuller_noIv_usesSequenceIv` | 只写 `METHOD=AES-128` 不写 IV 的播放列表，按序号推 IV 解得开，且和母片逐字节一致 |
| `pagePuller_failure_cleansPartialTs` | 第 2 片 404 时必须返回 null、删掉写了一半的 `.ts`，私密目录不留残片 |
| `vaultStore_realMediaHeaderRoundtrip` | 真 mp4 头能过 `playablePath`，注册/列表/删除整条闭环 |

**本轮实测结果**（本机，2026-12-10）

- L1 `testDebugUnitTest`：**72 / 72 通过**（7 个测试类，含 MockWebServer 与 Robolectric）
- L2 `tools/test_js_e2e.py`：**37 / 37 通过**（真 Chromium，JS 直接从 Kotlin 源码抽）
- L3 `connectedDebugAndroidTest`：**5 / 5 通过**（android-34 google_apis x86_64 无头模拟器）
- L4 `tools/verify_release.py`：versionCode 42 / 2.4.5、`lib/` 只有 arm64-v8a + armeabi-v7a、
  dex 里四个关键字符串都在、SHA-256 已核

**仍然没验证的**：video.example.com / t.me / x.com 的实网请求。那需要代理和真实登录态，
机器上过不去，只能等真机日志。

