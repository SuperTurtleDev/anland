# 虚拟输入扩展移除

6.x 通过 [Activity 插件](v6-plugins.md) 提供可选触摸板和快捷键，沿用现有 Session 输入接口。以下记录描述旧协议的移除。

移除 awl_virt_keyboard_protocol_v1 与 awl_virt_touchpad_protocol_v1 及其对象。
不再发布这两个 Wayland global，也不保留对应 Binder 控制/回传入口。
删除 app 配置的底部按钮栏、customkey/text 事件、协议控制的 IME 布局覆盖，
以及把屏幕触控转换成虚拟触摸板手势的状态机。

普通触屏继续发送标准 wl_touch；物理鼠标/触摸板、物理键盘、标准 text-input IME
及窗口设置中的 IME 悬浮/inset 选项保留。触屏在失焦/暂停时仍取消未结束的接触。
相关 XML、实现、专用测试和旧使用文档一并删除。客户端须停止绑定这两个 global。

验收：无生产代码和构建引用残留；native、APK/AAR、module 构建成功。

验证结果（2026-12-05）：native、APK/AAR、module 构建通过；git diff --check 通过。
扫描生成的 daemon，两个 global 名称均已消失；扫描 APK 的 DEX，AwlExtraKeys 与 Touchpad
类均已移除。源码、构建脚本、README 无残留功能引用。已部署到测试手机，并通过客户端 registry 验证两个 global 均不再发布；未进行完整触屏/物理输入回归。
