# Activity 插件包

插件系统只存在于 App/libawl。daemon 不加载插件包、不保存插件注册表或依赖图；
对未知功能和键只做根窗口所有权校验、Binder 转发和 Wayland 回包。
独立产物 `awl-touchpad.awlplug` 通过 App 设置页导入，不打包到 APK/AAR。

## 插件包格式与 API

`.awlplug` 是改名的 ZIP，安装时解压到 App 私有目录 `filesDir/awl-plugins/<id>/`：

```text
<name>.awlplug
  classes.dex
  AnlandPluginManifest.xml
  lib/<abi>/libxxx.so        (可选，可包含多个 ABI)
```

`AnlandPluginManifest.xml` 必须位于包根目录，schema：

```xml
<anland-plugin>
  <jni>
    <library name="libxxx.so"/>
  </jni>
</anland-plugin>
```

根元素 `anland-plugin` 无属性；`jni` 最多一个，可省略；`library` 只允许 `name`
属性，名称必须是 `*.so` 文件名且不能包含路径。未知元素/属性、DTD/实体声明和重复
库名拒绝导入。安装时按 `Build.SUPPORTED_ABIS` 顺序选择第一个存在且与声明完全
匹配的 `lib/<abi>`，其余 ABI 不保留；声明与 `.so` 集合不一致（缺失或多出）拒绝导入。
宿主把所选目录作为插件类加载器的 native 搜索路径，插件代码用
`System.loadLibrary("xxx")` 加载；宿主不自动加载，避免 JNI_OnLoad 绑定到宿主
class loader。native 库和插件代码同进程、同权限，不是隔离沙箱。

入口 `com.anlandnext.plugin.Entry`，公共无参数构造，实现
`com.anlandnext.awl.plugin.AwlPlugin`，API 版本 1。宿主提供 API 类，插件包不打包 SDK。
入口提供 id/title/apiVersion 和 register(Registration)。插件 ID 为 1–80 字节的
字母、数字、点、下划线或横线，不能以点开头，并作为解压目录名。包总解压大小最多 64 MiB，
manifest 最多 64 KiB；只接受 `classes.dex`、manifest 和 `lib/<abi>/*.so`，
拒绝路径穿越、重复条目和未知文件。使用独立 DexClassLoader、宿主为 parent；
API 不匹配、重复注册或环依赖拒绝导入。
导入/删除对下一次 Activity resumed 或新 Activity 生效；不在线卸载正在执行的插件代码。
插件目录中不属于 `.awlplug` 解压目录的旧格式文件（裸 `.dex`、`.a`/`.b`/`.c`
等）和相关产物目录直接忽略，不显示加载错误。
更新同 ID 替换插件目录，已运行实例继续使用自己的类加载器直到退出当前 ready 周期。
更新同 ID 保留原有禁用状态；删除插件同时清除其禁用状态。

## 插件管理界面

宿主设置页（Activity 插件）以列表展示已安装插件，每行显示插件标题、插件 ID 和
设置页数量，禁用的插件标注「已禁用」；加载失败的插件包在列表下方以错误文本列出。
列表顶部提供导入入口。

- 点击插件行进入该插件的设置页。插件注册多个设置页时，宿主先弹出页面选择；
  没有设置页的插件点击后提示无设置页。
- 长按插件行弹出高级菜单：禁用/启用、删除。
- 删除必须二次确认；确认后删除插件目录并清除禁用状态，列表立即刷新。
- 禁用状态按插件 ID 保存在宿主 SharedPreferences（`awl.plugins` / `disabled`）。
  禁用的插件仍保留插件目录和列表条目，但构建注册表时跳过 register：其设置页、
  value 和 service 全部不可用，依赖它的服务按虚拟节点处理。
- 启用/禁用与导入/删除一样，对下一次 Activity ready 生效；已运行的实例不受影响。
  禁用当前正在执行的插件不会在线卸载其代码，退出当前 ready 周期后自然停止。

每个 Activity ready 周期独立创建注册表。register 在 UI 线程执行，按插件 ID 排序。
注册只声明，不创建控件或启动服务；注册过程须快速完成。每个插件注册事务原子合并：
失败不污染其他插件。支持：

- value(key, supplier)：只读字符串键值，UTF-8 最多 3072 字节。
- settings(id, title, factory)：设置页 View 工厂；宿主展示入口并管理页面。
- service(id, factory)：按需创建 Service，提供 start(JSON object)、stop、canStop。
- dependsOn(service, dependency)：启动 service 前先启动 dependency。

Service 可选实现 `AwlPlugin.FdRequestHandler`（`int fd(String key)`），供客户端通过
`request_fd` 获取服务 fd；未实现或返回 -1 表示不支持该关键字。

依赖任一端不存在时创建虚拟服务节点。虚拟服务没有启动回调，但递归启动依赖，
重复启动也是 noop。稍后注册真实服务只补上 factory，保留节点及依赖边；
同名第二个真实实现拒绝。所有插件注册完成后冻结图，再接受启动请求。
使用完整 ID，不按字符串前缀推导依赖；`awl:nested-compsitor-services` 保持此拼写。

宿主保留虚拟服务 `awl:always-on-services`，每个 Activity 恢复周期在冻结注册表前预声明。
插件用 `dependsOn("awl:always-on-services", "<service>")` 把服务挂到它下面；宿主在
Activity 的 Surface 成功 attach（对客户端 ready）后自动执行
`enable("awl:always-on-services", "{}")`，客户端无需申请。依赖按拓扑顺序启动，
依赖参数为空 JSON 对象；启动失败回滚本次新启动的节点并记录日志，不影响其他服务。
客户端对它的 enable 是幂等 noop，disable 返回 unsupported=3；pause/close 时与
所有服务一样强制停止，下一次恢复并 attach 后自动重新启动。插件不能为保留 ID 注册真实 service。

## 服务状态与释放

每 Activity 每服务最多一个实例。enable 按依赖拓扑顺序启动，已经运行的节点 noop，
不再次调用 start，不重复添加控件/hook。显式启动需求按服务 ID 去重，不累计引用数。
依赖可共享：disable 只撤销该 ID 的显式需求，仍被其他显式服务依赖的节点保持运行。
只作为依赖运行的服务不能单独停掉（busy）；canStop=false 的显式服务返回 unsupported。
关闭父服务后不再被需要的依赖按逆拓扑停止。失败回滚本次新启动的节点，既有服务保留。
依赖参数为空 JSON 对象，显式服务收到请求 args；重复 enable 不更新参数。
不存在的 ID 返回 unknown_feature，不会因为普通 enable 自动创建虚拟节点。

暂停、Surface 丢失、根窗口改绑、Activity 销毁强制反序停止全部服务，清除显式需求；
强制清理不受 canStop 限制。再次 ready 后除宿主自动启动的 `awl:always-on-services`
外，应用需重新 enable 自己的服务，不自动恢复上周期服务。
每个服务有独立 Session：控件、键盘 hook、注入的按下状态由宿主跟踪，
stop 抛异常也执行兜底释放。插件不得缓存跨周期 Session；已关闭 Session 拒绝操作。
异常回调记录插件/服务 ID 并返回 internal_error，不把异常传给 Binder 或 Wayland。

## 服务 fd

客户端先 enable 服务，再调用 `request_fd(serial, id, key)`；宿主只在服务处于运行
状态时查询 handler。`FdRequestHandler.fd(key)` 返回非负 fd 时，宿主通过 Binder
回复把 fd 交给 daemon，再以 `fd` 事件发给客户端；客户端拥有收到的 fd。
handler 返回 -1 或服务未实现接口时返回 unsupported=3，不发送 fd。
服务 ID 未知返回 unknown_feature=2，服务存在但未运行返回 unavailable=5，
key 非法返回 invalid_args=4，handler 抛异常返回 internal_error=7。
宿主取得 handler 返回 fd 的所有权，转发后关闭；需要保留自身副本的插件应先 dup。
每次请求只交付一个 fd，不缓存；同一 features 对象仍有未完成请求时返回 busy=6。
服务停止/暂停后 fd 不再可申请，客户端应重新 enable 后再次请求。

## 控件与输入

Session 提供 Activity、插件 SharedPreferences、根内容尺寸、挂载控件、键盘 hook 和输入
注入。插件挂载普通 Android View/ViewGroup，自己指定 FrameLayout.LayoutParams、大小、
位置、elevation/translationZ，不要求全屏。控件与 SurfaceView 同属 Activity 内容树，
使用 Android 原生 Z 序、命中测试、onTouchEvent/onInterceptTouchEvent 和返回值决定
触摸消费/透传；宿主不另建触摸优先级或透明度判断。落到原始 SurfaceView 的事件继续
原有 Wayland 输入。插件可以挂载多个小控件，也可以选择全屏触摸板 View。

挂载返回可关闭句柄；Session 结束自动移除控件（Android 取消正在进行的触摸目标）。
所有 API/回调在 UI 线程；耗时工作由插件管理，结束时必须自行取消。
多个插件可同时注册键盘 hook，严格按注册顺序传递上一个 hook 输出的事件：原事件表示
透传、替换事件表示过滤、null 表示消费并停止本次传递。已消费的事件不再送到 Wayland。
按下时记住最终映射和处理链，释放使用相同链并补齐映射后的 key-up；hook 卸载/失焦
补齐已转发或注入的 release，防止粘键。注入直达本根窗口现有输入桥，不重新进入 hook，
不使用 Android 全局输入注入。所有注入状态由 Session 跟踪，在强制关闭时兜底释放。

## 首个插件：触摸板

`awl:touchpad:version` 返回版本，`awl:touchpad` 注册真实服务。设置启用触摸板模式时
声明 `dependsOn("awl:nested-compsitor-services", "awl:touchpad")`，目标不存在则变为虚拟服务。
设置关闭时不声明依赖，仍允许应用显式启动 touchpad。默认模式关闭。
客户端流程：绑定 awl_activity_protocol_v1，ready 后对该 root 获取 feature 对象，
查询版本，再 enable("awl:nested-compsitor-services", "{}")；left 后视为服务已停止，
下次 ready 重新请求。宿主不根据 app_id 自动猜测 KWin，也不内置任何 nested 角色逻辑。

触摸板状态机从 legacy 复制到独立插件包，支持移动、轻触、双指右键/滚动、拖拽、
多指触摸转发。插件挂载全屏触摸板 View 和自绘指针，通过 Session 输入接口发送新指针/触控事件。
设置页沿用 legacy 的模式开关、轻触、滚动后保护时间、日志、灵敏度、反向滚动、
多指过滤、滚动速度/阈值、移动阈值、手势缩放。物理鼠标捕获属于现有窗口输入策略，
此屏幕触摸板插件不改变物理设备捕获。

## 构建和验收

SDK 是独立 Gradle Android library，输出 `awl-plugin-sdk-release.aar`。触摸板有自己的
Gradle Wrapper/工程，仅通过 `-PawlPluginSdk=/path/to/sdk.aar` 引用 SDK，不依赖主项目
构建或源码。插件英文/中文位于 values/values-zh 的 strings.xml；独立构建将翻译
编译进 `classes.dex`，按 Android Configuration locale 选择，不引用宿主 R。宿主页面使用 Android
原生字符串资源。构建检查各语言键齐全；单个 `classes.dex` 不携带 Android 二进制资源表。
`./gradlew awlplug` 生成 `build/outputs/<project>.awlplug`：manifest 位于
`src/main/AnlandPluginManifest.xml`，JNI 库放在 `src/main/jniLibs/<abi>/*.so`。
验证依赖虚拟节点提升、重复启动、共享依赖、环检测、失败回滚、反序释放；
真机通过设置入口导入 `.awlplug`，查版本、启动虚拟聚合服务、重复启动、触摸转换、
关闭/暂停清理及恢复重新启动。
服务 fd 验证未启用/未知服务、未实现 handler、handler 返回 -1、成功交付 fd 及停止后不可用。
管理界面验证列表展示、点击进入设置、长按菜单、禁用后设置页与服务不可用、
启用后恢复、删除二次确认与取消；独立测试插件包验证键盘过滤/消费和 控件清理；
宿主无插件时保持普通输入。插件包验证 ABI 选择、manifest 严格解析、声明与
`lib/<abi>/*.so` 一致性、路径穿越/未知条目拒绝和同 ID 替换；旧格式文件和
非插件目录静默忽略。
虚拟服务验证 `awl:always-on-services` 在 ready 后
自动启动依赖、无需客户端请求、重复 enable noop、disable 返回 unsupported，
以及启动失败回滚与下一次 Surface attach 时重新启动。
