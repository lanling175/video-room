# 第三方组件与许可证

本项目自身以 **GPL-3.0** 分发（见仓库根目录 `LICENSE`）。原因是 alpha07 起引入了
GPL-3.0 的软件解码库，整包必须跟随同一许可证分发。

## 软件解码：NextLib Media3 Extensions

| 项目 | 说明 |
|---|---|
| 坐标 | `io.github.anilbeesetti:nextlib-media3ext:1.11.1-0.19.0` |
| 来源 | <https://github.com/anilbeesetti/nextlib> |
| 许可证 | **GNU GPL-3.0**（全文见 `licenses/GPL-3.0.txt`） |
| 作用 | 为 Media3 提供 FFmpeg 软件解码器，补足系统 MediaCodec 缺失的格式 |

引入它解决的问题：Android 设备普遍没有 DTS（dca）解码器，Media3 也从不随库发布
`media3-decoder-ffmpeg`。没有它时，带 DTS 音轨的片源在音轨列表里只能显示
“本机不支持”，无法切换。接入后由内置 FFmpeg 解码，DTS、DTS-HD、TrueHD、MLP 均可播放。

### 链接方式与合规边界

- 以 **AAR 二进制依赖**方式链接，`NextRenderersFactory` 作为 Media3 的
  `RenderersFactory` 实现被调用。
- 依据 GPL-3.0 第 6 条，本仓库**完整提供对应源码**（本项目源码 + 上方 NextLib 仓库地址），
  并附许可证全文，满足源码可得性要求。
- 本项目未修改 NextLib 源码；如需修改，必须在仓库内以 GPL-3.0 公开修改后的版本。
- 分发 APK 时必须同时提供 `LICENSE`、`licenses/GPL-3.0.txt` 与本说明。

## NextLib 随包携带的原生依赖

AAR 的 `assets/native-dependencies/` 内含以下组件的许可证文本，构建时打包进 APK，
请勿在裁剪资源时删除：

`expat-2.8.4`、`fontconfig-2.16.0`、`freetype-2.14.1`、`fribidi-1.0.16`、
`harfbuzz-14.4.0`、`libass-0.17.5`、`libunibreak-7.0`

其中 FFmpeg 部分编译时启用了 `--enable-version3`，与 GPL-3.0 一致。

## AndroidX / Kotlin / Ktor 等

其余依赖均为 Apache-2.0 或同等级宽松许可证，与 GPL-3.0 兼容，不改变本项目自身的
分发义务。

## 体积影响

软件解码以原生库形式提供，仅保留真机需要的 `arm64-v8a` 与 `armeabi-v7a` 两个 ABI
（`app/build.gradle.kts` 的 `abiFilters`），debug 包约 39 MB。若移除 x86/x86_64
过滤，体积会增至约 73 MB。
