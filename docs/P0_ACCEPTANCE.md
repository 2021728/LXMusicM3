# P0 验收报告（2026-12-20）

## 范围
P0：KMP 工程骨架 + 领域模型 + LxHost 沙箱 / 洛雪兼容层 / `__lxRequest` 桥接 / 按 sourceKey 令牌桶限流 + 最小音源 UI + 双端实机运行。

## 交付内容
- 工程：`composeApp`（Kotlin Multiplatform，Android + Desktop），包名 `app.lxmusic.m3`，minSdk 29，Material 3 + Compose Multiplatform 1.13。
- `domain/Models.kt`：`LxQuality / SourceLimitConfig / LxScriptMetadata / LxSourceDeclaration / LxInitedPayload / LxSource / Song`。
- `data/script/`：
  - `LxBootstrapJs.kt`：注入 QuickJS 的洛雪兼容层（`lx.on/send/request/utils/EVENT_NAMES/env/version/currentScriptInfo.rawScript`、console、setTimeout/setInterval、Buffer、atob/btoa、TextEncoder/Decoder、URLSearchParams）。
  - `QuickJsScriptRuntime.kt`：真实脚本执行、`inited` 解析、`musicUrl` 调用（透传完整 `musicInfo`）、`__lxRequest` 桥接、请求取消、定时器、统一 UA 覆盖、60s 取址超时、日志脱敏。
  - `RateLimiter.kt`：命名令牌桶（默认 120 次/分钟，burst 30，可注入时钟，配置修改即时重建，`RATE_LIMITED` 回传脚本）。
  - `LocalScriptStore.kt` / `ScriptManager.kt`：应用私有目录脚本持久化；启动 `restore()` **真实执行**每个脚本；导入、重载、删除、测试取址；单脚本失败隔离。
  - `LogRedactor.kt`：日志中屏蔽 `MUSIC_U`、`__csrf_token`、`Cookie` / `Set-Cookie` 及值。
- 桌面 UI + Android UI：四页导航（下载/音源/网易云/设置，后三页除音源外为占位说明）；音源页支持粘贴导入、文件导入（桌面 FileDialog / Android SAF OpenDocument）、脚本卡片（状态、元数据、声明源与档位、被忽略的未知档位）、测试取址对话框（musicInfo JSON、档位选择、结果自动滚动显示）。
- 桌面 `--selftest`：验证内嵌 JRE + QuickJS 原生库加载。
- 测试：`composeApp/src/desktopTest` 共 13 个测试。

## 验证证据
### 1. 单元/集成测试
命令：`gradle :composeApp:desktopTest --offline`
结果：**13 tests completed, 0 failed**（含 1 个默认跳过的联网测试）

| 测试 | 结果 |
|---|---|
| loadsScriptParsesInitedAndResolvesMusicUrl | 通过 |
| sandboxDoesNotExposeHostBindingsOrNodeGlobals | 通过（脚本视角无 `__lxHost*`、`require`、`process`） |
| rateLimitRejectsEleventhRequestAndUpdateTakesEffectImmediately | 通过（10 次后第 11 次 RATE_LIMITED；改配置 20 后立即放行 20 次） |
| timersAndBufferAndCryptoUtilitiesWork | 通过（setTimeout/setInterval、Buffer、md5、base64） |
| missingInitedTimesOutAndEmptySourcesFails | 通过 |
| importRestoreActuallyExecutesScriptsAndResolveWorks | 通过（重启用新 manager `restore()` 真实执行脚本；日志脱敏断言） |
| badScriptsAreMarkedErrorWithoutKillingManager | 通过 |
| tokenBucketRefillsWithClockAndConfigUpdateIsImmediate | 通过 |
| logRedactorMasksSensitiveTokensAndCookieHeaders | 通过 |
| hostCryptoAesAndRsaWorkThroughJsUtils | 通过 |
| okHttpBridgeSendsUnifiedUaWithoutCookieAndReturnsParsedBody | 通过（本地 HTTP server：UA 被统一覆盖、无宿主注入 Cookie、响应头/JSON body 正常） |
| threeCommunityScriptsLoadAndDeclareSources | 通过（用户提供的 3 个真实脚本均 READY） |
| liveResolveFromRealScripts（`-Dlx.live=true` 已单独运行） | 通过（3 个脚本均取得真实 musicUrl） |

### 2. 真实脚本加载与联网取址（`-Dlx.live=true`）
测试歌曲：`Whisper a Secret to Me`（ID 3468201620，来自测试歌单 2081075687）。
- `default.js`（杰翔聚合音源 v2.4.4）：加载 READY，声明 tx/wy/kw/kg/mg；wy 320k 取址成功（`m701.music.126.net`，约 558ms，日志显示“网易云官方 成功”）。
- `stellarwave-v4.0.1.js`（星澜聚合音源）：加载 READY，声明 tx/wy/kw/kg/mg/qs；wy 320k 取址成功（约 207ms）。
- `gd-music-source.js`（GD音乐台音源）：加载 READY，声明 wy/tx/kw/kg/mg；wy 320k 取址成功（约 1884ms），wy flac24bit 亦成功。
- 三个脚本的未知档位（hires/atmos/master/192k/spatial 等）被记录但不进入回退链，UI 标注“已忽略”。
- 说明：按 D2 未向脚本注入网易云登录 Cookie；脚本如需上游 Cookie，由用户在脚本自身配置中填写。

### 3. Windows 桌面实机
- `:composeApp:run --args="--selftest"`：`java=21`、`quickjs=version=2026-06-04 eval=quickjs-ok`、`selftest=ok`。
- 通过本地点击自动化真实操作界面：启动 → 粘贴 GD 脚本 → 导入并加载 → 显示“已就绪 1/1”与 5 个源 → 测试取址 wy/320k 成功 → 关闭 → 重启后自动恢复 READY 1/1。
- 截图：
  - `artifacts/p0-desktop-sources.png`（初始空态）
  - `artifacts/p0-desktop-paste-dialog.png`（粘贴对话框）
  - `artifacts/p0-desktop-loaded-gd.png`（导入后 READY）
  - `artifacts/p0-desktop-resolve-result.png`（取址成功）
  - `artifacts/p0-desktop-restored.png`（重启自动恢复）
- 数据目录：`%APPDATA%/LXMusicM3/sources/`。

### 4. Android 真机
- 设备：`PCT-AL10`，Android 10（API 29），序列号 `46HDU19118016107`。
- 构建：`gradle :composeApp:assembleDebug --offline` 成功；APK 39,299,711 字节，`applicationId=app.lxmusic.m3`，`versionName=0.1.0`，debug 已安装并运行。
- 实机验证：
  - 修复了 Manifest 中 `android:name=".MainActivity"` 与 namespace 不一致导致 Activity 不存在的问题，改为 `app.lxmusic.MainActivity`。
  - 首屏与 Material 3 底部导航正常渲染（`artifacts/p0-android-empty.png`）。
  - 将 GD 脚本写入应用私有目录并重启：`restore()` 在 Android QuickJS 上真实执行成功，界面显示“已就绪 1/1”和 5 个源（`artifacts/p0-android-loaded-gd.png`）。
  - 通过 `adb input tap` 真实操作：点击“测试取址”→ 点击“开始取址”→ QuickJS 经宿主 OkHttp 取址成功，日志 `LxMusicM3: [ui] test resolve wy/320k ok=true`，结果对话框自动滚动显示完整 URL（`artifacts/p0-android-resolve-result.png`）。
- 模拟器未启动（本机 AVD 名称与 AVD_HOME 不匹配，且已连接真机），因此使用真机验收。

## 已知事项 / 下一步
- 构建时有 AGP 9 对“KMP 插件 + com.android.application 同模块”的弃用警告；当前通过 `android.builtInKotlin=false` / `android.newDsl=false` 兼容运行，功能与实机均通过。若后续升级 AGP 或打包遇到阻碍，应把 Android application 拆为独立子模块。
- 目前仅实现 P0；下载队列、网易云元数据/扫码、回退下载、标签与核验、Schema 设置分别在 P1–P4。
- 测试脚本位于 `test-fixtures/private-scripts/`，已加入 `.gitignore`，不进入代码仓库。
- 真机上保留的是 `app.lxmusic.m3` P0 debug 包（约 39MB），方便你直接查看效果。
