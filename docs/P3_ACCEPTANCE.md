# P3 验收报告：多艺术家 / 歌词 / 封面 + 独立核验 L1–L4 + 事务性标签

日期：2026-12-20
范围：`TagWriter`（jaudiotagger 文本 + 自写字节封面）、`TagFormat` 纯 Kotlin 解析器（L2）、`JaudiotaggerTagBackend`（L1 回读）、`ProcessExternalTagTools`（L3 metaflac/ffprobe）、`AudioFingerprint`（L4 音频负载哈希）、`TaggingPipeline` 事务与失败保留、`TagVerifier` 分层核验、核验失败 UI 操作。

## 1. 红线自查

| 红线 | 实现与验证 |
|---|---|
| 标签写入后必须独立核验 | 核验分层 L1/L2/L3/L4；L2 纯 Kotlin 解析与 L4 音频负载哈希为必通过项；L1 jaudiotagger 回读辅助（严格模式要求通过）；禁止"只用 jaudiotagger 回读" |
| 核验失败不得覆盖原始下载文件 | `TaggingPipeline` 始终只在副本（`<name>.tagwork.<ext>`）写入；通过才移动到输出目录；失败清理副本与注入临时文件，原始下载文件字节不变；`DownloadControllerTest` 断言保留文件与原始下载逐字节一致 |
| 封面不依赖 `javax.imageio` | MP3：自写 `Id3CoverInjector` 在 jaudiotagger 写完文本标签后重建 ID3v2 头并追加单个 APIC（FrontCover=3），v2.3 帧长普通大端 int32、v2.4 syncsafe，清除旧 APIC；FLAC：自写 `METADATA_BLOCK_PICTURE` 结构字节 + base64 写入 Vorbis Comment |
| `qualitys` 不可信 | P2 的 `AudioValidator` 与 P3 核验共同兜底；核验只读最终文件，不信任写入层自报 |
| 不静默覆盖/不冒充 L3 | 外部工具不可用时 L3 检查记录 `skipped=true, passed=null` 与原因；不把跳过计入通过 |

## 2. 标签写入（P3 完整能力）

### 2.1 MP3（`JaudiotaggerTagBackend.writeMp3` + `Id3CoverInjector`）
- 保留已有 ID3v2 主版本：已有 `ID3v24Tag` → 新建 `ID3v24Tag`；否则新建 `ID3v23Tag`（v2.2 也升级为 v2.3）。
- 使用全新标签对象覆盖写入（自动清理旧字段/旧封面，不会叠加）：`TITLE`、`ARTIST`（**单个 TPE1 帧**，值内用设置的分隔符连接，默认 `/`）、`ALBUM_ARTIST`（默认第一艺术家/`Song.albumArtist`）、`ALBUM`、`LYRICS`（USLT）。
- 封面：`Id3CoverInjector` 读取写入后的 ID3v2 头，按版本遍历帧（v2.3 普通 int32 长度、v2.4 syncsafe），**跳过/重建旧 APIC**，追加 1 个 `APIC` 帧：encoding=0、MIME 串（`image/jpeg`/`image/png`）、pictureType=3、空描述、图片字节；重写 header 与音频尾部（音频负载字节原样保留）。
- jaudiotagger 的 `setEncoding` API 实际抛出 `UnsupportedOperationException("Not Implemented Yet")`（实测发现），已移除该调用；使用库默认编码路径，经中文标题/艺术家/歌词往返测试确认编码正确。
- 临时副本文件名必须保留扩展名（`.tagwork.mp3/.flac`），否则 jaudiotagger `AudioFileIO` 报 `No Reader associated with this extension:tmp`（实测发现并修复）。

### 2.2 FLAC（`JaudiotaggerTagBackend.writeFlac`）
- 新建 `VorbisCommentTag`（替换旧 tag，清理旧注释与旧图片）：
  - `TITLE`、`ALBUM`、`ALBUMARTIST`、`LYRICS`；
  - **每个艺术家一条重复的 `ARTIST` 字段**（`addField("ARTIST", artist)`，不合并、不覆盖）。
- 封面：`METADATA_BLOCK_PICTURE` Vorbis comment，值为 `buildPictureBlock(pictureType=3, mime, "", imageBytes)` 的标准 Base64（`Base64Codec` 纯 Kotlin 实现，无换行）。PICTURE 结构：pictureType(4 BE)、mimeLen+mime、descLen+desc、width/height/depth/colors 16 字节、dataLen(4 BE)+data。
- 用 `FlacTag(vc, emptyList())` 替换并 `AudioFileIO.write` 落盘。实测 jaudiotagger 3.0.1 能保留重复 ARTIST 注释，且 L1 回读可读到 2 条。

## 3. 独立核验 `TagVerifier`

| 层 | 实现 | 严格/非严格行为 |
|---|---|---|
| L1 | `JaudiotaggerTagBackend.readBack` → 读取容器、标题、专辑、专辑艺术家、TPE1 帧数（MP3）/ARTIST 条数（FLAC）、歌词 | 缺失/失败时：严格模式记失败；非严格模式记 skipped；不作为唯一通过依据 |
| L2 | `TagFormat.readId3` / `readFlac` 纯 Kotlin 解析：ID3v2.2/2.3/2.4 帧长按版本解析、TPE1 帧计数与分隔符值、USLT 解码、APIC 图片字节；FLAC 元数据块与 Vorbis Comment 逐条解析、ARTIST 条数与内容、METADATA_BLOCK_PICTURE/PICTURE 解码 | 必过：容器可解析、标题/专辑/专辑艺术家、MP3 仅 1 个 TPE1 且值等于 `artists.joinToString(separator)`、FLAC `artistEntryTexts == artists`、歌词 snippet 包含、封面唯一/类型 3/MIME 规范化匹配/字节完全一致 |
| L3 | `ProcessExternalTagTools`（PATH 查找 `metaflac`/`ffprobe`，超时保护）：FLAC `metaflac --list` 校验 ARTIST/TITLE；`ffprobe` 校验容器 | 工具存在则执行并断言退出码/内容；不存在必须记为 `skipped` 并记录原因；不参与通过判定。桌面端注入，Android 端同样记录 skipped |
| L4 | `AudioFingerprint` / `TagFormat.fingerprint`：写前/写后对比音频负载区间（MP3：ID3v2 之后到 ID3v1 之前；FLAC：全部元数据块之后到文件尾）SHA-256；FLAC 额外比对 STREAMINFO 34 字节摘要；写后容器可重新解析 | 必过：容器不变、音频负载 SHA-256 一致、FLAC STREAMINFO 摘要一致 |

- `VerificationReport`：`passed = 无失败 && L2 通过 && L4 通过`；`summary()` 列出通过/失败/跳过数量及每条非通过明细。真实桌面与 Android 下载报告的均为「通过 21，失败 0，跳过 2」。

## 4. 事务性写入 `TaggingPipeline`

流程：
1. 读取原始下载文件并计算 `AudioFingerprint`（解析容器失败直接 `WriteFailed`）。
2. 复制为工作副本 `<downloaded>.tagwork.<mp3|flac>`；任何 `.tmp` 残留由 `finally` 清理。
3. `backend.write` 在工作副本写标签；异常 → 删除副本 → `WriteFailed`（原始文件保持不变）。
4. L1 回读（异常仅记录为不可用）→ `TagVerifier.verify` 核验副本。
5. 核验失败 → 删除副本/注入临时文件 → `VerifyFailed`；原始下载文件保留，不写输出目录。
6. 核验通过 → `NamingTemplate.uniqueName` 计算唯一文件名（重名 ` (1)` 后缀）→ 优先 `atomicMove`，不支持时 copy+delete 回退 → 成功后可删除原始下载文件。

`DownloadEngine` 的失败处理：
- `TAG_VERIFY_FAILED`：保留 `retainedTempPath`（原始下载文件）与 `verifyReport`；UI 提供「重试标签」与「降级基础标签（标题+艺术家+专辑，仍必须核验通过）」；`tag.verifyFailureAction` 可设 `MANUAL`（默认）、`DOWNGRADE_BASIC`（自动降级重试）、`RETRY`（自动完整重试一次）。

## 5. 自动化测试结果

`TaggingPipelineTest`：**8 tests, 0 failed**

| 测试 | 验证点 |
|---|---|
| `mp3MultiArtistSingleTpe1CoverAndLyricsPassIndependentVerification` | 中文多艺术家：TPE1 帧数=1 且值 `周杰伦/费玉清`；TPE2=第一艺术家；歌词含 LRC；APIC 1 张、type=3、MIME=image/jpeg、字节一致；L1/L2/L4 全通过；成功后清理原始临时文件，无 `.tmp` 残留 |
| `flacRepeatedArtistEntriesAndCoverRoundTrip` | FLAC24 真实 STREAMINFO 24bit：独立解析 `artistEntryTexts == ["塞壬唱片-MSR","Adam Gubman"]`（条数==艺术家数）、ALBUMARTIST、LYRICS、METADATA_BLOCK_PICTURE base64 往返字节一致；jaudiotagger L1 也能读回 2 条 ARTIST |
| `id3v24KeepsVersionAndRewritingCleansOldFieldsAndCover` | 输入含 ID3v2.4 时写后仍为 v2.4（syncsafe 帧长）；二次写入已含旧标签/旧封面的文件后 TPE1 仍 1 帧、APIC 仍 1 张且为新封面（不叠加） |
| `flacRewritingCleansOldCommentsAndCover` | FLAC 重复写入：旧艺术家/旧封面被清理，新封面唯一且字节一致 |
| `brokenWriterIsDetectedAndOriginalFileIsUntouched` | 假 Writer 故意写错标题并丢掉一个艺术家 → `VerifyFailed`；L2 存在失败项；原始文件写前写后**逐字节相同**且音频 SHA-256 不变；输出目录为空；工作目录无 `.tmp` |
| `corruptingWriterLeavingTruncatedWorkCopyKeepsOriginalIntact` | 假 Writer 截断工作副本音频负载 5000 字节且 L1 不可用（非严格模式）→ L4 容器/负载哈希仍判失败，原始文件逐字节不变 |
| `externalToolsSkippedOrPassedAreRecordedHonestly` | 工具不可用：L3 两项 `skipped=true, passed=null` 且有原因；假工具可用且输出匹配：L3 两项 `passed=true, skipped=false` |
| `audioPayloadHashStableAcrossMp3AndFlacTagging` | MP3 与 FLAC 写标签+封面后音频负载 SHA-256、音频字节长度、FLAC STREAMINFO 摘要前后完全一致 |

补充：`AudioValidatorTest` / `DownloadEngineTest` 中真实 MP3/FLAC 文件经 `TaggingPipeline` 写入后由 L2 独立验证通过；`DownloadControllerTest` 覆盖 UI 等价的「重试标签/降级基础标签」状态流转。

## 6. 真实文件验证

- **桌面真实 FLAC24**（GD 源，42,606,665 字节，`塞壬唱片-MSR, Adam Gubman - Whisper a Secret to Me [flac24bit].flac`）：
  - 核验报告弹窗：`核验通过（通过 21，失败 0，跳过 2）`；跳过项 `[L3] metaflac --list（metaflac 不在 PATH 中）`、`[L3] ffprobe（ffprobe 不在 PATH 中）`。
  - 截图：`artifacts/p4-desktop-verify-report.png`、`p4-desktop-attempts.png`。
- **桌面真实 320k MP3**（聚合源 flac 虚标自动降级场景，8,535,728 字节）：独立解析标题、双艺术家单 TPE1（`塞壬唱片-MSR/Adam Gubman`）、专辑艺术家、1,286 字歌词、242,395 字节封面全部匹配。
- **Android 真机真实 FLAC24**（Able Heart - Whisper，API 29 debug 包）：核验报告同样 `通过 21，失败 0，跳过 2`，证明 jaudiotagger 3.0.1 + 自写注入器在 Android 上实际可运行（无 `javax.imageio` 依赖），native 核验路径没有崩溃或回退。
  - 截图：`artifacts/p4-android-verify-report.png`。

## 7. 验收条目对照

| P3 验收项 | 结果 | 证据 |
|---|---|---|
| 1 FLAC 写后独立解析器 ARTIST 条数==艺术家数；MP3 仅 1 个 TPE1 且分隔符正确 | 通过 | 单测 + 真实文件解析 |
| 2 封面 APIC/PICTURE 字节往返一致；无 `javax.imageio` 依赖（Android 实机验证） | 通过 | `TaggingPipelineTest` + Android 真机 21 项核验通过 |
| 3 破坏写入 → 核验失败；原始下载文件 SHA-256/大小完全未变；无 `.tmp` 残留 | 通过 | `brokenWriter...`、`corruptingWriter...`、`DownloadControllerTest` |
| 4 已有旧标签/旧封面重复写入不叠加 | 通过 | ID3v2.4/FLAC 二次写入测试 |
| 5 Windows 上 `metaflac/ffprobe` 存在/不存在两种情况都能正确执行或跳过；不把跳过当通过 | 通过 | 真实环境 skipped；假工具测试 passed/skipped 字段区分；报告显示跳过明细 |

## 8. 已知限制

- 本机未安装 `metaflac`/`ffprobe`，因此 L3 在实际机器上是 skipped（已如实显示）；其执行逻辑使用 `ExternalTagTools` 假实现单测验证。
- 合成音频夹具的"可播放性"由容器结构 + 负载哈希保证；真实下载文件通过完整解析与标签核验，未使用外部解码器进行听感验收。
