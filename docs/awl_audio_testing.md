# AWL 音频：构建与真机测试

协议：[awl_audio_protocol_v1](awl_audio_protocol_v1.md)。测试程序源码：
[awl_audio_test.c](../services/waylandbridge/awl_audio_test.c)。

## 构建

```sh
export ANDROID_HOME=/home/wyb/android-sdk
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
make native apk module NDK_VERSION=29.0.14206865
```

产物：

- `build/waylandbridge`：含音频控制协议和 Binder fd 转发的守护进程。
- `build/anland-wayland.apk`、`build/anland-awllib.aar`：含 Activity 音频服务端。
- `build/module/anland-awl.zip`：用于 KernelSU / SukiSU 的模块。
- `build/libawlaudio.so`：arm64 Bionic 可执行文件；虽然使用 `.so` 文件名，运行方式仍是可执行程序。

## 运行

程序必须能创建并映射顶层窗口，宿主必须处于可见、可挂载 Activity 的状态。
通过 `WAYLAND_SOCKET` 继承连接也可运行，使用方式与 `libawl` 的其他客户端相同。
以下示例使用已开启的 Unix socket 监听，`runtime_dir` 按设备配置调整。

```sh
adb push build/libawlaudio.so /data/local/tmp/awlaudio
adb shell "su -c 'chmod 755 /data/local/tmp/awlaudio'"
adb shell "su -c 'XDG_RUNTIME_DIR=/data/local/tmp/awl WAYLAND_DISPLAY=wayland-0 /data/local/tmp/awlaudio list'"
```

命令行：

```text
awlaudio list
awlaudio play|record [设备ID] [格式] [采样率] [声道掩码] [秒数] [结束方式]
```

默认 ID 为 `0`，格式为 `1`（S16），采样率为 `48000`，时长为 `2` 秒。
播放默认掩码为 `3`（FRONT_LEFT / FRONT_RIGHT），采集为 `4`（FRONT_CENTER）。
格式 `2` 为 packed S24，`3` 为 S32，`4` 为 Float32。
默认 ID 不代表系统默认设备，必须先查看枚举结果；输入和输出 ID 分开解释。

```sh
# 以下 ID 来自本次手机的枚举快照，其他设备必须先 list。
# 输出 ID 1：48 kHz、S16、立体声、440 Hz 低幅度测试音。
adb shell "su -c 'XDG_RUNTIME_DIR=/data/local/tmp/awl WAYLAND_DISPLAY=wayland-0 /data/local/tmp/awlaudio play 1 1 48000 3 2 endpoint'"

# 输入 ID 0：48 kHz、Float32、单声道。
adb shell "su -c 'XDG_RUNTIME_DIR=/data/local/tmp/awl WAYLAND_DISPLAY=wayland-0 /data/local/tmp/awlaudio record 0 4 48000 4 2 window'"
```

采集需要宿主获得 Android `RECORD_AUDIO` 权限。没有权限时返回 `permission_denied`，
Activity 请求系统授权；允许后重新运行测试。已明确授权的自动化测试也可以使用 root
`pm grant com.anlandnext android.permission.RECORD_AUDIO`。`record` 模式只计算字节数、RMS、峰值，
不保存音频文件。每次正常采集先验证 300 ms 内没有数据，再发送两次 `start_stream` 验证启动及幂等性。

结束方式：

| 参数 | 检查 |
| --- | --- |
| `endpoint`（默认） | 销毁端点，保留本地 fd 检查 HUP / EOF |
| `window` | 销毁顶层窗口角色，检查 HUP / EOF |
| `peer` | 客户端直接关闭 fd |
| `no-start` | 输入始终不发 start，要求数据量为零；最后销毁端点检查 HUP |
| `cycles` | 同一端点连续创建并关闭 24 个 fd，保留全部流对象至循环结束，检查服务端是否仅凭 fd 关闭释放资源；输入不启动采集 |
| `invalid-id` | 强制使用 `UINT32_MAX` ID，要求创建失败状态为 `invalid_device` |
| `invalid-spec` | 强制使用未知格式，要求创建失败状态为 `unsupported_spec` |
| `external` | 在给定时长内等待外部中断，必须先传输 PCM，再收到 HUP，否则失败 |

程序成功退出码为 `0`，失败为非零，并输出 `PASS` / `FAIL`。有超时保护，
不会在窗口未挂载或服务不可达时无限等待。

## 2026-12-05 真机结果

设备：Xiaomi `2512BPNDAG`（`nezha`），arm64，Android 17 / API 37，SELinux enforcing。
使用 `su -c pm install -r` 更新 APK，使用 `ksud module install` 安装模块。

枚举得到输出 `4` 个、输入 `6` 个；数量事件仅包含数量。
本次输出 ID `1` 对应内置扬声器，输入 ID `0` 和 `2` 对应两个内置麦克风端点。
Activity 的实际路由日志分别为 Android 设备 `3`、`24`、`26`。
这些是本次设备快照的结果，不能硬编码为其他手机的编号。

| 测试 | 结果 |
| --- | --- |
| 输出 ID 1，S16 / 48000 Hz / 立体声 | 通过，PCM 送入 AudioTrack；销毁端点后 HUP |
| 输出 ID 1，Float32 / 44100 Hz / 单声道 | 通过；销毁窗口后 HUP |
| 输入 ID 0，S16 / 16000 Hz / 单声道 | 通过，收到非零 PCM |
| 输入 ID 0，Float32 / 48000 Hz / 单声道 | 通过，收到非零 PCM |
| 输入 ID 0，packed S24 / 48000 Hz / 立体声 | 通过，收到非零 PCM |
| 输入 ID 2，S16 / 48000 Hz / 单声道 | 通过，实际路由为设备 26，收到非零 PCM |
| 输入在 start 之前 | 300 ms 内无数据；整个 no-start 测试数据量为零 |
| 重复 start | 通过，没有重建或重启流 |
| 非法 ID、未知格式 | 分别返回状态 2、3，Wayland 连接保持可用 |
| 未启动麦克风，仅关闭客户端 fd，重复 24 次 | 通过；保留 Wayland 流对象期间未耗尽 16 条服务端流限额 |
| Android 禁止进行中的麦克风访问 | 通过，客户端收到 HUP；没有持续补静音 |

Android 中断测试先等待客户端报告 `PCM active`，临时将 **宿主 UID** 的
`RECORD_AUDIO` AppOps 设为 `ignore`，结束后在 finally 中恢复原来的 `foreground`。
这验证系统报告采集被静音/中断后的 socket 关闭路径，不以全零采样本身判断断流。

构建、设备枚举、测试矩阵和中断结果保存在本地 `build/logs/audio-*.log`。
这些日志不包含录音内容，不纳入源码版本管理。

实测边界：本次没有外接 USB / 蓝牙音频设备，尚未验证物理热插拔；也没有可用的
S32 或超过立体声的输入设备用于实测。支持规格由每次查询结果决定。
播放验证以客户端传输、实际路由和 AudioTrack 播放计数为依据，不替代人工音质验收。
