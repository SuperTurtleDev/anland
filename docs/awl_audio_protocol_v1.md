# awl_audio_protocol_v1

状态：v1 已实现。本文定义 XML、服务端和 Bionic 测试程序的共同契约。

协议源文件：[awl-audio-v1.xml](../services/waylandbridge/protocols/awl-audio-v1.xml)。
设备实测结果和边界见 [真机测试记录](awl_audio_testing.md)。

## 1. 模型

音频绑定客户端自己的 Wayland 窗口。窗口必须已有对应的 Android Activity；Activity 是音频服务端，负责 Android 设备选择、音频对象和 PCM 传输。

每条流使用独立的 `socketpair(AF_UNIX, SOCK_STREAM)`：Activity 保留服务端 fd，将客户端 fd 通过 Binder 交给 `waylandbridge`，再由 Wayland 事件传给客户端。守护进程只转发控制和 fd，不处理 PCM。客户端不需要创建 Android 音频对象。

```mermaid
sequenceDiagram
    participant C as Wayland 客户端
    participant W as waylandbridge
    participant A as 窗口 Activity
    C->>W: get_audio(wl_surface)
    W->>A: 绑定窗口，取得设备快照
    A-->>W: 成功
    W-->>C: ready
    C->>W: create_stream(方向, 设备 ID, 格式, 采样率, 声道掩码)
    W->>A: 创建音频对象和 SOCK_STREAM socketpair
    A-->>W: 客户端 fd（Binder）
    W-->>C: ready(fd)（Wayland）
    Note over C,A: 输出流：客户端可立即写入 PCM
    C->>C: 输入流：先安装 fd 接收循环
    C->>W: start_stream
    W->>A: 启动麦克风采集
    A-->>C: 原始 PCM，通过 socket 直接传输
    Note over C,A: 窗口关闭或音频中断 → 关闭 socket
```

流没有断开事件、续传、自动重连、保活静音或补帧。客户端通过 socket 的 EOF、HUP 或 I/O 错误感知断流，自行决定后续处理。

## 2. 接口和类型

全局接口名为 `awl_audio_protocol_v1`，Wayland 接口版本为 `1`。其创建的对象为：

| 接口 | 用途 |
| --- | --- |
| `awl_audio_protocol_v1` | 为一个窗口创建音频端点 |
| `awl_audio_window_v1` | 持有该窗口的设备枚举快照，查询设备和创建流 |
| `awl_audio_stream_v1` | 持有一条 PCM 流，启动输入和释放资源 |

以下签名中的 `uint` 为 Wayland 无符号 32 位整数，`string` 为 UTF-8 字符串，`fd` 为 Wayland 传递的文件描述符，`new_id<T>` 创建指定接口的对象。所有请求和事件均从版本 1 提供。

### 2.1 方向

| 值 | 名称 | 客户端操作 |
| --- | --- | --- |
| `0` | `output` | 向 fd 写入音频，Activity 播放 |
| `1` | `input` | 从 fd 读取音频，Activity 采集麦克风 |

### 2.2 PCM 格式

| 值 | 名称 | 每个采样的表示 |
| --- | --- | --- |
| `1` | `s16_le` | 16 位有符号整数，小端 |
| `2` | `s24_3le` | 24 位有符号整数，紧密排列为 3 字节，小端 |
| `3` | `s32_le` | 32 位有符号整数，小端 |
| `4` | `f32_le` | IEEE 754 单精度浮点，小端，正常幅度范围为 `[-1, 1]` |

这些是协议能够表达的格式，不代表每台设备都支持。服务端只公布当前后端支持的格式；客户端选择一项完整规格，服务端不得静默替换为另一规格。不提供压缩编码和分平面 PCM。

### 2.3 声道位置

`channel_mask` 为下列位置的按位或，不能为零。PCM 按帧交错排列，一帧内的声道顺序为掩码位从低到高；声道数为置位数量。此掩码由协议定义，不直接传递 Android 的方向相关掩码。

| 位值 | 名称 |
| --- | --- |
| `0x00001` | `FRONT_LEFT` |
| `0x00002` | `FRONT_RIGHT` |
| `0x00004` | `FRONT_CENTER` |
| `0x00008` | `LOW_FREQUENCY` |
| `0x00010` | `BACK_LEFT` |
| `0x00020` | `BACK_RIGHT` |
| `0x00040` | `FRONT_LEFT_OF_CENTER` |
| `0x00080` | `FRONT_RIGHT_OF_CENTER` |
| `0x00100` | `BACK_CENTER` |
| `0x00200` | `SIDE_LEFT` |
| `0x00400` | `SIDE_RIGHT` |
| `0x00800` | `TOP_CENTER` |
| `0x01000` | `TOP_FRONT_LEFT` |
| `0x02000` | `TOP_FRONT_CENTER` |
| `0x04000` | `TOP_FRONT_RIGHT` |
| `0x08000` | `TOP_BACK_LEFT` |
| `0x10000` | `TOP_BACK_CENTER` |
| `0x20000` | `TOP_BACK_RIGHT` |

单声道使用 `FRONT_CENTER`，立体声使用 `FRONT_LEFT | FRONT_RIGHT`。位置表示 PCM 声道布局，不保证对应独立的物理扬声器或麦克风胶囊。后端只提供声道数量、无法确定布局时，不得猜测多声道位置；只公布能够明确映射的布局。

### 2.4 操作结果

| 值 | 名称 | 含义 |
| --- | --- | --- |
| `0` | `ok` | 成功，仅用于查询结束 |
| `1` | `unavailable` | Activity 未就绪或已失效，或者设备已移除 |
| `2` | `invalid_device` | ID 不在该方向的快照范围内 |
| `3` | `unsupported_spec` | 不支持指定的完整 PCM 规格 |
| `4` | `permission_denied` | 宿主没有麦克风权限或系统禁止访问 |
| `5` | `busy` | 设备占用或服务端资源限额 |
| `6` | `internal_error` | 其他创建或查询失败 |

操作失败不应断开整个 Wayland 连接。无效方向、使用不属于客户端的窗口对象等协议用法错误，使用 Wayland protocol error；具体错误枚举见第 7 节。

## 3. 全局接口 awl_audio_protocol_v1

### 请求

```text
destroy()
get_audio(new_id<awl_audio_window_v1> audio, object<wl_surface> surface)
```

`destroy` 只销毁全局绑定，不影响已有窗口端点。

`get_audio` 要求 `surface` 是该客户端的、具有顶层窗口角色的 surface。子表面和 popup 不能直接作为音频窗口。端点绑定此次对应的 Activity 实例；Activity 更换后，旧端点不会自动转移到新实例。

请求创建端点对象，结果由该端点的 `ready` 或 `failed` 返回。窗口合法但尚未挂载 Activity 时返回 `failed(unavailable)`；客户端可在窗口就绪后销毁旧端点并重新申请。

## 4. 窗口接口 awl_audio_window_v1

### 4.1 初始化和设备 ID

```text
event ready()
event failed(uint status)
request destroy()
```

初始化恰好返回一次 `ready` 或 `failed`。收到 `ready` 后才能查询和创建流。初始化失败的对象仅允许 `destroy`。

初始化时，Activity 分别取得输入设备和输出设备快照，每个方向编号为 `0 .. count-1`。输入 ID `0` 和输出 ID `0` 是两个独立标识；编号不代表默认设备，也不是 Android 原生设备 ID。

ID 仅在本端点生命周期内有效，并始终指向快照中的同一设备。服务端保留到 Android 设备标识的映射；设备移除后不得将旧 ID 重定向到另一设备。新端点重新枚举，新 ID 可以变化。协议不提供热插拔通知，应用需要更新列表时重新创建端点。

一个窗口可拥有多个端点、每个端点可拥有多条流，具体并发能力受 Android 和资源限额约束。

### 4.2 查询数量

```text
request get_device_count(uint direction)
event device_count(uint count)
```

数量事件只包含 ID 数量，不附带设备列表、名称、布局或格式。有效 ID 为 `0 .. count-1`。没有设备时返回 `0`。

响应遵循同一端点上数量请求的顺序，客户端按请求队列关联方向。例如依次请求 `output` 和 `input`，依次收到输出数量和输入数量。

数量来自端点初始化时的快照，设备移除不会改变编号或快照数量；查询设备详情和创建流会检查设备是否仍可用。端点失效后的数量查询返回 `0`。

### 4.3 按 ID 查询属性和规格

```text
request get_device(uint direction, uint device_id)
event device(string name, uint android_type)
event spec(uint format, uint sample_rate, uint channel_mask)
event device_done(uint status)
```

一次查询成功的事件顺序为：一个 `device`、零个或多个 `spec`、一个 `device_done(ok)`。失败时只返回 `device_done(非零状态)`。同一端点上的设备查询按请求顺序完成，不交错两次查询的事件；客户端按请求队列关联方向和 ID。

`name` 为设备显示名称；`android_type` 为 Android `AudioDeviceInfo.TYPE_*` 数值，仅供识别设备类别，不参与 PCM 解释。未知类型应作为普通设备显示。

每个 `spec` 是一个完整、可申请的组合：采样格式、单位为 Hz 的采样率、声道位置掩码。例如：

```text
device("内置扬声器", TYPE_BUILTIN_SPEAKER)
spec(s16_le, 48000, FRONT_LEFT | FRONT_RIGHT)
spec(f32_le, 48000, FRONT_LEFT | FRONT_RIGHT)
device_done(ok)
```

示例中的名称和类型常量为说明写法；线上类型为整数，事件实际携带上文定义的数值。客户端不得把不同 `spec` 的字段交叉组合成一条未公布规格。没有 `spec` 表示该设备目前没有 v1 后端能够提供的 PCM 规格。

Android 返回的编码、采样率和声道列表可能不完整，空列表也可能表示动态能力。服务端不能将其简单做笛卡尔积，或将空列表解释为任意规格；应公布后端能够支持的明确组合。规格描述应用与 Activity 之间的 PCM，Android 可以在硬件链路中进行系统混音或转换，不承诺独占、硬件直通或无重采样。

能力查询不预留资源。即使规格已公布，之后的创建仍可能因权限、设备变化或资源占用失败。

### 4.4 创建流

```text
request create_stream(new_id<awl_audio_stream_v1> stream,
                      uint direction, uint device_id,
                      uint format, uint sample_rate, uint channel_mask)
```

输出流和麦克风流都必须指定设备 ID，没有省略值或“自动选择”哨兵。服务端验证方向、快照 ID、设备是否仍存在和完整规格，然后交由绑定的 Activity 创建。

服务端必须请求路由到指定设备。无法选择该设备时创建失败；启动后若实际路由改到别的设备，输入立即断开，输出停止播放并等待原设备，不得继续向客户端提供被替换设备的音频。

## 5. 流接口 awl_audio_stream_v1

```text
event ready(fd socket)
event failed(uint status)
request start_stream()
request destroy()
```

创建恰好返回一次 `ready(fd)` 或 `failed(非零状态)`。失败对象仅允许 `destroy`。`ready` 表示音频对象和 socket 已创建，不保证它们在客户端处理事件时仍然存活。

### 5.1 输出

收到 fd 后即可写入所选规格的 PCM。播放端自行消费 socket 数据，输出无需调用 `start_stream`；对输出调用它是幂等空操作。

### 5.2 麦克风

收到 fd 后流处于未启动状态：服务端不得启动采集、读取音频或向 socket 写入 PCM。客户端必须先安装 fd 接收循环或事件监听，再发送 `start_stream` 并 flush Wayland 请求。

首次 `start_stream` 才启动采集。重复调用为幂等操作；它不能恢复已经中断的流。不提供暂停或停止后重新启动。

`start_stream` 没有完成事件。启动失败通过关闭 socket 表达，包括创建之后发生的权限撤销或 Android 拒绝启动。

麦克风权限由宿主 Android 应用按系统流程申请。协议请求不能绕过权限；尚无权限时创建返回 `permission_denied`，获准后由客户端重新创建流，不在后台挂起原请求等待授权。

### 5.3 数据和背压

socket 只携带 PCM 字节，没有消息头、时间戳、包边界或格式变更。规格在创建成功后固定。每帧字节数为 `每采样字节数 × 声道数`。

`SOCK_STREAM` 的一次读写可能不足一帧，客户端和 Activity 都必须处理短读、短写及跨调用拼接。客户端可设置自己的 fd 为非阻塞并使用 `poll`/`epoll`；输出应处理 `EAGAIN`，输入应及时消费数据。

仅使用有限缓冲，不建立无界 PCM 队列。输出无数据时允许欠载，服务端不主动补静音；输入消费过慢时按 socket 背压处理，无法维持采集时关闭流，不承诺无丢帧。Android 自身的硬件缓冲和欠载行为不属于协议补流。

## 6. 断流和资源生命周期

以下情况结束对应流，Activity 关闭服务端 socket 并释放 Android 音频对象：

- 客户端关闭 socket，或销毁流对象。
- 销毁所属音频端点、顶层窗口角色或 `wl_surface`，或者客户端 Wayland 连接断开。
- 窗口关闭、Activity 销毁或原 Activity 与窗口的绑定失效。
- Android 音频对象报告终止性错误、输入设备或路由丢失，或输出等待原设备恢复超时。
- Android 撤销音频访问，或报告麦克风流被系统静音、停止。

仅失去窗口焦点不必然代表断流；由 Activity 生命周期和 Android 音频策略决定是否终止。
默认在 `onPause` 时关闭所有流并使端点失效。开启后台播放时仅保留原端点和已有输出，禁止后台采集或开流。
输出暂时失焦（含 duck）暂停消费，重新获得焦点后恢复；永久失焦关闭流。
路由丢失时停止播放，最多等待 10 秒，仅可恢复至原设备。详见 [6.x 媒体生命周期](v6-media.md)。
系统正常采集到的静音本身不是错误，不能通过检测全零 PCM 判断断流。

关闭后不发 `disconnected` 事件，不填充静音，不自动恢复。未启动的麦克风流也必须能够检测客户端关闭 fd 并释放资源。

客户端读取输入时，可能先读到内核缓冲中已有的数据，然后得到 `read() == 0`；`POLLHUP` 可以与可读事件同时出现。输出端通过 HUP、ERR 或写入失败感知关闭，写入应使用 `MSG_NOSIGNAL` 或自行处理 `SIGPIPE`。一次写入成功不保证音频已经播放。v1 不定义半关闭或 drain；客户端用完整关闭结束流，服务端观察到半关闭时也可以结束流。

端点销毁或窗口失效会关闭所有所属流的服务端资源，但不会替客户端销毁仍存在的 Wayland 流对象；客户端仍需调用各对象的 `destroy`。失效端点不可恢复，设备详情查询以 `unavailable` 结束，新建流返回 `failed(unavailable)`，已有流上的 `start_stream` 为空操作。

fd 传递过程中，Activity 和守护进程必须在交接后关闭客户端端的本地副本，守护进程不得保留数据通道。所有失败路径也必须关闭未交付的 fd。客户端收到的 fd 由客户端自己关闭，销毁 Wayland 对象不会代替客户端执行本地 `close()`。

## 7. 协议用法错误

错误枚举定义在 `awl_audio_protocol_v1` 上；错误由处理请求的相应对象报告，终止该客户端的 Wayland 连接。

| 值 | 名称 | 条件 |
| --- | --- | --- |
| `0` | `invalid_surface` | 窗口不属于调用客户端，或没有受支持的顶层窗口角色 |
| `1` | `invalid_direction` | 方向不是 `output` 或 `input` |
| `2` | `not_ready` | 初始化结果之前使用端点，或在流 `ready` 之前调用 `start_stream` |
| `3` | `failed_object` | 对初始化失败的对象调用 `destroy` 之外的请求 |

不存在的设备 ID 使用 `invalid_device` 操作结果；未知格式、零采样率、零掩码、未知声道位以及未公布的规格组合使用 `unsupported_spec`。这些属于可处理的申请失败，不是 fatal protocol error。

## 8. 客户端流程和 Bionic 验收

典型客户端流程：

1. 创建并映射真实顶层窗口，等待宿主 Activity 就绪。
2. 绑定全局，为该窗口调用 `get_audio`，等待端点 `ready`。
3. 分别查询输出和输入数量；按所需方向逐个查询 ID，取得名称、声道位置和完整规格。
4. 选择一个 ID 和该 ID 公布的规格，创建流并等待 `ready(fd)`。
5. 输出直接写入 PCM；输入先注册 fd 接收处理，再发送并 flush `start_stream`。
6. 在同一事件循环中持续分发 Wayland 事件和 socket I/O。
7. 遇到 EOF/HUP/错误后关闭本地 fd、销毁流对象；需要恢复时由应用重新查询、申请。

Bionic 测试程序 `build/libawlaudio.so` 创建实际窗口，提供 `list`、`play`、`record` 模式；
设备 ID、格式、采样率、声道掩码均可由命令行选择。`record` 是显式采集模式，
只报告字节数、RMS 和峰值，不保存录音。构建和运行命令见 [真机测试记录](awl_audio_testing.md)。

验收应覆盖：数量响应只含数量；ID 与设备属性对应；不同完整规格；非法 ID 和不支持规格；输入在 `start_stream` 前无 PCM；重复 start；权限拒绝；窗口关闭、客户端关闭 fd、端点销毁、设备移除和系统音频中断；所有 fd 副本正确释放。断流测试以 socket 行为为依据，不等待额外通知，也不期待补流。


## 9. Android 实现范围

- Activity 持有 `AudioTrack` / `AudioRecord`；一个工作线程处理一条 socket 的有限缓冲。
  `waylandbridge` 通过控制 Binder 事务 `11` 传递控制和 fd，不读写 PCM。
- Android 12 及以上按每个 `AudioProfile` 的编码、采样率和布局生成规格，避免合并不同 profile 的能力。
  Android 10/11 的输入能力接口较弱，当前保守公布 PCM16；24/32 位整数编码需要 Android 12 及以上。
- 输出同时公布 Android 混音路径支持的 PCM16 / Float32 单声道和立体声规格；这是客户端 PCM 能力，
  不等同于设备原生硬件格式。候选采样率为 8000、16000、22050、24000、32000、44100、48000、96000、192000 Hz，
  经 Android API 检查后返回；客户端始终以实际 `spec` 为准。
- 输出多声道位置来自设备 profile；当前输入只映射可明确识别的单声道和立体声。
  不将 Android 输入掩码误当作输出掩码，也不猜测仅有声道数量的多声道布局。
- 每个 Activity 最多 32 个端点、16 条同时存活的流，每个设备最多返回 341 项规格；超出流或端点限额返回 `busy`。
- 创建时调用 `setPreferredDevice`，运行中检查实际路由、设备存在性以及系统采集静音状态。
  允许在输出 socket 关闭前按原规格重建 AudioTrack。输入终止后不自动重建。
