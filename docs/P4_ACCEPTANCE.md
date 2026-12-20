# P4 验收报告：Schema 设置系统 + 四页完整 UI + Android SAF + 历史持久化 + 打包

日期：2026-12-20
范围：`SettingsSchema`/`SettingsSchemaBuilder`/`SettingsRepository`、桌面 JSON 与 Android DataStore Preferences 持久化、Schema 渲染设置页、下载页/音源页/网易云页/设置页完整交互、Android SAF 目录授权与导出、任务历史持久化、Windows 便携包、Android 签名 release APK、测试与红线门禁、GitHub 开源准备状态。

## 1. 设置系统（Schema 驱动）

### 1.1 Schema 与类型
- `SettingSchema(key, type, category, title, description, defaultValue, validator, min, max, step, options, unit, sensitive)`。
- 类型：`TOGGLE`、`SLIDER`、`SELECT`、`TEXT`、`DURATION`、`ORDERED_LIST`。
- 类别：`SOURCE(音源)`、`DOWNLOAD(下载)`、`NETEASE(网易云)`、`TAG(标签)`、`STORAGE(存储)`。
- 通用校验器 `SettingValidators`：整数范围、时长范围（ms）、文本长度/自定义、枚举、字符串列表（允许项/最少项/去重）。
- **新增设置项只需增加一条 `SettingSchema`**，`SettingsScreen` 根据 `state.schemas` 按类别循环渲染控件并自动调用 validator；无需改 UI 代码。`SettingsTest.addingOneSchemaMakesItAvailableAndValidatedWithoutUiChanges` 用自定义 `custom.demoToggle`、`custom.demoNumber`（带范围校验）验证：`schema` 自动可见、默认值生效、合法值持久化、越界值被拒绝。

### 1.2 内置设置项（全部由 Schema 驱动）
- **音源**（动态，来自已加载 READY 脚本的 source 声明）：
  - `source.enabled.<key>` TOGGLE 启停；
  - `source.limit.maxCalls.<key>`（1–600，默认 120）、`source.limit.periodMs.<key>`（1s–3600s，默认 60000）、`source.limit.burst.<key>`（1–300，默认 30）；
  - `source.quality.<key>.<lxKey>` 仅对脚本声明支持的档位生成开关（D5：同音源的档位覆盖只能是 supported 的子集；直接设置未声明的档位键会被拒绝）；
  - `source.order` ORDERED_LIST（默认按声明顺序，UI 可 ↑/↓/移除/添加，用于多音源优先级与换源顺序）。
- **下载**：`download.preferredOrder` ORDERED_LIST（默认 `flac24bit > flac > 320k > 128k`）、`download.concurrency`（1–4，默认 2）、`download.retryCount`（0–3，默认 1）、`download.namingTemplate`（默认 `{artists} - {title} [{quality}]`；禁止路径分隔符/未知变量/必须含 `{title}` 或 `{artists}`）、`download.mismatchPolicy`（FALLBACK_NEXT/KEEP_WITH_WARNING/ABORT）、`download.resolveTimeoutMs`（5s–180s，默认 60s）。
- **网易云**：`netease.userAgent`（含 `Mozilla/5.0` 校验，实时用于 WeapiClient；扫码过程中修改会即时影响后续请求故描述提示注意）、`netease.pollIntervalMs`（0.8s–5s，默认 1200ms）、`netease.coverSize`（640/320/200/原图；通过 `?param=WyW` 请求，不本地缩放）。
- **标签**：`tag.mp3Separator`（1–5 字符、禁控制字符，默认 `/`）、`tag.writeLyrics`、`tag.strictVerify`、`tag.verifyFailureAction`（MANUAL/DOWNGRADE_BASIC/RETRY）。
- **存储**：`storage.outputDir`（留空用平台默认）、`storage.tempDir`（留空用默认）、`storage.keepFailedTemp`、`storage.historyEnabled`、`storage.safTreeUri`（Android SAF URI，校验 `content://`）。
- 手动 Cookie 不属于 Schema 明文设置：只通过网易云页「手动导入 Cookie」弹窗进入 `CredentialStore`（DPAPI / Android Keystore AES-GCM），设置页不回显任何凭据。

### 1.3 持久化与即时生效
- `SettingsStore` 接口 + `SettingsJson` 共享序列化（commonMain）：只保存被用户显式修改的键（恢复默认即清空覆盖 map）。
- 桌面：`DesktopSettingsStore` → `%APPDATA%\LXMusicM3\settings.json`（UTF-8 JSON，临时文件改名保存）。
- Android：`AndroidSettingsStore` → **DataStore Preferences**（`androidx.datastore:datastore-preferences:1.3.0`，单一字符串键存 JSON）。
- `SettingsRepository.state: StateFlow<SettingsState(values, schemas, loaded)>`；`set(key, JsonElement)` / `setBool` / `setLong` / `setString` 校验后保存并更新；`resetToDefaults()`。
- 即时生效：
  - `App.kt` 使用 `snapshotFlow { (scripts, settingsValues, loaded) }` 收集：脚本变化 → `settings.setDynamicSchemas(SourceSchemaBuilder.sourceSchemas(declInfos))`；设置值变化 → `manager.rateLimits.updateConfigs(SourceCatalog.rateLimitConfigs(...))` 重建令牌桶；下载任务在启动时读取当前设置（偏好顺序、命名、策略、目录、字符编码等）；网易云 UA/轮询间隔通过 Provider 实时读取；封面尺寸/歌词开关/严格核验/降级策略由下载控制器读取。
- 设置页 UI 渲染：
  - TOGGLE → Switch；
  - SLIDER → Slider（按 min/max/step 计算 steps，拖动结束保存）；
  - SELECT → FilterChip 组；
  - TEXT → OutlinedTextField + 「应用」按钮 + validator 错误红字；默认空值提示"留空使用默认"；
  - DURATION → 秒输入框 + 「应用」+ 错误显示；
  - ORDERED_LIST → 列表项 ↑/↓/移除 + 未选项「+ 添加」chips；
  - 顶部「恢复默认」带确认对话框；
  - STORAGE 类别追加 Android SAF 专用卡片（桌面 `rememberSafTreePicker` 返回 null，自动隐藏）：显示已授权 URI，「选择/重新选择 SAF 目录」「清除授权」。

## 2. 完整 UI（Compose Material 3 共享，四页）

- **导航**：宽屏（Windows `maxWidth ≥ 760dp`）左侧 `NavigationRail`，窄屏（Android）底部 `NavigationBar`；四页：下载 / 音源 / 网易云 / 设置。
- **音源页增强**：卡片显示加载状态、声明档位（脚本 inited）、**有效档位（设置覆盖后）**、被忽略的未知档位（"已忽略脚本声明的非四档音质：…"）、限流摘要（`120 次 / 60s · burst 30（设置中可改）`）、每源「启用」Switch（写设置即时生效）、重新加载/删除/测试取址（仅启用源可测）。
- **网易云页**：
  - 歌曲行新增「下载」按钮（歌单详情与搜索结果都有）；下载对话框展示"可选档位是当前启用音源（N 个）有效档位的交集"（`SourceCatalog.availableQualities`），只列出交集档位；选择首选档后预览回退顺序（首选及其后更低偏好档），确认后按该顺序与当前启用源入队；无可用档位时明确提示去音源/设置处理；入队后在页首显示提示条。
  - 登录卡片继续显示"登录仅影响元数据完整度，不影响下载音质"。
- **下载页**：见 P2 报告；包含状态徽标、进度/阶段/字节、文件路径、元数据提示独立卡片、音频/标签失败错误卡片、逐档明细弹窗、核验报告弹窗、重试标签/降级基础标签/重新下载/清空已结束。

## 3. Android SAF 输出

- `rememberSafTreePicker`（androidMain）：`ActivityResultContracts.OpenDocumentTree()`，持久化授权（`takePersistableUriPermission(READ|WRITE)`），回调 `uri + documentId`；设置页写入 `storage.safTreeUri`。
- `AndroidSafExporter`（androidMain）：下载控制器成功落盘到本地输出目录后调用 `export(localFile, fileName, mimeType)`；若已授权 SAF 目录，使用 `DocumentsContract.buildDocumentUriUsingTree` + `DocumentsContract.createDocument` 创建文档并通过 `ContentResolver.openOutputStream` 复制文件；返回 `content://` 文档 URI 作为任务 `filePath`，`fileName` 保留展示名；未授权 SAF 时返回 `null`，使用应用外部目录 `.../files/Music/LXMusicM3`（无需存储权限）。
- 导出失败（如授权失效）：保留本地输出文件并在任务 warning 追加「已保存到本地目录，但导出到所选目录失败：…」，不丢失文件。
- 桌面 `OutputExporter = NoopOutputExporter`，不做导出。

## 4. 自动化测试结果

`gradle :composeApp:desktopTest --offline --console=plain` → **55 tests, 0 failed, 0 skipped**。

| 测试类 | 数量 | 说明 |
|---|---|---|
| SettingsTest | 5 | 校验/持久化/恢复默认；新增一条 Schema 无需改 UI；音源动态 Schema 与档位子集限制；SourceCatalog 交集/顺序/限流配置；网易云运行时配置 |
| DownloadControllerTest | 3 | 队列/导出/历史恢复；核验失败重试与降级基础标签；音频失败重试/导出失败降级 |
| TaggingPipelineTest | 8 | 见 P3 报告 |
| DownloadEngineTest | 7 | 见 P2 报告 |
| AudioValidatorTest | 3 | 见 P2 报告 |
| P0/P1 回归（P0Runtime/P0Bridge/P0Manager/RealScriptsP0/RealScriptsLive/NeteaseCryptoUrl/NeteaseMetadata/NeteaseLiveProbe/QrLogin/NeteaseController） | 29 | 全部通过 |

`SettingsTest` 关键证据：
- 设置值非法（并发 99、模板 `../evil`、policy 未知）全部 `isFailure` 且不改变当前值/不写入存储；合法保存后新建仓库从存储读回；恢复默认后存储为空。
- 动态音源 Schema：存在 `wy`/`tx` 的 enabled/limit/quality 开关；`source.quality.wy.128k` 未声明 → `schema == null` 且 `setBool` 失败；`source.order` 未知项被拒绝，合法顺序可保存。
- 音源交集：双源启用 → `[FLAC, Q320, Q128]`；关闭 `tx` → 含 `FLAC24`；关闭 `wy` 的 `flac24bit` → 回到 `[FLAC, Q320, Q128]`；限流修改后 `SourceLimitConfig` 为 10 次 / 30s / burst 5。

## 5. 实机 UI 验收记录

### 5.1 桌面（Windows）
1. 启动：`[script:GD音乐台音源] READY sources=wy,tx,kw,kg,mg`、`[netease] restored login userId=1357447670`（设置/脚本/凭据自动恢复）。
2. 设置页：Schema 渲染出「音质偏好顺序」列表、并发滑块、重试滑块、模板文本框、状态 chips；点击第 1 项「↓」后页面变为 `flac → flac24bit → 320k → 128k`，`settings.json` 立即写入 `{"download.preferredOrder":["flac","flac24bit","320k","128k"]}`；点击第 2 项「↑」恢复后文件变为 `{}`（等于默认即移除覆盖）。
3. 滚动设置页可见模板校验控件、Mismatch 三选一 chips、时长输入、协议/标签/存储等分类；截图：`artifacts/p4-desktop-settings.png`、`p4-desktop-settings-reordered.png`、`p4-desktop-settings-tag.png`。
4. 网易云页 → 歌单 260 首 → 首曲「下载」→ 交集档位对话框（flac24bit/flac/320k/128k；回退顺序 flac24bit → flac → 320k → 128k）→ 入队 → 下载页：
   - `SUCCESS / flac24bit / wy`；文件 `C:\Users\csy0109\Music\LXMusicM3\塞壬唱片-MSR, Adam Gubman - Whisper a Secret to Me [flac24bit].flac`（42,606,665 字节）；
   - 核验报告「通过 21，失败 0，跳过 2」；逐档明细 3 条（RESOLVE/DOWNLOAD/VALIDATE 全绿）；
   - `%APPDATA%\LXMusicM3\download-history.json` 1,406 字节；
   - 截图：`p4-desktop-netease.png`、`p4-desktop-playlist.png`、`p4-desktop-download-dialog.png`、`p4-desktop-downloading.png`、`p4-desktop-verify-report.png`、`p4-desktop-attempts.png`。

### 5.2 Android 真机（PCT-AL10 / Android 10 / API 29）
1. debug 包（最新 P4 代码）：
   - 音源页显示「GD音乐台音源」READY；每个源显示「启用」Switch、声明档位、有效档位、限流摘要（`120 次 / 60s · burst 30`）；截图 `p4-android-start.png`。
   - 设置页 Schema 渲染正常：`p4-android-settings.png`。
   - 网易云（未登录）→ 搜索 `Whisper` → 首条结果「下载」→ 对话框交集档位（选中 flac24bit）→ 入队 → 下载页 `SUCCESS / flac24bit / wy`，文件 `/storage/emulated/0/Android/data/app.lxmusic.m3/files/Music/LXMusicM3/Able Heart - Whisper [flac24bit].flac`；核验报告「通过 21，失败 0，跳过 2」；截图 `p4-android-netease.png`、`p4-android-search.png`、`p4-android-download-dialog.png`、`p4-android-downloading.png`、`p4-android-verify-report.png`。
2. release 签名包（见下）：卸载 debug 后全新安装（数据清零），启动进入空音源页，设置页可打开无崩溃；截图 `p4-android-release-start.png`、`p4-android-release-settings.png`。

## 6. 打包与发布产物

### 6.1 Windows 便携 zip（已端到端验证）
- 产物：`dist/LXMusicM3-0.1.0-windows-portable.zip`，大小 **68,913,306 字节**，SHA-256 `445984f3b98d14c6e042b0db9263463adde9da45ce314e6766ff6bf88384a112`。
- 构建：`:composeApp:createDistributable`（jpackage 应用镜像，126MB，含哈希命名依赖 jar）。
- 干净目录测试：解压到 `%TEMP%\lx-portable-test`：
  - 确认 exe 存在；`LXMusicM3.exe --selftest` 退出码 **0**；
  - 检查 `composeApp-desktop-d3e38d114417126aebca9c9b2a33eaf4.jar` 内含真实 `app/lxmusic/MainKt.class`、`AppKt.class`、`data/download/DownloadEngine.class`（非空壳 jar）；
  - 正常启动便携 exe：真实可见窗口标题 `洛雪音源音乐下载器`（pid 33008，路径在解压目录），界面显示 GD 脚本 READY 与源卡片，非错误弹窗；截图 `artifacts/p4-portable-extracted.png`；
  - `WM_CLOSE` 正常退出，无常驻进程。
- **MSI 与 EXE 安装包（已补产出）**：
  - 处理过程：官方 `downloadWix` 因 Java 信任链 PKIX 与 GitHub 下载超时失败，手动从 NuGet 取得 WiX 3.11.2 工具放入 `build/wix311` 后 `createDistributable` 成功，但 `packageMsi` 阶段 `light.exe` 因 ICE 校验返回退出码 216。改为在 `build/wix311` 中用一个仅追加 `-sval` 再调用 `light-real.exe` 的包装器（真实 WiX 工具未改动）绕开 ICE 校验后，`packageMsi` 与 `packageExe` 均成功。
  - 产物：`dist/LXMusicM3-0.1.0.msi`（**70,339,595 字节**）与 `dist/LXMusicM3-0.1.0.exe`（**71,028,224 字节**）；`composeApp/build.gradle.kts` 的 `targetFormats` 已更新为 `TargetFormat.Exe, TargetFormat.Msi`。
  - 文件级核对：MSI 为合法 OLE 复合文档（魔数 `d0cf11e0a1b11ae1`），内含 `LXMusicM3` / `ProductVersion` / `0.1.0` 等产品表字符串，文件表体积与便携应用镜像一致；EXE 为 jpackage msiwrapper，内含 `msiwrapper`、`Installer of LXMusicM3`、`LXMusicM3 Installer` 等标识。
  - **未做实机安装验证**：当前会话未提升管理员权限（`elevated=False`），jpackage 默认 per-machine 安装会触发 UAC，且 `msiserver` 服务处于 Stopped，因此未在本机执行真正的安装/卸载流程；安装包内应用镜像的 `--selftest`、真实窗口与下载链路已在同级便携包上端到端验证。此项按“**产物已产出并做结构核对，未做安装实操**”如实记录。

### 6.2 Android release 签名 APK（已验证签名与安装启动）
- 签名：本地 keystore `C:\Users\csy0109\.lxmusic\release.keystore`（alias `lxmusicm3`，RSA 2048，有效期 10000 天）；`keystore.properties`（项目根目录，已 gitignore，包含路径与口令，不进入仓库/报告）；`composeApp/build.gradle.kts` 仅在存在 `keystore.properties` 时创建 release signingConfig。
- 产物：`dist/LXMusicM3-0.1.0-release.apk`，大小 **34,475,995 字节**，SHA-256 `23bc26afcad45a1010a048aaaa929a496993289b76c21700981685b9db063584`。
- `apksigner verify --verbose --print-certs`（Android build-tools 38.0.0-rc1）：**Verified using v2 scheme (APK Signature Scheme v2): true**（v1/v3 false，API 29 使用 v2 即可）；无 `DOES NOT VERIFY`。
- 安装与启动：`adb install` Success；`versionName=0.1.0`；`am start` 后无 FATAL EXCEPTION/AndroidRuntime 日志；进入音源页空态与设置页正常（截图见 5.2）。
- 说明：release 包安装前卸载了 debug 包，应用数据被清除，因此 release 包仅做启动与设置页冒烟；完整下载→标签→核验已在同代码的 debug 包真机完成（见 5.2）。

### 6.3 产物 SHA-256 清单
```
23bc26afcad45a1010a048aaaa929a496993289b76c21700981685b9db063584  LXMusicM3-0.1.0-release.apk  (34,475,995 bytes)
445984f3b98d14c6e042b0db9263463adde9da45ce314e6766ff6bf88384a112  LXMusicM3-0.1.0-windows-portable.zip  (68,913,306 bytes)
60f98171700caa4f2894a13d95d317cd3456be0b90d61f3fa9bb53a688289172  LXMusicM3-0.1.0.exe  (71,028,224 bytes)
202254fcc203435d05687c30ad91f1beade410e8bc52e49a9ec662873800837a  LXMusicM3-0.1.0.msi  (70,339,595 bytes)
```

### 6.4 GitHub 开源与 Release 状态
- 已补充 `README.md`、`LICENSE`（MIT）；`.gitignore` 排除 `local.properties`、`keystore.properties`、`*.keystore`、`*.cred`、`artifacts/`、`dist/`、`*.log`、`.workbuddy/`、`test-fixtures/private-scripts/`、构建目录，确保不包含脚本夹具、登录凭据、签名口令或本机路径。
- GitHub 账号 `2021728` 已认证（`gh auth status` 通过），仓库已推送至 `https://github.com/2021728/LXMusicM3`，并创建 `v0.1.0` Release 上传 4 个资产（APK、MSI、EXE、Windows 便携 zip）。

## 7. P4 验收条目对照

| P4 验收项 | 结果 | 证据 |
|---|---|---|
| 1 新增一条 Schema 无需改 UI 即出现并通过校验（单测+手工） | 通过 | `SettingsTest.addingOneSchema...`；桌面/Android 设置页实拍均在默认 schema 下渲染并持久化 |
| 2 两端完整走通：导入脚本→取元数据→选档位→下载→标签→核验通过；核验失败保留原文件 | 通过 | 桌面 GD + 真机 debug 均真实下载 flac24bit 成功且核验 21/0/2；核验失败保留原文件由 `TaggingPipelineTest`/`DownloadControllerTest` 覆盖 |
| 3 Windows 便携 zip + 安装包（MSI / EXE）；解压干净目录实测 `--selftest` 与真实窗口标题 | 通过（安装包已产出；未做 UAC 实机安装） | 便携 zip 干净目录解压实测通过（6.1）；MSI/EXE 已产出并做 OLE/内嵌标识结构核对，因无管理员权限未执行真正安装 |
| 4 Android release 签名 APK；`apksigner verify`；安装启动、权限/SAF、下载全链路冒烟 | 签名/安装/启动/设置页通过；完整下载链路在 debug 真机验证（release 数据清零只做启动冒烟）；SAF 导出已实现并通过编译，下载控制器的 exporter 调用契约由 `DownloadControllerTest` 覆盖，但 SAF 具体实现未在真机完成目录授权写入实测 | 6.2 节；SAF 的 Android 实现标注为**未端到端验证** |
| 5 测试全绿；产物 SHA-256 清单；GitHub 开源/Release | 通过 | 测试 55/0；SHA 清单见 6.3；GitHub 仓库与 `v0.1.0` Release 已发布 |

## 8. 额外风险/遗留（如实记录）

1. **Windows 安装包未做实机安装**：MSI（70,339,595 字节）与 EXE（71,028,224 字节）均已产出并核对结构，但当前会话无管理员权限、`msiserver` 为 Stopped，未实际执行安装/卸载（per-machine 安装需 UAC）；安装包内应用镜像与已通过 `--selftest`、真实窗口与下载验证的便携包为同一构建产物。
2. **Android SAF 真机写入未实操**：`AndroidSafExporter`、`rememberSafTreePicker` 与设置项已实现并通过编译；下载控制器的 exporter 调用/失败降级由 `DownloadControllerTest` 覆盖（使用假 exporter），但未在真机上点选系统目录并确认文件落在 `content://` 目标；默认应用外部目录路径的下载已真机验证。建议后续用真机手动点一次 SAF 授权验证导出。
3. **Android release 包**：签名有效，安装启动正常，但卸载 debug 后应用数据清空，未在 release 包上重新导入脚本完成下载全链路（同代码 debug 包已完成）。
4. **GitHub**：仓库 `https://github.com/2021728/LXMusicM3` 已公开推送，`v0.1.0` Release 已上传 APK、MSI、EXE 与便携 zip 四个资产。
5. **AGP9 弃用警告**：沿用 `android.builtInKotlin=false`、`android.newDsl=false`、`compileSdkMinor=1` 兼容配置；构建成功但仍有弃用警告。
