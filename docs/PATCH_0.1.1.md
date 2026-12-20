# v0.1.1 修复与验证记录

日期：2026-12-20

## 改动内容

1. **可选档位改为并集**：`SourceCatalog.availableQualities` 从多个启用音源的 `effectiveQualities` 求交集改为求并集（仍按用户偏好顺序排序、仍剔除未知档位）。网易云歌曲下载对话框与一键下载歌单对话框提示文案同步改为「并集」；`SettingsSchema` 中相关描述同步更新。
2. **一键下载歌单**：
   - 歌单详情头部新增「一键下载歌单（N 首）」按钮，打开与单曲下载一致风格的档位选择对话框（显示并集档位与回退顺序）。
   - `DownloadController.enqueueMany(songs, preferredOrder, sourceChoices)` 一次批量创建任务、仅一次状态更新与历史持久化，按歌单顺序 FIFO 执行。
   - 修复下载调度器并发超发隐患：改为用调度器私有的 `launched` 待启动集合 + 非 QUEUED 运行任务计数，确保 `download.concurrency` 严格生效，批量入队不会一次性启动全部任务。
3. **音源界面启用开关无效修复**：
   - 根因：`App.kt` 用 `snapshotFlow { settings.state.value ... }` 监听 `StateFlow`，但 `StateFlow` 不是 Compose Snapshot 状态，`snapshotFlow` 不会在其变化时重新发射，导致脚本加载后从未生成动态音源 Schema（`source.enabled.*`、`source.quality.*`、限流项）。开关点击调用 `settings.setBool` 因「未知设置项」失败且结果被忽略，界面读取默认值始终为 true。
   - 修复：改用 `combine(manager.state, settings.state)` + `distinctUntilChanged()` 监听脚本列表/设置值/loaded，重建动态 Schema 并即时更新限流配置（过滤仅 schemas 变化的重复发射避免自触发循环）。
   - `ScriptsScreen.SourceRow` 改为直接从收集到的 `settingsValues` 计算启用状态、有效档位与限流展示，保证开关随状态实时刷新；保存失败时显示错误横幅而非静默忽略。
   - 顺带修复 `P0RuntimeTest.timersAndBufferAndCryptoUtilitiesWork` 在机器负载下偶发超时（定时器测试改为轮询等待 interval 计数达标）。

## 验证

- **自动化测试**：`gradle :composeApp:desktopTest --offline --console=plain` → **56 tests, 0 failed, 0 skipped**（新增 `DownloadControllerTest.enqueueManyAddsAllSongsOnceAndRunsInPlaylistOrder` 验证批量入队与并发=1 时的执行顺序；`SettingsTest` 更新为并集断言：wy 四档 + tx 三档 → 并集四档；禁用 wy 的 flac24bit 且 tx 禁用时仅剩三档；重新启用 tx 仍为三档）。
- **Windows 桌面实机（UI 自动化点击）**：
  - 音源页点击 wy「启用」开关 → 开关视觉关闭、「测试取址」禁用、`%APPDATA%\LXMusicM3\settings.json` 写入 `{"source.enabled.wy": false}`、日志 `[settings] source.enabled.wy updated`；再次点击恢复启用后 `settings.json` 回到 `{}`。
  - 网易云歌单「十载高风起喜欢的音乐」260 首 → 显示「一键下载歌单（260 首）」→ 对话框显示并集档位四档与回退顺序 `flac24bit → flac → 320k → 128k`。截图：`artifacts/fix-desktop-switch-off.png`、`fix-desktop-playlist.png`、`fix-desktop-batch-dialog.png`。
- **Android 真机（PCT-AL10 / Android 10 / API 29）debug 包**：
  - 导入 GD 脚本后点击 wy 开关 → 开关关闭、测试取址禁用、logcat `[settings] source.enabled.wy updated`；截图 `artifacts/fix-android-switch-off.png`。
  - 未登录匿名解析歌单 `2081075687`（260 首）→ 显示「一键下载歌单（260 首）」→ 对话框显示 5 个启用源并集档位与 260 首提示；截图 `artifacts/fix-android-batch-dialog.png`。
- **打包产物（v0.1.1）**：
  - `dist/LXMusicM3-0.1.1-release.apk`：34,508,759 字节，SHA-256 `6d9cfd9c179988f78b9e35005be6838fca951c258c41a73f2aed0252d0c9bb9f`；`apksigner` 验证 v2 签名通过；真机卸载旧 debug 后安装启动成功，`versionName=0.1.1 / versionCode=2`，无 FATAL。截图 `artifacts/fix-android-release-start.png`。
  - `dist/LXMusicM3-0.1.1-windows-portable.zip`：68,926,643 字节，SHA-256 `8c792e1b564a7752d5cb55bcd5a180bc7851584a238f14d494498c36e83c9e44`；解压到干净目录 `LXMusicM3.exe --selftest` 退出码 0。
  - `dist/LXMusicM3-0.1.1.exe`：71,040,512 字节，SHA-256 `11768b0493c8bf7e67312c81d4027e2c1cc4a034c1f4e6a8501d84cbf906dcfe`。
  - `dist/LXMusicM3-0.1.1.msi`：70,351,882 字节，SHA-256 `64c4ab412445223f78d11ecea40927811dd0a5d824888af315acf6441920637d`。
  - 安装包同样未在当前无管理员权限环境执行 UAC 实机安装（与 0.1.0 说明一致）；便携 zip 已完成解压自检。
