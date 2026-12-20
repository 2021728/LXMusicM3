# v0.1.2 功能更新与验证记录

日期：2026-12-20

## 改动内容

1. **歌单复选框 + 下载选中歌曲**
   - 歌单详情每首歌曲行左侧新增复选框；头部新增「下载选中歌曲（N 首）」按钮（未选中时禁用）与「全选 / 取消全选」。
   - 点击后弹出与单曲/整单一致的档位选择对话框（并集档位、偏好回退顺序），确认后仅把勾选的歌曲批量加入下载队列。
   - 选中状态按歌单 id + 曲目数重置，使用行索引定位，兼容歌单内重复歌曲；受影响的 `BatchDownloadDialog` 重构为通用批量请求（标题/歌单名/歌曲列表），同时服务「一键下载歌单」与「下载选中歌曲」。

2. **下载完成后立即清理临时目录**
   - 每个下载任务使用独立临时目录 `<tempRoot>/<taskId>/`；`DownloadEngine` 的 `.part` 改为任务内固定名称 `dl-<uid>-<quality>.part`。
   - `DownloadController.runTask` 的 `finally` 中，任务成功 / 不可续传失败 / 核验失败后立即清理该任务临时目录（核验失败按红线仅保留原始下载文件的单文件，删除标签副本等其余文件）；`clearFinished` 也整目录清理；`retryTagging` 成功后立即清理。
   - 启动 `initialize()` 时清扫不属于历史任务/断点/保留文件的遗留临时文件（含旧版本遗留的 `dl-*`、`*.tagwork.*`、`*.cover.tmp`）。
   - 设置 `storage.keepFailedTemp` 默认值改为 `false`（默认任何失败也不留临时文件；用户显式开启时才保留失败校验临时文件；成功始终清理）。

3. **断点续传（HTTP Range）**
   - `OkHttpAudioFetcher.open(url, timeoutMs, rangeStart)`：当任务临时目录存在已有 `.part` 时发送 `Range: bytes=<size>-`；服务器返回 `206` 时校验 `Content-Range` 并追加写入（`appendingSink`），进度按完整文件总长度显示；服务器忽略 Range 返回 `200` 时自动覆盖重下；返回 `416` 或无法校验的 `206` 时自动退回从头下载。
   - `OkHttpAudioTransfer.saveTo`：流中断/取消时**保留**已写入的 `.part` 断点；写满后校验实际字节数与 `Content-Length` 一致；206 响应跳过 HTML 文本嗅探（正文从文件中间开始）。
   - `DownloadEngine`：网络/超时/5xx 失败保留 `.part`；同档重试自动带 Range 续传；任务终态 `ALL_EXHAUSTED` 且仍有断点时返回 `resumable = true`；确定性文件名保证同一任务重试复用断点。
   - 跨重启续传：任务开始时将 `ResumeState`（Song、偏好顺序、来源及有效档位）随任务历史落盘（`DownloadTaskState.resumeState`）；应用被杀后重启，`initialize()` 恢复运行时上下文，把未完成任务标为可续传的「已中断」，下载页按钮显示「继续下载（断点续传）」，点击后重新取址并对残留 `.part` 发起 Range 续传；成功后清空 `resumeState` 并清理临时目录。核验失败任务的续传上下文也会保留，重启后仍可重试标签。

## 验证

- **自动化测试**：`gradle :composeApp:desktopTest --offline --console=plain` → **60 tests, 0 failed, 0 skipped**（新增 4 个）：
  - `DownloadEngineTest.resumesPartialDownloadWithHttpRange206`：预置半截 `.part` → 请求头 `Range: bytes=<half>-`、响应 206、DOWNLOAD 记录「断点续传：复用 … 字节」、最终文件标签正确、无 Cookie/统一 UA、成功后临时目录为空。
  - `DownloadEngineTest.serverIgnoringRangeFallsBackToFullOverwrite`：服务器忽略 Range 返回 200 → 自动覆盖重下成功、临时目录为空。
  - `DownloadEngineTest.interruptedStreamKeepsPartialAndAutoRetriesWithRange`：首次响应声明完整长度但只发一半后断流 → 保留断点，同档重试自动带 Range 收到 206 续传成功，临时目录为空。
  - `DownloadControllerTest.interruptedTaskRestoresFromHistoryAndResumesWithRangeThenCleansTemp`：构造「下载中」历史 + 续传上下文 + 半截 `.part` → `initialize()` 恢复为可续传已中断任务 → `retryTask` 发出 `Range: bytes=<split>-` → SUCCESS、清空 `resumeState`、任务临时目录被删除。
- **真实联网回归**：`RealPipelineLiveTest`（`-Dlx.live=true`）通过：聚合脚本取址成功，脚本虚标 flac 实际返回 MP3 被文件级校验识别并降级到 320k，真实下载 8.29MB 后标签/封面/歌词核验通过。
- **桌面实机（Windows UI 自动化）**：歌单 260 首显示复选框；勾选前两首后按钮变为「下载选中歌曲（2 首）」并可用；点击弹出「下载选中歌曲 / 将把所选 2 首歌曲全部加入下载队列」对话框且档位并集/回退顺序正常。截图：`artifacts/r012-desktop-playlist.png`、`r012-desktop-checked.png`、`r012-desktop-selected-dialog.png`。
- **Android 真机（PCT-AL10 / API 29，debug 包）**：匿名解析 260 首歌单，勾选两首后按钮显示「下载选中歌曲（2 首）」；点击弹出「将把所选 2 首歌曲全部加入下载队列」对话框。截图：`artifacts/r012-android-playlist.png`、`r012-android-checked.png`、`r012-android-selected-dialog.png`。
- **打包产物（v0.1.2）**：
  - `dist/LXMusicM3-0.1.2-release.apk`：34,541,531 字节，SHA-256 `b1e3decca1871d9d4f89e8de48b8b76f5a73cb5aeda6ae52dcb0b44294d9a880`；`apksigner` v2 签名通过；真机卸载 debug 后全新安装启动成功，`versionName=0.1.2 / versionCode=3`，无 FATAL。
  - `dist/LXMusicM3-0.1.2-windows-portable.zip`：68,967,168 字节，SHA-256 `877af48750d3e5d40a99e568503be6eb6b66887f05b89eb428a1c2ac2fcb9287`；干净目录解压后 `LXMusicM3.exe --selftest` 退出码 0。
  - `dist/LXMusicM3-0.1.2.exe`：71,077,376 字节，SHA-256 `c6481062024fccd527c6c244b1badc24b07209c1e0cfe387e3dff34d41e331db`。
  - `dist/LXMusicM3-0.1.2.msi`：70,388,747 字节，SHA-256 `9aa61e5ff79f96b56a161d58545c428ab2581160527a168a3925205af4740f61`。
  - 与之前版本一致，MSI/EXE 已做结构核对但当前会话无管理员权限未执行 UAC 安装；便携 zip 已解压自检。

## 说明与限制

- 断点续传依赖音源服务器支持 `Range`；不支持 Range 的源会自动从头重下（仍能成功，只是不复用断点）。
- 断点续传验证使用本地 HTTP 服务器对 206/200/416/断流场景做确定性测试，并在控制器层验证跨重启恢复；未在真实公网 CDN 上人为中断进程做手动续传演练。
- 鉴权/标签安全红线不变：核验失败仍保留原始下载文件并支持重试或降级基础标签；成功或不可续传失败后才清理临时目录。
