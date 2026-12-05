# awl_dmabuf v1：根窗口 handle 表

状态：已实现 ANW handle 表并通过单机验证；相机协议已撤下，type=1 仅保留。**awl_dmabuf 是共享的存储记录，不是逐帧创建的 Wayland 对象。**
daemon 为 ANW 的真实 Android 存储分配 root 内唯一的 uint32 handle，发布一次性创建描述；
app 建立自己的 handle → fd/layout/导入缓存映射。ANW 的帧消息只引用 handle。

## 作用域与身份

- uint32 handle = `(type << 24) | (instance << 8) | index`：最高 1 byte 为服务类型
  （1=camera 保留、2=ANW，0 保留），中间 2 byte 为实例 ID（1..65535），最低 1 byte 为 buffer 索引（0..255）。
- 每个 ANW 有独立数组；按 type/instance 直接分发，按 `handle & 0xff` 直接查询。
  daemon、app 边运行边按需扩容，不进行专门预热；第一次注册较慢，后续热路径 O(1)。
- 不提供 buffercount 查询，不假定实际 BQ 分配数量固定。
- 实例 ID 由 daemon 在 root 内单调分配，Activity 重建不复用；每实例 buffer 索引按首次发现的
  实际存储分配，最多同时保留 256 个映射。达到限制报资源错误，不能回绕或覆盖活跃映射。
- 关闭不是热路径：逐个发送 closed(handle)，不使用批量销毁事件。
- daemon producer 与 Android BQ 持有底层分配引用，daemon 维护路由状态；真正的内存寿命由 Android BQ、
  AHB、DMA-BUF fd 和 GPU 导入引用共同决定，close(handle) 不等于强制销毁底层内存。
- 同一生产者反复出队同一实际分配只创建一次映射；不能只按 BQ slot 识别，slot 被重分配须用新 handle。
- ANW 的写入权由 pop/queue/cancel 管理，持有一个 handle 不代表当前有权读写。

## 一次性建表与关闭通知

XML 为 `awl-dmabuf-v1.xml`，全局 `awl_dmabuf_protocol_v1` 和 root 订阅 `awl_dmabuf_table_v1`。
app 在创建 ANW 前安装表监听器。每个连接每根窗口只能有一个表订阅。

```text
awl_dmabuf_protocol_v1:
  destroy()
  get_table(new_id<awl_dmabuf_table_v1> table, wl_surface root)

awl_dmabuf_table_v1:
  destroy()

  event created(uint handle, uint width, uint height, uint drm_fourcc,
                uint modifier_hi, uint modifier_lo, uint plane_count, uint known)
  event plane(uint handle, uint index, uint offset, uint stride, uint known)
  event plane_fd(uint handle, uint index, fd dmabuf)
  event created_done(uint handle)
  event closed(uint handle)
```

{handle, fd, params} 用有序事件组传递，支持多个 plane；不是重复传输整套记录的逐帧消息。
created → plane/plane_fd → created_done 必须在首次引用 handle 的 popped 之前入同一连接的发送队列。
客户端收到 created_done 后完成本地建表，但直到 popped 才获得当次访问权。
不同回调/线程必须通过该连接的同一有序派发路径汇合，不能让 popped 越过建表事件。

**closed(handle) 是释放映射通知；queue/cancel 是归还本次使用权，两者完全不同。**

- 正常逐帧归还不删除 handle，不关闭导入 fd，也不重复传 planes/元数据。
- 生产者确认该分配不再交付且没有未归还访问权时，发送 closed；app 释放该 handle 的 GPU/CPU
  导入、关闭 plane fd、删除本地映射。closed 最多一次，不自动销毁根窗口或表对象。
- ANW 销毁/换代时关闭其不再使用的映射；同一分配若仍有其他合法持有者，不提前 closed。
- ended 时仍有 app 持有的帧：先结束流并停止交付，app 完成访问后按流协议归还，随后才发送对应 closed。
  无持有帧的映射可直接关闭。不得把 closed 当作 GPU 同步，也不在 app 访问中提前复用存储。
- ANW 归还附带的 fence 已转交 Android 后可以关闭协议映射；底层内存继续由 native BQ/fence/导入引用保护。
- 正常清理先归还所有使用权，销毁 ANW，接收 closed 完成本地清理，最后销毁 table。
  table 存在活跃生产者或未关闭映射时 destroy 属于 busy 错误，不能让后续帧失去映射。
- root 销毁后不新增 handle/帧，表与 ANW 对象仍可用于旧帧归还和 closed 清理；最后由 app 显式 destroy。
  连接断开时两端释放各自对象和 fd，不向已断开的 app 发 closed。

## params、未知字段与 fd

created.known 位：width=1、height=2、drm_fourcc=4、modifier=8、plane_count=16。
plane.known 位：offset=1、stride=2。对应 known 位未置位时，整数只是占位，不能作真实值。
modifier=0 只有 modifier 已知时才表示 LINEAR，format=0 不代表 RGB。
width/height 为像素，offset/stride 为字节；modifier_hi/lo 组成 uint64。

plane_count 已知时为 1–4，index 连续；每个 plane 对应一个 plane 事件，已确认 fd 才有 plane_fd。
多个 plane 可以共享底层存储，但每个收到的 fd 副本仍由 app 单独关闭。
plane_count 未知时为 0 且不发送 plane；没有 plane_fd 表示 fd 未知，不发送 -1 或伪造描述符。

读取失败只将相应字段标未知，**不失败、不 ended、不丢帧**。优先读取 mapper 标准元数据和
经过验证的 vendor fd 元数据。不能猜 native_handle 首个 fd、stride×4 或 LINEAR。
没有足够导入信息仍建表/交付 handle，app 可直接归还。app 自行决定是否处理/显示。
每个 handle 的存储布局快照不可原地修改；已知布局发生变化时关闭旧映射并创建新 handle。

## 同步与性能

ANW popped(handle[,acquire_fence]) 授予写入权；queue/cancel(handle[,completion_fence])
放弃写入权并提交给 native BQ。fence 是本次使用权的信息，不能缓存在 handle 描述上跨帧复用。

ANW 原样转交 native dequeue/queue/cancel fence，不等待 GPU，不复制或转换像素。
fd/layout 只在建表时发送，逐帧不重复传 DMA-BUF fd。Activity 只在创建时通过 Binder
传递独立 Surface，后续由 daemon native producer 执行 BQ 操作，不经过 Activity 逐帧中转。
ANW 专用交换链不经普通 wl_surface 绕回 AWL 合成器。

## 验证

验证同 root 跨 ANW 实例 handle 唯一、跨 root 隔离、Activity 重建不复用编号、建表先于帧、
同一分配只传一次存储 fd、部分/全部未知仍交付可归还、逐帧归还不释放映射；
停止/异常结束后所有 handle 都有 closed，持有帧延迟归还时不提前 closed，app 导入/fd 无泄漏。
同时检查 Binder 与 Wayland 两段的 fd 传输计数，不能仅凭 handle 复用断言减少了重传。

实际覆盖范围见 [ANW 验证记录](awl_anw_testing.md)。
