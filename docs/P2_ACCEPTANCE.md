# P2 验收报告：回退下载引擎 + 文件级校验 + 基础标签 + 任务队列

日期：2026-12-20
范围：`DownloadEngine`、音质回退与换源、URL 预检、流式下载、`AudioValidator`、命名模板、任务队列/历史、元数据失败与音频失败分离；MP3/FLAC 文本标签基础链路（多艺术家/歌词/封面与独立核验完整能力见 P3）。

## 1. 红线自查（P2 相关）

| 红线 | 实现与验证 |
|---|---|
| 音频 URL 只来自洛雪脚本 | `DownloadEngine` 只通过注入的 `MusicUrlResolver`（`ScriptManager.resolveMusicUrl`）取址；下载层无任何网易云音频接口（`song/url`、`enhance/player/url` 等 0 处）；无 VIP/账号音质权限判断 |
| 元数据接口与音频下载分离 | 网易云仅用于元数据；下载请求由独立 `OkHttpAudioFetcher` 发出，不挂 CookieJar/拦截器、不注入登录 Cookie |
| 音质只由脚本 `inited.qualitys` 决定 | 回退链 = 设置偏好顺序 ∩ 源 `effectiveQualities`；用户覆盖只能是脚本声明档位的子集；未知档位不进入回退链 |
| 文件级校验兜底 | `AudioValidator` 解析真实文件格式与码率/位深；声明与文件不一致按 `TagMismatchPolicy` 三选一或判无效换档 |
| 事务性写入/失败保留原始文件 | 下载文件存于临时目录，标签写入在副本上进行（P3 完整事务）；失败时原始下载文件不被覆盖 |
| 日志不泄露凭据 | 下载日志只输出任务 id、状态、档位、sourceKey；不打印 URL query/Cookie |

## 2. 交付内容

### 2.1 数据模型与命名
- `DownloadStatus`：`QUEUED/RESOLVING/DOWNLOADING/VALIDATING/TAGGING/VERIFYING/SUCCESS/FALLBACK_USED/TAG_VERIFY_FAILED/METADATA_FAILED/AUDIO_FAILED/RATE_LIMITED/CANCELLED/ALL_EXHAUSTED`。
- `AttemptRecord`：逐档逐阶段记录 `sourceKey/scriptId/quality/stage/ok/reason/httpStatus/contentType/host`，供 UI 明细展示。
- `DownloadResult`：`file/quality/sourceKey/scriptId/status/warning/metadataWarning/attempts/verifyReport/retainedTempPath`。
- `NamingTemplate`：变量 `{title}/{artists}/{album}/{quality}/{source}`；Windows 非法字符净化、保留名（CON/PRN/AUX/NUL/COM1-9/LPT1-9）转义、首尾点/空格清理、150 字符截断、重名自动 ` (1)` 后缀；模板校验禁止路径分隔符和未知变量。

### 2.2 URL 预检与流式下载（`OkHttpAudioFetcher`）
- 统一 `LxHttpDefaults.USER_AGENT`；**不带任何 Cookie**；独立 OkHttp 实例（不挂 CookieJar），跟随重定向后校验最终协议为 http/https。
- 状态码非 2xx 判 `HTTP`（403/4xx 直接换档）；`Content-Type` 为 `text/*`、html/json/xml/javascript 判 `NON_AUDIO`；`Content-Length` 小于 16KB 判 `TOO_SMALL`；对响应流做 256 字节 peek，疑似 HTML/JSON 错误页判 `NON_AUDIO`。
- 预检通过后用同一响应流式写入临时 `.part` 文件，按 64KB 上报进度；写入字节数与 `Content-Length` 不符判网络不完整。
- 错误分为 `TIMEOUT/NETWORK/HTTP/NON_AUDIO/TOO_SMALL/PROTOCOL`，供回退策略使用。

### 2.3 AudioValidator（commonMain 纯 Kotlin）
- MP3：跳过 ID3v2 / ID3v1 边界；解析 MPEG1/2/2.5 Layer I–III 帧头（码率表、采样率、填充、帧长、每帧采样数）；按帧计数计算时长与平均码率；CBR 取帧头码率，VBR 用帧总字节/时长估算；声明 `320k` 实际 <256k、声明 `128k` 实际 <96k 判 `Mismatch`；声明 `flac/flac24bit` 但容器为 MP3 判 `Mismatch`。
- FLAC：校验 `fLaC` 魔数并遍历元数据块（必须有 `last` 块；STREAMINFO 至少 34 字节）；解析采样率、声道、位深、总采样数；声明 `flac24bit` 实际 <24bit 判 `Mismatch`，声明 `flac`/`flac24bit` 实际更高位深视为满足；声明 MP3 档位但容器为 FLAC 判 `Mismatch`。
- 通用：文件小于 16KB / 小于档位下限、帧数不足、时长 ≤0 判 `Invalid`；`Song.durationMs` 存在时做时长一致性校验（容差 max(15s, 25%)），拿不到期望时长则跳过该项，不伪造通过。

### 2.4 DownloadEngine（commonMain）
- 源按 `SourceCatalog.enabledSources` 用户顺序（`source.order`）依次尝试；每源候选链 = `preferredOrder.filter { it in source.effectiveQualities }`。
- 取址超时/为空/脚本错误 → 记录 `RESOLVE` 失败并换下一档；`RATE_LIMITED` 单独标记，继续下一档/下一源。
- 同档下载失败：网络错误或 HTTP 5xx 按 `download.retryCount`（默认 1）重试一次；超时、4xx、HTML/非音频、文件过小直接换档（不重试同档）。
- `AudioValidation.Invalid` → 记录 `VALIDATE` 失败，按 `keepFailedTemp` 清理临时文件后换档。
- `AudioValidation.Mismatch` → 三策略：
  - `FALLBACK_NEXT`：清理临时文件并换下一档（默认）；
  - `KEEP_WITH_WARNING`：继续打标，最终结果带警告；
  - `ABORT`：立即终止，返回 `AUDIO_FAILED`（warning 含"终止"），不产出文件。
- 所有候选档位/源耗尽 → `ALL_EXHAUSTED`，保留全部 `AttemptRecord`；无启用源也返回 `ALL_EXHAUSTED` 并说明原因。
- 成功状态：首选源首选档成功为 `SUCCESS`；发生换档或换源为 `FALLBACK_USED`，`quality/sourceKey/scriptId` 记录实际值。
- 元数据补充：歌词/封面获取失败只加入 `metadataWarning`（"歌词获取失败/封面获取失败"），**不阻止**音频下载与基础标签；与 `warning`/失败状态严格分开。

### 2.5 DownloadController（commonMain）
- 队列调度：按 `download.concurrency`（默认 2，可设 1–4）启动任务；任务创建入队返回 id；支持 `retryTask`（音频失败任务重新入队，历史恢复任务不可重试）。
- 任务状态流 `DownloadsUiState(tasks, runningCount)`；状态阶段与进度实时更新；成功时调用 `OutputExporter`（桌面 Noop；Android SAF 导出见 P4），导出失败保留本地文件并写入 warning。
- 轻量历史持久化：`download-history.json`（默认开启，最多 200 条）；非终态任务重启后转为 `CANCELLED` 并标注"上次运行中断（不做断点续传）"，不伪造完成；不做分段断点续传。
- 历史字段不包含 Cookie/音频 URL query。
- `DownloadControllerTest` 同时验证了：成功落盘+导出 URI 覆盖+历史恢复 `historyOnly`；核验失败保留原始文件并重试/降级；音频失败重试+导出失败保留本地文件并告警。

### 2.6 基础标签（P2 范围，完整能力见 P3 报告）
- MP3：jaudiotagger 写标题/单 TPE1（多艺术家以分隔符连接，默认 `/`）/TPE2/专辑/USLT 歌词；封面自写 APIC 注入（见 P3）。
- FLAC：jaudiotagger `VorbisCommentTag` 写 `TITLE/ARTIST.../ALBUM/ALBUMARTIST/LYRICS/METADATA_BLOCK_PICTURE`。
- 标签写入先在临时副本进行，独立核验通过后才移入输出目录（详见 P3）。

### 2.7 UI（下载页与入口）
- 新增「下载」页：任务卡片显示状态徽标、档位、音源、文件名/路径、进度与阶段、逐档明细弹窗、核验报告弹窗；`metadataWarning` 用独立「元数据提示（不影响音频下载结论）」卡片呈现；`warning`/失败用错误卡片，区分"音频下载失败（全部档位耗尽）/音频下载失败/标签核验失败"；`TAG_VERIFY_FAILED` 提供「重试标签」「降级基础标签」按钮；其他失败可「重新下载」；「清空已结束」。
- 网易云页歌曲行新增「下载」按钮 → 档位选择对话框，只展示当前启用音源有效档位的交集，并预览回退顺序；入队后提示可在下载页查看。
- 音源页显示限流与档位覆盖来源（P4 完整控制）。

## 3. 自动化测试结果

`gradle :composeApp:desktopTest --offline --console=plain` → **55 tests, 0 failed, 0 skipped**（其中 P2 新增 13 个，其余为 P0/P1 回归与 P3/P4 测试，见各自报告）。

P2 新增测试：

| 测试类 | 数量 | 覆盖 |
|---|---|---|
| `AudioValidatorTest` | 3 | MP3 128k 有效 / 声明 320k 实际 128k 检出 / 声明 128k 实际 320k 满足 / ID3v2+ID3v1 边界；FLAC 16bit vs flac24bit 交叉校验；HTML/过小/时长不一致； |
| `DownloadEngineTest` | 7 | 本地 HTTP 正常 320k 下载+封面+歌词+标签往返+请求无 Cookie/统一 UA；HTML 错误页 320k→128k 换档且不重试；403 不重试/5xx 重试一次/超时不重试；三态 Mismatch 策略（FALLBACK/KEEP+warning/ABORT）；MP3 320k 声明实际 128k 检出换档；全部 403→ALL_EXHAUSTED + 元数据失败独立 `metadataWarning`；RATE_LIMITED 换源成功并记录尝试； |
| `DownloadControllerTest` | 3 | 队列/真实落盘/导出 URI/历史恢复；标签核验失败原文件字节不变+重试成功/降级仅基础标签成功（均仍核验通过）；音频失败重试成功+导出失败保留本地文件告警； |

关键断言证据：
- 下载请求头：`Cookie == null`，`User-Agent == LxHttpDefaults.USER_AGENT`（音频与封面请求均断言）。
- 403 请求计数 = 1；500 重试后总请求 = 2；超时请求计数 = 1 且直接换档。
- FLAC16 声明 flac24bit：`FALLBACK_NEXT` 结果 `FALLBACK_USED` 且档位 `flac`、attempt 含 `MISMATCH ... 16bit`；`KEEP_WITH_WARNING` 结果 `SUCCESS` 且 warning 含"不一致"；`ABORT` 结果 `AUDIO_FAILED` 且输出目录为空。
- 元数据失败：封面 403 + lyricProvider 抛异常 → 音频任务仍 `SUCCESS`，`warning == null`，`metadataWarning` 同时含"歌词获取失败"和"封面获取失败"，产物仅基础标签无封面。

## 4. 真实联网端到端证据（`-Dlx.live=true`）

### 4.1 `RealPipelineLiveTest`（真实脚本 → 真实下载 → 校验 → 标签 → 核验）
- 脚本：`test-fixtures/private-scripts/default.js`（杰翔聚合音源，加载 READY，sources `tx/wy/kw/kg/mg`）。
- 元数据：歌单 `2081075687` 首曲 `Whisper a Secret to Me`（uid 3468201620，塞壬唱片-MSR / Adam Gubman，207194ms，有封面；使用本机已保存登录态提升元数据完整度）。
- 实测关键结果：
  - 脚本声明 `wy: flac` 后返回的 URL 实际响应为 `audio/mpeg`、8,290,605 字节；`AudioValidator` 检出 `MISMATCH：声明 flac（FLAC）但文件实际为 MP3` → 自动回退 `320k`。
  - `320k` 下载 8,290,605 字节，校验 `MP3 · 320kbps · 48000Hz · 207s`；总耗时约 2.0s。
  - 结果 `FALLBACK_USED / 320k / wy`；最终文件 8,535,728 字节，音频负载 8,290,560 字节；标题/双艺术家/单 TPE1（`塞壬唱片-MSR/Adam Gubman`）/专辑艺术家/歌词 1,286 字/封面 242,395 字节全部独立核验通过（L1/L2/L4；L3 两项 skipped，报告标注"跳过"）。
- 结论：真实验证了"脚本虚标音质 → 文件级校验兜底 → 自动降级 → 标签与核验"。

### 4.2 桌面 UI 真实流程（GD 音乐台音源）
- 登录态恢复（`[netease] restored login userId=1357447670`），歌单 260 首加载；首曲「Whisper a Secret to Me」点击「下载」→ 对话框显示 5 个启用源有效档位交集（flac24bit/flac/320k/128k）与回退顺序 → 选择 flac24bit 入队。
- 结果：`[download] ... -> SUCCESS quality=flac24bit source=wy`；输出文件 `C:\Users\csy0109\Music\LXMusicM3\塞壬唱片-MSR, Adam Gubman - Whisper a Secret to Me [flac24bit].flac`（42,606,665 字节）。
- 下载页「核验报告」：`核验通过（通过 21，失败 0，跳过 2）`，跳过项明确为 `metaflac --list` / `ffprobe` 不在 PATH。
- 历史文件 `%APPDATA%\LXMusicM3\download-history.json` 已生成（1,406 字节，含任务状态/档位/源/文件名/路径）。
- 证据：`artifacts/p4-desktop-netease.png`、`p4-desktop-download-dialog.png`、`p4-desktop-downloading.png`、`p4-desktop-verify-report.png`、`p4-desktop-attempts.png`。

### 4.3 Android 真机真实流程（debug 包，PCT-AL10 / Android 10 / API 29）
- 网易云匿名搜索「Whisper」→ 首条结果点击「下载」→ 对话框交集档位选择 flac24bit → 入队；logcat：`[download] ... -> SUCCESS quality=flac24bit source=wy`。
- 文件：`/storage/emulated/0/Android/data/app.lxmusic.m3/files/Music/LXMusicM3/Able Heart - Whisper [flac24bit].flac`；核验报告 `核验通过（通过 21，失败 0，跳过 2）`（L3 跳过）。
- 证明 jaudiotagger 写标签、自写封面注入、独立解析器、L4 负载哈希在 Android API 29 真机上全部实际运行通过。
- 证据：`artifacts/p4-android-search.png`、`p4-android-download-dialog.png`、`p4-android-downloading.png`、`p4-android-verify-report.png`。

## 5. 验收条目对照

| P2 验收项 | 结果 | 证据 |
|---|---|---|
| 1 本地 HTTP：正常下载、HTML 自动降级、403/超时换档、全部耗尽 ALL_EXHAUSTED | 通过 | `DownloadEngineTest` 7 用例 |
| 2 下载请求无 Cookie + 统一 UA；元数据请求带登录 Cookie | 通过 | 本地 HTTP 断言 + P1 测试回归 |
| 3 声明 24bit 实际 16bit 三策略；声明 320k 实际 128k 检出 | 通过 | `mismatchPolicyThreeWays...`、`mp3Declared320kActual128k...`、`AudioValidatorTest` |
| 4 元数据失败与音频失败分别呈现；无 VIP/音质权限判断 | 通过 | 数据模型/UI 双通道 + 代码审查 grep 门禁（见下） |
| 5 标签基础写入后 jaudiotagger 正确读出；容器完整可解析 | 通过 | `TaggingPipelineTest` + 真实 FLAC/MP3 下载 |

红线 grep 门禁（`composeApp/src`）：
- `song/url`、`enhance/player/url` 等网易云音频接口：业务代码 0 处；不存在 VIP/账号音质权限判断（`vipType` 仅作为网易云账号元数据字段透传，不参与下载或音质逻辑）。
- 下载模块不引用 `NeteaseSession`/Cookie 注入；`OkHttpAudioFetcher` 无 `Cookie` 请求头构造。

## 6. 已知限制与说明

- 合成 MP3/FLAC 夹具用于确定性单元测试；真实音频的可播放性由 L4（音频负载哈希不变）+ 真实下载文件核验报告与设备端流程佐证；本机无 ffmpeg/metaflac/ffprobe，L3 在实际环境为 skipped（已如实标注，不计为通过）。
- `storage.keepFailedTemp` 默认 `false`：音频无效/校验失败临时文件默认清理；`TAG_VERIFY_FAILED` 无论该设置如何都保留原始下载文件（红线 5）。
- 不做断点续传；中断任务重启后标为 `CANCELLED` 可重新下载。
