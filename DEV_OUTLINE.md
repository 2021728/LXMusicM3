# 洛雪音源音乐下载器（Material 3 / Android 29 + Windows）开发大纲

> 版本：v0.1（待审阅） · 2026-12-20
> 本文是开工前的执行基线，合并了原始开发指引与旧项目（lxmusic-downloader v1.0.5）的实测教训。
> 标记 **【默认决策】** 的条目，若你没有否决，P0 开工即按此执行；标记 **【待确认】** 的条目需要你拍板。

---

## 0. 一句话目标

在 Android（minSdk 29）与 Windows 上交付一个 Material 3 音乐下载器：**网易云 API 只取元数据（搜索/歌单/详情/歌词/封面/登录），音频 URL 只能由洛雪自定义音源脚本在沙箱内返回**；脚本声明的音质只是候选，文件级校验与独立标签核验是最终兜底。

### 红线（与原始指引一致，逐条写进测试）
1. 音频 URL 只来自洛雪脚本；代码中不存在任何网易云音频接口调用，也不存在 VIP/账号音质权限判断。
2. 网易云 API 只用于元数据；登录 Cookie 只进元数据请求，下载请求不带 Cookie。
3. 音质可用性只由脚本 `inited.qualitys` 决定，用户覆盖只能是子集；回退只在“脚本不支持 / 下载或校验失败”时触发。
4. 脚本无文件系统、网络客户端、Cookie、系统 API；HTTP 只能经受控桥接由宿主代发。
5. 标签写入先写临时副本，独立核验通过后才原子替换；失败保留原始下载文件。
6. `qualitys` 声明不可信，必须做文件级格式/码率校验并交叉验证。
7. 日志不得出现 `MUSIC_U`、`__csrf_token` 或完整 Cookie 头。

---

## 1. 【默认决策】开工前已定的 11 条（前一版问题清单）

| # | 议题 | 默认决策 |
|---|---|---|
| D1 | 扫码登录参数 | 采用旧项目实测能通 8821 的组合：固定 Cookie 前缀 `os=pc; appver=3.1.17`、macOS Chrome UA、**1.2s** 轮询、累积 `unikey` 建码会话 Cookie、803 同时读响应头与响应体 `cookie` 字段；WEAPI 的 RSA 输出锁死 **256 位 hex**（回归用例锁住）。保留手动导入 Cookie 入口。 |
| D2 | 登录 Cookie 与脚本 | 严格按红线 4：**登录 Cookie 绝不注入/暴露给任何脚本**。扫码登录只提升元数据完整度；脚本需要上游 Cookie 时由用户在脚本自身配置/设置中自行填写。接受因此下降的脚本取址成功率。 |
| D3 | 沙箱兼容面 | 只对脚本暴露 `lx` 受控门面；兼容层内置 `console`、`setTimeout/setInterval/clear*`、`Buffer`（utf8/base64/hex）、`lx.version`、`lx.env`、`lx.currentScriptInfo.rawScript`（脚本读自身注解/CONFIG，不暴露宿主 Cookie）；`lx.request` 支持洛雪回调/Promise 形态与 options(method/headers/body/timeout)；取址超时默认 60s、可配置。 |
| D4 | 标签写入与核验 | jaudiotagger **只写文本字段**；封面走自写字节写入（MP3 APIC / FLAC Vorbis `METADATA_BLOCK_PICTURE` base64），不碰 `javax.imageio`。写入在临时副本进行，独立核验通过后原子替换；失败原始文件不动。L4 用“音频负载区间 SHA-256 前后一致”替代无法实现的 STREAMINFO PCM MD5 重算；Windows 上检测到 `metaflac/ffprobe` 才追加 L3。 |
| D5 | 用户覆盖档位 | `effectiveQualities = supportedQualities ∩ userOverride`；恢复配置时剔除非法项，UI 不允许勾选脚本未声明档位。 |
| D6 | 未知音质档位 | 只实现 4 档下载；脚本声明的 `192k/hires/atmos/master` 等不进入回退链，但在音源详情中明确显示“已忽略”，不静默吞掉。 |
| D7 | MP3/FLAC 交叉校验 | MP3 解析帧头码率（CBR 帧头 / VBR 用 Xing/VBRI 或文件大小÷时长）；声明 320k 实际 <256k 判不匹配，128k 阈值 96k。FLAC 解析 STREAMINFO：声明 `flac` 16bit 满足，声明 `flac24bit` 实际 <24bit 才判不匹配；实际位深高于声明视为满足。 |
| D8 | 数据模型 | `Song` 增加 `durationMs: Long?`、`albumArtist: String?`；`musicInfo` 存原始 JSON 节点（`JsonElement`/JSON 字符串），原样透传；文件对象用 `okio.Path`（commonMain 不出现 `java.nio.file.Path`）；TPE2 暂取第一艺术家；MP3 多艺术家分隔符默认 `/`，可设置。 |
| D9 | 限流 | 自实现命名令牌桶（commonMain，可注入时钟）；默认 **120 次/分、burst 30、按每次实际上游 HTTP 请求计**；`RATE_LIMITED` 只让该次 `lx.request` 失败回调、不炸脚本；修改配置即时重建桶。 |
| D10 | 回退与换源 | 取址超时 / 返回空 / URL 预检失败 / HTML / 403 都算失败并进下一档；同档只在网络/5xx 错误重试 1 次，超时/4xx 直接换档；多启用源按用户排序，源整体失败后允许自动换下一个启用源，结果记录实际源。 |
| D11 | 工程与交付 | 在当前工作区新建工程，不修改旧仓库；按 P0→P4 顺序，每阶段双端可运行 + 测试通过后进入下一阶段；最终打包 Windows 便携 zip（+可选 MSI）与签名 APK，是否发布 GitHub Release 见待确认项。 |

---

## 2. 工程结构

单 KMP 模块 `composeApp`，Android 与 Windows 共用 UI 与全部业务逻辑。

```
2026-12-20-00-17-26/
├── settings.gradle.kts / build.gradle.kts / gradle.properties
├── gradle/libs.versions.toml
├── composeApp/
│   ├── build.gradle.kts
│   └── src/
│       ├── commonMain/kotlin/app/lxmusic/
│       │   ├── domain/            Song, LxSource, LxQuality, DownloadTask, DownloadResult, SourceLimitConfig
│       │   ├── data/script/       LxHost, LxEvent, LxBridge(expect), ScriptRegistry, BootstrapJs
│       │   ├── data/netease/      WeapiCrypto, MetadataClient, QrLoginClient, SessionStore
│       │   ├── data/download/     DownloadEngine, QualityFallback, AudioValidator, UrlPrecheck, NamingTemplate
│       │   ├── data/tagger/       TagWriter, TagVerifier, IndependentTagReader, CoverFrameWriter
│       │   ├── settings/          SettingSchema, SettingRegistry, SettingStore(expect)
│       │   └── ui/                App, 四页导航, 通用组件, 设置渲染器, 主题
│       ├── jvmSharedMain/         OkHttp 客户端、QuickJS 绑定、jaudiotagger 适配、DPAPI/JNA（android+desktop 共用 JVM 产物）
│       ├── androidMain/           MainActivity、Application、SAF、Android Keystore、路径、通知/权限
│       ├── desktopMain/           main()、窗口、--selftest、文件选择器、DPAPI、路径
│       ├── commonTest/            纯逻辑与契约测试
│       ├── jvmSharedTest/         沙箱、限流、WEAPI、校验、标签、独立核验
│       └── desktopTest/           本地 HTTP 集成、真实文件往返、测试夹具
├── test-fixtures/                 最小合法 MP3/FLAC 样本、假脚本（不含真实用户 Cookie）
└── dist/ / artifacts/             每阶段验证截图、最终安装包（产生后）
```

### 2.1 技术栈锁定
- **Kotlin 2.5.x + AGP 9.x + Compose Multiplatform 1.13.x + Gradle 9.6 + JDK 21**（沿用本机旧项目已验证组合，规避 AGP9 内置 Kotlin 冲突；本机已确认：`D:\jdk-21`、Android SDK `platforms/android-29,37.0,37.1`、Gradle 9.6 缓存均存在）。
- **quickjs-kt**：Android 与桌面 JVM 共用；旧经验：`evaluate` 不 await Promise，脚本响应走回调/`lx.send` + deferred。
- **OkHttp + Okio**：两端统一；单一客户端注入统一 UA、超时、重定向控制；下载客户端独立，不挂 Cookie 拦截器。
- **kotlinx.serialization + kotlinx.coroutines + kotlinx-datetime**。
- **jaudiotagger**：只做 MP3/FLAC 文本标签；不调用 `ArtworkFactory`/`javax.imageio`。
- **zxing core**：本地生成登录二维码矩阵，Compose Canvas 绘制（内容不上传）。
- **存储**：设置 Android DataStore / Windows JSON；凭据 Android Keystore AES-GCM（或 EncryptedSharedPreferences）/ Windows DPAPI（JNA `Crypt32`）；音源脚本原文存应用私有 `sources/`；任务队列轻量 JSON 持久化（不断点续传，**【待确认】**）。
- **限流**：commonMain 自实现令牌桶（比引入 Bucket4k/kmp-resilient 更可控，60 行内 + 可注入时钟测试）。

### 2.2 依赖与跨平台边界
- 只有 JVM 产物的库集中在 `jvmSharedMain`，对 `commonMain` 暴露接口（`HttpEngine`、`JsEngine`、`TagBackend` 等）。
- 系统差异全部在 `androidMain` / `desktopMain`：数据目录、安全存储、文件选择/SAF、外部工具调用、应用入口。
- 不在 `commonMain` 使用 `java.*` 文件 API；统一 okio `Path` + expect 目录解析。

---

## 3. 数据模型（定稿草案）

```kotlin
enum class LxQuality(val lxKey: String) { Q128("128k"), Q320("320k"), FLAC("flac"), FLAC24("flac24bit") }

data class LxSource(
  val key: String, val name: String,
  val supportedQualities: Set<LxQuality>,      // 仅来自 inited 解析
  val unknownQualities: Set<String> = emptySet(), // 展示用，不进回退链
  val userOverride: Set<LxQuality>? = null,     // 恢复时与 supported 取交集
  val enabled: Boolean = true,
  val scriptPath: String, val loadedAt: Long, val status: SourceStatus, val error: String? = null,
) { val effectiveQualities: Set<LxQuality> get() = supportedQualities.intersect(userOverride ?: supportedQualities) }

data class Song(
  val uid: String, val title: String, val artists: List<String>, val album: String,
  val albumArtist: String? = null, val durationMs: Long? = null,
  val coverUrl: String?, val lyrics: String?,
  val musicInfo: JsonElement, // 原始 JSON，原样透传给脚本
)

enum class TagMismatchPolicy { FALLBACK_NEXT, KEEP_WITH_WARNING, ABORT }
enum class DownloadStatus { QUEUED, RESOLVING, DOWNLOADING, VALIDATING, TAGGING, VERIFYING, SUCCESS,
  FALLBACK_USED, TAG_VERIFY_FAILED, METADATA_FAILED, AUDIO_FAILED, RATE_LIMITED, CANCELLED, ALL_EXHAUSTED }
data class DownloadResult(val file: okio.Path?, val quality: LxQuality?, val sourceKey: String?,
  val status: DownloadStatus, val warning: String? = null, val attempts: List<AttemptRecord> = emptyList())
```

---

## 4. 各模块设计

### 4.1 脚本沙箱与 LxHost（P0 核心）
- **加载**：读取脚本文本 → 在 QuickJS 沙箱执行 `bootstrap.js`（仅注入白名单 JS 层能力）→ 注册 `lx` → 执行脚本 → 等待 `inited`。**`inited` 超时/未到 = 加载失败**，UI 显示错误原因；脚本崩溃只影响自身。
- **调用**：向脚本发起 `musicUrl` 请求，透传完整 `musicInfo`（含 `songmid = song.uid` 及 `strMediaMid` 等全部原始字段）与目标档位；兼容真实脚本的 request/response 方向与 Promise/回调两种形态，以真实脚本实测锁定，不凭猜测。
- **沙箱隔离**：脚本只见 `lx` 与白名单 JS 内建；宿主的 HTTP 桥接以闭包/私有符号存在，脚本枚举 `globalThis` 看不到文件、网络、Cookie、`process`、Java 类；测试脚本主动探测并断言拿不到。
- **限流**：`lx.request` → `__lxRequest` 入口按当前 `sourceKey` 取令牌；拒绝时以可识别错误 `RATE_LIMITED` 回给脚本该次请求（不抛出中断脚本）。桶配置变更即时生效（重建桶）。
- **脚本存储与恢复**：导入（文件选择/粘贴文本）后保存原文到应用私有目录；启动时并发 `start()` **真正执行每个脚本**（旧版只登记不执行的 bug 专项回归测试）；单脚本失败互不影响。
- **日志**：脚本 `console.log` 转发到应用日志前经脱敏器；不打印完整带 token 的 URL。

### 4.2 网易云元数据与 QR 登录（P1）
- **WEAPI**：AES-CBC（随机 16 字节 iv + 固定 nonce）+ RSA；**`encSecKey` 必须 256 位 hex**（旧版 258 位导致全量空响应，补单测）。固定浏览器 UA 与请求参数（时间戳防缓存）。
- **接口范围（仅元数据）**：搜索、歌单详情/分类、歌曲详情、歌词、账号信息与用户歌单；**代码层面无任何音频 URL 接口**（审查清单 + grep 门禁）。
- **登录**：`unikey` 建码 → 本地 zxing 生成二维码 → 1.2s 轮询；`801/802/803/800` 状态机；建码响应 `Set-Cookie`（NMTID/__csrf 等）全程累积；803 同时取响应头/响应体 `cookie` 中的 `MUSIC_U`；**先调 `account.profile` 验证非 null 才持久化**；失败退避、不连续猛刷建码。
- **手动 Cookie 导入**：粘贴整段 Cookie 或 `MUSIC_U=...; __csrf=...`，同样先校验账号再保存。
- **安全**：凭据只进独立安全存储；内存中尽量受限持有；日志/异常/崩溃信息统一脱敏（`MUSIC_U`、`__csrf_token`、`Set-Cookie`、`Cookie` 一律打码）；单测捕获所有日志做扫描。
- **UI 文案**：登录页明文提示“登录仅影响元数据完整度（歌单/歌词/封面），不影响下载音质”。

### 4.3 下载引擎与音质回退（P2）
- **流程**：任务入队 → 取源（启用且有效的源，按用户排序）→ 偏好顺序 ∩ 源有效档位 → 逐档 `resolveMusicUrl(song, quality, musicInfo)`（60s 超时）→ URL 预检 → 流式下载到临时文件 → `AudioValidator` → 标签写入 → 独立核验 → 原子移动到输出目录。
- **URL 预检**：Range/HEAD 轻量请求检查状态码、`Content-Type`（拒绝 text/html、json 等非音频）、`Content-Length` 阈值；403/HTML 直接判失败；兼容部分 CDN 拒绝 HEAD 的情况（回退到带 Range 的 GET，并复用该响应流）。记录诊断只存状态码、Content-Type、host，不存完整 query。
- **下载请求**：不带任何网易云 Cookie；统一浏览器 UA；跟随重定向但校验最终协议/类型；写临时文件流式校验；支持取消与顺序重试；并发数可设置（默认 2）。
- **AudioValidator**：
  - MP3：ID3v2 跳过 → 帧同步 0xFF Ex/Fx → 帧头解析版本/层/码率/采样率；CBR 校验帧头码率，VBR 用 Xing/VBRI 帧数或大小/时长估算平均码率；按 D7 阈值比对声明档位。
  - FLAC：`fLaC` 魔数 + 遍历元数据块 + STREAMINFO 采样率/声道/位深/总采样数；声明 24bit 实际 16bit 判不匹配，按设置三选一处理（默认回退下一档）。
  - 通用：Content-Type、大小下限、时长与 `Song.durationMs` 交叉校验（拿不到时长则跳过该项，不伪造通过）。
  - 结果：`ok` / `downgrade(mismatch)` / `invalid(reason)`；每个失败档位留下一条 AttemptRecord 供 UI 显示。
- **回退链**：严格按 D10；若所有档位失败，换下一个启用源；全部耗尽返回 `ALL_EXHAUSTED` 并保留逐档原因；`RATE_LIMITED` 进入等待/换源策略而非硬失败。
- **文件命名**：模板变量 `{title} {artists} {album} {quality} {source}`；Windows 非法字符/保留名/尾部点空格/长度截断；重名自动 ` (1)` 后缀。
- **输出**：Windows 写入用户选择的目录（默认音乐目录）；Android 走 SAF 目录授权（P4 完成前默认应用外部目录便于验收）。

### 4.4 标签写入与独立核验（P2 基础标签，P3 完整能力）
- **MP3**：保留已有 ID3v2.3/2.4 主版本，无标签默认 v2.3；写入用 jaudiotagger，**注意 ID3v2.3 帧长是普通大端 int32、v2.4 才是 syncsafe**（旧项目踩坑，回归测试锁死）。
  - 多艺术家：**单个 TPE1 帧**，值用分隔符（默认 `/`）连接。
  - 歌手/专辑艺术家：TPE1 / TPE2（第一艺术家）。
  - 封面：自写 APIC 注入器（FrontCover，type 3），JPEG/PNG 魔数自检，不依赖 `javax.imageio`。
  - 歌词：USLT。
- **FLAC**：Vorbis Comment：`TITLE`、`ALBUM`、重复的 `ARTIST` 每条一个、`ALBUMARTIST`、`LYRICS`；若 jaudiotagger 高层不允许重复 ARTIST，降级到 `VorbisCommentTag`/自写 VorbisComment 块写入（先做最小行为测试再集成）。封面按指引写 `METADATA_BLOCK_PICTURE`（base64，type 3），独立解析器往返验证，同样不依赖 ImageIO。
- **事务性写入**：复制临时副本 → 写标签（清理旧封面/旧字段避免叠加）→ 核验 → 通过后原子 replace/最终落盘；任何失败保留原始下载文件，临时文件标记/清理，不留 `.tmp` 残留。
- **独立核验 TagVerifier**：
  - L1 jaudiotagger 回读（两端，仅辅助）。
  - L2 纯 Kotlin 独立解析器（两端）：ID3v2 帧长度按版本解析、TPE1 唯一性/分隔符/数量、APIC 图片字节哈希；FLAC 元数据块与 VorbisComment 逐条解析、ARTIST 计数、PICTURE base64 解码比对。
  - L3 Windows 可选：PATH/配置里发现 `metaflac`/`ffprobe` 时执行并解析结果，超时保护；找不到则跳过且不宣称跑过（记录 skip 原因）。
  - L4 完整性：写前记录音频负载区间 SHA-256，写后重新定位负载起点比对；另校验容器仍可解析、STREAMINFO 位置未被破坏。
  - 任一硬项失败 → `TAG_VERIFY_FAILED`；UI 提供“重试 / 降级为仅基础标签（标题+艺术家+专辑，仍要核验通过）/ 保留原始文件”；**禁止覆盖原始下载文件**。
- **测试夹具**：仓库内放置最小合法 MP3/FLAC 样本（由开发期用公开样本生成），覆盖 ID3v2.3/2.4、已有标签、无标签、FLAC 16/24bit；另提供故意写错字段的假 Writer 验证核验器能检出（防“自己验自己”）。

### 4.5 设置系统（P0 打底，P4 完成）
- `SettingSchema(key,type,category,default,validator,description)`；类型 `TOGGLE/SLIDER/SELECT/TEXT/DURATION/ORDERED_LIST`；共享序列化在 commonMain。
- 默认项（全部由 schema 驱动渲染，不硬编码 UI）：
  - **音源**：每源启用、每源限流（maxCalls/period/burst，默认 120/60s/30）、档位覆盖（子集选择）、未知档位提示。
  - **下载**：偏好顺序（默认 FLAC24>FLAC>Q320>Q128）、并发（2）、重试（1）、命名模板、声明不匹配策略（FALLBACK_NEXT / KEEP_WITH_WARNING / ABORT）。
  - **网易云**：UA（默认 macOS Chrome 125，改动提示会影响扫码）、轮询间隔（1200ms，最小值限制）、取址超时（60s）、手动 Cookie（安全存储，不进 settings 明文）、退出登录。
  - **标签**：MP3 分隔符（`/`）、USLT 开关、封面尺寸（通过网易云图片参数请求，不做本地缩放）、严格核验模式、仅基础标签降级策略。
  - **存储**：输出目录、临时目录、失败临时文件保留策略、任务历史持久化开关。
- 修改即时生效：限流重建桶；偏好顺序影响后续任务；目录变更校验可写；Cookie 走独立安全通道。
- 验收：只新增一条 Schema，设置页自动出现可用控件并通过校验——由“Schema→UI 描述符”单元测试锁住。

### 4.6 UI（Compose Material 3 共享）
- **导航**：宽屏（Windows）`NavigationRail`，窄屏（Android）`NavigationBar`；四页：**下载 / 音源 / 网易云 / 设置**。
- **下载页**：任务列表（进度、音源、档位、状态、警告）；元数据失败与音频下载失败用不同卡片/文案；核验失败项可重试或降级基础标签；任务详情显示逐档 AttemptRecord；空态引导先导入音源。
- **音源页**：导入脚本（文件/粘贴）、启停、重载、删除；卡片显示状态（READY/ERROR）、声明档位 vs 有效档位、被忽略的未知档位、限流配置、最近错误。
- **网易云页**：未登录态（扫码登录 / 手动导入 Cookie + 明确“登录不影响音质”提示）；已登录态（账号信息、我的歌单、歌单详情、搜索、URL 解析——支持歌单链接 5 种形态与搜索）；歌曲行带下载操作与档位选择，**只展示当前启用源有效档位的交集**；底部/弹窗提示元数据获取失败与下载失败分开。
- **设置页**：按类别分组，由 Schema 渲染；重置默认；敏感字段不回显明文。
- **主题**：Material 3 浅色/深色，统一色板；状态颜色遵循中文习惯（失败/错误用红，警告用橙）。

---

## 5. 分阶段实施与验收闸门

> 每阶段顺序执行；**闸门不通过不进入下一阶段**。测试以 `desktopTest`/JVM 为主，Android 侧每阶段至少 `assembleDebug` + 真机/模拟器冒烟。

### P0：工程骨架 + 沙箱 + 桥接 + 限流
**交付**
- 可编译运行的 KMP 工程；桌面窗口与 Android 入口；最小音源页（导入/加载/状态/测试取址）。
- `domain` 模型、`LxHost`、`lx` 兼容层、QuickJS 沙箱、`__lxRequest` 桥接、令牌桶、脚本存储与启动恢复；统一日志脱敏器雏形。
- 假脚本夹具 + 用户提供的真实社区脚本加载/取址测试（真实脚本不在仓库内置）。
**验收**
1. 4 个真实社区脚本（或其中存活者）能加载并进入 READY，解析出 sources/qualitys；`inited` 缺失判失败。
2. 至少一条真实脚本成功返回可下载 `musicUrl`（若全部上游失效，如实报告并用本地可控上游夹具验证同一数据路径，不假装成功）。
3. 配置 10 次/分钟：第 11 次被拒且脚本收到 `RATE_LIMITED`；修改配置后立即生效。
4. 沙箱探测测试：脚本无法访问文件、网络、Cookie、宿主对象；`__lxRequest` 不可从脚本直接调用。
5. 两端运行正常；桌面不靠“有窗口句柄”判断（`--selftest` + 窗口标题）。

### P1：网易云元数据 + QR 登录
**交付**
- WEAPI 客户端、QR 登录状态机、手动 Cookie、安全存储、脱敏器、元数据接口与页面（歌单/详情/搜索/链接解析）；网络层 UA 统一。
**验收**
1. WEAPI RSA 向量测试：encSecKey 长度恰好 256 hex；mock 服务器验证加密请求结构与解析。
2. 未登录可获取歌曲详情、封面、部分歌词；登录后可拉账号/歌单/完整歌词；歌单链接 5 种形态解析正确。
3. 扫码 801→802→803 流程（mock + 真实一次，需要你配合扫码）；803 后 `account.profile` 非 null 才持久化；8821 出现时提示并引导手动导入。
4. 日志扫描测试：所有日志/异常文本中不出现 `MUSIC_U`、`__csrf_token`、完整 Cookie 头。
5. 登录页文案明确“登录不影响音质”。

### P2：回退下载引擎 + 基础标签 + 队列
**交付**
- `DownloadEngine`、URL 预检、流式下载、`AudioValidator`、回退/换源、命名模板、输出落盘、任务列表（元数据失败与音频失败分开）；MP3/FLAC 基础文本标签（单艺术家/标题/专辑/歌词先打通）。
**验收**
1. 本地 HTTP 服务器集成测试：正常下载、HTML 错误页自动降级下一档、403/超时换档、全部耗尽返回 `ALL_EXHAUSTED`。
2. 服务器断言下载请求不带 Cookie、带统一 UA；元数据请求带登录 Cookie。
3. 声明 24bit 实际 16bit 触发不匹配策略（三种设置分别验证：换档 / 保留并告警 / 终止）；声明 320k 实际 128k 帧头检测能检出。
4. `Meta` 失败与音频失败在数据与 UI 上分别呈现；无任何 VIP/账号音质权限判断（代码审查 + grep 门禁）。
5. 标签基础写入后 jaudiotagger 能正确读出；文件仍可播放/容器完整。

### P3：多艺术家 + 歌词 + 封面 + 独立核验
**交付**
- MP3 单 TPE1 分隔/TPE2/APIC/USLT、ID3v2.3/2.4 兼容；FLAC 重复 ARTIST/ALBUMARTIST/LYRICS/METADATA_BLOCK_PICTURE；自写封面注入；TagVerifier L1–L4；事务性临时副本替换；核验失败 UI 操作。
**验收**
1. FLAC 写后独立解析器读到 ARTIST 条数 == 艺术家数；MP3 仅 1 个 TPE1 且分隔符正确。
2. 封面 APIC/PICTURE 字节往返一致，全程无 `javax.imageio` 依赖（Android 实机验证）。
3. 破坏写入（假 Writer 故意写错/删字段）→ 核验失败；**原始下载文件 SHA-256 与大小完全未变**，无 `.tmp` 残留。
4. 已有旧标签/旧封面文件重复写入不叠加（重复条目/封面清理）。
5. Windows 上存在/不存在 `metaflac/ffprobe` 两种情况都能正确执行或跳过；不会把跳过当通过。

### P4：Schema 设置系统 + 完整 UI + 打包
**交付**
- 全部设置 schema/存储/渲染器；四页完整 UI；Android SAF 输出目录；任务历史 JSON 持久化；打包脚本与产物。
**验收**
1. 新增一条 Schema 设置项无需改 UI 代码即出现并通过校验（单测 + 手工各一次）。
2. 两端完整走通：导入脚本→网易云取元数据→选档位→下载→标签→核验通过；核验失败保留原文件。
3. **Windows**：构建便携 zip（+ MSI 若 Windows Installer 服务可用）；解压到干净目录，用官方启动器与直接 java 两条路径实测，核对 `--selftest` 输出与窗口标题（防同名空 jar 覆盖 / 错误框冒充主窗口）。MSI 若无法安装验证，明确标注“未端到端验证”，不宣称通过。
4. **Android**：release 签名 APK；`apksigner verify`；设备安装启动、权限/SAF、下载全链路冒烟。
5. 所有测试全绿；产物 SHA256 清单；是否需要 GitHub 开源/Release 见待确认项。

---

## 6. 风险清单与防御（含旧项目教训）

| 风险 | 防御 | 验证证据 |
|---|---|---|
| 脚本虚标音质 | URL 预检 + 文件级码率/位深解析 + 三态策略 | 假 24bit/128k 文件测试 |
| 脚本返回非音频/HTML | 预检 Content-Type/长度、Range 流式前 64KB 嗅探 | HTML 服务器测试 |
| 网易云 8821 | D1 实测参数、固定会话 Cookie 累积、1.2s 轮询、退避；手动 Cookie 兜底 | mock 状态机 + 真实扫码一次 |
| WEAPI RSA 长度错 | 256 hex 断言 + 加密测试向量 | 单测锁死 |
| 网易云风控/限频 | 不连续猛建码；登录失败退避；手动导入入口 | 日志与 UI 提示 |
| 脚本兼容缺口 | 真实社区脚本回归集（用户提供），兼容层按需补齐 | P0 4 脚本 READY 记录 |
| 沙箱越权 | 闭包注入、白名单、globalThis 探测测试、无 Cookie 桥接 | 恶意测试脚本断言失败 |
| `javax.imageio` 缺失 | 封面自写字节注入，jaudiotagger 仅文本 | Android 实机封面可读 |
| ID3v2.3/2.4 帧长错位 | 按版本区分帧长；既有/新建标签双测试 | 带封面往返测试 |
| 核验失败破坏原文件 | 临时副本 + 原子替换 + 原文件哈希断言 | 假 Writer 破坏测试 |
| 限流失效/误伤 | 可注入时钟单测；配置变更重建；RATE_LIMITED 不炸脚本 | 第 11 次拒绝 + 热更新测试 |
| jpackage 同名空 jar 覆盖 | 按 group 命名收集；jar 清单检查；解压发布包实跑 `--selftest` + 真实窗口标题 | 打包验收记录 |
| 启动恢复不执行脚本 | 启动并发 `start()`，真实执行；单脚本失败隔离 | 重启恢复测试 |
| 输出路径非法/重名 | 字符净化、保留名、长度截断、自动后缀；SAF 最终写入才落盘 | 平台用例 |

---

## 7. 验证与测试策略

- **测试分层**：`commonTest` 纯逻辑（模型、schema、校验规则、命名）；`jvmSharedTest`（QuickJS 沙箱、限流时钟、WEAPI、独立标签读写）；`desktopTest`（本地 HTTP 服务器集成、真实文件往返、打包前自检）。测试中不联网，联网用例用环境变量显式开启（`LX_LIVE_TESTS=1`），不把真实 Cookie 写进代码/夹具。
- **门禁脚本（每阶段跑）**：编译三端（desktop、android、测试）→ 单测 → Desktop `--selftest` / 启动冒烟 → Android `assembleDebug`（+ 有设备时安装启动冒烟）→ 红线 grep 检查（无网易云音频 URL 接口、无 VIP 判断、无 Cookie 日志）。
- **证据留存**：每阶段把测试输出摘要、截图/日志路径写入阶段报告，不复述未验证的事项；不把错误弹窗当应用窗口。
- **当前测试环境**：JDK 21、Android SDK（29/37）、Gradle 9.6 缓存、WiX 可用；**当前 adb 无连接设备**，`ffmpeg/metaflac` 不在 PATH（L3 按存在与否运行）；无 Android 模拟器确认，需你连接真机或确认模拟器可用。

---

## 8. 明确不做（本版范围外）

- 任何网易云音频 URL 接口、VIP/音质权限校验、Cookie 注入脚本。
- 内置音源脚本/账号/Cookie；云同步；歌词逐字渲染/播放器功能。
- 分段断点续传（默认仅轻量任务历史持久化，见待确认）；后台下载服务/通知/托盘（如需要后续单列）。
- 破解/DRM 绕过；任何把用户凭据写入日志或明文设置文件的行为。

---

## 9. 【待确认】需要你回复的事项

1. 以上 D1–D11 **默认决策**是否有要改的条目？
2. 4 个真实社区脚本能否重新提供（当前工作区没有），或允许从上次会话附件取用？其中上游很多已失效，是否接受“实测为准、失效不伪造”的验收口径？
3. Android 验收方式：现在 `adb devices` 为空，你能接真机，还是用模拟器？
4. 任务队列：接受“轻量 JSON 历史 + 重启后未完成任务可重试，但**不做分段断点续传**”吗？
5. 打包与发布：Windows 便携 zip 是否足够（MSI 尽力而为）；是否需要 GitHub 开源 + Release？包名/签名是否用全新 `app.lxmusic.m3`（避免与旧版安装冲突）。
6. 扫码登录真实验收需要你配合扫一次码；能否接受？
