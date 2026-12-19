# P1 验收报告：网易云 WEAPI 元数据 + 扫码登录

日期：2026-12-20
范围：元数据客户端（账号 / 歌单 / 歌单详情 / 搜索 / 歌曲详情 / 歌词）、歌单链接解析、扫码登录状态机、手动 Cookie 导入、加密凭据存储、网易云页面 UI。

## 1. 红线自查

| 红线 | P1 落实情况 |
|---|---|
| 音频 URL 只来自洛雪脚本 | 网易云数据层只调用元数据接口，不含任何 `song/url` 等音频地址请求 |
| 元数据接口仅用于元数据 | 账号、歌单、歌单详情、搜索、歌曲详情、歌词；不参与下载链路 |
| 仅影响元数据完整度 | 页面与登录弹窗均写明「登录不影响下载音质」 |
| 不向脚本暴露 Cookie / 凭据 | P1 不向脚本传递任何网易 Cookie；凭据只在网易云模块与 CredentialStore 中使用 |
| `MUSIC_U` / `__csrf_token` 不进日志 | 日志仅出现 `QR login success userId=...` / `restored login userId=...`；已核对运行日志与凭据文件 |

## 2. 模块与实现

### 2.1 WEAPI 加密
- `WeapiCrypto`：固定密钥双 AES-128-CBC + RSA（无填充，指数 65537）；`encSecKey` 严格 **256 位 hex**。
- 与 OpenSSL 参考向量逐字节一致；随机参数 30 次均为 256 hex。

### 2.2 NeteaseMetadataClient
- 固定 UA（`LxHttpDefaults.USER_AGENT`，两端一致），每个请求带时间戳参数 `_t`，带 `Referer: https://music.163.com/`。
- 已登录时注入 `MUSIC_U` / `__csrf` Cookie；未登录匿名请求可获取歌曲详情、封面、歌词。
- 接口：
  - `/weapi/w/nuser/account/get`（匿名返回 `profile: null`，控制器据此判断）
  - `/weapi/v1/user/playlist`（我的歌单）
  - `/weapi/v6/playlist/detail`（歌单详情；测试歌单 `2081075687` 返回 260 首）
  - `/weapi/cloudsearch/pc`（搜索；旧路径 `/cloudsearch/get/web` 实测 50000005 已弃用）
  - `/weapi/v3/song/detail`（歌曲详情）
  - `/weapi/song/lyric`（歌词 + 翻译）
- `Song` 保留完整 `musicInfo` 原始 JSON、`durationMs`、封面、歌词、`albumArtist` 等字段。
- 修复 JSON `null` 被渲染成 `"null"` 的问题。

### 2.3 歌单链接解析（`PlaylistUrlParser`）
- 支持 `music.163.com/#/playlist?id=`、`music.163.com/playlist?id=`、`y.music.163.com/m/playlist?id=`、`music.163.com/m/playlist?id=`、`music.163.com/playlist/<id>` 等形态。
- 对 `song` / `album` / `artist` 等非歌单链接明确拒绝并给出提示。

### 2.4 扫码登录（`QrLoginClient` + `NeteaseController`）
- 建码：`POST /weapi/login/qrcode/unikey`，payload `{type:1, csrf_token:""}`。
- 轮询：**`POST /weapi/login/qrcode/client/login`（无 query）**，加密 body `{key, type:1, csrf_token}`；间隔 **1.2s**。
- 请求头：固定 `Cookie: os=pc; appver=3.1.17` 前缀 + 全程累积的 `NMTID` / `__csrf` / `__csrf_token`。
- 状态处理：`801` 等待 / `802` 已扫待确认 / `800` 过期 / `803` 成功 / `8821` 风控引导手动导入 Cookie。
- `803` 同时读取响应 `Set-Cookie` 与响应体 `cookie` 字段；取到 `MUSIC_U` 后**先调用 `account` 校验 `profile` 非空**，再加密保存。
- 二维码内容只在内存中用于本地 Canvas 绘制，不写日志、不落盘。
- 手动导入 Cookie 弹窗作为 8821 / 风控降级入口，同样校验 `account.profile`。

### 2.5 凭据存储（`CredentialStore`）
- 桌面：**Windows DPAPI**（JNA `Crypt32Util`），密文写入 `%APPDATA%\LXMusicM3\session.cred`。
- Android：**Android Keystore AES-GCM** 加密后存储。
- 登出即清除凭据并清空会话。

### 2.6 网易云页面 UI（`NeteaseScreen.kt`）
- 登录卡片：头像/昵称/UID、退出登录、状态提示。
- 扫码对话框：`Canvas` 绘制二维码、等待/已扫/过期/失败状态、重新生成。
- 手动 Cookie 导入弹窗。
- 三个标签：**我的歌单**（含曲目数，点击进入歌单详情，260 首完整展示）、**链接解析**、**搜索**。
- 歌单详情：封面/名称/创建者/曲目数/歌曲列表（艺术家、专辑、时长）。
- 歌词弹窗：先加载提示，随后显示完整 LRC 与翻译；失败归为「元数据获取失败」。
- 登录说明文案明确「登录仅影响元数据完整度（歌单、歌词、封面），不影响下载音质；音频地址仍只由音源脚本返回」。

## 3. 测试结果

`gradle :composeApp:desktopTest --offline` → **28 tests, 0 failed, 0 skipped**

| 测试类 | 数量 | 覆盖 |
|---|---|---|
| NeteaseCryptoAndUrlTest | 2 | WEAPI 固定向量、256 hex、链接解析与拒绝非歌单链接 |
| NeteaseMetadataClientTest | 1 | 未登录/已登录账号、歌单、详情、搜索、歌曲详情、歌词、请求头与时间戳 |
| QrLoginClientTest | 5 | 建码、801/802/803/800 状态机、803 从响应体取 cookie、8821 失败 |
| NeteaseControllerTest | 6 | 803 校验失败不落盘、成功后保存并恢复、登出清理、8821 引导手动导入、凭据恢复 |
| NeteaseLiveProbeTest | 1 | 真实网络探测（默认仅离线测试运行时也会执行断言结构） |
| P0 相关回归测试 | 13 | 沙箱、桥接、限流、脚本管理、三个真实脚本加载 |

真实联网探测（`-Dlx.live=true`）：测试歌单 `2081075687` 返回 260 首；首曲 `Whisper a Secret to Me` 详情/歌词/翻译正常；`account` 匿名返回 `null`；真实扫码成功后打印 `[netease] QR login success userId=1357447670`。

## 4. 实机验证记录

### 4.1 桌面（Windows）
1. 真实扫描二维码并在手机确认后：日志出现 `[netease] QR login success userId=1357447670`；`%APPDATA%\LXMusicM3\session.cred` 生成（1094 字节，DPAPI 密文头 `01000000d08c9ddf...`，文件不含明文 `MUSIC_U` / `__csrf`）。
2. 彻底结束进程后重新启动：日志 `[netease] restored login userId=1357447670`，自动进入「我的歌单」，账号卡片显示「十载高风起 / UID 1357447670」。
3. 打开「十载高风起喜欢的音乐」：260 首加载完整。
4. 打开首曲歌词弹窗：显示完整 LRC 与制作信息。
5. 运行日志未出现 `MUSIC_U=` / `__csrf_token=` 明文。

截图：
- `artifacts/p1-desktop-restored-login.png`（重启后恢复登录 + 我的歌单）
- `artifacts/p1-desktop-restored-playlist.png`（260 首歌单详情）
- `artifacts/p1-desktop-restored-lyrics-ok3.png`（歌词弹窗）
- `artifacts/p1-desktop-qr-dialog-fixed.png`（修复后的扫码二维码）
- `artifacts/p1-android-search.png`（Android 真机搜索）

### 4.2 Android 真机（PCT-AL10 / Android 10 / API 29）
- 最新含 P1 与修复后扫码参数的 debug APK 已安装成功。
- 页面切换、搜索、歌单展示在真机上验证通过（`p1-android-search.png`、`p1-android-netease.png`）。

## 5. 过程中发现并修复的问题

1. **扫码登录返回 803 但没有 `MUSIC_U`**：原指引写的 `type=3` + query 传参会被服务端当作「授权成功」但不返回登录 Cookie。已改为与旧项目实测一致的 `type=1` 且 `key` 放在加密 body 中，同时保留响应头与响应体 `cookie` 双路读取。修复后真实扫码一次成功。
2. **搜索接口 50000005**：`/weapi/cloudsearch/get/web` 对当前参数返回错误，已换为 `/weapi/cloudsearch/pc`，真实搜索正常。
3. **歌单描述中的 JSON null 显示为字面量 `"null"`**：已修正字符串取值逻辑。
4. **多实例窗口重叠干扰自动化点击**：验证时发现前一次 `:run` 的窗口进程在 Gradle 退出后仍残留，导致点击命中旧窗口。已清理后单实例复验；残留原因是验证脚本强杀而非应用逻辑（最终通过 `WM_CLOSE` 正常退出时 Gradle `BUILD SUCCESSFUL`）。

## 6. 下一步（P2）

- 回退下载引擎（偏好顺序交集、逐档尝试、轻量预检、独立记录实际源与档位）。
- AudioValidator：MP3 帧头/比特率估算，FLAC STREAMINFO 魔数与位深交叉校验。
- 下载任务历史与 Metadata 获取失败 / 音频下载失败分开提示。
