# 洛雪音源音乐下载器（LXMusicM3）

Kotlin Multiplatform + Compose Multiplatform 的音乐下载器，支持 **Android（minSdk 29）** 与 **Windows**。
Material 3 共享 UI；音频地址只由洛雪自定义源脚本返回，网易云 API 仅用于元数据（搜索 / 歌单 / 详情 / 歌词 / 扫码登录）。

> 本项目不内置任何音源脚本、账号或 Cookie；请使用自己合法获取的脚本与账号，并遵守所在地区法律与平台条款。

## 红线（代码与测试中强制）

1. 音频 URL 只来自洛雪自定义源脚本；代码中不存在 `song/url`、`enhance/player/url` 等网易云音频接口，也没有 VIP / 账号音质权限判断。
2. 网易云 API 仅用于元数据；登录 Cookie 只注入元数据请求，**音频与封面下载请求不带任何 Cookie**。
3. 音质可用性只由脚本 `inited.qualitys` 决定；用户覆盖只能是脚本声明档位的子集；未知档位（hires/atmos/master 等）不进入回退链但会展示"已忽略"。
4. 脚本运行在 QuickJS 沙箱中，只暴露受控 `lx` 门面；HTTP 必须经宿主桥接按 `sourceKey` 令牌桶限流代发，不暴露文件/网络客户端/Cookie。
5. 标签写入只在临时副本进行，独立核验通过后才移入输出目录；核验失败保留原始下载文件，不覆盖。
6. 脚本 `qualitys` 声明不可信：文件级解析 MP3 帧头码率 / FLAC STREAMINFO 位深并与声明档位交叉校验。
7. 日志与异常统一脱敏，不输出 `MUSIC_U`、`__csrf_token` 或完整 Cookie 头。

## 功能

- **脚本沙箱与限流**：QuickJS（quickjs-kt 1.1.3）；兼容 `lx.on/send/request/utils`、`console`、定时器、`Buffer`、`rawScript`、`lx.env/version`；`__lxRequest` 按 sourceKey 令牌桶（默认 120 次/分、burst 30），配置修改即时生效。
- **网易云元数据与登录**：WEAPI 加密（encSecKey 严格 256 位 hex）；搜索、我的歌单、歌单详情、歌曲详情、歌词/翻译；扫码登录（801/802/803/800/8821，固定 `os=pc; appver=3.1.17`、1.2s 轮询、803 双路读取 Cookie）；手动导入 Cookie 降级入口；`account.profile` 校验非空才落盘；凭据桌面 DPAPI / Android Keystore AES-GCM 加密；歌单链接 5 种形态解析。
- **回退下载引擎**：可选档位取当前启用音源有效档位的**并集**（按偏好顺序排序）；逐源逐档尝试（偏好顺序 ∩ 该源有效档位）；脚本取址超时/为空/失败换档；URL 预检（状态码、Content-Type、长度、HTML/JSON 嗅探）；同档仅网络/5xx 重试一次，超时/4xx 直接换档；多启用源按用户顺序自动换源；`RATE_LIMITED` 标记后继续换档/换源；逐档 AttemptRecord。
- **文件级校验**：MP3 MPEG 帧头码率/时长；FLAC fLaC + STREAMINFO 采样率/位深/采样数；声明与格式不一致时三策略：回退下一档 / 保留并告警 / 终止下载；与 `Song.durationMs` 交叉校验。
- **事务性标签与独立核验**：
  - MP3：单 TPE1 帧（多艺术家用分隔符连接，默认 `/`）、TPE2、TITLE、ALBUM、USLT、自写字节 APIC（FrontCover=3，ID3v2.3 普通帧长 / v2.4 syncsafe）。
  - FLAC：重复 `ARTIST` 字段（每位艺术家一条）、`ALBUMARTIST`、`TITLE`、`ALBUM`、`LYRICS`、`METADATA_BLOCK_PICTURE`（base64，type=3）。
  - 核验 L1 jaudiotagger 回读、L2 纯 Kotlin 解析器、L3 外部 `metaflac/ffprobe`（不可用时显式 skipped，不冒充通过）、L4 音频负载区间 SHA-256 与 STREAMINFO 摘要前后一致。
  - 失败保留原始文件，UI 支持重试标签或降级为仅基础标签（仍需核验通过）。
- **任务队列、断点续传与临时清理**：并发 1–4（调度器严格按并发上限发放）；歌单详情每首歌曲带复选框并支持「下载选中歌曲（N 首）」与「一键下载歌单」；`download-history.json` 轻量历史 + 续传上下文。网络中断/取消/进程被杀后保留 `.part` 断点，重试或重启后点击「继续下载」通过 HTTP Range（206）续传；服务器忽略 Range 返回 200 或返回 416 时自动从头覆盖下载。每个任务使用独立临时目录，下载完成或失败后立即清理（含标签副本），核验失败按红线保留原始文件；元数据提示与音频下载失败分开呈现。
- **Schema 驱动设置**：类型 TOGGLE/SLIDER/SELECT/TEXT/DURATION/ORDERED_LIST；桌面 JSON、Android DataStore Preferences；新增一条 `SettingSchema` 即自动出现在设置页并校验，无需改 UI；动态音源 Schema（启停/限流/档位子集/源顺序）。
- **Android SAF**：通过系统目录选择器授权并持久化 tree URI；最终文件导出到所选系统目录（未授权时使用应用外部目录 `.../files/Music/LXMusicM3`）。

## 工程结构

```
composeApp/src/
 ├── commonMain/kotlin/app/lxmusic/
 │    ├── domain/             Song, LxQuality, SourceChoice, DownloadResult, AttemptRecord ...
 │    ├── data/script/        QuickJS 运行时接口, ScriptManager, RateLimitService, LogRedactor
 │    ├── data/netease/       WeapiCrypto, WeapiClient, NeteaseMetadataClient, QrLoginClient, NeteaseController
 │    ├── data/download/      DownloadEngine, AudioValidator, AudioFetcher, SourceCatalog, NamingTemplate, DownloadController
 │    ├── data/tagger/        TagFormat(纯 Kotlin 解析/指纹), TagVerifier(L1-L4), TaggingPipeline(事务)
 │    ├── settings/           SettingSchema, SettingKeys, SettingsSchemaBuilder, SettingsRepository
 │    ├── ui/                 App 四页: DownloadsScreen, ScriptsScreen, NeteaseScreen, SettingsScreen
 │    └── platform/           expect 入口
 ├── jvmSharedMain/           QuickJS 绑定与兼容层, OkHttp 桥接/音频/封面, jaudiotagger 后端, 外部工具, LocalEnvironment
 ├── androidMain/             MainActivity, DataStore 设置存储, Keystore 凭据, SAF 选择/导出
 ├── desktopMain/             main() + --selftest, DPAPI 凭据, JSON 设置存储, 文件选择
 └── desktopTest/             55 个自动化测试（本地 HTTP 集成、真实文件/标签、设置、控制器、真实联网 live 测试）
docs/                         P0–P4 验收报告
```

## 构建与测试

环境：JDK 21、Android SDK（compileSdk 37.1 / minSdk 29）、Gradle 9.6（Kotlin 2.5.0 / AGP 9.5.3 / Compose MP 1.13.0）。

```bash
# 全部桌面测试（离线）
gradle :composeApp:desktopTest --offline --console=plain

# 真实联网端到端（需要自备洛雪脚本放在 test-fixtures/private-scripts/，不随仓库分发）
gradle :composeApp:desktopTest --offline -Dlx.live=true --tests "app.lxmusic.data.download.RealPipelineLiveTest"

# 桌面运行 / 自检 / 便携包
gradle :composeApp:run --offline
gradle :composeApp:run --offline --args="--selftest"
gradle :composeApp:createDistributable --offline
gradle :composeApp:packageMsi --offline        # 需要 build/wix311 中的 WiX 3.11 工具（本机 light 包装器追加 -sval 绕过 ICE 校验）
gradle :composeApp:packageExe --offline        # 同上，生成自解压 EXE 安装器

# Android 调试包 / 签名 release 包
gradle :composeApp:assembleDebug --offline
gradle :composeApp:assembleRelease --offline   # 需在项目根目录提供 keystore.properties（已 gitignore）
```

`keystore.properties` 示例（不要提交到版本库）：

```properties
storeFile=C:/path/to/release.keystore
storePassword=***
keyAlias=lxmusicm3
keyPassword=***
```

## 运行数据位置

- **Windows**：`%APPDATA%\LXMusicM3\`（`sources/` 脚本、`settings.json`、`session.cred`（DPAPI 密文）、`download-history.json`、`tmp/`）；默认输出 `%USERPROFILE%\Music\LXMusicM3\`。
- **Android**：应用私有 `files/`（`sources/`、DataStore 设置、Keystore 凭据 `session.cred`、`download-history.json`、`tmp/`）；默认输出 `Android/data/app.lxmusic.m3/files/Music/LXMusicM3/`，授权 SAF 后同时导出到所选目录。

## 已知限制与未验证项

- 不内置音源脚本/Cookie；聚合脚本取址可能因上游风控在 60s 超时内失败或返回非目标档位（文件级校验会自动降级，全部失败返回 `ALL_EXHAUSTED`）。
- 断点续传依赖源服务器支持 HTTP Range；不支持 Range 的源会自动从头重新下载。不做后台下载服务/通知/托盘。
- `metaflac` / `ffprobe` 仅在桌面 PATH 中存在时作为 L3 执行；不存在时报告显示"跳过"，不计为通过。
- Windows 提供便携 zip、MSI 与 EXE 安装包（MSI/EXE 使用 WiX 3.11 构建，未在无管理员权限环境实机安装；便携 zip 已解压实测 `--selftest`、窗口与下载链路）；Android release APK 已通过 v2 签名校验并安装启动，但卸载 debug 后数据清空，完整下载流程在 debug 真机上验证；Android SAF 导出逻辑已实现但未在真机上完成目录授权写入实测。
- AGP 9 对单模块 KMP+application 仍有弃用警告（使用 `android.builtInKotlin=false` / `android.newDsl=false` 兼容）。

## 文档

- `DEV_OUTLINE.md`：开发大纲与 D1–D11 默认决策
- `docs/P0_ACCEPTANCE.md` / `P1_ACCEPTANCE.md` / `P2_ACCEPTANCE.md` / `P3_ACCEPTANCE.md` / `P4_ACCEPTANCE.md`

## 许可

MIT，见 `LICENSE`。
