# v6 多屏刷新率与窗口归属

## 接口

每个公开的 Android Display 对应一个标准 `wl_output` v3。客户端按根窗口的
`wl_surface.enter/leave` 选择当前输出，按 `mode.refresh` 读取整数 mHz。
版本 2 起，mode 后有 done。geometry 的 model 为 `android-<displayId>`，便于与
`awl_screen_protocol_v1` 对照。自定义协议的 XML 和字段保持不变。窗口的初始
placement 只用于启动，实际归属取自宿主 Activity，允许系统改派或换屏。

Binder 20 仍只接受 root 的完整快照。原本的屏幕数组后顺序追加每屏一个 int32 mHz。
Binder 22 在原 root、host、mHz 后追加 int32 displayId。两种格式都接受旧报文，旧版
20 不覆盖已知刷新率，旧版 22 只能更新默认屏。拒绝缺项、非法长度、负 ID、负刷新率，
0 表示未知。daemon 先验证窗口权限、宿主 token 和 attached 状态。刷新率由 Android
Display 读取并四舍五入为 mHz，保留 59.94 Hz 的精度。切屏、恢复、显示属性变化均能触发上报。

## 状态和释放

启动时保留默认屏 0，未实测时使用启动刷新率。外接屏的新增和移除由完整快照决定。
临时不可用保留原输出。先于新增快照的 Activity 报告可等待目标屏出现，不创建虚构屏幕，
也不更改其他屏幕的 mode。每个输出独立保存刷新率。所有输出沿用相同的虚拟坐标原点和
只增不减的窗口尺寸上界，确保 Xwayland 输入可达。实际像素尺寸仍可从屏幕协议查询。

根窗口只向本连接绑定的对应 output 发送 enter/leave。晚绑定时先发状态，再补 enter。
重复报告仍可更新 mode，避免重复 enter。跨屏先 leave 再 enter，解绑宿主时 leave 并保留
屏幕的最后模式。拔屏时先清除窗口归属，再发 global_remove。旧资源只接受 release，
即使复用 Android 显示 ID 也不会收到新屏事件。最近 64 个已移除全局对象保留给在途 bind，
超过上限回收最旧对象。资源随 release 或断连释放，服务退出由 display 释放全局对象。

屏幕快照生产者按顺序更新输出和屏幕订阅，不在屏幕订阅锁内调用窗口拓扑。输出资源和
归属由拓扑写锁保护。构建时对固定版本的 libwayland 源码副本打补丁，序列化注册表
增删与查询，在调用 bind 回调前释放注册表锁，避免与拓扑锁互相等待。新增失败时保留
其他输出，下次快照重试。嵌套 KDE 客户端逐屏绑定，按根窗口所在屏选择刷新率，旧服务
没有 enter 时使用首个输出。

## 验收

运行 `bash tests/check-displays.sh`，覆盖双屏 120000 和 60000 mHz、59940 mHz、
跨屏、晚绑定、释放、热插拔、同 ID 重插以及无效报告。真机在原来的
`python3 tests/awl_output_refresh_device.py` 基础上，使用 awlscreentest 的
`outputs` 命令绑定所有屏，分别在两屏创建根窗口，核对输出名称、刷新率与 enter/leave。
移动窗口、拔插外接屏、重启监视器并检查两屏互不覆盖，另检查 Xwayland 大窗口边缘触摸。

## 本轮主机验证

真实 libwayland socketpair 测试在 UBSan 下通过，覆盖 v1/v3 客户端、双屏不同刷新率、
延迟绑定、跨屏、解绑、旧资源、重新绑定和连续 72 轮拔插。测试用 Android 快照替身驱动服务端。
KDE 的 `bash nested-compsitor/kde/anland_backend/tests/run_media_ime_test.sh` 通过，
包含移到 59940 mHz 副屏后忽略主屏 90000 mHz 的断言。Java 源码通过 API 36 编译检查。
当前主机地址空间不足以启动 ASan，未连接 Android 设备，未验证实际 HDMI 切屏或触摸。
