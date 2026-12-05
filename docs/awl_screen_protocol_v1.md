# awl-screen-protocol-v1

全局接口 `awl_screen_protocol_v1`，版本 1；XML 为 `awl-screen-protocol-v1.xml`。
本协议枚举 Android 显示器、订阅插拔/属性变化，并为本 Wayland 连接创建的下一个根窗口
指定首次 attach 的显示器及初始尺寸。嵌套合成器可在创建根窗口前指定其初始输出尺寸。与 compositor 的虚拟 `wl_output` 分开，不改变现有输出协议。

## 屏幕列表与事件

每个 Wayland 连接最多一个存活的 screen 对象。绑定即订阅，立即对已知屏幕发送 `added`。
Android 监听器尚未提供快照时列表查询返回 `unavailable`，不能把它当作确定的空列表。
监听器恢复后重新同步列表。客户端应查询属性，不把显示 ID 当成永久硬件标识。

```text
request destroy()
request get_screens(uint serial)
request get_screen(uint serial, int display_id)
request set_next_window(uint serial, int display_id, int width, int height)
request clear_next_window()

event added(int display_id)
event removed(int display_id)
event changed(int display_id)
event screen(uint serial, int display_id, string name, uint kind,
             int physical_width, int physical_height,
             int logical_width, int logical_height,
             int width_mm, int height_mm, uint rotation, int density_dpi)
event done(uint serial, uint status)
event consumed(uint serial, object<wl_surface> window)
```

- `get_screens` 返回当前快照中的每个 `screen`，最后 `done`；`get_screen` 返回单个记录与 `done`。
  快照传输与插拔更新串行化。`serial` 由 app 分配，关联请求与结果。
- `added`/`removed` 为 Android 显示器增加/移除；`changed` 表示已有显示器的尺寸、方向、
  名称等属性变化，收到后再次查询。显示器休眠不等同于拔出。
- 包含内置屏、外接屏和公开的虚拟/无线显示器。过滤 Android private 显示器，
  枚举可见不保证该显示器的 Android 策略允许指定 Activity 启动。
- `kind` 对应 Android 类型：unknown=0、internal=1、external=2、wifi=3、overlay=4、virtual=5。
- physical_width/height 是当前 Display.Mode 的物理像素尺寸，按模式原始方向；
  logical_width/height 是当前方向下 Android `getRealSize` 报告的显示器像素范围，可能受分辨率覆盖影响。
- rotation 为相对设备自然方向的 0/90/180/270 度，不是横竖屏布尔值。
- width_mm/height_mm 由物理模式像素与 Android 报告的 xdpi/ydpi 估算，四舍五入为毫米；
  DPI 缺失或无效时返回 0，表示未知。它不是 EDID 测量值，不保证物理测量精度。
- density_dpi 是 Android 逻辑密度，不用于上述毫米计算。

status：ok=0、unavailable=1、unknown_display=2、invalid_size=3。
manager 协议错误：already_bound=0。

## 下一个根窗口

`set_next_window` 原子设置一份待消费配置；同一对象的后一次有效请求替换前一次。
请求先返回 `done`；无效请求保留原待消费配置。

- display_id=-1 表示使用 Android 默认启动选择；其他值必须存在于当前显示器快照。
- width/height 单位为目标显示器上的像素；两者同时为 0 表示采用现有窗口默认尺寸；
  否则两者均须在 1–16384 范围内。
- `clear_next_window` 清除尚未消费的配置。destroy 取消订阅并清除待消费配置。
- 在该连接下一次成功创建 `xdg_toplevel` 或 Xwayland 根角色时消费，发送
  `consumed(serial, window)`。不是首次 buffer commit 顺序，也不是异步 Activity 启动顺序。
  必须在创建顶层角色前提交请求；无角色 surface、subsurface、popup 不消费配置。
- 消费结果存入该根窗口，首次 attach 前不会因 screen 对象销毁而丢失。
  创建后未映射便销毁仍算已消费，不把配置退给下一个窗口。
- xdg 根窗口的首次 configure 使用请求尺寸，之后以 Android Surface 的实际尺寸为准。
  Xwayland 的 X 端尺寸协商不变，Android 启动边界采用请求尺寸。
- “应用”在协议内指当前 Wayland 连接，不跨同 UID 的不同连接共享。
  Xwayland 的所有 X 客户端共用一条连接，因此这是 Xwayland 连接级控制，无法按 X 应用 PID 隔离。

## Android attach

原生自动 attach 和 libawl 的 `Awl.attachWindow` 都读取根窗口保存的启动参数：
通过 `ActivityOptions.setLaunchDisplayId` 指定屏幕，通过 `setLaunchBounds` 请求初始矩形。
指定尺寸时申请 Android freeform 窗口，矩形放在目标显示器中间并裁剪到显示范围。
只指定屏幕不改变窗口模式。不修改用户全局 freeform 设置。

Android/ROM 可以拒绝或调整显示器、freeform 模式或边界；本协议不承诺强制实现任意尺寸。
目标在请求成功后被拔出，或者 Android 拒绝启动时，回退到默认显示器/系统窗口模式并记录日志。
实际窗口尺寸通过既有 xdg configure/Surface resize 返回；客户端不能假设请求尺寸已被系统采纳。
已有窗口重新 attach 以现有任务的位置和尺寸为准，不移动它来重复满足首次启动配置。
直接提供自建 Activity/Surface 的消费者应使用 libawl attach API 或自行应用查询到的参数。

Android 屏幕监听独立于窗口 Activity 存活：root Java helper 使用 DisplayManager listener，
将完整快照经受 root 限制的 Binder 入口送给 daemon；没有根窗口时也能订阅事件。
监听器适配 Android 的内部事件掩码，订阅 added、removed 和基本属性 changed。
helper 随 daemon 退出，daemon 监护重启 helper。宿主 APK 缺失或监听失败时报告 unavailable。
启动前验证包管理器返回的 APK 路径；helper 启动失败时自动 attach 回退到原有 am 启动。
模块允许 system_server 读写本 daemon 域的命令管道，使 pm path 能经 Binder 返回路径；
这不要求关闭系统 SELinux enforcing。

## 所有权与验收

屏幕快照由 daemon 持有，订阅资源随连接/对象销毁释放；绑定屏幕不获得硬件独占权。
根窗口销毁清除启动参数；同一 wl_surface 上的新顶层角色重新消费新配置。
回调不得在持有屏幕状态锁时进入窗口拓扑或同步调用 Android，避免与 attach 锁反转。

测试包括：无窗口枚举、属性查询、未知屏幕/非法尺寸、一次性消费、仅 popup 不消费、
连续根窗口顺序、映射前保存与清除、多连接隔离、窗口默认恢复，以及显示器增加/移除/旋转。
Bionic app 创建测试窗口并记录 consumed、configure；真机使用 Android 虚拟显示器辅助覆盖
插拔事件，真实 HDMI/USB-C 显示器未连接时明确记录未覆盖，不能以虚拟屏测试代替硬件结论。

尺寸验收分别记录请求值、首次 configure、Android 任务边界和实际 Surface configure，
覆盖 0×0、1×1、320×240、640×480、800×600、480×800、1024×768、1280×720、
1920×1080、1200×2608、2608×1200、16384×16384，以及只一边为 0、负数和超过上限。
尺寸被 ROM 调整不算协议失败，但首次 configure 与有效请求不符、无效请求覆盖待消费配置属于失败。

## 构建与测试程序

```sh
ANDROID_HOME=/home/wyb/android-sdk JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 \
  make native apk module NDK_VERSION=29.0.14206865
# 部署当前 APK、daemon 和模块策略，设备配置 auto_attach=1 后：
PYTHONDONTWRITEBYTECODE=1 python3 tests/awl_screen_device.py
PYTHONDONTWRITEBYTECODE=1 python3 tests/awl_screen_sizes.py
```

Bionic 客户端产物为 `build/libawlscreentest.so`。运行时设置
`XDG_RUNTIME_DIR=/data/local/tmp/awl WAYLAND_DISPLAY=wayland-0`。
stdin 命令：`list SERIAL`、`query SERIAL DISPLAY`、`next SERIAL DISPLAY W H`、
`clear`、`new INDEX`（创建根角色，暂不映射）、`map INDEX`、`destroy INDEX`、
`bare INDEX`、`popup INDEX PARENT_INDEX`、`unbind`、`bind`、`duplicate`、`quit`。
窗口 INDEX 为 0–63。客户端打印 added/removed/changed、screen、done、consumed 和 size。

自动测试临时修改 Android overlay_display_devices 与旋转设置，并在 finally 中恢复。
尺寸测试输出 `build/logs/screen-sizes.json`，同时保存每组 Android Activity 任务边界；
协议测试输出在 `build/logs/screen-a.log`、`screen-b.log` 等文件。

## 真机结果（2026-12-05）

设备 Xiaomi 2512BPNDAG，Android 17 / API 37，内置屏 1200×2608。
原生 daemon、Bionic 测试程序、APK/AAR、模块 ZIP 构建通过；APK 通过 `su pm install` 安装，
模块通过 `ksud module install` 安装并更新当前运行的 daemon。

- 无窗口枚举、属性查询、非法屏幕/尺寸保留旧配置、一次性消费、后请求覆盖、clear、
  对象销毁、未映射根销毁、多连接隔离，以及 bare surface/popup 不消费均通过。
- 已消费配置在 screen 对象销毁后仍用于首次 attach；重复绑定按协议报错。
- Android 800×600 模拟显示器 added/removed 和属性查询通过；拔出后查询返回 unknown_display，
  拔出前创建、拔出后映射的根窗口回退到主屏通过。
- 旋转后收到 changed，属性由逻辑 1200×2608 / 0° 变为 2608×1200 / 90°，
  物理模式像素保持 1200×2608。
- Android 17 内部监听掩码发生变化，已通过反射适配；修复后拔出和旋转事件均已真机复测。
- 此 ROM 拒绝在模拟显示器上启动 Activity（launchDisplayId SecurityException），
  默认屏回退已验证；成功在副屏显示窗口、真实 HDMI/USB-C 插拔、旧版 Android、
  第三方 libawl 手动 attach 和 Xwayland 路径尚未真机覆盖。

12 组有效尺寸测试结果如下。除 0×0 采用默认 800×600 外，首次 configure 均与请求一致；
Surface 列记录 ROM 调整后的实际尺寸，不承诺其他设备具有相同行为。

| 请求尺寸 | 首次 configure | attach 后 Surface |
| --- | --- | --- |
| 0×0 | 800×600 | 1200×2608 |
| 1×1 | 1×1 | 1×1 |
| 320×240 | 320×240 | 1200×1920 |
| 640×480 | 640×480 | 1200×1920 |
| 800×600 | 800×600 | 1200×1920 |
| 480×800 | 480×800 | 480×800 |
| 1024×768 | 1024×768 | 1200×1920 |
| 1280×720 | 1280×720 | 1200×1920 |
| 1920×1080 | 1920×1080 | 1200×1920 |
| 1200×2608 | 1200×2608 | 1200×2608 |
| 2608×1200 | 2608×1200 | 1200×1200 |
| 16384×16384 | 16384×16384 | 1200×2608 |

另外 0×480、640×0、-1×480、640×-1、16385×480、640×16385 均返回 invalid_size，
且后续根窗口仍消费此前有效的 641×481 配置。
