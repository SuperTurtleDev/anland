# Android 窗口传递回归

在 Linux x86_64 上，对已启动的 Android 13 或 15 x86_64 模拟器执行 `tests/android/check-surface.sh 33` 或 `tests/android/check-surface.sh 35`。使用 ANDROID_HOME 中的 NDK、build-tools 和 platform-tools，以 ANDROID_SERIAL 指定该模拟器。独立工作流 surface.yml 使用 sdkmanager 和 avdmanager 创建临时设备，不安装应用或启动模块，不访问宿主的用户数据。

测试程序通过 app_process64 加载只读 dex 和测试动态库。使用生产版 Bridge.java、awl_compat.cpp 与 awl_surface_reader.cpp，测试入口只接收并保存 awl_run_bridge 的读取函数指针。API 33 验证兼容读取器，API 35 同时验证系统读取器。对普通窗口和子窗口，写入真实的 Surface、不同前缀以及可选尾随 Binder 和 64 位 host。校验读取后的准确位置、窗口宽高、尾随字段与空输入、截断输入处理。分别在已附加的 Java 调用线程和新建原生线程执行，并检查原生线程读完后已从 VM 分离。

Java 端负责释放源 Surface、SurfaceTexture 和 Parcel。读取器交出的 ANativeWindow 引用及借用 Parcel 的 NDK 包装由测试代码释放。原生线程与 Java 调用同步结束，不跨线程使用 JNIEnv。成功必须同时满足进程正常退出和本轮对应 API 的完整通过标志。启动超时、读取失败、运行异常和缺失通过标志均导致任务失败，脚本清理临时文件并保留诊断日志。此测试只覆盖窗口交接路径，不能替代 arm64 手机和完整模块的运行验收。

2026-12-14 本地验证通过了 API 36 android.jar 下的 Java 编译、Android 13 系统头文件下的 C++ 语法检查、工作流 YAML 解析和 Bash 语法检查。本机无 KVM 和可用模拟器，实际 NDK 链接和模拟器结果以独立工作流为准。

构建工作流在修复分支完成打包后，还会下载同一次构建的 APK 并校验 SHA-256。在临时模拟器上全新安装，用无障碍节点定位首页设置入口、两项默认关闭的开关及内置插件，保存截图供复核。无需安装 root 模块。设备只用于自动化检查，作业结束即释放。安装失败、页面未加载或默认开关错误均判为失败。

两个工作流共用 tests/android/with-emulator.sh。它显式指定临时 AVD 目录，验证创建结果，检测模拟器进程是否提前退出，最多等待 480 秒开机。只结束本次启动的进程。应用验证使用 API 35 的 Google APIs 镜像，检查两个内置插件的 ID 和首次启动时的自动启动状态，保留界面节点和截图。

2026-12-14，提交 1b43de7 的 GitHub Actions 运行 49265971729 在 Android 13 和 15 的 x86_64 模拟器上通过了以上窗口传递检查，包括原生工作线程和 Java 线程。运行 49265971546 在支持 arm64 转译的 Android 15 镜像上通过签名 APK 的安装与页面检查。后续同一对模拟器也运行剪贴板管道回归，方法见 v6-clipboard.md。
