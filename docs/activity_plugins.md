# Activity 插件包

插件系统只存在于 App/libawl。daemon 不加载插件包、不保存插件注册表或服务集合；
对未知 ID 和键只做根窗口所有权校验、Binder 转发和 Wayland 回包。
宿主 APK 随附同源触摸板与快捷键，独立包仍可导入。详见 [6.x 插件升级和屏幕输入](v6-plugins.md)。

## 插件包格式

`.awlplug` 是改名的 ZIP，安装时解压到 App 私有目录 `filesDir/awl-plugins/<id>/`：

```text
<name>.awlplug
  classes.dex
  AnlandPluginManifest.xml
  lib/<abi>/libxxx.so        (可选，可包含多个 ABI)
```

`AnlandPluginManifest.xml` 必须位于包根目录，schema：

```xml
<anland-plugin entry="com.anlandnext.plugin.Entry">
  <jni>
    <library name="libxxx.so"/>
  </jni>
</anland-plugin>
```

根元素的 `entry` 必填，是入口类的二进制名：以 `.` 分段，每段是 Java 标识符，内部类用 `$`
连接，最多 240 字节；缺少或不合法拒绝导入，没有 `entry` 的旧格式包同样被拒绝。`jni` 最多
一个，可省略；`library` 只允许 `name` 属性，名称必须是 `*.so` 文件名且不能包含路径。未知
元素/属性、DTD/实体声明和重复库名拒绝导入。安装时按 `Build.SUPPORTED_ABIS` 顺序选择第一个
存在且与声明完全匹配的 `lib/<abi>`，其余 ABI 不保留；声明与 `.so` 集合不一致（缺失或多出）
拒绝导入。宿主把各插件所选的 ABI 目录作为插件运行时的 native 搜索路径，插件代码用
`System.loadLibrary("xxx")` 加载；宿主不自动加载，避免 JNI_OnLoad 绑定到宿主
class loader。native 库和插件代码同进程、同权限，不是隔离沙箱。

## API

入口类由 manifest 的 `entry` 指定，公共无参数构造，实现
`com.anlandnext.awl.plugin.AwlPlugin`，API 版本 3。宿主提供 API 类，插件包不打包 SDK。
入口提供 id/title/apiVersion 和 register(PluginApi)。`PluginApi` 既是注册句柄，也是插件内部调用
服务/变量接口的入口。

```java
interface AwlPlugin {
    String id();
    String title(Context context);
    void register(PluginApi api) throws Exception;

    interface PluginApi {
        Context context();
        SharedPreferences preferences();
        void settings(String id, String title, SettingsPage page);
        void getvar(String id, Getvar<Activity> handler);
        void setvar(String id, Setvar<Activity> handler);
        void getFd(String id, GetFd<Activity> handler);
        void service(String id, ServiceFactory factory);
        void join(String id, String setId);
        /* 插件内部调用：与客户端请求走同一条路由 */
        void start(String id) throws Status.Failure;
        void stop(String id) throws Status.Failure;
        String getvar(String key) throws Status.Failure;
        void setvar(String key, String value) throws Status.Failure;
        int getFd(String key) throws Status.Failure;
    }
    interface Getvar<H> { String get(H activity, String key) throws Exception; }
    interface Setvar<H> { boolean set(H activity, String key, String value) throws Exception; }
    interface GetFd<H> { int fd(H activity, String key) throws Exception; }
}
```

ID 是 `awl` 或以 `awl:` 开头的字符串，1–128 字节的字母、数字、点、下划线、横线或冒号，
不解析结构。同一 ID 可以只注册处理器（设置类插件）、只注册服务，或两者都有。

### 键路由

客户端的请求、字符串上限和状态见 [awl-feature-protocol-v1](awl_feature_protocol_v1.md)。
键依次交给满足「键以 `ID + ":"` 开头」的 ID，ID 字符串长的优先，长度相同按注册顺序：
`awl:a:b:c` 先试 `awl:a:b:`，未被消费再试 `awl:a:`，最后 `awl:`。匹配只做前缀比较，
`awl:a:` 不匹配 `awl:ab:x`；注册 `awl` 可接收所有未被消费的键。

处理器用返回值表示是否消费：`getvar` 返回非 null 字符串、`setvar` 返回 true、`getFd`
返回非负 fd 即为消费，不再尝试更短的 ID；返回 null、false、-1 表示不处理，交给下一个 ID。
全部不处理时客户端收到 `no_impl`。`no_impl` 只由这里的路由产生；守护进程和宿主只做转交，
送不到时回 `error_not_ready`。

- 处理器可以 `throw new Status.Failure(status)` 抛出任意状态（标准值，或插件自定义的 8 及以上），
  原样到达客户端，不再尝试更短的 ID。服务未启动时通常抛 `Status.ERROR_NOT_READY`。
- 处理器抛出其他异常或 LinkageError 时记录日志并返回 `error_runtime`。
- 同一 ID 的同类处理器只能注册一次，重复注册拒绝导入。宿主保留 `awl:toast`，插件不能
  注册它或它的子 ID（`awl:toast:…`）。
- `getvar` 返回值最多 3072 UTF-8 字节、不含 NUL，超出按 `error_runtime`。

所有 API 和回调在 UI 线程执行。单个请求的处理器超过 3 秒未返回时客户端收到
`error_timeout`，迟到的结果被丢弃，其中的 fd 由宿主关闭。处理器必须快速返回：耗时工作由
插件管理，放到自己的线程；需要耗时初始化的 fd 先返回、再在后台就绪，失败通过关闭 fd 表达。
回调收到的 Activity 只在当前 ready 周期有效，插件不得缓存。

服务运行与否不影响路由，处理器自行决定：例如服务未启动时抛出
`Status.Failure(Status.ERROR_NOT_READY)`。

### 服务

`service(id, factory)` 注册真实服务；`service(id, null)` 只声明一个 ID，没有启动回调。同名第二个
真实实现拒绝。所有插件注册完成后冻结表，再接受启停请求。使用完整 ID，不按字符串前缀推导关系；
`awl:nested-compsitor-services` 保持此拼写。

`join(id, setId)` 把 id 加入集合 setId：对 setId 的 `start`/`stop` 同时发给 id。集合不需要单独声明，
就是被 join 的那个 ID；集合可以再加入别的集合，`start`/`stop` 沿 join 关系发给整棵树，每个 ID
一次。一个 ID 既有 factory 又被别的 ID join 时两者都会收到。

宿主保留集合 `awl:always-on-services`，每个 Activity 恢复周期在冻结注册表前预声明为空集合。
插件用 `join("<service>", "awl:always-on-services")` 把服务加进去；宿主在 Activity 的 Surface
成功 attach（对客户端 ready）后自己发起一次 `start`，客户端无需申请，下一次恢复并 attach 后
再发一次。客户端对这个 ID 的请求按普通集合转发，没有特殊规则。插件不能为保留 ID 注册真实
service，也不能把保留 ID 加入别的集合。

### 插件内部调用

插件保存 `register` 收到的 `PluginApi`，在处理器回调里调用 `start`、`stop`、`getvar`、`setvar`、
`getFd`，与客户端请求走同一条路由，同一线程同步返回。成功时正常返回（`getvar` 返回值，`getFd`
返回归调用方所有的 fd），状态不是 `success` 时抛出 `Status.Failure(status)`。`register` 执行
期间调用抛 IllegalStateException。

`setvar` 的值和 `getvar` 的返回值是 UTF-8 字符串，最多 3072 字节、不含 NUL，宿主原样转交、不解释
内容。插件之间可以约定任何用法，例如 JSON，或者以数字写出的 C/C++ 指针：所有插件的 native 库在
同一进程里，指针跨插件有效。需要传递 fd 时用 `getFd`。

核心不处理依赖：插件需要别的服务，在自己的启动回调里调用 `start`，自行决定顺序、重试和失败
处理；不要在自己的回调里再启动自己。

### 插件运行时

每个 ready 周期，宿主用当时启用的全部插件建一个 `DexClassLoader`（插件运行时）：dex 路径是各插件
的 `classes.dex`，native 搜索路径是各插件所选的 ABI 目录，父加载器提供 SDK 的类。所有插件的类
互相可见，可以直接调用：编译时依赖另一个插件的类，或者用自己的入口类取 `getClassLoader()` 后
按名字查找。宿主不提供查找服务；插件之间约定的类、方法和数据格式都不属于 API，宿主不保证。

禁用的插件不参与运行时，它的类对其他插件不可见；启用和禁用到下一次 ready 才生效。

- 两个插件不能有同名类，入口类也一样。导入时读取包内 dex 的类名表，和已安装的可用插件（包括
  禁用的）有重名就拒绝导入。启动时再查一遍，重名的后加载者（按目录名排序）不加载，在管理界面
  报错，其他插件不受影响。
- 导入校验只加载候选包自己：入口类的构造、`id`、`title`、`apiVersion` 不得依赖其他插件的类。

## 插件管理界面

宿主设置页（Activity 插件）以列表展示已安装插件，每行显示插件标题、插件 ID 和
设置页数量，禁用的插件标注「已禁用」。加载失败的插件包在列表下方显示错误和删除入口。
列表顶部提供导入入口，文件由系统文件选择器（ACTION_OPEN_DOCUMENT）选取。宿主没有导出组件，
不注册为 `.awlplug` 的打开方式。

- 点击插件行进入该插件的设置页。插件注册多个设置页时，宿主先弹出页面选择；
  没有设置页的插件点击后提示无设置页。
- 长按插件行可禁用或启用插件，外部包还可以删除。内置版本和同 ID 外部版本的自动启动开关见 [6.x 说明](v6-plugins.md)。
- 删除必须二次确认；确认后删除插件目录并清除禁用状态，列表立即刷新。
- 禁用状态按插件 ID 保存在宿主 SharedPreferences（`awl.plugins` / `disabled`）。
  禁用的插件仍保留插件目录和列表条目，但构建注册表时跳过 register：其设置页、
  处理器和服务全部不可用，它加入的集合里不再有这个成员。
- 启用/禁用与导入/删除一样，对下一次 Activity ready 生效；已运行的实例不受影响。
  禁用当前正在执行的插件不会在线卸载其代码，退出当前 ready 周期后自然停止。

每个 Activity ready 周期独立创建注册表。register 在 UI 线程执行，按插件 ID 排序。
注册只声明，不创建控件或启动服务；注册过程须快速完成。每个插件注册事务原子合并：
失败不污染其他插件。

## 服务转发与释放

单个服务：每次 `start(id)` 调用一次 `factory.create(session).start()`，插件抛什么状态就回什么
状态（普通异常为 `error_runtime`）；每次 `stop(id)` 转发一次停止。宿主不去重、不计数、不判断是否
已在运行：重复 start、并发 start 都原样交给插件，幂等与否、是否拒绝由插件决定（例如已在运行时抛
`Status.Failure(Status.BUSY)`）。没有该 ID 返回 `no_impl`。

服务集合：`start` 按树的顺序对每个有 factory 的成员各调用一次启动，`stop` 按相反顺序各转发一次
停止。全部成员回 `success` 或 `busy` 时集合回 `success`，只要有一个成员回了别的状态就回
`error_generic`。失败的成员不影响其余成员被发送，已经启动成功的成员保持运行，不回滚。

- 每次 start 对应插件的一个 Service 实例和独立 Session；实例的 `stop()` 被调用后 Session 关闭，
  插件抛异常也执行兜底释放。
- stop 找不到可转发的实例时不做任何事，回复 `success`。

暂停、Surface 丢失、根窗口改绑、Activity 销毁时，宿主按转发的相反顺序对仍存活的每个实例调用
`stop()` 并关闭 Session，不经过插件同意。再次 ready 后除宿主自己转发的
`awl:always-on-services` 外，应用需重新 start 自己的服务，不自动恢复上周期服务。
Session 跟踪控件、输入 hook 和注入的按下状态；插件不得缓存跨周期 Session，已关闭 Session
拒绝操作。异常回调记录插件/服务 ID，不把异常传给 Binder 或 Wayland。

## fd

客户端对某个键调用 `get_fd`，宿主按键路由找到处理器，取得它返回的 fd，通过 Binder
回复交给 daemon，再以 `fd` 事件发给客户端；客户端拥有收到的 fd，负责关闭。
宿主取得处理器返回 fd 的所有权，转发后关闭；需要保留自身副本的插件应先 dup。
每次请求只交付一个 fd，不缓存；同一 features 对象仍有未完成请求时返回 busy。
fd 的含义、生命周期和失效方式由提供它的插件定义。

## 控件与输入

Session 提供 Activity、插件 SharedPreferences、根内容尺寸、挂载控件、输入 hook 和输入
注入。插件挂载普通 Android View/ViewGroup，自己指定 FrameLayout.LayoutParams、大小、
位置、elevation/translationZ，不要求全屏。控件与 SurfaceView 同属 Activity 内容树，
使用 Android 原生 Z 序、命中测试、onTouchEvent/onInterceptTouchEvent 和返回值决定
触摸消费/透传；宿主不另建触摸优先级或透明度判断。落到原始 SurfaceView 的事件继续
原有 Wayland 输入。插件可以挂载多个小控件，也可以选择全屏触摸板 View。

挂载返回可关闭句柄；Session 结束自动移除控件（Android 取消正在进行的触摸目标）。
所有 API/回调在 UI 线程；耗时工作由插件管理，结束时必须自行取消。

### 输入 hook

插件用 `Session.input(hook)` 注册，写法和 Activity 相同。三个方法都是默认实现，不写的等于
透传：

```java
interface InputHook {
    default boolean dispatchKeyEvent(KeyEvent event) { return false; }
    default boolean dispatchTouchEvent(MotionEvent event) { return false; }
    default boolean onGenericMotionEvent(MotionEvent event) { return false; }
}
```

- 宿主在 Activity 的分发入口调用它们，先于 View 树和宿主自己的输入处理。`dispatchKeyEvent`
  收到每个按键事件，`dispatchTouchEvent` 收到每个触摸通道事件（触摸屏触摸，以及鼠标/触摸板
  按住时的移动），`onGenericMotionEvent` 收到每个通用运动事件（悬停移动、鼠标/触摸板按键、
  滚动、指针捕获下的原始触摸板流，以及其他来源）。绑定到窗口的输入法先于 Activity 收到按键，
  它消费的按键不会到达 hook，这一点和 Activity 自己的 `dispatchKeyEvent` 相同。
- 多个 hook 按注册顺序依次调用。返回 `true` 表示消费：后面的 hook、View 树和宿主都收不到
  这个事件，也不转发给 Wayland。返回 `false` 表示透传给下一个 hook；全部透传时宿主的处理
  与没有插件时相同。
- hook 只能消费或放行，不能替换事件。事件是借用的：不得修改、回收，不得在返回后继续使用。
- 回调在 UI 线程同步执行，必须快速返回。抛出异常或 LinkageError 时记录日志并按消费处理。
- 宿主不记录 hook 的路由状态，不配对按下和释放。hook 放行了一个按下、之后又消费了对应的
  释放时，Wayland 侧的按键或指针按键保持按下，直到失焦或指针离开窗口。要拦截某个手势的
  插件应从它的按下开始整体消费。
- `input` 返回可关闭句柄，关闭即移除；Session 结束自动移除。

注入直达本根窗口现有输入桥，不重新进入 hook，不使用 Android 全局输入注入。所有注入状态
由 Session 跟踪，在强制关闭时兜底释放。

### 显示区域与缩放

- `Session.insets(l, t, r, b)` 用像素在四边给当前服务保留空白，Wayland 内容区缩到剩余的矩形，
  客户端收到新尺寸后自行重排；插件在空出来的区域里挂自己的控件，例如窗口装饰。同一边上多个服务
  的数值相加，返回值是四边的总量 `{left, top, right, bottom}`，本次设置的量排在总量的最后一段：
  之前合计 100、本次设 50，就在 100–150 之间绘制。再次调用替换本服务之前的值并返回新的总量；
  其他服务之后改变不会通知，需要时用当前值再调用一次读取总量。负数抛 IllegalArgumentException。
  Session 结束时清除本服务的 insets，内容区随之恢复。
- 底边与输入法避让叠加（覆盖模式下键盘浮在上面，不叠加）。四边合计不会把内容区压到 0，至少
  留 1 像素。
- `Session.zoom()` 是显示缩放的百分比（100 表示 1:1），Wayland 逻辑尺寸 = 像素 × 100 / zoom，
  和设置页的“显示缩放”是同一个值。每次调用向 daemon 查询；daemon 不可达时返回 100。

## 首个插件：触摸板

触摸板在 `awl:touchpad` 上注册 getvar 处理器（`awl:touchpad:version` 返回版本）和真实服务。
插件自己保证单实例：已在运行时再次 start 抛 `busy`。
设置启用触摸板模式时 `join("awl:touchpad", "awl:nested-compsitor-services")`。
设置关闭时不加入集合，仍允许应用显式启动 touchpad。
默认模式关闭。客户端流程：绑定 awl_activity_protocol_v1，ready 后对该 root 获取 feature 对象，
getvar 查询版本，再 start("awl:nested-compsitor-services")；left 后视为服务已停止，
下次 ready 重新请求。宿主不根据 app_id 自动猜测 KWin，也不内置任何 nested 角色逻辑。

触摸板状态机从 legacy 复制到独立插件包，支持移动、轻触、双指右键/滚动、拖拽、
多指触摸转发。插件挂载全屏触摸板 View，通过 Session 输入接口发送指针和触控事件，指针由客户端或守护进程绘制。
设置页沿用 legacy 的模式开关、轻触、滚动后保护时间、日志、灵敏度、反向滚动、
多指过滤、滚动速度/阈值、移动阈值、手势缩放。物理鼠标捕获属于现有窗口输入策略，
此屏幕触摸板插件不改变物理设备捕获。

## 构建和验收

SDK 是独立 Gradle Android library，输出 `awl-plugin-sdk-release.aar`。触摸板有自己的
Gradle Wrapper/工程，仅通过 `-PawlPluginSdk=/path/to/sdk.aar` 引用 SDK，不依赖主项目
构建或源码。插件英文/中文位于 values/values-zh 的 strings.xml；独立构建将翻译
编译进 `classes.dex`，按 Android Configuration locale 选择，不引用宿主 R。宿主页面使用 Android
原生字符串资源。构建检查各语言键齐全；单个 `classes.dex` 不携带 Android 二进制资源表，
字符串资源编译成入口类所在包里的 `Strings` 类。
`./gradlew awlplug` 生成 `build/outputs/<project>.awlplug`：manifest 位于
`src/main/AnlandPluginManifest.xml`，JNI 库放在 `src/main/jniLibs/<abi>/*.so`。

主机 JVM 测试 `tests/ServiceGraphTest.java` 和 `tests/KeyRoutesTest.java` 编译 SDK 的
纯 Java 类运行，覆盖服务集合和键路由，不需要设备。真机通过设置入口导入 `.awlplug`，
查版本、启动服务集合、重复启动、触摸转换、关闭/暂停清理及恢复重新启动。
键路由验证最长 ID 优先、未消费时落到更短 ID、跨插件的嵌套 ID、全部未消费返回 no_impl、
处理器抛出的状态原样到达、普通异常为 error_runtime，以及重复 ID 拒绝导入。
fd 验证未启动服务的 error_not_ready、成功交付、宿主关闭转交后的副本及销毁后的清理。
管理界面验证列表展示、点击进入设置、长按菜单、禁用后设置页与服务不可用、
启用后恢复、删除二次确认与取消；独立测试插件包验证输入 hook 在按键、触摸、通用运动三个
通道上的消费与透传、注册顺序，以及 控件清理；宿主无插件时保持普通输入。插件包验证 ABI 选择、manifest 严格解析、声明与
`lib/<abi>/*.so` 一致性、路径穿越/未知条目拒绝和同 ID 替换。旧版目录报错后允许清理，非插件目录静默忽略。
服务集合验证 `awl:always-on-services` 在 ready 后
自动转发给成员、无需客户端请求，以及集合的整树转发、全为 success/busy 时成功、
有成员失败时回 error_generic 且不回滚，和下一次 Surface attach 时重新启动。
manifest 验证 `entry` 必填、非法入口名和没有 `entry` 的旧格式包拒绝导入；两个包有同名类时
拒绝导入，启动时重名的后加载者报错而其他插件照常加载；两个插件的类在运行时里互相可见。
insets 验证内容区按设置收缩、返回同边相加后的总量、Session 结束后恢复；`zoom()` 与 daemon 的
显示缩放一致。

## 验证结果

2026-12-06，Xiaomi 2512BPNDAG（Android 17），三个插件包（touchpad、probe-first、probe-second）
解压到宿主插件目录，触摸板模式已开启：

- 插件设备测试连续多轮通过（当时按键 hook 还是替换事件的旧模型）：最长 ID 优先与跨插件的嵌套 ID、
  未消费键 `no_impl`、插件状态原样到达、服务未启动时 `error_not_ready`、服务 fd 交付、集合重复
  start（成员回 busy）为 `success`、含拒绝成员的集合为 `error_generic` 且已启动成员保持运行、
  单个服务重复 start 原样回 busy、always-on 集合在 ready 时自动启动成员并在下一次 ready 重新启动、
  插件内部调用（`getvar`/`start`/`stop` 走同一路由，busy 以 `Status.Failure` 抛出）、原生 Z 序
  透传、触摸板的指针/按键/触摸转发、暂停清理与恢复。
- 测试中修正了一处测试自身的问题：MIUI 桌面在窗口刚打开的转场期间会丢弃注入的触摸，脚本改为
  3 秒无响应就重试，点击次数的断言相应放宽为至少一次。
- 输入 hook（`InputHook`）改完后，整条插件设备测试**没有跑通**，测试代码没有提交：
  - 真机上看到的：两个 hook 按注册顺序收到 ESCAPE 的按下和释放，放行后宿主把它转发到 Wayland
    （扫描码 0x01）；第一个 hook 消费的键，第二个 hook 和 Wayland 都收不到。
  - 宿主没有申请输入法，但窗口获得焦点后系统仍把输入法会话绑定到它（`dumpsys input_method`：
    `mBoundToMethod=true`、`mInputShown=false`，这台设备上是 GBoard），按键先经过输入法再到
    Activity。ENTER、SPACE 的按下稳定被它拿走，TAB 排在 ESCAPE 后面时丢一个事件（3 轮都是）；
    换成 DPAD_LEFT / PAGE_UP 的那一轮 DPAD_LEFT 没有成对转发到 Wayland，没有继续查。
  - 触摸、通用运动、鼠标触摸通道三个通道的消费与透传还没有执行到。
- 共用运行时、`entry`、insets 和 zoom（`API_VERSION` 还是 2 时跑的）：三个插件各自搬到独立的包后由
  同一个加载器加载，路由查询、always-on 集合和集合启动照常；`insets(40, 50, 60, 70)` 返回
  `40,50,60,70`，客户端收到的逻辑尺寸从 1200×2608 变为 1100×2488，清零后恢复 1200×2608；`zoom()`
  返回 100。dex 类名表的读取在三个真实插件包上与 `dexdump` 的结果一致。这之后测试仍停在按键阶段。

未覆盖：重名拒绝——导入要经过文件选择器，没有执行；启动时的拒绝没有得到验证，装了重名副本的那一轮
在更早的阶段失败，原因没有查明。`Session` 结束时自动清除 insets 没有单独验证（测试在服务停止之前
就失败了）。`API_VERSION` 改成 3 之后只做了主机编译，没有重新上设备。输入 hook 三个通道的真机验证
（见上）；设置页的导入（文件选择器）、列表、长按禁用/删除
没有在真机上执行，插件是用 root 解包安装的；集合嵌套和 join 成环只有主机 JVM 测试覆盖，设备上的
插件只用了一层集合；`PluginApi` 的 `setvar` 和 `getFd` 内部调用没有在真机上调用。
