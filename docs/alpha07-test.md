# alpha07：内置 FFmpeg 软件解码，DTS 音轨可播

## 这一版解决了什么

alpha06 的结论是“设备没有 DTS 解码器，因此 DTS 音轨标为不支持”。那个结论本身没错，
但它只是**当时技术选型下**的结论，不是设备能力的上限：Android 设备普遍不带 DTS
解码器，而 Media3 从来不随库发布 `media3-decoder-ffmpeg`，所以只走系统 MediaCodec
就必然放不了 DTS。

alpha07 改变的是这个前提——把 FFmpeg 软件解码接进来，DTS 不再依赖设备厂商。

## 依赖链路的实际代价（升级前先算清楚）

| 组件 | 之前 | 现在 | 为什么必须变 |
|---|---|---|---|
| `nextlib-media3ext` | 无 | `1.11.1-0.19.0` | 提供 `dca`(DTS)、`mlp`、`truehd` 软件解码 |
| Media3 | 1.6.1 | **1.11.1** | NextLib 的 POM 硬性依赖 1.11.1 |
| `compileSdk` | 35 | **36** | NextLib 与 Media3 1.11.1 的 AAR 都声明 `minCompileSdk=36` |
| AGP | 8.8.2 | **8.10.1** | compileSdk 36 需要 AGP 8.9+ |
| Gradle | 8.10.2 | **8.11.1** | AGP 8.10 需要 Gradle 8.11.1+ |
| Build Tools | 35.0.0 | **36.0.0** | 与 compileSdk 匹配 |

也就是说，引入一条 `implementation` 会连带升级 5 个构建组件。这不是可以只改一行依赖的事，
评估时要把这条链算进去。

> `minCompileSdk=36` 是逐版本验证过的：1.7.1~1.9.0 仍是 35，1.10.0 起全部变成 36。
> 想停在 compileSdk 35 就只能放弃 NextLib。

## 代码改动

**1. 播放器换渲染器工厂**（`RoomController.kt`）

```kotlin
private fun playerBuilder() = ExoPlayer.Builder(app,
    NextRenderersFactory(app)
        .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        .setEnableDecoderFallback(true))
```

`EXTENSION_RENDERER_MODE_ON` 的语义是**平台解码器优先、平台不支持时才用 FFmpeg**。
选它而不是 `PREFER`，是为了让硬件解码继续承担 AAC/AC-3 这类常见格式——软解更耗电，
没必要抢硬件的位置。

**2. 收紧安装包体积**（`app/build.gradle.kts`）

```kotlin
ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
```

NextLib 的 AAR 带 4 个 ABI 的 FFmpeg 原生库。真机都是 arm，x86/x86_64 只对模拟器有用：

| 配置 | APK |
|---|---|
| 保留 4 ABI | 73.0 MB |
| 只留 arm（本版） | **40.9 MB** |

**3. 修正已经变成错误的提示文案**

接入软解后，原来那套“设备没有 DTS 解码器”的说法会反过来误导人：

- 面板里的“系统音频解码能力” → 改为“平台音频解码能力”，并补一句“DTS/TrueHD 等缺失格式由内置 FFmpeg 解码”。
- 音轨不可用时的长提示：原来劝用户“换带 AC-3/AAC 的片源，或用支持 DTS 的电视/播放盒”，
  现在连内置解码器都失败，只可能是音轨封装损坏或不支持的 DTS 变体，文案相应改成排查音轨本身。
- 单测里对旧文案的断言同步改写，并**反向断言**不再出现“设备没有 DTS 解码器”——
  防止这段过时结论被悄悄改回来。

## 验证结果

| 项目 | 结果 |
|---|---|
| 单元测试 | **44 项全通过**（room-core 38 + app 6），0 失败 0 跳过 |
| Lint | 通过。仅 3 条版本类提示：targetSdk 35 可升、Gradle 有新版、x86_64 ABI 缺失（后两条均为预期） |
| APK | `0.1.0-alpha07-debug.apk`，40,905,894 字节 |
| sha256 | `0fe49a85199817d131a2b8a7d6190d1f838c3edea0439e1bdcac3bc7449973ce` |
| 签名 | `apksigner verify` 通过，CN=Android Debug，证书与前版一致（可覆盖安装） |

### 关键一验：dca 解码器确实在包里

README 说支持 dca 不算证据。实际从打出的 APK 里解出 `libavcodec.so`，检查两件事：

1. **FFmpeg 编译配置横幅**里确有 `--enable-decoder=dca`（同时有 mlp、truehd、ac3、eac3、ac4）：
   ```
   --enable-decoder=ac3 --enable-decoder=eac3 --enable-decoder=dca
   --enable-decoder=mlp --enable-decoder=truehd ...
   ```
2. **Java 侧的 MIME 映射**：反编译 `FfmpegLibrary` 确认 `audio/vnd.dts` 与
   `audio/vnd.dts.hd` 都映射到编解码器名 `dca`，且 `FfmpegLibrary.supportsFormat()`
   会先查 `ffmpegHasDecoder()` 再返回支持。

两个 ABI 的 `libavcodec.so` 都验过，裁剪 ABI 后 dca 仍在。
`NextRenderersFactory.buildAudioRenderers()` 也确实把 `FfmpegAudioRenderer` 加进了渲染器列表。

## 许可证：这一版从“无许可证”变成 GPL-3.0

NextLib 是 **GPL-3.0**，链接进 APK 后整包必须以 GPL-3.0 分发。已补：

- `LICENSE`（GPL-3.0 全文）
- `licenses/GPL-3.0.txt`
- `licenses/THIRD-PARTY.md`（依赖清单、合规边界、NextLib 随包携带的 7 个原生依赖许可证）

合规要点：以 AAR 二进制方式链接、**未修改** NextLib 源码、完整提供对应源码。若日后修改
NextLib，必须在仓库内以 GPL-3.0 公开修改版。分发 APK 时必须带上上述三个文件。

## 仍需真机确认

单元测试和字节级检查都无法证明“声音真的出来了”。以下必须在真机验：

1. 用带 DTS 音轨的 MKV 选 DTS 音轨，确认有声音、口型对得上（不是无声或杂音）。
2. 切回 AAC 音轨，确认走的是硬解（`CC` 面板 + 系统解码器占用），没有意外全部软解。
3. 双机同房：房主用软解播 DTS 时，房间进度同步、拖动、观众端音频是否正常。
4. ASS/SSA 字幕：NextLib 也带 libass，确认内嵌字幕渲染没有变化。

## 已知取舍

- **包体从 15.5 MB 涨到 40.9 MB**：这是软解的原生库成本，无法用 R8 或资源压缩消除。
- **软解耗电高于硬解**：DTS 音轨的解码在 CPU 上完成，长片播放时热量和耗电会上升。
- **x86 模拟器不再支持**：`abiFilters` 已裁掉 x86/x86_64，在模拟器上装会失败。需要调试时
  临时去掉该过滤即可。
- **GPL-3.0 不可逆**：一旦对外分发这一版，后续版本也必须保持 GPL-3.0。若要换回宽松许可证，
  只能移除软解。
