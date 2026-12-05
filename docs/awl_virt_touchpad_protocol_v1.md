# awl-virt-touchpad-protocol-v1

XML 文件为 `awl-virt-touchpad-protocol-v1.xml`；Wayland 全局为
`awl_virt_touchpad_protocol_v1`，窗口声明对象为 `awl_virt_touchpad_v1`，版本 1。

## 窗口声明

```text
awl_virt_touchpad_protocol_v1.destroy()
awl_virt_touchpad_protocol_v1.get_touchpad(new_id<awl_virt_touchpad_v1>, wl_surface window)
awl_virt_touchpad_v1.destroy()
```

app 为自己的根窗口（xdg_toplevel / Xwayland）持有 touchpad 对象，声明该窗口使用虚拟屏幕触摸板。
可在建立顶层角色后、映射前声明。非根窗口为 invalid_surface=0 协议错误。
同一窗口允许多个声明，最后一个对象销毁才恢复直接触摸。销毁 manager 不影响已创建对象。
窗口销毁或客户端断开时声明失效；Activity 暂停取消当前手势，重新挂载后仍遵循存活声明。
声明无事件；控制状态经 Binder 推送到 Activity 主线程，因此模式切换不是输入事件屏障。

## 输入语义

不是禁止触控，而是替换直接触摸路径：Activity 的所有屏幕触摸先经过 legacy Touchpad 状态机，
再产生新的鼠标移动、鼠标按键、滚动或重新映射的触摸事件。原始触摸不再同时直接发送。
外接鼠标和 Android 已分类的物理触摸板保留各自输入路径。

手势逻辑移植自 legacy `consumers/anland_v5/android_consumer/.../Touchpad.java`：

- 单指相对移动，保留加速、平滑及抖动阈值；指针保持在窗口范围内，抬指不跳转。
- 单指轻点左键、双击、长按拖动，保留 legacy 的时间与位移阈值。
- 双指同向移动滚动，双指轻点右键；滚动结束发送 finger axis_stop。
- 双指捏合及三指以上手势转为新触摸，按等比方形区域映射到当前指针附近，保留 legacy 默认 gesture scale=800。
- 模式切换、取消、窗口失焦和 Activity 暂停释放拖动按钮及已转发触点，避免卡键；正在进行的原始手势在切换时取消，等下一次 DOWN 开始新模式。

兼容性修正：legacy 的 maxMag/minMag 在两指等幅反向位移时都选中第二指，导致捏合误判滚动。
移植版让等幅时分别选取两指，保持反向符号，按预期转为映射触摸。
保留 legacy 阈值及正常手势语义，同时修正以下中断和事件边界。

### 状态机边界

- 只有 DOWN 建立手势；UP/CANCEL、失焦及模式切换结束手势，后续孤立 MOVE/UP 被忽略。
  未结束时收到新的 DOWN，先释放旧手势的按钮/触点，再开始新手势。
- CANCEL 同时清除双击历史；正常 UP 保留连续轻点的 legacy 双击语义。
- 单指及双指轻点检查释放事件中的最终位移，不能因缺失最后一次 MOVE 而误点击。
- 双指阶段按 pointer ID 跟踪接触点，事件内索引重排不改变滚动/捏合分类。
- 滚动减少为单指、取消或转换为映射触摸时，先结束滚动；三指转换必须在第一个
  touch_down 前发送 axis_stop。映射触摸一旦开始，保持到整段手势结束，不在抬到一指时切回鼠标。
- 所有出口保证每个合成按钮 press 有 release、每个映射 touch_down 有 touch_up，
  重复取消不得重复释放。任务列表导致的 Activity 失焦/暂停使用同一取消路径。

触摸板只产生标准 wl_pointer / wl_touch 输入，不定义第二套指针协议。
指针图像由 app 用 wl_pointer.set_cursor 提供，合成器显示；协议不内置固定指针。
已有 pointer lock/confine 继续约束虚拟指针；lock 只发送相对移动，confine 保持在约束区域内。

## 验证

Bionic 测试 app 创建根窗口、持有声明，设置自定义彩色指针 surface，记录标准输入事件。
Android 注入测试检查相对移动、单击、双击、拖动、双指右键/滚动、捏合/多指映射，
确认单指触摸板输入不同时产生原始 touch；销毁最后一个声明后恢复直接触摸。
检查暂停/恢复、窗口销毁与手势取消不残留按钮/触点。

## Bionic 测试运行

`make native apk module NDK_VERSION=29.0.14206865` 生成宿主、模块及 `build/libawlpadtest.so`。
按 su pm / ksud CLI 安装并启用新 daemon 后，把测试程序部署为 `/data/local/tmp/awlpadtest`（chmod 755）。
程序从 stdin 接收 `drop-one`、`direct`、`enable`、`quit`，其他文本只作为测试阶段标记。
启动时在映射前持有两个声明，以检查初次 Activity 挂载时同步输入模式。

测试使用 `tests/AwlTouchpadInject.java` 经 root app_process 注入真实 Android MotionEvent，
`tests/awl_touchpad_device.py` 检查 app 收到的标准 Wayland 事件，不绕过 Activity 手势处理。
测试期间不要同时操作手机屏幕，以免外部输入混入断言。

```sh
mkdir -p build/pad-inject/classes build/pad-inject/dex
javac -source 8 -target 8 -cp "$ANDROID_HOME/platforms/android-36/android.jar" \
  -d build/pad-inject/classes tests/AwlTouchpadInject.java
"$ANDROID_HOME/build-tools/36.0.0/d8" \
  --lib "$ANDROID_HOME/platforms/android-36/android.jar" \
  --output build/pad-inject/dex build/pad-inject/classes/AwlTouchpadInject.class
(cd build/pad-inject/dex && zip -q ../inject.jar classes.dex)
adb push build/pad-inject/inject.jar /data/local/tmp/awl-pad-inject.jar
adb push build/libawlpadtest.so /data/local/tmp/awlpadtest
adb shell "su -c 'chmod 755 /data/local/tmp/awlpadtest'"
python3 tests/awl_touchpad_device.py
```

测试截图 `build/logs/pad-custom-cursor.png` 仅包含测试窗口的棋盘与 app 自定义指针。
输入日志为 `build/logs/pad-device.log`；实际覆盖范围见下方验证记录。

### 独立状态机回放

`TouchpadStateTest` 直接调用生产 Touchpad，并使用 Android 原生 MotionEvent，
不注入系统输入。固定 touchSlop=24，检查释放配对、索引重排、释放时位移、取消后历史、
新 DOWN 替换旧手势和 500 组固定种子多指流。它不代替 Activity/Wayland 真机集成测试。

```sh
mkdir -p build/pad-state/classes build/pad-state/dex
javac -source 8 -target 8 -cp "$ANDROID_HOME/platforms/android-36/android.jar" \
  -d build/pad-state/classes app/libawl/src/main/java/com/anlandnext/awl/Touchpad.java \
  tests/TouchpadStateTest.java
"$ANDROID_HOME/build-tools/36.0.0/d8" \
  --lib "$ANDROID_HOME/platforms/android-36/android.jar" \
  --output build/pad-state/dex build/pad-state/classes/com/anlandnext/awl/*.class
(cd build/pad-state/dex && zip -q ../state.jar classes.dex)
adb push build/pad-state/state.jar /data/local/tmp/awl-pad-state.jar
adb shell su -c 'CLASSPATH=/data/local/tmp/awl-pad-state.jar app_process /system/bin com.anlandnext.awl.TouchpadStateTest'
```

窗口集成测试会打开 Android 最近任务列表以中断拖动、滚动和三指手势，再通过原窗口
`anland://win/<id>` Intent 恢复同一任务。检查结束事件和恢复后的输入，不依赖 BACK 恰好返回测试窗口。

### 本次验证记录

设备为 Xiaomi 2512BPNDAG，Android 17 / API 37。

- native、APK、AAR 和模块构建通过；已通过 su pm / ksud CLI 安装，当前 daemon 已更新。
- 真机通过移动、自定义指针、单击/双击、拖动/取消、双指右键/滚动、捏合、三指映射、
  捏合取消、滚动转映射触摸前 axis_stop、多声明、恢复直接触摸及切换期间丢弃孤立 UP。
- 独立状态机回放通过定向转换及 500 组固定种子多指流，1521 次结束检查无按钮/触点残留。
- 暂停/恢复集成脚本未通过：`dumpsys activity top` 超时且未能识别测试窗口，
  因而不能声称任务列表中断后的释放及恢复已完成端到端验证。
- pointer lock/confine、外接鼠标及物理触摸板未做本轮设备验证；后续公测继续覆盖。

构建、状态机与集成输出分别在 `build/logs/pad-final-build.log`、
`build/logs/pad-state.log`、`build/logs/pad-matrix.log`（本地产物，不纳入 Git）。
