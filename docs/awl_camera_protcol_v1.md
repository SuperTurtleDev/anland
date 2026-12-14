# awl_camera_protcol_v1：Camera2 到客户端 SHM

保留未定稿的协议名称（包含 `protcol` 拼写）及版本 1。恢复根窗口绑定的相机服务、
设备数量/属性/输出规格查询和创建流；帧传输改为 app 主动提交 SHM fd。
旧 wl_buffer、AHB/DMA-BUF 租借与归还接口不再属于相机协议。ANW 不受此变更影响。

## 服务及生命周期

`start_service(new_id, wl_surface)` 仅接受本客户端根 toplevel / Xwayland surface，
Activity 必须已经 attached 且 resumed。Activity 内运行 NDK Camera2，daemon 转发控制
和 SHM fd，不接收整帧 Binder 数据。服务返回 `ready` 或 `failed(status)`。
服务的设备枚举是一次快照，整数 camera_id 为快照下标，不等于 Android 字符串 ID。

- `get_camera_count` → `camera_count(count)`，仅数量。
- `get_camera(id)` → `camera(android_id, facing, orientation, hardware_level, flash_available, max_width, max_height)`
  + `camera_done(status)`；属性保持 NDK 数值，读不到为 `0xffffffff`（未知）。
  最大尺寸取 Camera2 默认及 MAXIMUM_RESOLUTION 输出配置中像素面积最大的尺寸，
  app 用 64-bit `max_width × max_height` 计算最大像素数。包含照片/RAW 等格式，不能用
  该数值推断 SHM 视频流可创建的规格；实际视频规格仍以 get_output_specs 为准。
- `get_output_specs(id)` → 零个或多个 `output_spec(format,width,height,fps_min,fps_max)`
  + `specs_done(status)`。仅公开 CPU 可读 YUV_420_888 输出，对每个受支持尺寸及 AE FPS
  区间提供 I420/NV12；按最小帧时长筛选，实际帧率仍受 AE、光照及系统资源影响。
- `create_stream(new_id,id,format,width,height,fps_min,fps_max)` → `layout` + `ready`
  或 `failed(status)`。每 Activity 可同时使用系统声明支持并发的不同相机，组合不支持或资源冲突返回 busy。
  新增流可能短暂中断已有会话。重配、回滚和释放规则见 [6.x 媒体生命周期](v6-media.md)。

流创建成功后自动开始采集。核心请求为 `poll_frame(serial,shm_fd)` 和析构请求
`destroy_stream`，另有无参数 `torch_on` / `torch_off`；没有 start/stop、帧租借/归还，
也没有独立 `frame` 或 `ended` 事件。

每次 poll 恰好返回一个 `result(serial,status,sequence,timestamp_hi,timestamp_lo)`：
status = success(0)、end(1)、error(2)。无帧时异步等待下一帧，不返回 no_frame，不阻塞
Wayland 分发线程。每流最多一个未完成 poll，额外请求返回 error，不覆盖原请求。
无效 SHM 返回 error，流仍可继续；设备错误导致后续 poll 始终 error。
Activity pause、根窗口或服务销毁是正常 end；相机被抢占、权限撤销、设备故障或宿主
异常死亡是 error。无 poll 时不主动发送流结束通知；已有 poll 在结束时返回 end/error。
ended 状态不会恢复；恢复 Activity 后需重新创建流。

app 使用完必须 `destroy_stream`，并 destroy 无用 service 和持有的相机根 surface，
关闭/解除映射 SHM。`destroy_stream` 可取消未完成 poll，不再向已销毁对象发送结果，
服务端会停止写入并释放资源。需要明确 SHM 可复用时，先等待 result 再 destroy，或在
析构请求之后等待 wl_display.sync。客户端断开时自动清理，不等待下一帧。

## 闪光灯

`torch_on` / `torch_off` 直接控制该流所用相机的常亮灯，由 app 决定调用时机。
初始关闭；调用会更新 Camera2 repeating request 的 FLASH_MODE（TORCH / OFF），
不调用全局 setTorchMode，不抢占相机。每次请求按顺序返回 `torch_result(status)`，使用
服务状态枚举，表示 Android 接受控制请求，不保证闪光灯的实际亮度或生效帧编号。
无闪光灯时 on 返回 unsupported_spec，off 成功；已结束/失败流返回 unavailable。
重复开关可重入，无帧所有权变化，也不影响正在等待的 poll。pause、destroy_stream 和
宿主销毁会关闭相机，释放灯光；控制失败不改变当前采集请求。

## SHM 和 PipeWire 像素布局

format 为 FourCC：I420 = `0x32315559`（DRM YUV420 / YU12），NV12 = `0x3231564e`。
对应 PipeWire `SPA_VIDEO_FORMAT_I420` / `SPA_VIDEO_FORMAT_NV12`；FourCC 不等于 SPA 枚举，
app 构造 PipeWire format pod 时必须映射。像素为 8-bit 4:2:0，不通过 GPU、不导出厂商
PRIVATE buffer，不进行 RGB 转换；按 AImage 的 plane rowStride / pixelStride 逐行重排。
相机不保证曝光、色域或量化范围；v1 不伪造色彩元数据，PipeWire 应保留 unknown。

`layout(format,width,height,size,stride_y,stride_u,stride_v,offset_u,offset_v)` 在 ready 前
发送一次。v1 仅接受正数偶数尺寸，布局固定且紧密：

| 格式 | Y stride / offset | U stride / offset | V stride / offset | 总大小 |
| --- | --- | --- | --- | --- |
| I420 | W / 0 | W/2 / W×H | W/2 / W×H×5/4 | W×H×3/2 |
| NV12 | W / 0 | W / W×H | 0 / 0（V 与 U 交错） | W×H×3/2 |

poll 获取最新可用帧，允许丢弃积压旧帧。success 的 result 表示 CPU 写入完成，sequence
递增，timestamp 为 Camera2 原始纳秒时间戳，不能假定与 Wayland 时间同源。end/error
的 sequence/timestamp 为 0，SHM 内容不可使用。等待帧超出 5 秒按设备错误处理，以免
无回调的异常设备无限占用请求。app 在收到 result 后决定何时发起下一次 poll。

app 提供可读写 memfd（MFD_ALLOW_SEALING），先 ftruncate 至至少 layout.size，再加
F_SEAL_SHRINK，防止异步传递期间被截短导致 SIGBUS。daemon 与 Activity 都 fstat 验证真实
大小、无目录链接的匿名文件、读写权限、SHRINK seal，拒绝 WRITE/FUTURE_WRITE seal、管道、只读及过小
fd，返回 error；无效 fd 不消耗相机帧、不终止流。app 必须在 result 之前不改写该
SHM，也不能让其他消费者读它；result 表示映射已释放、fd 副本已关闭、CPU 写入完成。
之后 app 可直接把 SHM 交给 PipeWire，或复用同一个 fd 进行下一次 poll。

Android 跨域共享使用专用 SELinux 类型 `awl_camera_shm`（仅匿名、已校验的 SHM）。daemon
给同一 backing file 设置共享标签，并通过 /proc/self/fd 重开为自己的 fd 后转交 Activity，
避免容器/root 原始 fd 的创建者域和 MLS 分类阻止 Binder 传递；不创建新的像素存储。
app 必须把传入 SHM 视为跨 Android 域共享对象。模块策略只授予该类型的映射/读写权限。

服务只映射 layout.size 字节并直接写入，不分配中间整帧副本；尾部空间不写。所有源平面
长度/stride、目标大小均进行溢出及边界校验。失败帧可能部分写入，非 success 时不得使用。
每次 acquire 的 AImage 在返回之前 delete 归还 Camera2，app 不持有相机 BQ buffer，
无需 release_buffer/fence。这里的 SHM 写入是明确的 CPU 拷贝路径。

## 状态及验收

服务/创建状态：ok=0、unavailable=1、invalid_camera=2、unsupported_spec=3、
permission_denied=4、busy=5、internal_error=6。属性未知用 0xffffffff。
流 poll 的 status 是独立枚举：success=0、end=1、error=2。
权限不足返回 failed 并在 Activity 请求 CAMERA，授权后 app 重建流。

先构建 native/APK/module，再真机测试：查询全部设备及规格；I420/NV12 成功写入多帧、
时间戳递增、亮度内容变化；测试 app CPU 转 RGB 后用 wl_shm 显示；过小/未 seal/只读 fd
被拒绝且不影响后续正常帧；pause 后只通过 poll 返回 end、无额外事件；取消未完成 poll、
destroy/disconnect 后资源回收；最大像素属性、torch 开关及无灯设备拒绝。旧 DMA-BUF 测试记录不代表当前实现。
