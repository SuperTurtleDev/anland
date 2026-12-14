# wl_output 刷新率

v6 的多屏绑定与热插拔规则见 [v6 多屏刷新率与窗口归属](v6-displays.md)。
以下为早期单屏版本的设计及真机验证记录。

## 早期版本

刷新率使用标准 `wl_output.mode.refresh`，单位 mHz，不扩展 awl-screen-protocol-v1。
绑定 `wl_output` 即接收当前 mode，之后每次更新主动发送 mode；版本 2+ 随后发送 done。
未绑定的客户端不接收；release 销毁 output 资源后停止投递。

## Android 上报

Activity 在成功 attached（包含 resume/re-attach）时读取当前 `Display.getRefreshRate()`，
并在当前显示器 `onDisplayChanged` 时重新读取。即使值相同，也允许更新事件再次发送。
Android 36+ 显式监听 DISPLAY_CHANGED 与 DISPLAY_REFRESH_RATE；旧版沿用 DisplayListener。
监听器仅在 Activity attached 且 resumed 时存活，pause、Surface 销毁、换根窗口和 Activity
销毁时卸载。无定时轮询，也无逐帧上报。

Java 将 Hz 四舍五入为整数 mHz（59.94 Hz → 59940），通过单向 Binder 发送 root ID、
Activity host token 与 mHz。daemon 校验调用者窗口权限、attached 状态及 host token，
忽略旧宿主/已 detach 的报告。无效读数使用 0 表示未知，没有有效 Display 时暂不发送。

## 虚拟 output 语义

当前只有一个共享虚拟 wl_output，尺寸继续按现有规则只增不减。刷新率采用最近一次
有效 Activity 报告，并发送给所有已绑定的 output 资源。多窗口跨不同物理屏幕时，
它不能同时表达各屏幕的独立刷新率；本次不引入多 output 或按窗口定制 output。

首次 Activity 报告之前保留现有启动刷新率（当前默认 60000 mHz，非实测值）；之后缓存
mHz 原值，窗口尺寸增长和后续 bind 均使用缓存值，不先取整为 Hz。
无 Activity 时保留最后的 mode，detach 不伪造屏幕拔出。mode/done 与 bind/release/尺寸更新
使用同一 output 拓扑锁，防止资源释放后投递。Binder 宿主状态锁不嵌套 output 拓扑锁。
这是显示模式属性，不是帧回调或 VSYNC 时间戳，也不涉及 ANW fence。

## 验证

构建 native、APK、module。真机通过标准 wl_output listener 验证：bind 初始 mode、
attached 更新、系统刷新率切换触发 changed、重新 attach（值相同也发送）、release 后无事件、
重新 bind 获取缓存值，以及不绑定 output 时无事件。检查 mode 后跟 done（版本 2+）。
临时系统刷新率设置必须在 finally 中恢复；ROM 未采纳切换时明确记录未覆盖。
Bionic screen 测试程序增加 `output` / `unoutput` 命令，只使用标准 wl_output 接口。

### 真机结果（2026-12-05）

设备 Xiaomi 2512BPNDAG，Android 17 / API 37。native、APK、module 构建通过，
APK 经 `su pm install` 安装，daemon 已热更新，模块经 `ksud module install` 更新。
运行 `python3 tests/awl_output_refresh_device.py` 全部通过：

- bind 初始 60000 mHz，Activity attached 后收到实测 120000 mHz。
- 当前显示器在 60 / 120 Hz 切换时，两个独立客户端收到 60000 / 120000 mHz。
- 从未绑定 output 的客户端无 mode；release 后停止投递，重新 bind 获取缓存值。
- Activity pause 后停止上报；两次重新进入均收到 mode/done，读数均为 120000 mHz。
- 根窗口销毁后保留最后的 mode；全部 mode 都带 CURRENT | PREFERRED，随后有 done。

设备采用自适应刷新率：只提高系统刷新率上限时可能仍停留在 60 Hz，测试在窗口内容区
产生一次点击以触发升频；重新进入时也可能临时升到 120 Hz，即使系统配置为 60 Hz。
上报值始终来自 Android Display，不从设置值推算。测试结束已恢复原来的 min（未设置）
与 peak（120）设置。构建及测试日志分别为 `build/logs/output-refresh-build.log` 和
`build/logs/output-refresh-device.log`。

未覆盖旧 Android DisplayListener 分支、wl_output v1 客户端、59.94 Hz 实际设备和多物理
显示器不同刷新率并存；当前共享单 output 的限制如上。
