# 视频播放室 Android MVP 设计方案

- 版本：1.1
- 状态：阶段 A 本地共看链路已实现；[双机断外网真机验收](stage-a-test.md)待进行
- 日期：2026-12-09

## 1. 产品目标

让同一 Wi-Fi 或手机热点中的 Android 用户无需云账号或外网服务，通过房主创建房间、观众自动发现并加入，一起观看房主选定的视频、同步播放、聊天和发送时间轴弹幕。

首版规模目标为 1 位房主 + 4 位观众。先保证断外网时本地视频共看可用；公网直链为按设备独立拉取的可选能力，并明确标记“需联网”。

## 2. 首版范围和验收目标

### P0：局域网本地视频共看

- SAF 选择器选择本地视频。
- 系统分享入口接收应用分享的视频 URI。
- 房主 HTTP Range 服务按需向观众提供视频字节。
- NsdManager/mDNS 自动发现房间。
- WebSocket 同步播放状态、成员、聊天和弹幕。
- Media3 ExoPlayer 播放。
- 首批优先保证 MP4 容器、H.264 视频、AAC 音频。

### 后续阶段

1. **P1：网络直链**：粘贴或分享可直接播放的 MP4/M3U8；所有客户端自行访问原始来源。每名观众独立报告可用性。
2. **P2：DLNA DMR**：房主设备接收 URI 投屏，默认跟随投屏端，房主可以接管控制但不停止投屏方会话。
3. **P3：HOST_RELAY**：首版不实现。需要实际、明确且获授权的源站需求后再评估；不得转发 DRM 内容或暴露成员无权使用的凭据。

不在首版范围：云端服务、账号系统、跨网房间、房主迁移、P2P 互传、在线视频平台集成、通用防盗链代理、完整 HLS 代理、所有容器/编码兼容承诺。

## 3. 技术架构

房主手机作为单房间权威节点：

```text
SAF / 系统分享
       │
       ▼
房主 RoomHost
  ├─ NSD 房间广播
  ├─ HTTP Range 媒体服务（带会话 Token）
  └─ WebSocket 房间状态、播放控制和实时消息
       ▲                                    │
       │ 加入与控制                         │ 按需取流
       ▼                                    ▼
观众 RoomClient ───────────────────── Media3 ExoPlayer
```

多个独立房间可在同一局域网并存。首版每台设备同时主持一个房间；房间状态、视频流、聊天和弹幕彼此隔离。使用房主作为权威节点，客户端缓冲和短暂离线不暂停其他观众。

### 建议技术栈

- Kotlin、Jetpack Compose + Material 3
- ViewModel + StateFlow
- Jetpack Media3 ExoPlayer
- NsdManager/mDNS 服务发现
- HTTP Range 本地供流
- WebSocket 控制、聊天和弹幕
- Room 或 DataStore 保存少量偏好设置
- Ktor CIO 或经核实适合 Android 生命周期的轻量内嵌 HTTP/WebSocket 实现（库待项目初始化时评估）

## 4. 片源模型与分发策略

入口统一映射为一份 `RoomSource`；UI、播放器、同步、聊天和弹幕不按入口复制实现。

建议模型：

```text
RoomSource
  contentId           稳定的房间内容身份
  title               展示名称
  mimeType            媒体类型
  streamKind          PROGRESSIVE | HLS
  delivery            HOST_RANGE | CLIENT_DIRECT | HOST_RELAY
  durationMs          可空；未知或直播可为空
  isLive              直播标记
  seekable            当前来源是否可拖动
  sourceGeneration    每次更换内容递增
```

`HOST_RELAY` 只保留模型扩展位，首版不提供实现。媒体授权 Token、临时访问 URL 更新属于传输细节；刷新不应改变 `contentId`、清空弹幕或重置播放进度。

### 4.1 本地 SAF 文件和系统分享：HOST_RANGE

- SAF 通过系统文档选择器选择内容，保存可持久化的 URI 读取授权（provider 支持时）。
- 分享接收 `ACTION_SEND`、`ACTION_SEND_MULTIPLE` 和适用的 `ACTION_VIEW`，读取 `EXTRA_STREAM`/URI/MIME 并立即验证授权。
- Android `content://` Provider 不保证返回可随机读取的文件描述符，也不一定知道文件长度。建房时探测内容长度及 seek 能力：
  - 支持随机读取且长度已知：标记 `seekable=true`，支持 Range 和拖动。
  - 不支持随机读取、描述符来自 pipe 或长度未知：提供明确提示，用户确认后导入应用私有缓存，再提供 Range；拒绝导入则不作为支持可拖动来源。
- 对文件内容使用唯一 `contentId` 访问，不暴露目录或任意文件路径。分享收到后不能假定临时授权会覆盖稍后启动的后台服务；尽早打开并持有有效文件句柄，或确认复制到私有缓存完成后再开房。
- HTTP 支持 `bytes=a-b`、`bytes=a-`、`bytes=-n`；成功范围返回 `206`、`Content-Range` 和一致的 `Content-Length`，越界返回 `416` 及 `Content-Range: bytes */length`。无 Range 请求可返回 `200`。各请求不能共用相互影响的文件游标。
- 端口默认尝试 `8737`，若占用就绑定动态临时端口；实际端口通过 NSD/二维码发布。

### 4.2 网络直链：CLIENT_DIRECT（P1）

- 先支持普通渐进式 MP4 和常见 HLS 播放列表；Media3 支持范围和设备兼容性需按依赖版本与真机验证。
- 房间同步分享稳定 `contentId` 和来源描述；可访问性由每位观众的播放器独立检测。
- 房间及播放页清楚标注“需联网”。某台设备打不开时只向该设备显示错误，不阻塞其他人，也不伪报全房失败。
- 需要登录、Cookie、Referer、User-Agent 特殊头、IP 会话绑定的源首版提示“不支持”，不向其他观众发送凭据。DRM 来源不接入。
- 首版不探测或绕过源站防盗链，不实现上游代理。

### 4.3 DLNA DMR（P2）

- App 在房主手机上实现 DMR 接收端：通过 SSDP 广播服务，公开设备描述并实现适用的 AVTransport 控制接口。它与 NSD/mDNS 房间发现是两套协议。
- 默认“跟随模式”：将投屏端 Play/Pause/Seek 作为房间权威命令，全房跟随。房主选择“接管”后，房间改由房主控制，但不主动 Stop 原投屏会话。
- URI 可能只在发送端本机可访问、没有 Range 或随发送端退出而失效；接入时先验证可访问性。由于首版没有代理作回退，不满足多端直连条件的 URI 不承诺全房可看。
- DLNA 不等于 Miracast 屏幕镜像，也不意味着支持电视厂商私有投屏协议。范围和实际兼容性必须在独立阶段验收。

### 4.4 系统分享

- 通过受支持的 Android Intent 接收视频 URI；检查 MIME、大小、授权和是否具有随机访问能力。
- 分享的 HTTP/HTTPS 文本仅当解析为合法链接后进入直链确认流程。普通文本不得直接被解释为 URL 或创建房间。
- 不支持的视频、撤销的授权或无法安全持续读取的 URI 必须给出具体错误，不意外暴露任意文件。

## 5. 服务发现、加入与会话安全

### NSD/mDNS

- 注册自定义 TCP 服务类型 `_vroom._tcp.`。
- 服务 TXT 记录放置最小发现元数据：房间 ID、协议版本、房间展示名、房主昵称及是否加锁；不要放密码、媒体 Token 或其他秘密。
- NsdManager 解析服务地址及实际端口；房间 HTTP 仅提供展示所需的基本详情，不返回播放快照、片源地址或凭据。
- NSD 发现失败时提供带局域网地址和短时加入 Token 的二维码/链接作为备用。AP 隔离会阻止设备互连，二维码不能绕过隔离。

### 推荐入房时序

1. 客户端发现服务并读取最低限度的房间信息。
2. 用户选择房间，客户端建立 WebSocket 并发送 `JOIN`，携带适用的加入凭据。
3. 房主完成准入校验，在处理房间状态的同一个串行队列里先将完整 `ROOM_SNAPSHOT` 放入该成员的发送队列，再把成员纳入实时更新广播。快照包含协议版本、当前片源、播放进度锚点和版本；成员专属取流描述只发给该成员。
4. 客户端收到快照后开始准备播放器，同时继续接收更新并保留最新权威状态。播放器准备好后应用最新状态，不等待播放器就绪才消费 WebSocket 消息。
5. 对当前房间丢弃旧播放版本；断线重连重新鉴权、接收最新快照，不重放断线期间的播放命令。

避免先 GET 播放快照再建立 WebSocket，否则两者之间发生的换片或暂停可能丢失。同一连接还必须由同一发送队列保持顺序，不能仅依赖 WebSocket 本身有序。

### 安全基线

- 每个房间随机 roomId、随机 joinToken；Token 至少 128 位随机数；支持可选房间密码。
- 媒体 Token 绑定房间、内容及成员会话，支持轮换/撤销，不写访问日志，不进入 mDNS TXT 记录。
- 服务仅访问当前获授权的 `contentId`，按需绑定当前局域网接口，不向网络公开整个文件系统。
- 限制同房连接数为 4 名观众，限制消息长度、弹幕频率、并发 Range 流和单连接带宽。
- 聊天、播放控制和踢人分别检查房间角色权限。房主是首版唯一播放权威；观众仅能调本地音量及弹幕显示。
- Android 局域网/多播权限需按最终 `targetSdk` 和正式文档逐版本确认；只请求真实使用所需权限。首版明文 HTTP/WS 仅用于可信局域网；密码和 Token 控制加入和访问，不提供传输加密，也不能防止同网窃听。

## 6. 实时协议及播放状态

WebSocket 用版本化 JSON 或 Protocol Buffers；首版在验证易调试性和包体后选定一种，不同时维护两套。所有客户端消息均有 `protocolVersion`；破坏性变更提升协议版本并明确拒绝不兼容客户端。

### 房间快照与播放锚点

```json
{
  "type": "ROOM_SNAPSHOT",
  "protocolVersion": 1,
  "roomId": "random-id",
  "stateVersion": 42,
  "sourceGeneration": 7,
  "source": {
    "contentId": "content-id",
    "title": "Movie",
    "streamKind": "PROGRESSIVE",
    "delivery": "HOST_RANGE",
    "mimeType": "video/mp4",
    "durationMs": 5400000,
    "isLive": false,
    "seekable": true
  },
  "deliveryInfo": {
    "url": "http://host:8737/s/<opaque-token>"
  },
  "playback": {
    "playing": true,
    "positionMs": 125430,
    "playbackSpeed": 1.0,
    "updatedAtMonotonicMs": 831240
  }
}
```

示例字段名为协议草案，不是已实现 API。单调时钟值只在房主设备上有意义，不能直接与观众本机的 elapsedRealtime 起点相减。观众需要根据 WebSocket ping/pong 往返样本估算房主与本机的时间偏移；房主事件携带 anchor 和发送基准。更换片源后 `sourceGeneration` 与 `stateVersion` 均递增。

### 核心事件

- `ROOM_SNAPSHOT`：加入/重连时的完整状态。
- `SOURCE_CHANGED`：片源与 generation 更新。
- `PLAYBACK_STATE`：播放、暂停、seek、倍速及新锚点。
- `MEMBER_JOINED` / `MEMBER_LEFT`：成员列表变化。
- `CHAT_MESSAGE`：普通即时消息。
- `DANMAKU_MESSAGE`：含 `contentId` 与视频 `positionMs` 的时间轴消息。
- `PING` / `PONG`：心跳、延迟估算和断线检测。
- `CLIENT_STATUS`：仅上报该观众的播放器错误/缓冲状态；不得让其自动暂停全房。

所有写入携带 `clientOperationId`，服务端通过 `stateVersion` 顺序化并按需识别重试，客户端用 operation ID 抑制自己操作的回声和重复确认。

### 播放同步策略

- 权威播放状态保存一个可计算的锚点：`positionMs`、`playing`、`playbackSpeed`、房主更新时间、`stateVersion` 和 `sourceGeneration`。
- 房主播放中时可计算目标：`anchorPosition + elapsedSinceAnchor × playbackSpeed`。暂停时目标位置固定。
- `sourceGeneration` 每次换片递增。每个异步播放器操作关联当前会话、片源代次和播放器实例；恢复执行或收到回调时先确认三者仍有效。过期的准备、seek 或回调不许操作新播放器。
- `stateVersion` 单调递增。即使未换片，新的暂停或拖动也要使旧的同步任务停止发出后续命令；播放器就绪时应用该会话中最新的播放状态。`clientOperationId` 用于跟踪命令的重试、回声和确认，不能替代状态版本。
- 观众入房、重连、播放器准备完成和个人缓冲恢复后，按当前快照追到权威位置。
- 只校正本地客户端：误差在配置容忍范围内不处理，中误差短时调速，大误差 seek。默认具体毫秒值作为真机调参项，不照抄 SyncTV 的 1.2s 默认阈值。seek、换片、sourceGeneration 变化时强制重新对齐。
- 记录最近有效时钟偏移/RTT；同步协议不能依赖墙上时钟。单调时间锚点结合时钟估算，不将不同手机单调时钟原始数值直接混用。
- 个体缓冲只停该客户端；播放恢复后重新估计 target，并按漂移策略追赶。
- 本地播放/解码错误只反馈给当前用户，不发全房暂停。

## 7. 普通聊天与弹幕

### 普通聊天

建议消息包含 `messageId`、服务端序号、`senderId`、昵称、文本和发送时间。首版只保留内存消息；房间关闭后清空。明确长度与限速策略，房主支持关闭全房聊天、禁言和移除成员。

### 时间轴弹幕

消息绑定 `contentId`、`positionMs`、sender、文本、颜色、服务端序号及 ID。客户端按实际播放器时钟显示，而不是按网络到达时间显示。

- 暂停/缓冲时暂停弹幕调度。
- seek 或片源切换后清除旧显示项并重新计算当前时间窗。
- 换片时只载入新 `contentId` 的弹幕，防止旧弹幕污染新片。
- 设置文本长度、发送速率、画面密度和房主禁言/关弹幕控制。
- 首版弹幕与聊天室消息同房间内存广播，不做历史存储和平台弹幕抓取。

## 8. 首版 UI 与 Android 生命周期

### 页面

1. **附近房间**：自动发现、房名、房主、成员人数、是否加锁、当前播放；显示发现/局域网权限状态；扫码加入。
2. **创建房间**：房名、昵称、SAF 视频选择、可选密码及权限说明。
3. **观看房间**：视频、房间状态、同步状态、成员、聊天、时间轴弹幕开关、断线和格式错误提示。

### 房主后台运行

房主离开播放界面后若要继续给观众供流，使用符合当前 Android 版本要求的前台服务和常驻通知。用户主动关闭房间、房主网络持续断开或系统结束进程时，结束房间。首版不承诺锁屏、省电限制或进程回收时永久维持。

## 9. 建议模块边界

```text
app/
  ui/home/              附近房间与 NSD 状态
  ui/create_room/       选片、命名与开房
  ui/watch_room/        播放器、成员、聊天、弹幕
  discovery/            NsdRoomAdvertiser、NsdRoomScanner
  source/               RoomSource、SAF 与分享 Intent 适配
  host/                 RoomHostService、RangeMediaServer
  protocol/             RoomProtocol、消息编解码与版本
  session/              RoomSession、RoomClient、RoomAuthority
  playback/             Media3 包装器、PlaybackSynchronizer
  chat/                 聊天状态与消息分发
  danmaku/              时间轴数据与渲染层
  security/             join/media token、权限与输入校验
```

接口设计保持单向：SAF/share/URL/DLNA 输入适配器只产出 `RoomSource`；播放器只消费稳定 `contentId` 和解码输入；会话状态层唯一处理权威事件和权限；UI 不直接修改 socket/server 内部状态。

## 10. 开发顺序和验收

### 阶段 A：双机本地共看垂直链路

1. 建立 Kotlin + Compose 工程与最小 RoomScreen。
2. 实现一台房主注册 NSD、另一台客户端发现/加入/退出。
3. 房主通过 SAF 取得本地 MP4 并启动 Range HTTP 服务。
4. 观众从 HTTP Range 地址用 Media3 边缓冲边播放。
5. 房主发送可版本化播放快照和 PLAY/PAUSE/SEEK；客户端重连后收到最新快照。
6. 加入 `sourceGeneration` 异步过期保护与 operation ID 去重。
7. 实机验证断网保留 Wi-Fi：发现、加入、拖动、缓冲、断线重连与关房。

### 阶段 B：房间完整体验

- 加入 1 主 + 4 观众容量、权限、房间密码/二维码备用、普通聊天和弹幕。
- 验证重复消息、旧版本、旧 sourceGeneration、后台回调和网络变化。
- 五台真机进行并发上行、电池、温度和连续播放检查。

### 阶段 C：直链、DLNA 与发布适配

- P1 逐设备直拉并测试公网不可达、M3U8 与权限边界。
- P2 单独实现 DLNA DMR 和控制权模式，测试多种投屏客户端 URI 生命周期。
- 按目标 Android 版本适配局域网权限、前台服务、SAF 生命周期及后台行为。

### 可测的 MVP 目标

- 断外网、同一可互访 Wi-Fi 下房间自动发现并播放本地文件。
- 房主关闭或可观察到的宿主进程结束后，观众明确收到房间结束反馈。
- 稳定 Wi-Fi、播放器就绪且未缓冲时，以观众相对房主的播放位置差 <500ms 为目标；房主拖动后以 1 秒内恢复到该容差为目标。单独记录首帧、缓冲与重连耗时，不把设计目标当作实测结果。
- 房间主持端只有 1 个，最多 4 位观众；一位观众缓冲/报错不拖停其他人。
- 观众掉线期间房主换片后重连，客户端使用新快照，不恢复旧片。
- 连续快速换片时，旧播放器准备完成/seek 回调不能让新播放器跳回旧片或发出旧命令。
- Range 起始、中间、结尾和越界请求返回正确状态及字节；拖动确实触发目标范围读取。
- 未授权房间会话无法获取媒体 Token；移除成员后旧 Token 失效。
- 系统分享 URI 经授权与随机读取检查；不支持的格式/来源给出可行动说明。

## 11. 验收记录模板

真机验证时记录设备型号、Android/API、App targetSdk、热点/Wi-Fi、外网是否断开、来源格式与大小、观众数量、首帧时间、seek 恢复时间、同步漂移、丢包/断线恢复、温度与服务日志摘要。性能结论须附对应环境与多轮观测，不用方案目标代替实测结果。

当前验收状态：阶段 A 已产出安卓调试包，并完成 JVM 核心测试；**尚未取得双机真机数据**。按[阶段 A 真机验收](stage-a-test.md)记录结果。

## 12. 外部参考

- Android NSD：[官方文档](https://developer.android.com/develop/connectivity/wifi/use-nsd)
- Android 局域网权限：[官方文档](https://developer.android.com/privacy-and-security/local-network-permission)
- Jetpack Media3 ExoPlayer：[官方文档](https://developer.android.com/media/media3/exoplayer)
- SyncTV 服务端 README 与源码（MIT，作为架构/行为参考）：[仓库](https://github.com/synctv-org/synctv/tree/4d4c0e19a16c3910d7765dc8ee3356a81d6cfe68)
- SyncTV 客户端（Apache-2.0；仅作为同步执行、弹幕、重连行为参考）：[仓库](https://github.com/synctv-org/synctv-app/tree/ee59dd2c7fd359139e58f8336e0002319615e160)

学习 SyncTV 设计不等于直接复制其实现；若日后移植源码/实质代码片段，应逐文件核对许可证声明、NOTICE/归属及依赖许可证。方案文档并未复制 SyncTV 实现代码。
