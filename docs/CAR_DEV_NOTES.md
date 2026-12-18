# 车机适配版开发注意事项与踩坑手册

> 本文记录 `fn-music-tv-car` 车机适配版在真实车机（ADAYO Salvator-X）与平板模拟环境上踩过的坑、关键约束和复用经验。
> 面向后续维护者：动手改布局、登录、连接或发布前，先读对应章节，能避开大量重复排查。
> 版本沿革见 `CHANGELOG.md`，最新稳定版为 **1.1.30（versionCode 55）**。

---

## 目录

1. [环境与工具链](#1-环境与工具链)
2. [真车机与平板模拟](#2-真车机与平板模拟)
3. [屏幕适配核心（scale / 切屏）](#3-屏幕适配核心scale--切屏)
4. [布局与交互约定](#4-布局与交互约定)
5. [登录、FNID 与网络连接](#5-登录fnid-与网络连接)
6. [播放体验](#6-播放体验)
7. [车机原生媒体体系](#7-车机原生媒体体系)
8. [ADB 实用技巧](#8-adb-实用技巧)
9. [发布流程](#9-发布流程)
10. [快速排错表](#10-快速排错表)

---

## 1. 环境与工具链

### 1.1 工具复用原则（强制）

机器上已安装的 SDK / JDK / ADB / Gradle / 依赖缓存**一律优先复用**，只有确实不可用或版本不兼容才下载新的。

| 用途 | 路径 |
| --- | --- |
| ADB / JDK / SDK | `D:/AI-DEV-TOOLS/Android-devlops-tools-chains/` |
| Gradle 发行版 + 缓存 | `D:/AI-code/fnmusic-build-home/` |
| Gradle 可执行文件 | `D:/AI-code/fnmusic-build-home/wrapper/dists/gradle-8.14-all/8mguqc37c200i71ledpgw8n5m/gradle-8.14/bin/gradle` |

不要因为默认 `~/.gradle` 没缓存就去联网重新拉依赖。若某个 Gradle home 的 `init.gradle` 与当前构建冲突，新建无 init 脚本的 home，并用 junction/symlink 复用已有 `caches`、`wrapper`、`native` 目录，别重新拉依赖。

### 1.2 编译铁律（必须遵守，否则打出的包 FNID 登不上）

构建**必须**先 `source build_env.sh` 注入签名凭据，并加 `--rerun-tasks`：

```bash
source C:/Users/Admin/WorkBuddy/2026-12-17-14-26-29/build_env.sh
"D:/AI-code/fnmusic-build-home/wrapper/dists/gradle-8.14-all/8mguqc37c200i71ledpgw8n5m/gradle-8.14/bin/gradle" \
  -p C:/Users/Admin/WorkBuddy/2026-12-17-14-26-29/fn-music-tv-src \
  :app:assembleSideloadDebug --offline --console=plain --rerun-tasks
```

- 漏掉凭据 → `ConnectionResolver.lookup` 抛 `AppException null`，登录报「FNID 无可用连接」。
- 产物：`app/build/outputs/apk/sideload/debug/fn-music-tv-<版本>-sideload-debug.apk`（约 21 MB）。
- playback 模块测试任务名是 `:core:playback:testDebugUnitTest`（playback 没有 sideload flavor）；Robolectric 首次编译很慢。

### 1.3 公开仓库安全红线

本仓库是公开仓库，**禁止在源码或文档中写入真实账号、密码、FNID、PAT 等凭据**。凭据一律由用户输入或从登录历史恢复。提交前确认无敏感串。

---

## 2. 真车机与平板模拟

### 2.1 真车机环境

- 车机：ADAYO Salvator-X（瑞萨 R8A7795），**Android 9 / API 28（Automotive）**，物理屏 **1920×720 @ 160dpi（density 1.0）**。
- ADB：`10.126.126.2:5555`，只在车机在线（点火、同一网络）时可达，平时 ping 不通。
- 以太网 `eth0.13`：静态/ DHCP `172.16.13.99/24`，网关 `172.16.13.97`；DHCP 下发 DNS 常为 `114.114.114.114` / `8.8.8.8`（**这两个在车机上不可达，见 §5.2**）。
- `adb root` 可用（车机允许），需要改系统级设置时可先 root。
- 车机桌面是长城灵控桌面 `com.gwm.dynamiclauncher`，**会拦截 ADB 启动**：`am start` / `monkey` 启动本 App 会被重定向回桌面，**必须让用户在桌面手动点图标打开**。

### 2.2 平板模拟车机（小米平板 6 Pro / LineageOS）

ADB：无线调试 `adb-c6ca45a5-V4knOE._adb-tls-connect._tcp` 或短号 `c6ca45a5`。原始规格 1800×2880 / 340dpi / 竖屏。

模拟成 1920×720 / density1.0 的**正确顺序**（反了会被按竖屏自然方向解释成 720×1920）：

```bash
ADB="D:/AI-DEV-TOOLS/Android-devlops-tools-chains/sdk/platform-tools/adb.exe"
DEV="c6ca45a5"
$ADB -s $DEV shell wm size reset
$ADB -s $DEV shell wm density reset
$ADB -s $DEV shell settings put system accelerometer_rotation 0
$ADB -s $DEV shell settings put system user_rotation 1     # 先转横屏，截图应为 2880x1800
$ADB -s $DEV shell wm size 1920x720
$ADB -s $DEV shell wm density 160                          # density 1.0 → 截图 1920x720
```

**关键坑**：`wm size 1920x720` 会把 `user_rotation` 重置为 0，但 override size 本身宽>高，截图正好就是横屏 1920×720——**此时绝不能再设 `user_rotation=1`**，否则会变成竖屏 720×1920。

恢复原样：`wm size reset` + `wm density reset` + `settings put system user_rotation 0`（回到 1800×2880 / 340dpi / 竖屏）。

density1.0 下顶部三屏 tab 旧坐标（导航条已移至底部，此坐标仅作历史参考）：正在播放 x≈856、全部歌曲 x≈960、我的 x≈1064，y≈30。

---

## 3. 屏幕适配核心（scale / 切屏）

### 3.1 用 getRealMetrics，绝不用 getMetrics 算 scale

- 车机物理屏是 1920×720（正是设计基准），但 `getMetrics()` 因系统装饰区（状态栏）只报 **1920×608**。
- 用 608 算 `heightScale=608/720=0.844` → 全局 Compose `density/fontScale` 缩到 0.844 → 字体变小；进度条绝对定位 `y=626dp` 只落到 ~528px，而底部按钮走流式布局在 ~650px，**错位 100+px**。
- 修复：`MainActivity.recomputeCarLayout()` 用 `windowManager.defaultDisplay.getRealMetrics(metrics)`（API 17+，始终返回物理 1920×720）作 scale 基准。诊断日志 `FNDEBUG carLayout` 同时打印 `real` / `avail` 两个尺寸。

> 历史教训：曾误判「getMetrics 返回完整 1920×720、carScale=1.0」，被真机实测推翻。不要往 0.844 方向「修」。

### 3.2 Android 9 不能用 currentWindowMetrics

`windowManager.currentWindowMetrics` 是 **API 30+** 接口，车机是 API 28，直接调用启动即 `NoSuchMethodError` 崩溃（1.1.24）。必须加版本判断：

```kotlin
val winBoundsText = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
    val b = windowManager.currentWindowMetrics.bounds
    "${b.width()}x${b.height()}"
} else "n/a(api${Build.VERSION.SDK_INT})"
```

拿物理尺寸统一用 `getRealMetrics()`。

### 3.3 切屏后布局下移 —— configChanges + 可观察 state

- 根因：`AndroidManifest.xml` 的 Activity 声明了 `configChanges="...|screenSize|orientation|uiMode|..."`，切屏时 Activity **不重建**，只回调 `onConfigurationChanged`。旧的 `carScale` / `isCarDetected` 是 `onCreate` 里算一次的一次性 `val`，切屏后屏幕尺寸变了但 scale 停在旧值 → 布局按错误比例放大、底部溢出，重启才恢复。
- 修复（1.1.30）：把 scale 与是否车机改成可观察 state（`mutableFloatStateOf` / `mutableStateOf`），计算逻辑抽成 `recomputeCarLayout()`；`onCreate` 调一次，新增 `onConfigurationChanged` 里再调一次 → Compose 读 state 自动重组。以后切屏无需重启。

### 3.4 多分辨率自适应规则

`scale = clamp(min(屏宽/1920, 屏高/720), 0.6, 2.0)`，长边/短边取 max/min 后再算，与横竖方向无关。所有 dp 尺寸按 scale 等比缩放，相对位置不变：

| 分辨率（density 1.0 横屏） | scale | 说明 |
| --- | --- | --- |
| 1920×720 | 1.0 | 车机基准 |
| 2560×720 | 1.0 | 受高度限制 |
| 1600×600 | 0.83 | 等比缩小 |
| 1280×720 | 0.67 | 等比缩小 |
| 3840×2160 | 2.0 | 触上限 |

进入车机布局的门槛：`density<=1.15` 且短边≥1600 且宽高比≥1.8，或设置里手动开「车机模式」开关。竖屏 / 高密度普通平板走 `LegacyAuthenticatedApp` 响应式 UI，不吃这套缩放。

---

## 4. 布局与交互约定

### 4.1 左侧原生工具栏安全留白（80dp）

依据车机 HMI 规格（`GwmVehicleApiKit/docs/HMI-DESIGN-SPEC.md`）：左侧 64dp 系统工具栏避让 + 16dp 边距 = 内容起点 **80dp**，避免被车机原生侧边栏（音乐/导航/车辆/主页）遮挡。

实现：`ui/CarGestures.kt` 的 `val CarSafeStart = 80.dp`。以下页面加 `padding(start = CarSafeStart)`：

- `AllSongsScreen`（CarThreeScreen.kt，仅车机）
- `BrowseMy`（AuthenticatedApp.kt，车机时；非车机 64dp）
- `SettingsScreen`（车机时；非车机 40dp）

**「正在播放」页不动**：封面列本就 `offset(x=96.dp)` + 外层 `start=34.dp`，已避开侧边栏。

### 4.2 顶部状态栏留白

车机顶部状态栏实测 **80px**（`dumpsys window` 的 `mContentFrame=Rect(0,0-1920,80)`，density1.0=80dp）。`CarGestures.kt` 定义 `CarSafeTop = 88.dp`（80dp 状态栏 + 8dp 间距）。注：导航条改到屏幕底部后此常量当前不再被 `ThreePageChrome` 使用，但保留备用。

### 4.3 三页导航改为底部指示器（1.1.27）

顶部悬浮的「正在播放 / 全部歌曲 / 我的」切换栏会挡歌词和搜索框，已改为**屏幕最底部的紧凑指示器**：

- `ThreePageChrome`：`Box contentAlignment` 从 TopCenter → BottomCenter，`padding(bottom=4.dp)`，高度 40→32dp，标签 104×34→96×26，字号 14→13sp；`ChromeArrow` 加 `compact` 参数（26dp / 20sp）。
- 当前页高亮，点击 / 箭头切换，各页面内容布局不动。

### 4.4 网络切换按钮（1.1.27 / 1.1.28）

- `ConnectionModeChip` 从播放页右上角（`TopEnd`，被状态栏遮挡）移到**底部控制按钮行末尾**（「播放队列」按钮后）。
- 菜单用 `androidx.compose.ui.window.Popup` 独立浮层、锚定 chip 向上弹出（`menuAbove=true`）。**不要**用普通 `Column` 在固定高度 `height(76.dp)` 的控制行里展开——会撑高整行 → Row 重新居中 → 按钮跳位、菜单被挤歪。

### 4.5 播放页定位基准（1920×720）

勿用设备旧包反推，以实测为准：

- 封面列 `offset(x=96.dp)`。
- 进度条绝对定位 `offset(x=129.dp, y=626.dp).width(artworkSize)`，中心 y=648 与控制按钮同轴，宽度=封面容器。
- 控制按钮行 `offset(x=artworkSize/2+26.dp)` 水平居中于右侧歌词容器（中心 x≈1176），纵向不动。
- 若 scale=1.0 后进度条仍与按钮重叠，再考虑改相对布局——用户多次手调过该位置，慎改。

### 4.6 配色复用

播放页随封面主色变化，复用 `PlayerScreen.kt` 的 `artworkAmbienceColor`（Palette 提取）+ `PlayerBackdrop`（650ms 渐变），**不要自造取色逻辑**。

### 4.7 漫游按钮

`NowPlayingScreen.startRandom(scopeFavorites: Boolean)` 用参数传范围（避免 StateFlow 滞后）。按钮每点一次切模式并立即随机播放；按钮为纯文字 glyph `收藏漫游` / `随机漫游`（无图标、无后置文字），通过 `BigControl.glyphFontSize=16.sp` 放 4 个中文字。模式持久化在 `car_three_screen_preferences.xml` 的 `random_scope_favorites`。

---

## 5. 登录、FNID 与网络连接

### 5.1 凭据来源

登录凭据原写死在 `FnMusicApp.kt`，1.1.22 因公开仓库已移除，改为用户输入 / 从登录历史恢复。`server` 初值取 `initialServer.address`（`EditableServerInput`，不是 String），`https` 取 `initialServer.useHttps`。

### 5.2 「FNID 无可用连接」的真正根因 = 车机 DNS（非 App bug）

典型误判：以为是凭据错、App bug。实际排查链：

- 车机 `ping 114.114.114.114` 100% 丢包、`ping 8.8.8.8` 不通、`ping 223.5.5.5` 通、`ping www.baidu.com` 通（有缓存/其他 DNS），但 `ping myxw94.fnos.net` unknown host。
- 本机用阿里 DNS 解析 `myxw94.fnos.net` 正常 → 域名没问题，是车机 DHCP 下发的 DNS 不可达导致 FNID 中继域名解析失败。

修复手法（无需改 App）：

```bash
adb connect 10.126.126.2:5555
adb root                          # 车机允许 root
adb shell ndc resolver setnetdns 100 "" 223.5.5.5 223.6.6.6   # netId=100 是 eth0.13 的 Ethernet 网络
adb shell ping -c 2 myxw94.fnos.net   # 应立即通
adb unroot
```

注意：这是**运行时修改，重启会丢**（DNS 由 DHCP 下发）。若重启后 DHCP 下发的 DNS 仍不可达会复现；可考虑做开机自动改 DNS（需 root 持久化）。此外 `setprop net.dns1`、非 root 的 `ndc` 都改不动 Android 的 DNS（由 netd 管理）。

### 5.3 切网自动重连（1.1.15~1.1.19）

- 场景：局域网 FNID 登录听歌 → 切数据 IP 连不上 → 以前要重新登录才走中继。优先级 LAN → P2P → 中继。
- 根因：登录时选中内网 IP，`profile.server` 固化该 IP，切网不重探测。
- `StoredLoginProfile` 加 `resource` 字段存 FNID 原文；`ConnectionResolver.reResolveFnId(fnId)` / `reResolveFnIdAs(mode)` 重探测；`SessionRepository.reconnect()` 用 resource 重解析，端点/relay 变了则 `api.updateConnection` + `ConnectionRuntime.publish` + `_connectionEpoch++`，带 `reconnectMutex` 与 20s 限流。直连地址不动。
- `ConnectionRuntime`（core:model 进程内单例）作当前地址真相源；主进程与 PlaybackService 同进程。
- 恢复播放：车机 `AuthenticatedApp.kt` 的 `LaunchedEffect(playback.error)` 里 `error!=null && hasMedia` 就 `reconnectForNetwork()`；epoch 变化时 `retryCurrentAfterNetworkChange()` 用新地址重建队列。

### 5.4 rewriteMediaUri 编码坑（1.1.15 致命回归）

`PlaybackService` 的 `ResolvingDataSource` 在每个媒体请求前把固化旧 host 换成 `ConnectionRuntime.activeApiBase` 的 origin。**必须用 `encodedPath()/encodedQuery()/encodedFragment()`**：

- 用 `Uri.Builder.path()/query()` 会把 query 里的 `=` 二次编码成 `%3D`（`guid=xxx` → `guid%3Dxxx`），服务器解析不到 guid 返回 401 JSON，ExoPlayer 报 `UnrecognizedInputFormatException`（装上就不播）。
- 鉴权头：`ConnectionRuntime.mediaHeaders()` 合并进每个媒体请求（factory 默认头在切网重建数据源时可能丢）。
- 诊断手法：logcat 打印 rewrite 前后 URI，一眼看出 `%3D`。

### 5.5 连接模式显示与手动锁定

- `core/model/ConnectionMode.kt` 定义 LAN / P2P / RELAY + `detectConnectionMode(apiBase, relayMode)`（私网 IP 判断 LAN，IPv6 fc/fd/fe80/::1 也算私网）。
- `SessionRepository.connectionMode: StateFlow` + `switchConnectionMode(mode)`（用 `reResolveFnIdAs` 只探测指定模式）。
- `preferredMode` 记录手动选择（ordinal+1，0=自动）；`reconnect()` 若 `preferredMode>0` 用 `reResolveFnIdAs` 保持该模式，避免手动切中继后被自动重连覆盖回 P2P。

### 5.6 登录密码体验（1.1.29）

- 同账号：密码框灰色圆点 placeholder 提示「已记住」，直接点登录走 `onHistoryLogin` 复用凭据，不用每次重输。
- 切换账号：点历史账号登录时 `hasSavedPassword=false`，不回显旧账号密码。
- 手动输入：提交时**不再立即清空**密码，只有登录成功（`runCatching{...}.isSuccess`）才清空 password / passwordEdited / accessCode；失败保留方便重试。

---

## 6. 播放体验

- **暂停态切歌立即播放**：`PlaybackController.next()/previous()` 增加 `player.play()`。
- **打开 App 自动播放**：偏好 `auto_play_on_start`（默认 false）；`restoreQueue()` 用 `if (autoPlayOnRestore) player.play() else player.pause()`；`AuthenticatedAppCoordinator` 收集偏好同步到 controller。
- **隐藏车机「歌词加载中」**：`PlayerScreen.TvLyrics` 在 `carMode=true` 时隐藏 loading / failed / 空歌词文本，避免切歌闪现。
- **平滑进度**：`playbackController.state` 是低频快照（几秒跳一次），实时进度在 `.progress`(StateFlow)；平滑靠 `PlayerScreen` 的 `interpolatedLyricPosition` + `withFrameNanos` 逐帧插值。
- **歌词解析**：`AuthenticatedApp.kt` 的 `rememberLyricsSnapshot` / `parseLyricsSnapshot`（LRC）。
- **音频预缓存**（1.1.20）：`SimpleCache` + `CacheDataSource` + `CacheWriter`，key = `encodedPath + encodedQuery`。Media3 的 `LeastRecentlyUsedCacheEvictor` 容量创建后不可变，需自定义可调整上限的 CacheEvictor；淘汰时**不要 iterator 遍历 TreeSet 再 `removeSpan()`**（会 `ConcurrentModificationException` 冷启动崩溃），用 `while (set.isNotEmpty()) cache.removeSpan(set.first())`。偏好 `futureCacheSongs` 默认 10，可选 0/5/10/20/50。

### 6.1 模块依赖边界

app 模块**没有 media3 直接依赖**（core:playback 用 `implementation`），`CarThreeScreen` 不能 import `androidx.media3.common.Player / PlaybackException`。状态判断用 `playback.error / displayName` + `durationMs` 推断。

---

## 7. 车机原生媒体体系

用户最初诉求：把「我们自己的 fn-music-tv」接进车机媒体卡片（**不是**车上现成的 `com.trim.music`）。

- 「管理媒体播放的卡片」属于长城灵控桌面 `com.gwm.dynamiclauncher` 的媒体卡片，由 ADAYO 音源管理服务 `com.adayo.service.sourcemngservice.SourceMngService`（action 同名，exported/persistent 系统服务）驱动；不是独立 App。
- 接口 `com.adayo.proxy.infrastructure.sourcemng.IAdayoSourceService`，服务名 `adayo.sourceswitch.v2.0`；内部走 MediaSession2 + ADAYO 音频焦点（`requestAdayoAudioFocus` 等）。音源枚举 `com.adayo.commontools.SourceConstantsDef$MEDIA_SOURCE_ID`（`ADAYO_SOURCE_NETMUSIC` / `NET_MUSIC` / `THIRD` 等）。
- **关键结论（真机日志证实）**：音源管理服务已自动把 `com.fnmusic.tv.debug` 识别为音源（`SrcAppMng getM_curSrcIDList() target.mId = com.fnmusic.tv.debug`）。即「注册成 ADAYO 音源」路径已自动生效，**无需系统签名 SDK**；标准 MediaSession 路线可行。
- 车机 APK 拉取：`apks/` 下有 `SourceMngService.apk` / `DLNA.apk` 完整包；`MultiMedia.apk.part` / `KRadioApp.apk.part` 残缺。车机 ADB pull 大文件常 0 字节，用 `pull_apk.py` base64 分块拉取。

---

## 8. ADB 实用技巧

- **掉线重连**：车机 WiFi ADB 频繁 offline（10060，熄火/离开 WiFi 更易发生）。操作合并到一条命令：先循环 `connect` + `get-state` 确认，再执行；传 21MB APK 常需重试 2~3 次。
- **截图截断**：`exec-out screencap -p` / gzip 在车机上常传输截断。可靠方式：设备内存图 + base64 再本地解码：
  ```bash
  adb -s $DEV shell "screencap -p /sdcard/c.png && base64 /sdcard/c.png" > cap.b64
  ```
  本地 `base64.b64decode`（先 `b''.join(data.split())` 去空白）再转 RGB。
- **路径转义**：Git Bash 下 ADB 路径会被转义，命令前加 `export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*'`。
- **输密码**：`input text` 输纯数字会串位（尾部多字符），输完必须 `uiautomator dump` 核对；软键盘弹起会让控件上移，点击坐标要现取。
- **启动拦截**：车机 `am start` / `monkey` 会被灵控桌面拦截回桌面，需用户手动点图标。平板若启动后卡在 NotificationShade，先确认屏幕未锁（power 键），必要时 `wm` 恢复原规格重置窗口态。

---

## 9. 发布流程

- 仓库：`https://github.com/xinruoyusixian/fn-music-tv-car`（公开，`QiaoKes/fn-music-tv` fork 改编）。README 顶部写明原作者 QiaoKes 与「基于该项目适配车机」，车机截图在 `docs/images/car/`。
- GitHub 连接器 MCP 只有读权限（写 403）；推送用本地 git + Windows 凭据管理器 PAT（用户 `x-access-token`），或 PAT 走 HTTPS。本地仓库曾是 shallow clone，直接 push 会报 `index-pack failed`，先 `git fetch --unshallow https://github.com/QiaoKes/fn-music-tv.git` 补全历史。
- Release 用 PAT 调 GitHub API：`POST /repos/{owner}/{repo}/releases` 建 release，再 `POST https://uploads.github.com/repos/{owner}/{repo}/releases/{id}/assets?name=<apk>` 传 APK（`Content-Type: application/vnd.android.package-archive`）。
- 当前 Release：`v1.1.22`、`v1.1.30`（均附对应 APK）。

---

## 10. 快速排错表

| 症状 | 最可能原因 | 处理 |
| --- | --- | --- |
| 启动即闪退 `NoSuchMethodError getCurrentWindowMetrics` | API28 调了 API30 接口 | 加 `Build.VERSION >= R` 判断，拿尺寸用 `getRealMetrics` |
| 字体偏小、进度条与按钮错位 | 用 `getMetrics`（1920×608）算 scale=0.844 | 改用 `getRealMetrics`（1920×720） |
| 切屏后内容下移、底部被切 | configChanges 不重建，scale 停在旧值 | `onConfigurationChanged` 重算 scale（1.1.30 已修） |
| 顶部导航/网络按钮点不到 | 被状态栏（80px）遮挡 | 导航移至底部指示器；网络按钮移入控制行 |
| 网络菜单点开按钮跳位 | 菜单 Column 撑高固定高度控制行 | 用 `Popup` 浮层向上弹 |
| 登录报「FNID 无可用连接」且域名解析失败 | 车机 DNS 不可达 | `adb root` + `ndc resolver setnetdns 100 "" 223.5.5.5 223.6.6.6` |
| 装上就不播、`UnrecognizedInputFormatException` / 401 | `rewriteMediaUri` 把 `=` 编成 `%3D` | 用 `encodedPath/encodedQuery/encodedFragment` |
| 切网后断播 | 登录时固化内网 IP，切网不重探测 | `reconnect()` 用 `resource` 重解析 + epoch 重建队列 |
| 预缓存冷启动崩溃 `ConcurrentModificationException` | 淘汰器 iterator 遍历 TreeSet 时 removeSpan | `while(set.isNotEmpty()) cache.removeSpan(set.first())` |
| 打的包 FNID 登不上 | 编译时没 source `build_env.sh` 缺签名凭据 | 按 §1.2 铁律重编译 + `--rerun-tasks` |
| ADB 启动 App 被弹回桌面 | 灵控桌面拦截 | 让用户在桌面手动点图标 |
| 截图全黑 / 传输截断 | 屏幕锁了 / screencap 流截断 | 确认唤醒解锁；用 base64 抓图 |

---

> 维护提示：修改涉及以上任一点时，同步更新本文与 `CHANGELOG.md`。真机验证以车机（1920×720@160dpi，Android 9）为准，平板模拟仅作辅助。
