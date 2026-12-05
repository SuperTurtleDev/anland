# awl_virt_keyboard_protocol_v1

状态：v1 实现已加入，验证方式与实际覆盖范围见文末。
XML 文件为 `awl-virt-keyboard-protocol-v1.xml`，全局接口为
`awl_virt_keyboard_protocol_v1`，窗口配置对象为 `awl_virt_keyboard_v1`，版本 1。

## 功能与配置归属

本协议的“虚拟按键”是 legacy `ExtraKeysBar` 的底部快捷按钮栏。
参考源码为 legacy 提交 `a9c8325c190ec4ea6cb60f16495ff3687be89ff6` 中的
`consumers/anland_v5/android_consumer/app/src/main/java/com/anland/consumer/ExtraKeysBar.java`。
它的典型布局是两行 ESC、TAB、CTRL、ALT、方向键等按钮；行数与每行内容可以由 app 改变。

一个根窗口配置同时管理以下两部分：

| 配置项 | app 声明时 | app 未声明时 |
| --- | --- | --- |
| 底部按钮栏及其布局、悬浮/inset | 完全由 app 提供 | 不显示按钮栏 |
| Android IME 的悬浮/inset | 覆盖该根窗口的 IME 设置 | 沿用窗口的 IME 设置 |

按钮栏没有宿主窗口设置、全局布局或隐式默认两行布局，也不读取 legacy 的 SharedPreferences。
app 要显示按钮栏，必须提交布局。两行只是常用配置，不是协议固定行数。
Android IME 是用户安装的输入法；本协议仅控制窗口如何避让它，其字符布局仍由输入法负责。

## 根窗口与对象

```text
awl_virt_keyboard_protocol_v1.destroy()
awl_virt_keyboard_protocol_v1.get_keyboard(new_id<awl_virt_keyboard_v1>, wl_surface window)

awl_virt_keyboard_v1.destroy()
awl_virt_keyboard_v1.set_config(uint serial, string config)

awl_virt_keyboard_v1.configured(uint serial)
awl_virt_keyboard_v1.rejected(uint serial, uint reason, string message)
awl_virt_keyboard_v1.text(uint serial, string text, uint modifiers)
awl_virt_keyboard_v1.awl_customkey(uint serial, uint id)
```

- `window` 必须是调用客户端自己的根窗口，支持 `xdg_toplevel` / Xwayland。
  不能给 subsurface、popup 或其他客户端窗口配置按钮栏。
- 可在创建顶层角色后、首次映射前创建对象及提交配置。
- 同一根窗口最多一个存活配置对象，避免多个配置的优先级争议。
- manager 销毁不影响已经创建的窗口配置对象。
- 对象新建时没有覆盖项：不显示按钮栏，IME 使用窗口设置。
- 对象销毁撤销全部覆盖项。根窗口或顶层角色销毁使对象失效并释放窗口端资源；
  客户端仍须销毁自己的代理。失效对象不能用于新角色或其他窗口。
- Activity 暂停不销毁配置，恢复或重新挂载时重放最新配置；断开 Wayland 连接则清除配置。

## 一份 config，整体替换

`config` 是 UTF-8 JSON 对象，`serial` 由 app 分配，用于关联结果与按钮事件。
一个存活对象内 serial 必须严格递增（包括被拒绝的请求）；用尽 uint 范围后重新创建对象。

每次 `set_config` 完整替换上一份配置，不做 JSON 增量合并：

- 省略 `bar` 或使用 `"bar": null`：隐藏并移除按钮栏。
- 省略 `ime_mode`：撤销 app 对 IME 的覆盖，恢复窗口设置。
- `{}`：移除按钮栏并恢复窗口 IME 设置。
- 只声明 `ime_mode`：只控制 IME，不创建按钮栏。
- 只声明 `bar`：显示 app 按钮栏，IME 继续使用窗口设置。

服务端先完整校验，再原子替换保存的配置。无效配置收到 `rejected`，旧配置继续有效。
成功收到 `configured(serial)` 表示 daemon 已接受并保存该配置；不代表 Android 已绘制完毕。
Activity 应用配置必须保持版本顺序，晚到的旧 Binder 消息不得覆盖新配置。
快速更新可以合并为最新显示状态，不保证每份配置都显示一帧。

`text` / `awl_customkey` 携带实际生成该事件的配置 serial，app 可识别切换期间的旧按钮事件。daemon 已接受更新后才到达的旧 Activity 按钮回调会被丢弃。
对象销毁后不再产生这些事件；已经排入 Wayland 连接的事件仍遵循连接顺序。

## JSON 字段

根对象只接受 `bar`、`ime_mode`。`ime_mode` 可取 `"overlay"` 或 `"inset"`。
`bar` 为 null 或以下对象：

| 字段 | 类型 | 规则 |
| --- | --- | --- |
| `mode` | string | 必填，`overlay` 或 `inset` |
| `rows` | array | 必填，按从上到下、从左到右排列的二维按钮数组 |
| `row_height_dp` | integer | 可选，默认 40，范围 24–96；仅是协议布局默认值，不读取窗口设置 |

每行按钮等宽，各行可以有不同按钮数。按钮栏横跨 Activity 内容区宽度，使用 Android dp 布局；
Wayland 窗口尺寸仍使用现有坐标与缩放规则。
`rows` 的长度就是行数，不另设可能与数组冲突的 `row_count`。

每个按钮必须包含 `label` 和 `type`：

| type | 额外字段 | 行为 |
| --- | --- | --- |
| `key` | `code`，可选 `repeat` | Linux evdev 键码，产生标准 `wl_keyboard` 按下/释放 |
| `modifier` | `code` | CTRL/ALT/SHIFT/SUPER 的暂存或锁定状态 |
| `text` | `text` | 发出本对象的 `text` 事件，由 app 处理字符串 |
| `keyboard` | 无 | 切换 Android IME 显示；使用既有 text-input/InputConnection 路径 |
| `customkey` | `id` | 发出本对象的 `awl_customkey(serial, id)` 事件，由 app 处理 |

`code` 是 Linux evdev 编号，不是 Android KeyEvent、XKB keysym 或 X11 keycode，不加 8。
v1 的 `key.code` 范围为 1–255，对应现有 seat 键盘范围；不接受 KEY_RESERVED 或 BTN_* 按钮。
具体字符解释取决于客户端收到的 seat keymap。
`modifier.code` 支持左右 CTRL（29/97）、SHIFT（42/54）、ALT（56/100）、SUPER（125/126）。

按钮可带 `popup`，值为另一个完整按钮对象，表示 legacy 的上滑副键；副键不可再次嵌套 popup。
`repeat` 默认 false，只允许用于 `key`。`label` 是纯显示文本，不自动解析成按键或执行命令。
`customkey.id` 是 app 指定的 uint32 整数（0–4294967295），包括 0。宿主只回传 ID，
不打开设置、不执行命令或 Intent。比如 app 收到 `awl_customkey(serial, 0)` 后打开自己的设置菜单。
ID 可以复用于多个按钮；label 不影响 ID 的语义。

配置限制：JSON 最多 16 KiB，1–8 行，每行 1–32 个主按钮，主按钮总数最多 128；
label 最多 64 UTF-8 字节，text 最多 1024 字节。
不接受空行、空 label、空 text、重复 JSON 字段、未知字段、字段类型错误、非整数键码或越界值。
空布局请移除 `bar`。校验包含全部 popup；不得悄悄丢弃错误按钮后接受部分布局。

## legacy 按钮交互

- 普通按钮点击发出一次动作；按住可重复键时，达到 Android 长按阈值后每 80 ms 重复一次，
  每次都是完整 key down/up。松手不额外补发一次点击，避免与客户端长按重复叠加。
- 修饰键短按切换暂存状态，下一次普通 key/text 动作消费后清除；长按进入锁定状态，
  后续动作继续使用该状态，再次点击解除。相同修饰键的多个按钮共享状态与视觉反馈。
- 修饰键的暂存/锁定是按钮栏本地状态，不能让 Linux 端永久保持按下。
  发送普通 key 时依次发送所需修饰键 down、目标键 down/up、修饰键逆序 up，
  同步标准 `wl_keyboard.modifiers`；不得释放其他输入源仍然持有的修饰键。
- `text` 事件的 modifiers 位掩码定义为 CTRL=1、ALT=2、SHIFT=4、SUPER=8。
  由 app 决定文本或快捷键处理；同一次动作不再重复发送 text-input commit。
  本协议不把 IME 的预编辑文本强行转换成按键，IME 仍遵循已有 text-input 契约。
- 上滑超过 Android touchSlop 后选择副键；本次抬指只触发副键，不再触发主键。
  已进入重复或修饰键长按状态后不再切换副键；取消时关闭副键提示并停止计时。
- `keyboard` 仅请求 IME 显示/隐藏，不伪造 text-input enable。没有活跃文本输入目标时，
  打开请求不生效；app 必须先通过已有 text-input 协议启用文本输入。
- `keyboard`、`customkey` 不消费暂存修饰键。按钮栏可以在没有活跃 text-input 对象时正常发送
  `key` / `text` / `customkey`；标准 key 仍要求键盘焦点属于该根窗口或其子窗口。

按钮栏由宿主 Activity View 绘制，不创建新的 Wayland 窗口，也不抢走根窗口的 Wayland 键盘焦点。
按键栏命中的触摸由按钮栏独占，不同时进入原始 wl_touch 或虚拟触摸板识别器。
同一 Android 手势在 DOWN 时确定归属，移出按钮栏不能把手势尾部转交给内容区，反之亦然。
overlay 的“悬浮”表示叠在内容上，并不表示可拖动的独立浮窗。

## 按钮栏与 IME 的布局

按钮栏始终可独立于 IME 显示。IME 隐藏时停靠内容区底部；IME 出现时移动到其报告的底部
遮挡区域上方，避免按钮栏被盖住。两者的显示模式都由同一份有效 config 决定；
未覆盖的 IME 模式在窗口设置变化后重新计算。

设 I 为 Android WindowInsets 报告的 IME 底部遮挡高度，P 为可见按钮栏实测高度。
IME 隐藏或使用不报告底部 inset 的自由浮动键盘时 I=0；没有按钮栏时 P=0。
系统栏的既有布局处理不变，不重复计入 I。根 Surface 的底部避让量如下：

| 按钮栏模式 | IME 模式 | 根 Surface 底部避让 |
| --- | --- | --- |
| overlay | overlay | 0 |
| overlay | inset | I |
| inset | overlay | I + P |
| inset | inset | I + P |
| 无按钮栏 | overlay / inset | 0 / I |

按钮栏为 inset 时，内容区必须结束在按钮栏上方；因此即使 IME 指定 overlay，
为避让其上方的按钮栏仍需预留 I+P。这是两种模式同时出现时明确的几何规则。
IME overlay 本身不请求避让；移除 inset 按钮栏后立即恢复为 0。
Android 输入法自身的自由浮动形态不受本协议控制，不能承诺获取其任意浮窗矩形。

inset 导致 Surface 实际可用高度变化，沿现有窗口 resize/configure 路径通知 app；
overlay 不因显示按钮栏而缩小 Surface。客户端仍须遵循标准 xdg configure/ack 流程。
若窗口太小，避让量限制在保留至少 1 个 Surface 像素的范围内，按钮栏按内容区裁剪；
不因旋转、分屏或 IME 动画产生负尺寸，不把实际尺寸反写进 app 的逻辑配置。

## 生命周期与失败

Activity 失焦、暂停、配置替换、按钮栏移除或窗口关闭时，必须取消当前按钮手势、
重复任务及 popup，清除暂存/锁定修饰键，释放本输入源拥有的按键。
恢复只恢复配置，不恢复按下状态或重复定时器。多窗口间不共享按钮状态。
销毁配置对象恢复窗口 IME 模式，但不额外禁用 app 的 text-input，也不强行关闭已打开的 IME。

manager 协议错误：`invalid_surface=0`、`already_exists=1`。
`rejected` 原因：`invalid_config=0`、`too_large=1`、`window_gone=2`。
语法或字段错误不使整个 Wayland 客户端断开；失效窗口对象仍可 destroy。
内存分配失败使用 Wayland 标准 no_memory；Activity 暂未附着不是配置失败，保存后等待挂载。

## 两行布局示例

这是 app 明确提交的示例，不是宿主自动提供的默认布局：

```json
{
  "ime_mode": "inset",
  "bar": {
    "mode": "overlay",
    "row_height_dp": 40,
    "rows": [
      [
        {"label":"ESC", "type":"key", "code":1},
        {"label":"/", "type":"text", "text":"/"},
        {"label":"-", "type":"text", "text":"-", "popup":{"label":"|", "type":"text", "text":"|"}},
        {"label":"HOME", "type":"key", "code":102, "repeat":true},
        {"label":"↑", "type":"key", "code":103, "repeat":true},
        {"label":"END", "type":"key", "code":107, "repeat":true},
        {"label":"PGUP", "type":"key", "code":104, "repeat":true},
        {"label":"⌨", "type":"keyboard"}
      ],
      [
        {"label":"TAB", "type":"key", "code":15},
        {"label":"CTRL", "type":"modifier", "code":29},
        {"label":"ALT", "type":"modifier", "code":56},
        {"label":"←", "type":"key", "code":105, "repeat":true},
        {"label":"↓", "type":"key", "code":108, "repeat":true},
        {"label":"→", "type":"key", "code":106, "repeat":true},
        {"label":"PGDN", "type":"key", "code":109, "repeat":true},
        {"label":"设置", "type":"customkey", "id":0}
      ]
    ]
  }
}
```

## 实现与验收

1. daemon 验证根窗口及 JSON，保存配置，通过 Binder 交给对应 Activity；Activity 在主线程创建按钮栏。
2. Activity 将按键交给既有输入桥，将 text/awl_customkey 连同配置 serial 经 daemon 返回配置对象。
   IME 继续使用已有 InputConnection/text-input 桥，按新优先级计算布局。
3. Bionic 测试 app 创建根窗口并提交两行示例，显示按键、文本和动作日志，启用 text-input 验证 IME。
4. 测试一行/两行/多行替换、四种模式组合、IME 覆盖及省略后回退、`{}` 清除、对象销毁、
   映射前配置、Activity 重挂载、多窗口隔离和无效配置保留旧状态。
5. 检查 key down/up、修饰键暂存/锁定、长按重复、popup 取消、失焦/暂停释放、
   快速配置替换时 serial 关联，以及按钮栏与虚拟触摸板之间不重复投递触摸。

## 构建与测试

构建命令：

```sh
make native apk module NDK_VERSION=29.0.14206865
```

产物包含 `build/libawlkbdtest.so`。按 su pm / ksud CLI 安装宿主和模块，
启用新 daemon 后运行：

```sh
adb push build/libawlkbdtest.so /data/local/tmp/awlkbdtest
adb push tests/keyboard-example.json /data/local/tmp/awl-keyboard.json
adb shell su -c 'chmod 755 /data/local/tmp/awlkbdtest'
python3 tests/awl_keyboard_device.py
```

测试 app 在映射前提交示例配置，提供 SHM 棋盘窗口，记录标准键盘、触摸、
`text` 和 `awl_customkey` 事件。收到 ID 0 时输出 `app settings menu requested`，
表示 app 自己的回调已执行；测试程序不调用宿主设置页面。
也可直接启动并从 stdin 发送命令：

```sh
adb shell su -c 'XDG_RUNTIME_DIR=/data/local/tmp/awl WAYLAND_DISPLAY=wayland-0 /data/local/tmp/awlkbdtest /data/local/tmp/awl-keyboard.json'
```

命令包括 `config /data/local/tmp/<file>.json`、`invalid`、`clear`、`destroy`、`new`、
`ime-on`、`ime-off`、`quit`。`invalid` 检查拒绝无效布局后旧配置仍工作。
测试使用 UIAutomator 定位按键，并注入 Android 触摸；运行期间请勿同时操作屏幕。
IME 回退断言以测试设备的窗口设置为 inset 为前提。

配置解析器可在宿主用 ASan/UBSan 独立测试：

```sh
mkdir -p build/tests
cc -std=c11 -g -fsanitize=address,undefined -fno-omit-frame-pointer \
  -I services/waylandbridge tests/keyboard_config_test.c \
  services/waylandbridge/awl_keyboard_config.c -o build/tests/keyboard-config
build/tests/keyboard-config tests/keyboard-example.json
```

它检查重复字段（含转义别名）、UTF-8/代理对、类型和数量限制、ID 边界、旧 action 类型拒绝，
并用固定种子执行 10,000 次输入变异。变异测试用于发现内存越界，不代表穷尽 JSON 输入。


## 真机验证记录

设备：Xiaomi 2512BPNDAG，Android 17 / API 37，1200×2608，density=3。
宿主通过 `su pm install` 安装，模块通过 ksud CLI 安装，当前运行 daemon 已更新。

- native、APK、AAR、模块及 Bionic 测试程序构建通过。
- ASan/UBSan 下通过 44 个配置用例和 10,000 次输入变异。
- 真机通过普通 key、text、customkey、CTRL 暂存、ALT 锁定/解锁、方向键长按重复、
  上滑副键；点击按钮时未向内容区重复发送 touch/pointer 事件。
- `customkey` 的 ID 0 和 4294967295 均完整经过 Activity → Binder → Wayland 回传。
  ID 0 触发测试 app 自己的回调，宿主没有打开设置。
- 配置无效后旧布局继续工作；两行与单行替换、清空、对象销毁/重建通过。
- 四种显示组合通过：全部 overlay 时 Surface 为 1200×2608；仅 IME inset 为
  1200×1600；按钮栏 inset 且 IME 打开时为 1200×1360（两行共 240 px）。
  IME 隐藏后尺寸恢复。省略 IME 覆盖后恢复设备的窗口 inset 设置。
- 截图已检查：棋盘内容覆盖 Surface，底部显示 app 提供的两行按钮，overlay 背景半透明。
- 暂停/恢复、旋转/分屏、多窗口隔离、与物理键盘同时按修饰键、快速连续配置更新和
  与虚拟触摸板同时启用尚未完成本轮设备回归；这部分不计为已通过。

本地输出：`build/logs/keyboard-build.log`、`keyboard-test-build.log`、`keyboard-config.log`、
`keyboard-device.log`、`keyboard-matrix.log`、`keyboard-two-rows.png`；不纳入 Git。
