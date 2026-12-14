# Android 窗口传递回归

在 Linux x86_64 上，对已启动的 Android 13 或 15 x86_64 模拟器执行 `tests/android/check-surface.sh 33` 或 `tests/android/check-surface.sh 35`。使用 ANDROID_HOME 中的 NDK、build-tools 和 platform-tools，以 ANDROID_SERIAL 指定该模拟器。独立工作流 surface.yml 使用 sdkmanager 和 avdmanager 创建临时设备，不安装应用或启动模块，不访问宿主的用户数据。

测试程序通过 app_process64 加载只读 dex 和测试动态库。使用生产版 Bridge.java、awl_compat.cpp 与 awl_surface_reader.cpp，测试入口只接收并保存 awl_run_bridge 的读取函数指针。API 33 验证兼容读取器，API 35 同时验证系统读取器。对普通窗口和子窗口，写入真实的 Surface、不同前缀以及可选尾随 Binder 和 64 位 host。校验读取后的准确位置、窗口宽高、尾随字段与空输入、截断输入处理。分别在已附加的 Java 调用线程和新建原生线程执行，并检查原生线程读完后已从 VM 分离。

Java 端负责释放源 Surface、SurfaceTexture 和 Parcel。读取器交出的 ANativeWindow 引用及借用 Parcel 的 NDK 包装由测试代码释放。原生线程与 Java 调用同步结束，不跨线程使用 JNIEnv。成功必须同时满足进程正常退出和本轮对应 API 的完整通过标志。启动超时、读取失败、运行异常和缺失通过标志均导致任务失败，脚本清理临时文件并保留诊断日志。此测试只覆盖窗口交接路径，不能替代 arm64 手机和完整模块的运行验收。

2026-12-14 本地验证通过了 API 36 android.jar 下的 Java 编译、Android 13 系统头文件下的 C++ 语法检查、工作流 YAML 解析和 Bash 语法检查。本机无 KVM 和可用模拟器，实际 NDK 链接和模拟器结果以独立工作流为准。
