> 历史记录：相机协议已撤下并搁置，以下程序及测试不属于当前构建。

# Camera2 Bionic 测试

测试程序 `libawlcamtest.so` 是普通 Wayland 客户端，不调用 Android Camera API。
它先建立根窗口，让 Activity 提供 Camera2 服务，再查询相机和完整规格组合。

`list` 只枚举；`display` 把相机交付的同一个 wl_buffer 直接 attach/commit；
`hold` 先借出四帧检查背压，再进入显示循环；`return` 不显示，立即归还每帧，检查相机路径独立于渲染。
可选结尾模式 `stop` / `window` / `service` / `external`，检查唯一 ended 事件及结束后无 frame。
`invalid-id` / `invalid-spec` 检查创建失败且连接保持可用。

显示模式由测试 app 通过已有 linux-explicit-synchronization 协议接收合成器归还事件及 fence，
在 app 中确认消费结束后调用 release_buffer。相机协议不涉及 GPU 同步。
正常循环不 destroy buffer；日志报告帧数、发布的 buffer 数及同一 wl_buffer 的复用次数。
收到 ended 后也必须执行显式清理：移除最后一帧，处理消费者归还，release_buffer 归还剩余使用权，
再销毁 buffer 包装、流、服务以及测试 app 持有的相机显示 surface/角色对象，并 flush。
ended 不会自动销毁这些对象；遗漏该步骤会遗留资源。正常帧循环不 destroy，仅结束时清理。
不保存照片或视频。

构建：`make native apk module NDK_VERSION=29.0.14206865`。
将 `build/libawlcamtest.so` 推送为 `/data/local/tmp/awlcamtest` 并 chmod 755。
宿主须获得 CAMERA 权限。测试命令：

```sh
adb shell "su -c 'XDG_RUNTIME_DIR=/data/local/tmp/awl WAYLAND_DISPLAY=wayland-0 /data/local/tmp/awlcamtest list'"
adb shell "su -c 'XDG_RUNTIME_DIR=/data/local/tmp/awl WAYLAND_DISPLAY=wayland-0 /data/local/tmp/awlcamtest display 0 3 stop'"
```

参数依次为模式、相机快照索引（默认 0）、持续秒数（默认 3）、结束方式（默认 stop）。
程序优先选择设备公布的 640×480 PRIVATE、最高不超过 30 Hz 的组合，若没有则选择其他公布组合。
成功输出 PASS、退出 0；检查不满足或超时输出失败并非零退出。

## 2026-12-05 真机结果

Xiaomi 2512BPNDAG / nezha，Android 17 / API 37。使用 su pm 安装 APK、ksud CLI 安装模块。
native、APK、AAR、模块均构建通过。相机数量 2：ID 0 后置、ID 1 前置。
后置公布 214 个完整规格组合，前置 451 个；本次使用 PRIVATE 640×480 / 30 Hz。

| 检查 | 结果 |
| --- | --- |
| start 前 300 ms、重复 start | 无提前帧，重复启动无重复流 |
| 后置直接显示收到的 wl_buffer | 82 帧，9 个包装，复用 73 次，全部归还 |
| 暂持 4 帧后恢复显示 | 64 帧，14 个包装，复用 50 次；背压及恢复通过 |
| 不显示、直接归还 | 51 帧，45 次复用，0 个显示回调 |
| 前置显示 | 53 帧，7 个包装，46 次复用，全部归还 |
| stop / 根窗口关闭 / service 销毁 | 唯一 ended，分别 reason 0 / 1 / 1；结束后无帧 |
| 非法 ID / 格式 | failed 2 / 3，连接继续可用 |
| 系统中断 | UID CAMERA AppOps ignore 后 ended(device_error)，33 帧全部归还；恢复 foreground |
| 最终构建回归 | 后置背压显示 64 帧、前置根窗口关闭 53 帧，均 PASS |

标准显示回调及 EGL 外部纹理导入日志确认合成器消费真实 Camera2 AHB；没有像素复制路径。
测试 app 在结束后显式清理所有协议对象和显示 surface。Activity 日志确认流和 reader 被释放。
日志保存在本地 build/logs/camera-*.log，不包含相机图像。
未覆盖外接摄像头物理热插拔、JPEG/RAW，以及其他厂商设备。
