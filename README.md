# 🎬 视频播放室 · Android

> 同一局域网里，和朋友一起看片。房主手机就是服务器，不依赖外网。

`0.1.0-alpha08` 调试版支持同一局域网共看本地 MP4/MKV 和 DLNA 片源，并内置 FFmpeg 软件解码，可播放 DTS/DTS-HD/TrueHD 音轨。房间同步播放、暂停、拖动、换片、聊天和时间轴弹幕；音轨和字幕由各设备独立选择。`alpha08` 与 `alpha07` 功能一致，用于验证自动发版流水线。

- 📦 安装包：[Releases 下载 alpha08](https://github.com/lanling175/video-room/releases/tag/v0.1.0-alpha08)（Android 8.0 / API 26 起，调试签名，约 39 MB）
- ⚖️ **许可证：GPL-3.0**（引入 NextLib 软解所致）。详见 [第三方组件与许可证](licenses/THIRD-PARTY.md)
- 📝 验证记录与真机步骤：[alpha07 DTS 软解](docs/alpha07-test.md) · [alpha06 DTS 结论与提示位置](docs/alpha06-test.md) · [alpha05 DTS 说明与表情](docs/alpha05-test.md) · [alpha04 音轨、字幕与 HDR](docs/alpha04-test.md)
- 🧭 项目设计：[MVP 设计 1.1](docs/mvp-design-v1.1.md)

## ✨ 功能一览

| | 功能 | 说明 |
| --- | --- | --- |
| 📺 | **本地视频** | 房主选 MP4 或 MKV 建房；观众在「附近房间」加入，无需预存视频。房主手机通过 HTTP Range 供流，不依赖外网，也不会转码。 |
| 📡 | **视频应用投屏** | 房主点「接收视频应用投屏并开房」，在支持 DLNA 的视频应用中选择界面上显示的设备名。收到可直连片源后开房，默认跟随投屏端控制；可点「房主接管」，不切断原始视频流。 |
| 🖥️ | **全屏** | 轻点视频显示控制栏，点全屏图标进入横屏。全屏时控制栏默认隐藏；轻点视频显示退出全屏图标，再点画面隐藏。也可按返回键退出全屏。 |
| 👆 | **手势** | 有播放控制权的房主向右滑快进、向左滑快退，松手后同步到房间。左半屏上下滑调当前窗口亮度，右半屏上下滑调本机媒体音量。 |
| 💬 | **聊天与弹幕** | 在房间页的「聊天与弹幕」面板发送，全屏时轻点视频后打开「聊天」。输入框旁的表情按钮可分四组插入 72 个表情，插入在光标处，有选区则替换；聊天上限 200 字符、弹幕上限 60 字符，放不下时不会静默丢弃。普通聊天即时显示，弹幕按当前视频的播放进度滚动，可在本机关闭弹幕显示。 |
| 🎧 | **音轨与字幕** | 轻点视频 → `CC`。可选择内嵌音轨和字幕、关闭字幕，或导入 2 MiB 以内的本机 SRT、VTT、ASS/SSA。导入字幕可调整字号和时差（每次 0.5 秒，最多 ±30 秒），仅在本机显示，不发送给其他观众。音轨解码优先用系统 MediaCodec，系统不支持的格式（DTS、DTS-HD、TrueHD 等）由内置 FFmpeg 软件解码；只有当内置解码器也打不开某条音轨时，该行才会标注原因。 |
| 🌈 | **杜比与 HDR** | `CC` 面板显示当前片源格式、屏幕报告的 HDR 类型和平台报告的音频解码能力；平台缺失的 DTS/TrueHD 由内置 FFmpeg 兜底。能否实际输出 Dolby Vision、HDR 或 Atmos 取决于片源、设备和输出路径；应用不做 SDR 转 HDR 或立体声转 Atmos。 |
| 🔢 | **版本** | 房间协议 `4`（`alpha04` 起）。因此 `alpha04`～`alpha08` 可互通，但 `alpha04`/`alpha06` 没有软解，遇到 DTS 只能提示不支持；建议两端统一装 `alpha08`。`alpha01`～`alpha03` 协议为 `1`～`3`，不能混用。 |

## 📥 下载

仓库已公开，Releases 链接无需登录即可打开下载。

各版本调试包已发布到 GitHub Releases：

| 版本 | 说明 | Release |
| --- | --- | --- |
| `0.1.0-alpha08` | 与 alpha07 功能一致，验证自动发版 | [v0.1.0-alpha08](https://github.com/lanling175/video-room/releases/tag/v0.1.0-alpha08) |
| `0.1.0-alpha07` | 内置 FFmpeg 软件解码，DTS/DTS-HD/TrueHD 有声 | [v0.1.0-alpha07](https://github.com/lanling175/video-room/releases/tag/v0.1.0-alpha07) |
| `0.1.0-alpha06` | 仅系统 MediaCodec，DTS 等格式标「本机不支持」 | [v0.1.0-alpha06](https://github.com/lanling175/video-room/releases/tag/v0.1.0-alpha06) |

三个包都由 GitHub Actions 从对应标签的提交重新构建，签名一致可互相覆盖安装。房间协议均为 `4`，但建议两端装同一版本，避免音轨能力判断不一致。

### 🔐 发布资产校验值（由 GitHub 记录的摘要）

- `video-room-0.1.0-alpha08-debug.apk`：40,905,894 字节，`sha256:a1116cd6b09cd68094bb0dd5d8d6ac79471e0aa077edb1bf0129c68afd11c0b2`
- `video-room-0.1.0-alpha07-debug.apk`：40,905,894 字节，`sha256:7b89810dc4d9624321b85160e8aec8d757cee152f829f0ca7dab44121c187a0d`
- `video-room-0.1.0-alpha06-debug.apk`：15,508,404 字节，`sha256:233a035e730eb7bbb515929933e2b9d4c6fc5f99b65889d14920844e90bc8bee`

> 💡 注意：CI 每次构建的字节不一致（时间戳、签名块等），所以上述摘要以下载到的文件计算结果为准；若不一致，请以 Releases 页面标注的摘要为准。

### 🚀 自动发版

`main` 推送后，`Android CI` 会读取 `app/build.gradle.kts` 的 `versionName`，若远端没有对应 `v<versionName>` 标签，就自动打标签、创建 Release 并上传 APK 与 `SHA256SUMS.txt`；若 Release 已存在则只跑构建不再发版。发版说明可放在 `release-notes/<versionName>.md`（可选）。

## 🛠️ 构建

配置 JDK 17、Android SDK Platform 36 和 Build Tools 36.0.0，在本目录运行：

```sh
./gradlew :room-core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
```

`app/` 包含 Compose 界面、Android NSD、Media3 播放和文件选择；`room-core/` 包含房间协议、Range 服务、进度校正、DLNA 接收与 JVM 测试。Gradle 原始 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。

### ⚙️ GitHub Actions 自动构建

仓库包含 `.github/workflows/android.yml`：推送到 `main` 或发起 PR 时自动跑单元测试、Lint 并生成调试 APK；`main` 每次构建的 APK 可在 Actions 运行记录页的 **Artifacts** 下载（名称 `video-room-debug-apk-<run_number>`）。推送 `v*` 标签（例如 `git tag v0.1.0-alpha07 && git push origin v0.1.0-alpha07`）时，APK 还会自动挂到对应的 GitHub Release。

`dist/` 已加入 `.gitignore`，安装包不入库，统一走 CI 产物或 Releases。

## ⚠️ 当前边界

仅在可信局域网使用调试版。每房最多 4 位观众，设备兼容性、实际并发及同步误差仍待真机验证。DLNA 不是镜像投屏，仅接收各端都能访问的 HTTP(S) MP4/HLS 片源；公网片源需各设备联网，应用不转发视频或登录凭据，也不支持 DRM 或依赖特殊请求头的片源。聊天和弹幕只保留房间内的近期记录，关房后清空。暂未提供系统分享选片、手动直链入口、前台播放服务和房间密码；房间协议未加密。
