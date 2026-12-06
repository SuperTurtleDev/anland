# awl-anw-protcol v1

状态：已实现并完成单机验证，覆盖范围见 [验证记录](awl_anw_testing.md)。沿用需求中的 `protcol` 拼写，XML 为
`awl-anw-v1.xml`、全局 `awl_anw_protcol_v1`、对象 `awl_anw_v1`（下称 awl-anw）。
使用公共对象 [`awl_dmabuf`](awl_dmabuf_v1.md) 直接导出 DMA-BUF，支持 Linux/KWin 客户端导入。

## 目标与层级

为根窗口创建独立 Android Surface/ANativeWindow，直接将 BQ dequeue 得到的可写 buffer
交给 app，app 渲染完成后携带 fence queue 到同一个 BQ，由 Android 显示。

```text
root 表首次 created(handle, fd, params)
Android BQ dequeue → popped(handle[, acquire fence]) → app
app 导入并等待 acquire fence → app 自行渲染 → queue(handle, render fence)
Android BQ → SurfaceFlinger → 同一存储未来再次 dequeue
```

该路径不经过 AWL EGL 抽样/绘制，不复制像素；Android SurfaceFlinger 是否采用 GPU 合成
由 Android 决定，本协议不保证硬件直接扫描输出。

- 绑定 app 自己的根 wl_surface，与音视频对象的窗口归属一致。
- **Surface 位于原 EGL Surface 上方、Android UI 下方，支持自定义位置和大小。**
- v1 每根窗口至多一个存活 awl-anw；若需要多个同级 ANW，应另行明确堆叠顺序。
- 独立 Surface 不成为 Android 输入目标，触控继续经过根窗口现有输入路径。
- ANW 不隐式关闭 EGL；本次删除 activity 协议实现要求，不依赖该协议。
- **ANW buffer 是专用交换链，只能 pop/queue/cancel，不可 attach 到普通 wl_surface。**
  不通过 通用显示 release 表示归还，下一次成功 pop 才重新取得写入权。

## 接口

```text
awl_anw_protcol_v1:
  destroy()
  create_anw(new_id<awl_anw_v1> anw, wl_surface root)
  get_capabilities(new_id<awl_anw_capabilities_v1> caps, wl_surface root)
  create_anw_with_format(new_id<awl_anw_v1> anw, wl_surface root, uint format, uint color_space)

awl_anw_v1:
  destroy()
  set_geometry(uint serial, int x, int y, int width, int height)
  pop(uint serial)
  queue(uint serial, uint handle)
  queue_fenced(uint serial, uint handle, fd render_fence)
  cancel(uint serial, uint handle)
  cancel_fenced(uint serial, uint handle, fd completion_fence)

  event ready(uint instance, uint width, uint height)
  event configured(uint serial, int x, int y, uint width, uint height, uint status)
  event popped(uint serial, uint handle)
  event popped_fenced(uint serial, uint handle, fd acquire_fence)
  event done(uint serial, uint status)
  event ended(uint reason)
```

存储布局由 root 的 awl_dmabuf 表一次性发布；ANW 只传递 uint handle 和每次出队/归还的同步信息。
创建 ANW 前须订阅 root 表，无表返回 ended(activity_left)。

status：ok=0、unavailable=1、invalid_geometry=2、busy=3、unsupported=4、internal_error=5、ended=6。
end reason：activity_left=0、window_gone=1、surface_lost=2、queue_failed=3。
协议错误：invalid_surface=0、already_bound=1、invalid_buffer=2、buffer_not_owned=3、buffer_busy=4。

## 创建、几何与尺寸

create_anw 需要当前根窗口 Activity 宿主可用；不可用时返回 ended(activity_left)，对象不可恢复。
创建成功的 ready 只在独立 Surface 已创建、ANW producer 已连接后发送，不依赖新 activity 协议。
manager destroy 不销毁已创建的 ANW。

初始矩形铺满根窗口 Android 内容区域。建议坐标使用内容区物理像素，不用 dp、不包含状态栏，
与 Android Surface 的实际尺寸一致；不得把 buffer stride 当作矩形宽度。
自定义矩形 x/y >= 0，width/height 为 1–16384；必须位于当前内容区域内。
`set_geometry(serial,0,0,0,0)` 恢复随内容区自动铺满；其他仅一边为 0 的组合无效。
收到 ready 后可以修改几何；创建中或其他控制操作尚未完成时返回 busy。

位置修改仅移动 Surface，大小修改使后续 dequeue 使用新尺寸。旧 buffer 不会原地修改描述；
旧尺寸已交给 app 的帧仍可 queue/cancel，Android resize 过渡可能缩放它，app 按实际 popped buffer
尺寸绘制。若必须跳过旧尺寸帧，app 应 cancel 后再 pop。

根内容区变化时，自动铺满模式跟随新大小；自定义矩形超出边界时裁剪位置/尺寸到非空可见范围，
发送 configured(serial=0, actual geometry,ok)。serial=0 保留给宿主变化，app 的几何请求 serial 使用非零值。
configured 描述目标布局，实际存储尺寸以每个 buffer 的描述为准；二者不能混为同一个同步点。

## 像素格式与色彩空间（v1 未定稿扩展）

`get_capabilities(caps, root)` 异步查询该根窗口 Activity 当前所在 Android display，
不创建 Surface、不占用该根窗口的 ANW。caps 对象只有 destroy 请求；查询依次发送零个或多个
`supported(format, color_space)`，最后 `done(status)`。客户端必须 destroy caps。
每个 supported 是一个有效组合，不得对格式与色彩空间自行取笛卡尔积。
结果为当次快照，无热插拔订阅；窗口换屏后重新查询。Activity 不可用返回 unavailable。

format 使用 DRM FourCC，精确表示位布局（不是 Android PixelFormat 编号）：

| 候选格式 | FourCC | Android 格式 |
| --- | --- | --- |
| ARGB8888 | AR24 | BGRA_8888 (5) |
| ABGR8888 | AB24 | RGBA_8888 (1) |
| XBGR8888 | XB24 | RGBX_8888 (2) |
| ABGR2101010 | AB30 | RGBA_1010102 (43) |

只发布 Android 对当前尺寸及 GPU_RENDER_TARGET/GPU_SAMPLED_IMAGE usage 确认可分配的组合。
不伪造 Android 没有原生映射的 ARGB2101010 / XRGB8888；本路径不交换通道、不转换像素。
将来可按真实映射扩展候选集合。实际 stride、modifier、planes 始终来自 awl_dmabuf 元数据；
能力支持不保证客户端能导入厂商布局，也不保证硬件直接扫描输出。

color_space 枚举：srgb=0、display_p3=1、bt2020_pq=2、bt2020_hlg=3。
sRGB 是 SDR；Display P3 采用 sRGB 传递函数，仍是 SDR。
PQ/HLG 只在当前 Android display 公布对应 HDR 能力且格式为 ABGR2101010 时发布；
Display P3 要求 display 支持宽色域。10bit+sRGB 与 10bit+PQ 是两个独立组合。

`create_anw_with_format` 在创建 Surface 前确定组合。仅该构造方法产生一次
`format(format, color_space, status)` 事件：成功先 format(ok) 后 ready；失败先 format(status)
后 ended（无 ready）。format 事件中的参数回显请求，只有 status=ok 才表示接受。
客户端应在 ready 后 pop，创建失败仍须 destroy ANW。未知格式/色彩空间或不支持组合返回
unsupported；不降级为 8bit 或静默改变通道顺序。创建时重新验证能力，查询成功不保证
稍后创建成功（设备、显示或资源可能变化）。

原 create_anw 保持默认 ABGR8888+sRGB，不增加 format 事件。两种构造方法的对象互斥，
仍然每根窗口一个 ANW。格式/色彩空间在对象存活期间固定，改变时归还 lease、destroy，
再创建新对象；避免热路径重配或旧 handle 指代新布局。

Activity 使用指定 PixelFormat 创建独立 SurfaceView，daemon 将对应 format 和 dataspace
直接设置到 ANativeWindow，Android 接收原始像素和色彩标记。ANW 不处理 HDRW/HDRG，
因为 AWL 不参与它的像素渲染；嵌套合成器/app 负责 SDR 参考白和 HDR 内容增益。
后续普通 surface 输出的 HDRW（203 nit，80–500）/HDRG（100%，50–200）属于另一项工作。

验收包含能力查询与销毁、ARGB/ABGR 通道、10bit SDR/PQ、非法组合拒绝、失败后重新创建、
按真实布局绘图、带 fence 循环及每个 handle 的关闭。保留原帧循环性能与资源所有权。

## pop、queue、cancel 与 fence

每个 ANW 最多一个未完成 pop。每个成功 pop 仅返回一次 popped 或 popped_fenced，不再发送 done；
失败返回 done(serial,status)，不虚构 buffer。queue/cancel 每个请求返回一次 done，成功表示
ANW 接受了该操作，不表示画面已经显示。serial 由客户端分配且不能在请求完成前复用。

最简帧循环允许同时持有一个出队 buffer，归还后再 pop；v1 仅允许一个客户端 lease，
额外 pop 返回 busy。Android 内部仍使用多 buffer BQ，上一帧已 queue 不妨碍 pop 下一帧。
dequeue/queue 在对象专用 worker 上执行，不阻塞 Wayland dispatch、Android UI 或其他根窗口。

Wayland 的 fd 参数不能用 -1 代表“无 fence”，因此分别提供有 fence 和无 fence 的消息：

- popped_fenced 中 acquire fence 属于客户端，客户端必须在 GPU 写入之前导入并等待，
  或自行 CPU 等待；用完关闭 fd。AWL 不替 app CPU 等待 fence。
- queue_fenced 中 render fence 是本次渲染全部写入的 sync_file。服务端接收 fd 后直接交给
  ANativeWindow_queueBuffer(buffer, fence_fd)，Android consumer 负责等待；AWL 不插入额外 glFinish 或 EGL 拷贝。
- cancel_fenced 同样把完成 fence 交给 native cancel，避免池复用尚在写入的 buffer。
  尚未开始渲染但 acquire fence 仍未完成时，应将该 fence 传回 cancel_fenced，不能随意丢弃依赖。
- 无 fence 的 queue/cancel 只用于所有相关访问已经完成的情况，不能把无 fence 当作跳过同步。
- Wayland 发送 fd 后 app 仍需关闭自己的本地 fd 副本；服务端关闭或转交自己的收到副本，错误路径也必须处理。

宿主当前实现按 legacy consumer 的分工：daemon 的 ANW producer worker 在 dequeue 后先等待
acquire fence，再发送 `popped`（不带 fence）；KWin 只创建并 `queue_fenced` 提交 render
fence，不在客户端重复等待。`popped_fenced` 保留给自行等待 acquire fence 的客户端实现；
收到带 fence 的 popped 时仍须按上面的规则处理。

queue/cancel 请求发出后 app 不得继续访问该 lease 的存储；done 不会把写入权退给 app。
出错后结束交换链；不得因 queue 失败猜测已经安全，从而无 fence 重复归还。
重复归还、归还其他 ANW 的 buffer、无 pop 就 queue、closed 后再 queue 都是协议错误。

## buffer 描述与所有权

同一实际分配使用 root 内唯一 handle，daemon producer 首次识别该分配后在表上发送
created/plane/plane_fd/created_done，之后 popped/queue/cancel 只引用 handle。
存储布局未知仍正常交付，由 app 判断能否导入；不能因为元数据未知终止 ANW。
归还只放弃本次写入权，不删除映射；存储退役/ANW 关闭时单独发送 closed(handle)，
app 才释放本地导入、fd 和映射。每个 ANW 独立实例和数组，`handle = (2u << 24) | (instance << 8) | index`。
app/daemon 边运行边按需扩容，无专门预热，type/instance/index 分发和查询 O(1)。
不加入 buffercount 查询；关闭时逐个 closed(handle)，不增加批量销毁接口。

## 离开、结束与清理

Activity left、根角色销毁、独立 Surface 丢失或 BQ 错误发送一次 ended；此后不再发送 popped。
已挂起 pop 返回 done(ended)，worker 已取得但尚未交给 app 的 buffer 连同 fence 原样取消。
普通 resize 不发 ended；Activity resume 后旧对象不自动重连，app 创建新 ANW。

ended 不销毁客户端对象，也不意味着 GPU 已完成。app 必须先停止新增渲染，并把所有 lease
通过 cancel/cancel_fenced 归还，然后destroy anw；服务端随后通过仍存活的 root 表发送 closed(handle)，app 释放导入、fd 和本地映射。
结束后 queue 不再呈现，但仍接收 fence 按 cancel 路径完成归还；cancel 仍可用。
服务端保留旧 producer 的必要引用直到已发出的 lease 被安全归还，不能提前把它投入新宿主 BQ。

正常 destroy 要求无未归还 lease，服务端撤除独立 Surface 并经 root 表发送 closed(handle)，不修改 EGL 开关。
ended/resize 退役时也可提前关闭无 lease 的映射；仍持有 lease 的须等归还后再 closed。
客户端断线时协议对象强制清理、旧 BQ abandon/disconnect，存储不转交新交换链；
已经导出的 fd/AHB 引用在相关进程释放前仍可延长底层分配寿命。不得将缺失的完成 fence 伪造为已完成。

## 实现位置与验证

Activity 创建和定位独立 Surface，通过 Binder 将 Surface/ANW 交给 daemon；
daemon 为其建立 native producer 和工作线程，维护 BQ slot、root handle 映射与 lease。
不把一次 pop 的耗时操作放到 Activity 主线程。Android hidden ANW dequeue/queue API 须在启动时探测，
缺失时明确失败。需要与原 EGL Surface 使用不同 BQ，避免两个 producer 连接同一个窗口。

现有根窗口在首次 buffer commit 后才会自动启动 Activity：v1 仍需一个正常的根窗口映射过程
（例如小的启动 buffer），不能仅创建协议对象就假定 Activity 会出现。

Bionic 测试：创建根窗口 → 宿主可用 → 创建 ANW → pop → mmap 线性 DMA-BUF 绘制 →
queue；fence 模式额外生成 EGL pbuffer native fence，验证真实 fd 传递。
Linux/KWin 还需验证 DMA-BUF 导入与带 fence 的直出，不能用 Bionic AHB 成功替代。
覆盖自定义矩形/铺满、UI 层级、旋转/resize、新旧 buffer 回收、延迟 fence、多窗口、
pause/resume、Activity 死亡、根销毁、客户端断线、对象显式清理及错误归还。

## 当前实现边界

相机协议撤下，不作为 ANW 前置依赖；type=1 保留，ANW type=2。
Activity 创建独立 SurfaceView 并通过 Binder 传 Surface；daemon 专用 worker 连接原生 producer，
为首次出队的真实 AHB 分配低位索引，导出 DMA-BUF。实例 ID 仍由 root 分配器提供。
此处生产者位于 daemon，因此存储 index 在 daemon 分配，而非跨 Binder 逐帧传递。
默认 RGBA8888，usage 为 GPU_RENDER_TARGET/GPU_SAMPLED_IMAGE，不为测试附加 CPU usage 限制；
实际布局始终取 mapper 元数据，未知字段不导致断流。

当前 native 构建目标为 API 35，真机验证为 API 37。Surface Parcel 解包使用 API 34 引入的接口；
旧系统兼容性未验证，不保证旧系统能加载当前 daemon。
native dequeue/queue/cancel 使用 libnativewindow 导出接口；连接 producer 所需私有 ABI须探测版本。
Surface 创建失败、宿主暂停或销毁会结束该实例。每实例一个 worker 顺序处理 native 调用；queue/cancel 后允许紧接一个 pop，
客户端不必等待 done，服务端保证先入队再出队。其他并发请求返回 busy。生命周期由 Activity 的单向 Binder 通知及进程死亡通知检测，
不新增 activity 协议。测试 app 仅在真实布局为可读写 LINEAR 时 mmap DMA-BUF，自己等待 acquire fence、
执行 CPU 写入同步并 queue；GPU fence 路径须另行真机验证，不以 CPU 通过代替。

### 帧循环开销

queue/cancel 和 pop 热路径不向 Activity 同步查询状态，render fence 原样交给 native queue/cancel，
不执行 CPU poll/glFinish。宿主主动通知 Surface 几何变化和结束，进程死亡和根窗口销毁同样标记结束；
没有定时查询，也没有逐帧 Activity Binder 调用。native 调用自身的 Android BQ Binder 通信仍是原生行为。
app 可在同一次 flush 中发送 queue_fenced(serial1,handle,fence) 和 pop(serial2)，
依次收到 done(serial1) 和 popped(serial2)。仍只允许持有一个出队 buffer，不提前授予第二次写入权。

### 带 fence 验收

测试 app 连续发送 queue_fenced 与 pop，不等待 queue 的 done。测试使用 EGL native fence
导出的真实 sync_file；此 fence 验证传递路径，不将 pbuffer 操作冒充 DMA-BUF GPU 绘制。
DMA-BUF 图案仍由测试 app 自行 mmap 写入；服务端不进行像素操作。
另外覆盖 cancel、空闲时 Activity 离开、持有 lease 时结束后归还、根销毁和断线清理。

### 内部唤醒与退出

每个 ANW 的 eventfd 仅用于 worker/Binder 回调唤醒 Wayland dispatch，不传像素，也不是 GPU fence。
worker 退出时在回调锁保护下关闭 eventfd，迟到的 Binder 回调忽略通知；不依赖 Java GC 回收 fd。
Binder 回调的少量状态通过共享引用维持寿命，避免销毁与异步通知之间出现悬空访问。
