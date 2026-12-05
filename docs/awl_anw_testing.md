# ANW 验证记录

日期：2026-12-05。设备：Xiaomi 2512BPNDAG，Android 17 / API 37，adb `d29cc32a`。
以下早期记录对应初始 ANW；相机随后已恢复为独立 SHM 协议。

## 构建与运行

使用 NDK 29.0.14206865、JDK 17：

```sh
ANDROID_HOME=/home/wyb/android-sdk JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 \
make native apk module NDK_VERSION=29.0.14206865
```

产物：`build/waylandbridge`、`build/anland-wayland.apk`、`build/module/anland-awl.zip`、
Bionic 可执行测试 `build/libawlanwtest.so`。
APK 使用 `su pm install -r` 安装，daemon 使用模块目录内的 service.sh 启动。
测试可执行文件推送为 `/data/local/tmp/awlanwtest` 并 chmod 755：

```sh
adb shell "su -c 'XDG_RUNTIME_DIR=/data/local/tmp/awl WAYLAND_DISPLAY=wayland-0 /data/local/tmp/awlanwtest fence 3'"
```

模式：`display`、`fence`、`cancel`、`idle`、`held`、`root`、`disconnect`；第二参数为秒数（1–60）。
`idle/held` 打印 LIFECYCLE_READY 后，另行通过 root `input keyevent KEYCODE_HOME` 离开 Activity，
或 `killall -9 com.anlandnext` 模拟宿主死亡。`root` 自行销毁根窗口，`disconnect` 持有 buffer 直接断线。
测试返回 77 表示布局或 native fence 不支持，不能记为通过。

## 实际结果

- native/APK/module 构建通过，`git diff --check` 通过。
- 最终 GPU usage（无 CPU usage 提示）下，`fence 3` 完成 362 帧，6 次注册、357 次复用、6 次 closed。
  发送 queue_fenced 后立即 pop，未等待 queue 的 done。客户端测得 queue 到下次 popped 平均 5.497 ms，
  最大 12 ms；此数值包含 native BQ 调度与 Wayland 往返，不是纯 queueBuffer 耗时，也不是 legacy 对比。
- `cancel 2` 完成 9412 次周转，2 个 handle 均关闭；该项在移除 CPU usage 前测试。
- `display 10` 完成 1204 帧，6 个 handle 均关闭；截图确认图案出现在 (20,40)、320×240 区域。
  该截图在移除 CPU usage 前采集，最终 fence 测试也完成同样的 DMA-BUF CPU 绘制路径。
- 空闲 Activity 离开、持有 buffer 的 Activity 离开、持有 buffer 时 Activity 进程死亡均收到一次 ended；
  持有的 buffer 可以归还，随后收到 closed。根窗口销毁测试收到 ended(window_gone)，归还与清理通过。
- eventfd 回收修复后，连续 8 次持有 buffer 断线，daemon fd 数始终为 16（测试前/每次测试后/最终）。
  Binder 线程池在此期间从 10 个总线程增长至 11 个；不以线程总数恒定作为验收条件。
- 当时 camera global 尚未恢复；当前 ANW 测试已移除这一历史断言。

日志与截图在本地忽略目录 `build/logs/`：`anw-fence-final.log`、`anw-cleanup-final.log`、
`anw-cancel.log`、`anw-display.log/png`、`anw-idle.log`、`anw-held.log`、`anw-root.log`、`anw-death.log`。

## 验证边界

测试 app 的图像由 mmap + DMA_BUF_IOCTL_SYNC 写入；服务端不映射/复制像素。
fence 模式使用 EGL pbuffer 生成真实 sync_file，验证传递路径；没有将该 pbuffer 当作 DMA-BUF GPU 导入测试。
服务端源码中 queue/cancel 直接调用 native 函数并转交 fd，不 poll、不 glFinish、不调用 Activity 查询状态。
未覆盖人为延迟且保持未触发的 fence、Linux/KWin GPU 导入直出、其他厂商 mapper、旋转/多屏并发和旧 Android。
缺少 mapper 元数据时仍返回带 known 标记的未知描述；当前可导出 plane fd 的 vendor 路径为 QTI，其他路径待验证。


## 格式与色彩空间扩展（2026-12-05）

已构建 native/APK/module，并使用 su pm 更新 APK、原子替换当前模块 daemon。
自动设备测试：`python3 tests/awl_anw_formats_device.py`。
单独运行：`awlanwtest fence 2 abgr2101010 pq`；格式参数支持 argb8888、abgr8888、
xbgr8888、abgr2101010，色彩空间支持 srgb、p3、pq、hlg。不传格式保留旧默认构造。

- 设备公布 10 个组合：四种格式分别支持 sRGB/P3，ABGR2101010 另支持 PQ/HLG。
  十个组合全部通过带真实 native fence 的连续周转测试，实际导出 FourCC 与请求一致。
- 10bit PQ 的 2 秒测试完成 241 帧，5 个 handle 全部关闭，queue 到 pop 平均 4.826 ms；
  此数字包含 BQ 调度和协议往返，不代表纯 queueBuffer 时间。
- 8bit+PQ、无原生映射的 ARGB2101010、未知色彩空间均返回 unsupported。
  三种失败后均在同一个根窗口重新创建默认 ANW 并正常周转，无须重建根窗口。
- 创建前能力查询、提前销毁 pending 查询、持有 lease 时查询均通过；查询不关闭 ANW。
- 10bit PQ cancel、持有 buffer 时根窗口销毁及最终 closed 数量检查通过。
- ARGB8888、ABGR8888、10bit SDR、10bit PQ 分别运行 7 秒预览并保存截图及 SurfaceFlinger
  dump。PQ dump 确认 ANW 图层为 `BT2020_PQ (163971072)`，SDR 图层为 sRGB；
  不是仅更改协议标签。测试图案按实际通道顺序和位深写入。

日志：`build/logs/anw-formats-device.log`、`anw-format-*.log`、`anw-retry-*.log`、
`anw-visual-*.log/png`、`anw-sf-*.txt`。十五项自动测试全部 PASS，无 SKIP；
同根重试和四项预览也全部 PASS。`git diff --check` 通过。

能力是当前根窗口所在显示器及分配器的快照，仅发布本协议支持原生映射的格式。
尚未验证无 HDR 屏幕、外接屏换屏、其他厂商和旧 Android；没有测量实际面板 nit 或色准。
测试像素仍由 app CPU 写入，native fence 来自独立 EGL pbuffer；不冒充 Linux/KWin GPU 导入测试。
HDRW/HDRG 与普通 surface 的色彩协议、合成器输出设置留待后续实现。
