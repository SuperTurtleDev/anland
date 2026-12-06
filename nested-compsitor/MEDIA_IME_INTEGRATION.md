# KWin 嵌套合成器：音频、相机与输入法接入设计

本文档定义 `nested-compsitor/kde/anland_backend/` 接入 6.x 宿主协议的接口、状态机、资源所有权、释放规则、失败行为与验收方式。

## 1. 架构与线程边界

所有宿主 Wayland 协议对象（`awl_audio_protocol_v1`、`awl_camera_protcol_v1`、`zwp_text_input_manager_v3`）均归属 `anland::WaylandClient`，**只在 KWin 主线程（Wayland 分发线程）操作**。

两个 PipeWire 引擎（`AnlandAudioEngine`、`AnlandCameraEngine`）各自持有独立的 `pw_thread_loop`，**不直接调用任何 `wl_*` 接口**；引擎通过线程安全唤醒（跨线程回调投递回主线程事件循环）向 `AnlandBackend` 请求打开/关闭宿主音频流、相机流或发起下一次 `poll_frame`。

## 2. 音频接入（`awl_audio_protocol_v1` ↔ PipeWire）

协议契约见 [docs/awl_audio_protocol_v1.md](../../docs/awl_audio_protocol_v1.md)。

### 2.1 PipeWire 节点与生命周期
- `AnlandAudioEngine` 在 `AnlandBackend::initialize()` 启动（设置 `ANLAND_DISABLE_AUDIO=1` 时跳过），在析构时停止。
- 持有两个持久化 PipeWire 节点，不随 Activity 暂停/恢复销毁，避免 WirePlumber/应用丢失默认设备：
  - `anland-speaker`（`Audio/Sink`，优先级 `1010`）：接收桌面混音 PCM 并写入宿主输出流 socket。
  - `anland-mic`（`Audio/Source`，优先级 `1010`）：从宿主输入流 socket 读取麦克风 PCM 并喂给录音应用；未附加或欠载时输出静音。
- PipeWire 服务断开（`PW_ID_CORE` / `-EPIPE`）时以 1 秒周期自动重连并重建节点。

### 2.2 宿主协议状态与设备/规格选择
- `onActivityReady` 时打开 `awl_audio_window_v1` 端点；收到 `ready` 后按序查询 `output` 与 `input` 的设备数量及每个设备的 `device` / `spec`。
- 设备选择策略（仅选择至少公布 1 条有效 `spec` 的设备）：
  - 输出优先外接音频设备（USB Headset/Device、有线耳机/耳麦、蓝牙 A2DP/BLE、HDMI/Line），其次 `TYPE_BUILTIN_SPEAKER (2)`，最后兜底其他可用输出（尽量避开听筒/电话总线）。
  - 输入优先外接麦克风（USB Headset/Device、有线耳麦、蓝牙 SCO/BLE），其次 `TYPE_BUILTIN_MIC (15)`，最后兜底其他可用输入。
- 规格选择严格取服务端公布的完整 `(format, sample_rate, channel_mask)` 三元组，不交叉拼接：
  - 格式偏好：`s16_le (1)` > `f32_le (4)` > `s32_le (3)` > `s24_3le (2)`；四种格式均映射到对应 `SPA_AUDIO_FORMAT_*`。
  - 采样率偏好：`48000` > `44100` > 不超过 48000 的最高值 > 高于 48000 的最低值。
  - 声道偏好：输出优先立体声（`0x3`）> 单声道（`0x4`）；输入优先单声道（`0x4`）> 立体声（`0x3`）。
  - 声道位掩码按协议位序（低位到高位）映射到 `spa_audio_channel`。
- 按需开流以尊重 Android 音频焦点与麦克风隐私策略：
  - `anland-speaker` 进入 `PW_STREAM_STATE_STREAMING` 且端点就绪时，创建 `output` 流；离开 `STREAMING` 时销毁输出流并关闭 fd。
  - `anland-mic` 进入 `PW_STREAM_STATE_STREAMING` 且端点就绪时，创建 `input` 流；收到 `ready(fd)` 后，**必须先在 PipeWire 循环中注册 `SPA_IO_IN` 读取源**，再调用 `awl_audio_stream_v1_start_stream()` 并 `flush()`；离开 `STREAMING` 时销毁输入流并关闭 fd。

### 2.3 资源所有权、帧对齐与失败行为
- `WaylandClient` 收到 `ready(fd)` 后将 fd 设为 `O_NONBLOCK | FD_CLOEXEC` 并移交 `AnlandAudioEngine` 独占；销毁 IO source 或关闭引擎时必须 `close(fd)`。
- `SOCK_STREAM` 为无边界字节流：
  - 输出路径维护有界待发送残余缓冲（保证短写时不破坏帧边界）；队列满或阻塞（`EAGAIN`）时丢弃新周期，不阻塞 PipeWire 实时线程。
  - 输入路径使用有界环形缓冲区（溢出丢弃最旧整帧），读取到 `EOF`/`HUP`/非 `EAGAIN` 错误时立即解绑 fd 并通知主线程销毁对应 Wayland 流对象。
- `onActivityLeft` 或端点失效时：先解绑并关闭引擎侧全部音频 fd，再销毁宿主 `awl_audio_stream_v1` 与 `awl_audio_window_v1`；`failed` 对象只调用 `destroy`。
- 麦克风返回 `permission_denied` 或其他失败时记录日志并销毁失败流对象，不崩溃、不影响显示与输出流。

## 3. 相机接入（`awl_camera_protcol_v1` ↔ PipeWire）

协议契约见 [docs/awl_camera_protcol_v1.md](../../docs/awl_camera_protcol_v1.md)。

### 3.1 PipeWire 节点与生命周期
- `AnlandCameraEngine` 在 `AnlandBackend::initialize()` 启动（设置 `ANLAND_DISABLE_CAMERA=1` 时跳过），在析构时停止。
- `onActivityReady` 时打开 `awl_camera_service_v1`；收到 `ready` 后枚举 `get_camera_count`、逐台 `get_camera(id)` 与 `get_output_specs(id)`。
- 每台至少有 1 条可用 YUV 规格的相机对应一个持久化 PipeWire 节点 `anland-camera-<id>`（`Video/Source`、`Media.Role=Camera`），名称包含前后摄信息（Front/Back/External）。
- 仅公布服务端实际支持的 `NV12` / `I420` 规格（FourCC `0x3231564e` → `SPA_VIDEO_FORMAT_NV12`，`0x32315559` → `SPA_VIDEO_FORMAT_I420`），不伪造色彩元数据。
- Activity 离开时保留已有 PipeWire 节点并输出中性灰（所有字节填 `128`，对 I420/NV12 均为有效中性灰），避免正在采集的应用崩溃；Activity 恢复后自动重新枚举并在节点仍处于 `STREAMING` 时重新开流。

### 3.2 按需采帧、SHM 所有权与同步规则
- 遵循单 Activity 同时仅允许 1 条活动相机流的约束：仅当某个 `anland-camera-<id>` 节点进入 `PW_STREAM_STATE_STREAMING` 时才发起 `create_stream`；若已有其他相机流在运行，先销毁旧流再打开新流。
- 收到 `layout` + `ready` 后，为该流创建可读写匿名 `memfd_create(..., MFD_CLOEXEC | MFD_ALLOW_SEALING)`，`ftruncate` 至 `layout.size` 并施加 `F_SEAL_SHRINK`，再 `mmap(PROT_READ | PROT_WRITE, MAP_SHARED)`。
- 严格遵守单在途 `poll_frame` 契约：
  - 同一时刻至多 1 个未完成 `poll_frame(serial, shm_fd)`；发出后到对应 `result` 返回前，引擎不得读取或改写该 `memfd`。
  - 收到 `result(status=0)` 后，在主线程将 `layout.size` 字节拷贝到引擎最新帧缓存（受互斥锁保护，PipeWire `on_process` 仅做快速拷贝），随即若该节点仍在 `STREAMING` 则复用同一 `memfd` 发起下一次 `poll_frame`。
  - 收到 `result(status=1 end)` 或 `result(status=2 error)` 时，标记流结束并销毁 `awl_camera_stream_v1`、解除映射并关闭 `memfd`，节点回退中性灰。
- 节点离开 `STREAMING` 或 `onActivityLeft` 时：调用 `destroy_stream` 取消在途 `poll_frame`，执行 `wl_display_flush` / 等待安全释放后再 `munmap` 并 `close(shm_fd)`，确保不发生异步写入释放后内存或 fd 泄漏。

## 4. 输入法 / 文本输入接入（`zwp_text_input_v3` ↔ `AnlandTextInput`）

协议实现参考 [services/waylandbridge/awl_ime.c](../../services/waylandbridge/awl_ime.c)。

### 4.1 协议桥接与状态同步
- `WaylandClient` 绑定 `zwp_text_input_manager_v3`（v1），在 `wl_seat` 可用时创建 `zwp_text_input_v3`。
- 严格遵守 `zwp_text_input_v3` 双缓冲事件语义：缓存 `preedit_string`、`commit_string`、`delete_surrounding_text`，仅在收到 `done(serial)` 时提交回调并清空挂起态。
- KWin 侧复用 `AnlandTextInput`（[anland_text_input.cpp](kde/anland_backend/src/backends/anland/anland_text_input.cpp)）：
  - `wl_keyboard` 按键事件经 `AnlandTextInput::key()` 转发，保证与 Xwayland 临时 keymap 批次保序。
  - 宿主 `commit_string` 交由 `AnlandTextInput::submit()` 注入到 KWin 当前聚焦的 Wayland / Xwayland 窗口。
  - 监听 KWin `SeatInterface` 的 `textInputV3` / `textInputV2`（以及 `focusedTextInputSurfaceChanged`、`enabledChanged`、`cursorRectangleChanged`、`contentTypeChanged`）状态变化，同步向宿主发送 `zwp_text_input_v3_enable`（附带映射到设备坐标的光标矩形与 content type）或 `disable` + `commit`，从而自动弹出/收起 Android 软键盘并让候选框跟随光标。
- `onActivityLeft` 或 `leave` 时重置 `AnlandTextInput`，并向宿主重置禁用状态。

## 5. 验收方式

1. **宿主编译验收**：使用真实 KWin 头文件、Qt6、PipeWire (`libpipewire-0.3`)、Wayland (`wayland-client`) 与 `wayland-scanner` 编译 `anland_backend` 全部源文件及测试目标，确认零警告错误。
2. **协议与引擎自动化测试**：编写独立的 C++ 集成测试（`tests/media_ime_test.cpp`），在进程内拉起模拟 `waylandbridge` 的真实 `wl_display` 服务端，实现 `awl_audio_protocol_v1`、`awl_camera_protcol_v1`、`zwp_text_input_manager_v3`、`awl_activity_protocol_v1`、`awl_anw_protcol_v1`、`awl_dmabuf_protocol_v1` 与 `awl_feature_protocol_v1`，端到端验证：
   - 音频端点枚举、设备/规格选择、`SOCK_STREAM` 输出写入与短写帧对齐、麦克风“先注册 IO 再 `start_stream`”时序、断流清理与 Activity 重入恢复。
   - 相机服务枚举、单流切换、`memfd` + `F_SEAL_SHRINK` 校验、帧 `poll_frame` → `result` 连续拉帧、`end`/`error` 终止处理与 `destroy_stream` 取消在途 poll。
   - 文本输入 `enter` → `enable` + 光标矩形 + `commit` → `commit_string` + `done` → `disable` + `commit` 完整闭环。
   - 若测试环境存在可用 PipeWire 守护进程，额外验证虚拟节点创建与销毁不泄漏资源。
3. **真机验收（需连接 Android 设备及 Ubuntu 容器）**：在容器内运行 `build.sh` 重编安装 `kwin`，启动 KDE Plasma，验证系统声音播放、录音、摄像头预览（如 Firefox/Cheese/pw-dump）以及 Android 软键盘自动弹出与中文输入。
