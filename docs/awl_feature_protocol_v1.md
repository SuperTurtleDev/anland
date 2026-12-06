# awl-feature-protocol-v1

全局 `awl_feature_protocol_v1`，版本 1。以命名空间键查询只读值，以功能 ID 和 JSON args
请求 Activity 执行功能。仅注册的键/功能有效；不把 ID 当作 Java 方法、Intent 或 shell 命令。
本协议不恢复已移除的虚拟键盘、虚拟触摸板功能。

## 接口

```text
awl_feature_protocol_v1:
  destroy()
  query(uint serial, string key)
  get_activity(new_id<awl_activity_features_v1> features, wl_surface root)
  event value(uint serial, string key, uint status, string value)

awl_activity_features_v1:
  destroy()
  enable(uint serial, string id, string args)
  disable(uint serial, string id, string args)
  event result(uint serial, string id, uint status)
```

query 不要求窗口或 Activity。每次请求返回一个 value，未知键返回 unknown_key 和空值。
key/id 区分大小写，长度 1–128 UTF-8 字节；args 最多 3072 UTF-8 字节，是 JSON 对象。
serial 由客户端管理，允许 0，同一对象未完成请求之间不得复用；服务端原样回传。
key/id 超过 128 字节时返回 invalid_args，响应中的 key/id 为空，避免错误回显撑大消息。
结果可异步到达，应用按 serial 匹配，不能依赖完成顺序。无订阅或主动重复通知。

get_activity 只接受本客户端具有根 toplevel / Xwayland 角色的 surface，错误为协议错误
invalid_surface=0。对象绑定根窗口，不因 Activity pause 自动销毁；恢复宿主后可再次调用。
根角色或 surface 已销毁时请求返回 unavailable，不能改绑其他窗口。
每对象最多一个进行中的 Activity 调用，额外调用返回 busy，不排队堆积。
Wayland dispatch 不等待 Binder/UI；查询和其他窗口继续处理。

status：ok=0、unknown_key=1、unknown_feature=2、unsupported=3、invalid_args=4、
unavailable=5、busy=6、internal_error=7。错误是普通返回事件，不断开客户端。
unknown_feature 表示没有此功能；unsupported 表示已知功能不支持所请求的 enable/disable。

## 首批键与功能

| 查询键 | 返回值 |
| --- | --- |
| `awl:version` | daemon 模块版本字符串，构建时从 module/module.prop 的 version 生成，不是 APK 或协议版本 |
| `awl:toast` | JSON `{"enable":true,"disable":false}`，声明接口能力，不保证当前 Activity 可用 |

后续键与功能按各自文档扩展，不暴露任意 daemon 配置或宿主私有数据。

`enable(serial, "awl:toast", {"text":"消息", "duration":"short"})` 请求 Activity 显示普通文本
Toast。text 为必填非空字符串，最多 1024 UTF-8 字节；duration 可省略，默认 short，
可选 short/long。未知字段、错误类型、非对象 JSON、空文本均返回 invalid_args。
字符串中的嵌入 NUL 不允许。Activity 必须为该根窗口当前 resumed、非 finishing 的宿主。

每次 enable 都是一次新 Toast 请求，不是持久开关；ok 仅表示 UI 线程已调用 Toast.show，
不保证 Android 最终显示、显示时间或用户看到了内容。Android 可以限流/抑制 Toast。
`disable(..., "awl:toast", "{}")` 固定返回 unsupported，不取消先前 Toast。
其他状态型功能若支持 disable，应在该功能文档明确状态、参数及生命周期。

## 生命周期与资源

manager destroy 不销毁已创建的 features。destroy features / 客户端断线关闭事件监听和临时 fd，
不再发送结果；已交给 Android 的操作不保证撤销，也不会隐式调用 disable。
请求以当次宿主 Binder 为目标，不因重新 attach 转发到新 Activity。UI 线程执行前再次校验
宿主代次及 resumed 状态，离开返回 unavailable。UI 排队超时返回 unavailable 并取消尚未执行
的任务；已经开始执行的 Toast 不可撤回。

每次 Activity 请求只携带有限字符串与操作码，后台任务持有自己的 Binder 引用和完成 fd，
不持有 Wayland resource 指针。资源销毁后迟到结果直接丢弃，不能访问已释放对象。

## 验收

Bionic 客户端验证无窗口 version 查询、未知键、toast 能力、未就绪/恢复宿主调用、
Unicode 文本、short/long、关闭不支持、未知功能、错误参数、并发 busy、请求中 destroy、
根窗口销毁后的 unavailable。安装构建后的 APK/daemon，验证文本 Toast 和标准根窗口仍正常。

## 验证结果（2026-12-05）

`ANDROID_HOME=/home/wyb/android-sdk JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 make native apk module NDK_VERSION=29.0.14206865` 通过，`git diff --check` 通过。
使用 su pm 安装 APK，并更新运行中的 daemon。Android 17 真机运行
`python3 tests/awl_feature_device.py`，normal、invalid-root、external 三组通过。
覆盖无窗口查询、参数边界、并发 busy、对象/根窗口销毁和 HOME 后不可用、恢复后可用；
确认 registry 不含两个已删除的虚拟输入 global。截图确认中文 Toast 实际显示。
日志位于 build/logs/feature-device-suite.log，截图位于 build/logs/feature-toast.png。

## Activity 插件扩展（v1 未定稿）

新增 `awl_activity_features_v1.query(serial, key)` / `value(serial, key, status, value)`，
按对象绑定的根窗口把查询交给当前 Activity。返回值最多 3072 UTF-8 字节。
核心全局 query 保留 awl:version / awl:toast；未知键若本连接恰有一个 ready 根窗口，
转发给该 Activity；多个 ready 根窗口返回 unavailable，应用改用显式 root 对象查询；
无 ready 根窗口返回 unknown_key。插件查询不跨连接查找宿主。
未知 enable/disable 不再在 daemon 中拒绝，而是转发给所选 Activity，由插件注册表处理。
未就绪/不存在的根窗口返回 unavailable；已就绪但 Activity 无此键/功能时返回
unknown_key/unknown_feature。每个 manager 或 features 对象最多一个异步请求，额外请求 busy。
已提交请求固定当次宿主 Binder，不跟随根窗口更换到新宿主。详见 activity_plugins.md。
`awl:always-on-services` 是宿主保留的虚拟服务，Activity 的 Surface 成功 attach
（对客户端 ready）后自动启动，不需要客户端申请；客户端 enable 幂等返回 ok，
disable 返回 unsupported=3。
