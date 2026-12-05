# awl_camera_protcol_v1

状态：已实现并完成 Android 真机验证；结果见 `awl_camera_testing.md`。全局名称按本项目约定使用 `awl_camera_protcol_v1`（保留 `protcol` 拼写），接口版本为 1。

## 1. 服务和数据路径

相机流与音频采用相同的窗口归属：绑定客户端自己的、已经映射并挂载 Activity 的根窗口 `wl_surface`（xdg_toplevel 或 Xwayland 根窗口），不绑定子 surface。
Activity 内通过 JNI 使用 **NDK Camera2** 和 `AImageReader`，负责 Android CAMERA 权限、设备和流生命周期。
`waylandbridge` 处理 Wayland 对象、转交硬件 buffer 并合成到窗口。

以下展示测试 app 选择显示时的完整路径；相机服务仅负责取得与归还 buffer，显示不是相机协议的组成部分。

```text
Camera2 → AImageReader / Android BufferQueue
        → acquire AImage + AHardwareBuffer
        → Binder 转交硬件 buffer
        → 首次 buffer(new wl_buffer)，随后 frame(wl_buffer) → Wayland 客户端
        → wl_surface.attach / commit → EGL 外部纹理显示
        → wl_buffer.release → 客户端 release_buffer(wl_buffer)
        → 立即归还 AImage → 同一 BQ 存储再次用于采集
```

传递的是 Android BQ 中取出的硬件 buffer 的包装，不将相机画面复制成 wl_shm，不在客户端重建纹理或转换 RGB。
同一流内，每个 AHardwareBuffer 只封装为一个稳定的 `wl_buffer`；逐帧只交接使用权，不销毁或重建 buffer，不复制像素。Android BQ 归还操作结束当前 AImage 的 acquire 使用权，不销毁底层 AHardwareBuffer。

## 2. 设备与输出规格

相机编号为服务实例初始化时的快照索引 `0 .. count-1`，不是 Android 原生字符串 ID。
索引在本实例内不重新分配；新实例可以有不同编号。设备消失后申请失败，不改用另一相机。

数量查询只返回数量；属性查询返回 Android 字符串 ID、镜头方向、传感器方向、硬件级别、闪光灯能力。
镜头方向使用 Camera2 值：`0=front`、`1=back`、`2=external`；传感器方向为顺时针角度 `0/90/180/270`。
硬件级别沿用 `ACAMERA_INFO_SUPPORTED_HARDWARE_LEVEL`，客户端应接受未知数值。

输出规格为完整组合：`format, width, height, fps_min, fps_max`。帧率为整数 Hz；它是 AE 目标范围，不承诺恒定帧间隔。
服务端结合该分辨率的最短帧周期和设备 AE 帧率范围公布规格，不跨相机合并能力。
客户端必须使用查询返回的完整组合。v1 首先支持 Camera2 的 `PRIVATE=34` 硬件预览格式，通过外部纹理采样；
它是不可直接 CPU 解读的 opaque buffer，不代表 RGBA 内存。JPEG、RAW 和录像编码不在 v1 范围内。

## 3. 接口

以下 `uint` 为 Wayland 32 位无符号整数，`new_id<T>` 创建指定接口的新对象。

### awl_camera_protcol_v1

```text
request destroy()
request start_service(new_id<awl_camera_service_v1> service, object<wl_surface> window)
```

销毁全局绑定不影响既有服务。窗口必须属于调用客户端并有顶层角色。
窗口尚未挂载 Activity 时，服务对象返回 `failed(unavailable)`，应用稍后可重新申请。

### awl_camera_service_v1

```text
event ready()
event failed(uint status)
request destroy()

request get_camera_count()
event camera_count(uint count)

request get_camera(uint camera_id)
event camera(string android_id, uint facing, uint orientation,
             uint hardware_level, uint flash_available)
event camera_done(uint status)

request get_output_specs(uint camera_id)
event output_spec(uint format, uint width, uint height, uint fps_min, uint fps_max)
event specs_done(uint status)

request create_stream(new_id<awl_camera_stream_v1> stream,
                      uint camera_id, uint format, uint width, uint height,
                      uint fps_min, uint fps_max)
```

初始化恰好返回 `ready` 或 `failed`。失败对象只允许 `destroy`。
客户端等待 `ready` 后再查询、创建流。同类查询按请求顺序完成，不交错两次查询的响应。
属性查询成功返回 `camera`、`camera_done(ok)`，失败只返回 `camera_done(error)`。
规格查询返回零个或多个 `output_spec`，最后一个 `specs_done(status)`；失败时没有规格事件。

服务启动和枚举不打开相机。创建流需要 Android CAMERA 权限；尚无权限时返回 `permission_denied`，
Activity 按 Android 流程请求授权，应用获准后重新创建。
每个 Activity 最多一条未结束的相机流，重新选择相机或规格时先结束旧流。

### awl_camera_stream_v1

```text
event ready()
event failed(uint status)
request start_stream()
request stop_stream()
request destroy()

request release_buffer(object<wl_buffer> buffer)

event buffer(new_id<wl_buffer> buffer)
event frame(object<wl_buffer> buffer, uint sequence,
            uint timestamp_hi, uint timestamp_lo)
event ended(uint reason)
```

创建恰好返回 `ready` 或 `failed`。`ready` 表示相机与输出队列已初始化，尚未启动重复采集。
客户端安装 frame 事件处理后才调用 `start_stream`。重复 start 是空操作，不重启已结束的流。

首次遇到一个 AHardwareBuffer 时，服务端通过 `buffer` 事件发布对应的 `wl_buffer`，仅发布一次。
`frame` 引用已发布的同一对象并交接本帧使用权，客户端可直接 attach/commit 到自己的窗口。
`buffer` 本身不交接帧；只在收到 `frame` 后才可访问。对象、硬件存储在整个流中复用。
`sequence` 为该流从 1 开始的递增帧序号；当前实现在达到 INT32_MAX 前以 internal_error 结束，避免使用权标识回绕。
`timestamp_hi/lo` 组合成 Camera2 图像的 64 位纳秒时间戳；时间基准由设备决定，
应用不得未经校准就把它当作 Wayland 毫秒时间或跨设备的墙上时间。

`stop_stream` 是终止操作，不是暂停；正常结束返回 `ended(stopped)`。
需要恢复时创建新流。失败对象只允许 destroy。

## 4. 流结束事件

每条成功创建的流最多发送一次 `ended(reason)`，之后不再发送 frame：

| 值 | 原因 |
| --- | --- |
| `0 stopped` | 客户端 stop |
| `1 window_gone` | Activity 暂停/销毁、窗口或所属服务失效 |
| `2 disconnected` | Camera2 设备断开、被系统或更高优先级使用者抢占 |
| `3 device_error` | Camera2 报告设备或 session 错误 |
| `4 permission_denied` | 权限或系统策略禁止相机访问 |
| `5 internal_error` | buffer 获取、传递等内部错误 |

流对象显式 `destroy` 或 Wayland 连接断开时，直接清理，不向已销毁的接收方发送事件。
创建失败仅发送 `failed`，不再发送 ended。服务销毁会向仍存活的子流发送 `ended(window_gone)`。
start 后的失败用 ended 表达，不自动重新打开相机、不重新创建流。

已经交付的 buffer 在 ended 后仍需由客户端归还。结束采集必须停止 Camera2 生产，
但仍保留已交付 buffer 的句柄，等待 app 归还本次使用权。

### ended 后的显式清理

**`ended` 是通知，不是 destructor。app 必须显式释放自己持有的相机 surface 和相关对象，
不能只停止接收事件就丢弃引用，否则会遗留 Wayland 对象、buffer 包装及尚未归还的相机资源。**

清理顺序：

1. 停止提交新帧；若 app 将 buffer 用于显示，从相机消费/显示 surface 移除最后一帧，处理合成器归还。
   其他消费方式同样由 app 自行完成消费同步，相机服务不参与。
2. 对仍持有使用权的 buffer 调用 `release_buffer`，包括 ended 前已交付、尚未处理的帧。
3. 显式销毁不再使用的 `wl_buffer` 包装、`awl_camera_stream_v1`，以及不再需要的 `awl_camera_service_v1`。
4. 显式释放 app 为相机持有的显示 surface 及角色对象；绑定根窗口已不再使用时也应按 Wayland 顺序销毁。
   若根窗口仍承载其他业务，则只清除相机内容并释放相机相关对象，保留窗口供其他业务使用。
5. 将清理请求 flush 到服务端；仅删除本地引用不等于归还。

相机绑定的根窗口是 app 的 `wl_surface`；NDK AImageReader 的输出 `ANativeWindow`/Surface 由 Activity 持有，
app 不直接操作该 Android 对象。Activity 负责在流停止且所有已借出 AImage 归还后释放 reader 及其输出 surface。
正常逐帧循环只交接 buffer 使用权；以上 destroy 仅用于结束后的最终清理。


## 5. buffer 所有权、同步与背压

1. Activity 从 AImageReader acquire 图像，取得相应 AHardwareBuffer 的本帧使用权，经 Binder 传递硬件句柄（不复制画面）。
2. daemon 按硬件 buffer 身份复用 `wl_buffer`，首次才发送 buffer 事件；每帧用 frame 将使用权交给客户端。
3. app 自行使用 buffer；显示测试直接 attach/commit 同一个对象。所有消费同步（包括 GPU fence）由 app 负责。
4. 客户端调用流的 `release_buffer(buffer)` 归还本帧使用权；不显示时可以直接归还。
5. daemon 收到 release_buffer 后立即通知 Activity 归还本次 AImage，Android BQ 可再次填充同一存储。相机路径不检查 GPU 引用、不等待 fence、不延迟归还。
6. 再次 acquire 到该 AHardwareBuffer 时，frame 继续引用原 `wl_buffer`；客户端无需重新创建或销毁对象。

`wl_buffer.release` 仅表示合成器结束本次显示读取；`release_buffer` 才表示应用归还本帧。
归还前 app 必须确保全部消费者使用完毕；提前归还导致的读写竞争由 app 负责。归还后不能再次提交该 buffer，直到收到引用它的新 frame。
重复归还、归还其他流的 buffer、归还尚未交付的 buffer，或无使用权时提交，属于 `invalid_buffer=2` 协议错误。
帧不可交给其他 Wayland 连接。流结束后仍允许 release_buffer，用来归还已交付帧。
**正常帧循环不调用 wl_buffer.destroy**。所有 buffer 对象在流结束、使用权归还后由客户端最终 destroy；
流对象 destroy 时立即隐式归还其剩余使用权，buffer 包装可留到客户端最终清理；app 必须先完成消费同步。
客户端提前 destroy buffer 会终止所属流并发出 ended(internal_error)，避免在活动流中重建相同包装。

最多同时借出 4 帧；达到上限后暂停 acquire，使用 Android BQ 的有限缓冲形成背压。
服务端不会把未归还的帧偷偷替换成新内容，也不会复制到无界队列来绕过上限。
客户端应持续归还旧帧，以免耗尽槽位后停止收到新画面。

相机服务只调用 NDK Camera2 / AImageReader 并转换 Wayland 对象与所有权，不创建 EGLImage、纹理或 GPU 任务。
显示是 app 发起的独立消费行为；合成器可将真实 AHardwareBuffer 导入为外部纹理，不伪造 RGB dma-buf。
app 若用 wl_surface 显示，应通过显式同步取得合成器 release fence，自行等待后再 release_buffer；仅收到普通 wl_buffer.release 不能替代 GPU 完成同步。
本版采用 NDK 同步 acquireNextImage 获取生产完成的图像，不额外引入同步机制。

客户端断开、窗口销毁、Activity 消失、Camera2 回调与 buffer 归还可能并发：
每个帧使用权只归还一次；reader 保留到全部借出帧归还。
Activity 进程死亡时，daemon 仍持有的 AHardwareBuffer 引用保证其消费者引用期间内存不被释放。
daemon 死亡时所有客户端连接随之断开，Activity 清理该 daemon 遗留的相机使用权与输出 surface。

## 6. 可处理失败与协议错误

操作结果：`0 ok`、`1 unavailable`、`2 invalid_camera`、`3 unsupported_spec`、
`4 permission_denied`、`5 busy`、`6 internal_error`。
设备、权限和规格失败不终止 Wayland 连接。

协议错误：`0 invalid_surface`、`1 failed_object`、`2 invalid_buffer`。
仅接受当前客户端的已映射顶层窗口；对失败对象使用 destroy 之外的请求属于协议用法错误。

## 7. 实现与验收顺序

先依据本文件生成协议 XML，再接入 Activity 的 NDK Camera2 服务、Binder 控制和硬件 buffer 传递、
Wayland 帧对象与显示端导入，最后编写 Bionic 客户端测试。

真机测试必须：

- 查询相机数量、每个 ID 属性和输出规格，使用查询到的组合创建流。
- 验证 start 前无 frame，start 后持续收到不同帧序号与时间戳。
- **把收到的同一个 wl_buffer attach/commit 到实际窗口**，看到相机画面；不改成测试图或客户端复制图片。
- 由测试 app 等待显示 release fence 后调用 release_buffer，验证超过 4 帧后持续采集和显示，同一 wl_buffer ID 被复用，运行中不 destroy。
- 暂时持有 4 帧检查背压，归还后恢复收到帧。
- 验证 stop、窗口关闭、设备/系统中断的 ended 事件和“结束后无新 frame”。
- 验证非法 ID/规格、权限拒绝，以及断开后 buffer、相机和 reader 的释放。

不将相机画面保存为照片或视频；需要核对显示时仅使用测试过程中的窗口检查。
