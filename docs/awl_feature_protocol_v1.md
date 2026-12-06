# awl-feature-protocol-v1

全局 `awl_feature_protocol_v1`，版本 1。客户端用字符串键读取值、设置值、申请 fd，用服务 ID
启停 Activity 插件服务。键按前缀路由到插件；守护进程不解释键、值和服务 ID，只校验根窗口
所有权并在 Binder 与 Wayland 之间转发，路由在宿主 Activity 内完成。
本协议不提供虚拟键盘、虚拟触摸板功能。

## 接口

```text
awl_feature_protocol_v1:
  destroy()
  getvar(uint serial, string key)
  get_activity(new_id<awl_activity_features_v1> features, object<wl_surface> root)
  event value(uint serial, string key, uint status, string value)

awl_activity_features_v1:
  destroy()
  start(uint serial, string id)
  stop(uint serial, string id)
  getvar(uint serial, string key)
  setvar(uint serial, string key, string value)
  get_fd(uint serial, string key)
  event result(uint serial, string target, uint status)
  event value(uint serial, string key, uint status, string value)
  event fd(uint serial, string key, fd fd)
```

每个请求恰好回复一次：`getvar` 回 `value`；`start`、`stop`、`setvar` 回 `result`，`target` 原样
回传服务 ID 或键；`get_fd` 成功回 `fd`，失败回 `result`。

- 全局 `getvar` 不要求窗口，只回答核心键 `awl:version`。其他键转发给本连接唯一的 ready 根窗口：
  转发时没有唯一的 ready 根窗口返回 `error_not_ready`，应用改用显式 root 对象。
- `get_activity` 只接受本客户端具有根 toplevel / Xwayland 角色的 surface，否则协议错误
  `invalid_surface=0`。对象绑定根窗口，不因 Activity pause 自动销毁；根角色或 surface 已销毁时
  请求返回 `error_not_ready`，不能改绑其他窗口。
- `id`、`key` 区分大小写，1–128 UTF-8 字节，不含 NUL。`value` 是 UTF-8 字符串，可为空，最多
  3072 UTF-8 字节，内容由提供该键的插件定义。id、key 为空或超长、value 超长时不转发，返回
  `error_invalid_param`；id、key 超长时回复里的 target/key 为空串，避免错误回显撑大消息。
- 同一对象的请求按到达顺序逐个转发，前一个回复后才转发下一个；不并发、不拒绝。
- serial 由客户端管理，可为 0；同一对象未完成请求之间不得复用。结果可异步到达，应用按 serial
  匹配，不能依赖完成顺序。无订阅或主动重复通知。

## 键路由

插件和宿主内置功能在 Activity 内注册 ID。键 `K` 依次交给满足「`K` 以 `ID + ":"` 开头」的 ID，
ID 字符串长的优先，长度相同按注册顺序。例如 `awl:a:b:c` 先试 `awl:a:b:`，未被消费再试 `awl:a:`，
最后 `awl:`。匹配只做前缀比较，不解析键的结构：`awl:a:` 不匹配 `awl:ab:x`；注册 `awl` 可接收
所有未被消费的键。

未被消费指该 ID 的处理器对这次操作返回不处理：`getvar` 返回 null、`setvar` 返回 false、
`get_fd` 返回 -1。

`no_impl` 只由 Activity 的路由产生，守护进程和宿主的转交不判断它。

- 所有可能的 ID 都未消费（包括低版本插件不认识的键）：`no_impl`。
- 处理器抛出状态：按该状态原样回复，核心不校验、不替换，不再尝试更短的 ID。
- 处理器抛出普通异常：`error_runtime`，不再尝试更短的 ID。
- 处理器在 Activity 的 UI 线程执行。请求超过 3 秒回复 `error_timeout` 并丢弃迟到的结果，
  迟到的 fd 由宿主关闭。

服务运行与否不影响路由：处理器自行决定服务未启动时的回复，通常抛 `error_not_ready`。

## 状态

| 值 | 名称 | 含义 | 谁产生 |
| --- | --- | --- | --- |
| `0` | `success` | 成功 | 插件 |
| `1` | `no_impl` | 没有实现：没有 ID 消费该键，或没有该服务 ID（含低版本插件不认识的键） | Activity 路由 |
| `2` | `busy` | 忙，稍后重试 | 插件 |
| `3` | `error_generic` | 通用错误 | 插件 |
| `4` | `error_runtime` | 插件处理器抛出了普通异常 | Activity 路由 |
| `5` | `error_not_ready` | Activity 未就绪或已离开，请求送不到插件；或插件已实现但当前不可用。提示重试 | 转发层、插件 |
| `6` | `error_invalid_param` | id、key 为空或超长，或 value 超长，无法转发 | 转发层 |
| `7` | `error_timeout` | 插件处理器超过 3 秒未返回，迟到结果丢弃 | 转发层 |

转发层（守护进程和宿主的转交）只回答 `error_not_ready`、`error_invalid_param`、
`error_timeout`；Activity 的路由只回答 `no_impl` 和 `error_runtime`。8 及以上由插件定义。
插件抛出的任何状态原样到达客户端，宿主和守护进程不校验、不替换。客户端遇到未知状态按失败
处理。错误是普通回复，不断开客户端。

## 服务

`start(id)` / `stop(id)` 发给 ID 对应的插件服务，每次都发，幂等与否、是否接受并发启动由插件
决定，插件抛什么状态就回什么状态。ID 是服务集合时（其他服务加入了它），`start`/`stop` 发给
集合里的全部成员：全部成员回 `success` 或 `busy` 算成功，否则回 `error_generic`。没有该 ID
返回 `no_impl`。核心不处理依赖，插件需要别的服务时自己调用服务/变量接口，见
[Activity 插件包](activity_plugins.md)。每次请求返回一次 `result`；`success` 表示请求已交给
插件，不保证任何可见效果。请求固定当次宿主 Binder，不跟随根窗口更换到新宿主。

## 内置 ID `awl:toast`

宿主内置，插件不能注册 `awl:toast` 及其子 ID。

- `getvar("awl:toast:")` 返回 `{"setvar":["show"]}`，声明接口能力，不保证当前 Activity 可用。
- `setvar("awl:toast:show", value)` 请求 Activity 显示普通文本 Toast。value 是 JSON 对象：
  text 为必填非空字符串，最多 1024 UTF-8 字节；duration 可省略，默认 short，可选 short/long。
  未知字段、错误类型、非对象 JSON、空文本均返回 `error_generic`。字符串中的嵌入 NUL 不允许。
  Activity 必须为该根窗口当前 resumed、非 finishing 的宿主，否则请求送不到处理器，为
  `error_not_ready`。

每次 setvar 都是一次新 Toast 请求；`success` 仅表示 UI 线程已调用 `Toast.show`，不保证 Android
最终显示、显示时间或用户看到了内容。`awl:toast:` 下的其他键返回 `no_impl`。

## fd

`get_fd` 成功后客户端拥有 fd，负责读写和关闭；销毁对象或客户端断线不会替客户端关闭。
宿主和守护进程转交后关闭自己的副本，失败路径和超时同样关闭未交付的 fd。
fd 的内容由提供它的插件定义。

## 并发与资源

每个 manager 或 features 对象同一时刻只转发一个请求，其余按到达顺序排队，前一个回复后自动
转发，排队不产生任何状态。Wayland dispatch 不等待 Binder/UI；查询和其他窗口继续处理。manager
destroy 不销毁已创建的 features。destroy features / 客户端断线关闭事件监听和临时 fd，丢弃排队
和未回复的请求；已交给 Android 的操作不保证撤销，也不会隐式 stop 服务。宿主 UI 排队超时返回
`error_timeout` 并取消尚未执行的任务；已经开始执行的 Toast 不可撤回。

每次 Activity 请求只携带有限字符串和操作码，后台任务持有自己的 Binder 引用和完成 fd，不持有
Wayland 资源指针。资源销毁后迟到结果直接丢弃，不能访问已释放对象。

## 验收

Bionic 客户端验证无窗口 version 查询、未消费键、空和超长字符串的 `error_invalid_param`、Toast
能力查询与 setvar、错误参数、同对象并发按序转发、未就绪/恢复宿主调用 `error_not_ready`、请求中
destroy、根窗口销毁后的 `error_not_ready`，以及 start/stop 对未注册服务和 always-on 服务集合。
安装构建后的 APK/daemon，确认文本 Toast 实际显示。插件键路由的验收见
[Activity 插件包](activity_plugins.md)。

## 验证结果

2026-12-06，Xiaomi 2512BPNDAG（Android 17）：

- 主机：`make native` 通过、0 警告；`ServiceGraphTest`、`KeyRoutesTest`、`PluginPackageTest` 通过。
- feature 设备测试 normal / invalid-root / external 连续两轮通过：Activity 未就绪、按 HOME 之后、
  角色和根窗口销毁后均为 `error_not_ready`；空和超长 id/key/value 为 `error_invalid_param`；Toast
  参数错误为路由自己回的 `error_generic`；未消费键和未注册服务为 `no_impl`；同一对象上排队的请求
  按序回复；always-on 服务集合的 start/stop 均为 `success`。
- 整个测试过程中宿主日志没有 `AwlPlugins` 错误行。

未覆盖：`error_timeout` 没有在真机上触发（没有慢处理器）；宿主一侧的字符串长度检查只经过 daemon
同类检查的间接覆盖；manager 在存在多个 ready 根窗口时的 `error_not_ready` 未验证。
