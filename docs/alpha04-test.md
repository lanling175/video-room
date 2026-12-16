# 视频播放室 · alpha04 验证与真机验收

- 调试包：`dist/video-room-0.1.0-alpha04-debug.apk`（Android 8.0 / API 26 起）。
- 版本号 `0.1.0-alpha04`，versionCode `4`，房间协议 `4`。房主和观众均需更新；不能与 alpha03 及更早版本混用。
- SHA-256：`6a1f7ec33bb6a149243a75e46e81ec8b28214b93ac9b2b9387f40b1a971a6f3d`。

## 已验证

| 检查 | 结果 |
| --- | --- |
| `:room-core:test` | 30 项 JVM 测试通过，0 失败、0 跳过。覆盖字幕编码、读取上限、重叠字幕和时差，及本地 MKV 的 MIME、HTTP GET/HEAD/Range 和房间快照。 |
| `:app:assembleDebug` | 离线构建通过。 |
| `:app:lintDebug` | 0 问题。 |
| APK 校验 | 包名、版本、v2 签名、ZIP 对齐和 SHA-256 验证通过；调试签名与 alpha03 一致。 |

复用了已有的离线 Gradle 和 Android SDK，未新增依赖，未清理共享缓存。保留旧版 APK 和构建报告。JVM 测试在容器内执行；未接入 Android 真机，尚未验收 UI、实际音视频输出或双机 Wi-Fi 播放。

## 追加回归：用实际媒体替代测试字节

- 样片包：[video-room-alpha04-test-fixtures.zip](../dist/video-room-alpha04-test-fixtures.zip)，157475 字节，SHA-256 `027ce1c97188162692d530059e136f5c1e5572674d2997b18d622eadbe0e8912`。含 8 秒 SDR MKV（VP8、两条 Opus 音轨、两条中英内嵌字幕）和 5 个外置字幕文件（UTF-8／GB18030／带 BOM 的 UTF-16LE SRT、VTT、ASS）。这些是合成的测试素材，不含 HDR 或杜比编码。
- 离线重跑 `:room-core:test --rerun`，31 项通过，0 失败、0 跳过。Ktor 在回环地址对实际 MKV 提供 GET、HEAD、Range，两名测试观众收到相同的 4.2 秒暂停锚点。断线成员旧地址失效，重连取得新地址并恢复原片源及进度，另一名观众仍可取流。5 个外置字幕样本均通过本项目的格式、编码和读取测试。此处没有用 Android 文件提供器、NSD 或实际 Wi-Fi。
- 浏览器实测解析 320×180 视频并在跳到 4.2 秒后解码出不同画面，加载了 4 条外置 VTT 字幕；容器解析另确认两条内嵌字幕及 8 个索引点，Opus 解码核对两条音轨约为 440 Hz 和 880 Hz。这不等同于 Android 上的轨道切换、字幕渲染或音频输出验收。
- 样片由 `python3 tools/generate_alpha04_fixtures.py` 生成，使用 Pillow 的 WebP 编码和 `libopus.so.0`，不需要下载；Gradle 直接读取 `room-core/src/test/resources/fixtures/`，不依赖 Python。此次只增补测试和样片，未修改或重打 APK，原 SHA-256 校验通过。

## 真机验收（待执行）

1. 两台设备都装 alpha04，连到允许互访的同一 Wi-Fi。保留 Wi-Fi、断开外网（必要时关闭移动数据）。解压样片包，房主选 `alpha04-multitrack.mkv` 建房，观众从「附近房间」加入，观众设备无需拷贝 MKV。房主暂停并拖到约 4.2 秒，确认两端回到同一位置，再验证换片并用普通 MP4 回归一次。
2. 分别在竖屏和全屏轻点视频 → `CC`。两端各自选择不同的音轨或内嵌字幕，验证自动选择、关闭字幕，以及选择不会改变另一台设备的音轨或字幕。房间进度应继续同步。
3. 一台设备选择本机 SRT、VTT、ASS/SSA，至少测试一份 UTF-8 和一份 GB18030 中文字幕。确认文件不会传给另一端，能跟随播放、暂停和来回跳转。将延迟设为 `+0.5 秒`，确认字幕晚出现；再测试归零和调整字号。ASS 的排版、字体和动态特效不保证与原样一致。
4. 尝试读取超过 2 MiB 或没有有效字幕的文件，确认显示错误提示。短暂断开 Wi-Fi 后用同一片源重连，再由房主换片，分别检查同片源保留和换片清除本机字幕的行为。
5. 用已知的 PQ 或 HLG、Dolby Vision、杜比音轨样片测试。在 `CC` 面板核对片源与系统报告的能力；实际 HDR 或 Atmos 输出应以设备或外接音响的输出状态为准，不能仅凭面板判断。用普通 H.264/AAC SDR 片源做对照。设备不支持相关格式时，可改选兼容音轨或使用兼容片源。

回归既有 [全屏与手势](alpha03-test.md) 及 [DLNA 投屏](alpha02-test.md) 场景。DLNA 仍使用可直连的 MP4/HLS，不会转发 MKV 或替观众转码。
