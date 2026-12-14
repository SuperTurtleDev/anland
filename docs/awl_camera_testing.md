# Camera2 SHM 测试

当前相机协议使用客户端提供的 sealed memfd，按 poll 返回 I420 或 NV12。
测试程序为 Bionic Wayland 客户端 `libawlcamtest.so`，CPU 将收到的 YUV 转为 RGB，
用普通 wl_shm 三缓冲显示并等待 release。它不调用 Android Camera API。

## 构建及运行

```sh
ANDROID_HOME=/home/wyb/android-sdk JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 \
  make native apk module NDK_VERSION=29.0.14206865
cc -std=c11 -Wall -Wextra -Werror -fsanitize=address,undefined \
  -Iinclude tests/awl_camera_shm_test.c -o build/camera-shm-host-test
build/camera-shm-host-test
python3 tests/awl_camera_shm_device.py
```

设备测试前安装当前 APK、daemon 和模块 SELinux 策略，允许宿主 CAMERA 权限。
脚本通过 su 运行测试，external 用例会按 HOME 检查 Activity pause。
单独运行：

```sh
adb shell "su -c 'XDG_RUNTIME_DIR=/data/local/tmp/awl WAYLAND_DISPLAY=wayland-0 /data/local/tmp/awlcamtest nv12 0 10 destroy'"
```

参数为格式、相机快照索引、秒数、结束方式（destroy/service/cancel/external）。
成功输出 PASS 并退出 0。相机图像只用于本地预览。

可在结束方式后指定第二个相机快照索引。使用 `concurrent 1` 时检查第二路创建、第一路未完成的 poll、两路各三帧及销毁第二路后第一路继续出帧。仅在设备支持对应组合时使用。用 `busy 0` 在第一路也为 0 时检查重复请求返回 busy，原流继续出帧。

    awlcamtest i420 0 2 concurrent 1
    awlcamtest nv12 0 2 busy 0

## 2026-12-05 已验证结果

Xiaomi 2512BPNDAG，Android 17 / API 37。native、APK、AAR 和模块构建通过；
宿主 ASan/UBSan 检查通过，覆盖 padding、交错色度、短末行、边界、seal 和只读 fd。

| 检查 | 结果 |
| --- | --- |
| 后置 I420 / NV12、前置 I420 / NV12 | 四项预览及 destroy 通过 |
| service 销毁、取消 pending poll、Activity pause | 三项通过 |
| 相机属性及规格枚举 | 2 个公开相机，后置 428 / 前置 902 个规格组合 |
| 最大像素属性 | 两个相机均为 4096×3072（12,582,912 像素） |
| 640×480 帧布局 | I420/NV12 均为 460800 字节 |
| 小 fd、未 seal、只读及管道 fd | 拒绝后仍能正常 poll |
| 帧内容、时间戳及尾部 canary | 内容变化、序列递增、尾部未改写 |
| torch_on/off 重复调用 | 后置成功；前置无闪光灯时 on 返回 3、off 返回 0 |
| 无 poll 及 pause 后查询 | 无额外通知，后续 poll 返回 end |

日志见 `build/logs/camera-shm-device.log` 及各 `camera-shm-*.log`。
预览截图已确认实际相机画面。测试结束释放流、服务、SHM 和显示 surface。
尚未验证真实 PipeWire 消费者、旧 Android 设备和其他厂商；PipeWire 兼容性依据
标准 I420/NV12 字节布局。torch_result 表示 Android 接受请求，不代表实测灯光亮度。
