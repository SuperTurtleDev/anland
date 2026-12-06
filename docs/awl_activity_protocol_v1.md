# awl-activity-protocol-v1

全局 `awl_activity_protocol_v1`，版本 1。绑定即可监听同一 Wayland 连接所有根窗口的
Activity 可用性，不要求提前创建窗口。不同连接即使 UID、PID、app_id 相同也互不可见。
这不是现有 Binder 的窗口 created/attached 或前台焦点通知。

## 接口

```text
destroy()
set_egl(uint serial, uint root_hi, uint root_lo, uint enabled)
event ready(wl_surface root, uint root_hi, uint root_lo, uint egl_enabled)
event left(uint root_hi, uint root_lo)
event egl_result(uint serial, uint root_hi, uint root_lo, uint status, uint enabled)
```

root ID 为 daemon 的 64 位根窗口 ID，`(uint64_t)root_hi << 32 | root_lo`；不是 wl_surface
的协议对象 ID。ready 的 root 对象用于把 ID 对应到本连接已有的 wl_surface。只包括根
toplevel/Xwayland 窗口，不包括 popup/subsurface。多个订阅对象相互独立。
绑定时立即重放当前已 ready 的根窗口，然后继续增量通知；wl_display.sync 可作为初始
快照完成标志。绑定前的历史不重放，未就绪窗口不发送 ready 或 left。

## 就绪与离开

ready 表示当前 Activity 已 resumed、Surface 和服务控制 Binder 已安装，EGL 初始化成功，
专用渲染线程已成功 eglMakeCurrent 并进入工作状态。此时可申请音频、相机、ANW；
权限拒绝、设备忙等仍按各自协议返回。不要求客户端提交第二帧，也不要求已呈现到屏幕。
初始化失败不得发送 ready，不能只因 attached 标志置位就通知就绪。

HOME/onPause、Surface 丢失、Activity 被替换/销毁、宿主进程死亡以及根窗口 unmap/destroy
使服务不可用，发送一次 left。实例保留但暂停也发送 left；恢复后再次 ready。
left 之后应用不可再以旧 ready 推断服务仍可用；相机/音频已有流按各自规则终止。
与任何异步生命周期一样，收到 ready 后 Activity 仍可能立即离开。

主动关闭 EGL 不发送 left：Activity、输入、音频、相机和 ANW 保留。
同一根窗口的 EGL 选择跨 pause/resume 保留，直到根窗口 unmap/destroy。
恢复时若 EGL 已显式关闭，ready 的 egl_enabled=0，表示 Surface 和服务就绪，
不要求重建被应用关闭的 EGL。首次启动默认 EGL 开启。

## EGL 开关

set_egl 只接受本连接已 ready 的根窗口 ID，enabled 只能为 0 或 1。
0 停止并回收该窗口的 AWL EGL 渲染线程、context/surface 和导入缓存；保留 Android
Surface 引用供重新开启，不关闭 Activity，不影响 ANW 的独立 Surface。
1 重建 EGL 并等待渲染线程初始化成功，然后请求重新渲染。相同状态请求幂等。
关闭期间普通 wl_surface 不再呈现，也不伪造 frame done；应用应使用 ANW 呈现或暂停提交。
最后画面是否保留由 Android 决定。此开关不控制 ANW 或应用自己的 EGL。

每个请求返回一次 egl_result，serial 原样回传（可为 0，未完成请求不得重复）。
status：ok=0、invalid_root=1（不存在或不属于本连接）、unavailable=2（未就绪或宿主已变）、
invalid_args=3、busy=4、failed=5。enabled 在 ok 时为实际状态，其他状态为 0，不能据此
推断当前状态。无协议致命错误。每订阅对象最多一个未完成的 EGL 请求，额外请求返回 busy。
结果与其他对象事件可交错；应用按 serial 匹配。服务端不在 Wayland dispatch 上等待
渲染线程或 GPU。请求固定当前宿主代次，不会迟到作用于重新 attach 的宿主。
重新开启失败保留关闭状态，可重试；不关闭其他服务。

## 所有权与销毁

destroy 仅停止该对象的监听并丢弃未送达结果，不销毁窗口，不自动恢复 EGL。
已提交的 EGL 操作可能完成；应用需要恢复时应显式 set_egl(1)，不能把销毁监听当作撤销。
后台操作只持有数字 ID、代次和独立完成 fd，不持有 Wayland 资源指针。
根窗口销毁/客户端断线释放其原生 Surface、EGL 和监听资源；迟到操作不能重建已销毁窗口。

## 验收

构建 native、APK/AAR、module。Bionic 客户端先无窗口绑定，再建窗口：验证 ready 携带正确
surface/ID，ready 后立即调用 Activity 功能成功，晚绑定收到快照，同 UID 的另一连接
无法监听/控制。验证 EGL 关闭/重新开启、重复开关、错误 ID/参数、busy、请求中销毁监听、
关闭期间 Activity 功能仍可用。真机按 HOME 收到 left，恢复再次 ready；关闭状态跨恢复
保持，根角色销毁发送 left。检查渲染初始化失败不产生 ready 的代码路径。

## 验证结果（2026-12-06）

`make native apk module NDK_VERSION=29.0.14206865`（SDK/JDK 环境同项目构建说明）通过。
Android 17 真机安装 APK/daemon 后运行 `python3 tests/awl_activity_device.py`，normal/external
通过。覆盖无窗口监听、快照、同 PID/UID 不同连接隔离、无效参数/ID、busy、重复 EGL 开关、
关闭期间无伪造 frame done、开启后帧恢复、请求中销毁对象、根角色销毁，以及 HOME/恢复
时 EGL 关闭状态保留。ready 后不重试即申请音频/相机服务，返回 4 个输出设备、2 个相机；
关闭 EGL 和恢复 Activity 后再次申请成功。

`awlanwtest egl-off 2` 验证已运行的 ANW 在 AWL EGL 关闭后继续带 native fence 周转，
重新开启 EGL 后 ANW 不结束，buffer 全部归还释放。feature normal/invalid-root/external
回归通过。日志位于 build/logs/activity-{device-suite,normal,external,anw-egl-off,feature-regression}.log。
未注入 EGL 驱动初始化失败、Android Surface 单独销毁或宿主被系统杀死；这些路径已做代码
检查，但不计为真机覆盖。音视频验证覆盖服务申请/枚举，未在此次测试实际录音或采集帧。
