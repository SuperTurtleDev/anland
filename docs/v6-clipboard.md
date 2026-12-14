# 单项图片与文件剪贴板

文字保留原行为。宿主的“同步图片和单个文件”默认关闭，打开后才在窗口获得焦点时把 Android 剪贴板的单项 content URI 复制到 Wayland，或把客户端提供的原始数据写入 Android。单项大小为 1 字节到 8 MiB。双方支持 image/png、image/jpeg、image/webp、image/gif、application/pdf 和 application/octet-stream，其他 Android 文件归入最后一种。选择含多个 MIME 时，支持的原始图片或文件优先于纯文本。不会访问 file URI、目录或根据对端指定的路径打开本机文件。Linux 文件管理器只给出 text/uri-list 时无法跨命名空间传递文件内容。可以用 wl-copy --type application/octet-stream < report.bin 和 wl-paste --no-newline --type application/octet-stream > received.bin 传递文件内容。文件名和目录不随数据传递。

Binder T_CLIP_FILE = 23，参数依次为窗口 id:i64、MIME:string16、ParcelFileDescriptor（int32 1 加 PFD），同步回复 i32，0 表示选区已安装，失败返回负数或 Binder 错误。仅允许宿主通过原有窗口校验发送。Android 后台线程先在应用私有缓存中建立有大小上限的只读快照，检查焦点、事件序号和开关后发送。守护进程检查普通文件及大小，用 pread 从偏移 0 读取并保存一份有上限的副本。选区更新后释放旧副本，正在传输的线程持有自己的快照。每一端独立关闭自己的 fd。

反向 C_CLIP_FILE = 18，依次为 MIME:string16 和同格式 ParcelFileDescriptor，单向发送。沿用文本异步读取的过期保护，使用有上限的二进制数据和 MIME，不经字符串编码。服务端传递从偏移 0 开始的普通文件或 memfd，发送后关闭自己的 fd。APK 仅接受服务端回调，后台线程复制到私有缓存，检查选项、窗口、事件序号和内容后，以仅授权读取的 content URI 写入系统剪贴板。缓存采用随机文件名、限制保留数量并清理过期项。禁止根据 URI 访问其他文件。失败、关闭、过期、数据不完整时不发布半份内容。读写失败后仍能同步文本。

双向文件事件在进入后台队列前就使旧文字去重记录失效。先复制文字 A，再复制文件，随后再次复制 A，即使文件传输尚未结束、失败或因失焦取消，也要恢复文字 A。守护进程收到相同文字时保留已有文字选区，并使正在读取的旧文件请求失效，防止迟到的快照覆盖文字。

验收覆盖包含零字节、超限、空内容、慢速过期发送、非法 MIME、文件路径隔离及图片与文字交替复制。真机要复测剪贴板授权、后台窗口、文件管理器和聊天应用粘贴。

T_FOCUS 在原有 id:i64、has:i32 后追加 clipFiles:i32 和 host:i64，默认关闭。T_CLIP_FILE 在原有 PFD 后追加 host:i64，校验焦点和当前宿主实例。仅对通过身份检查的当前宿主启用文件同步。关闭时多种格式仍沿用文字优先策略。无窗口的同 UID 命令行复制工具可以为当前焦点窗口提供内容，其他窗口或不同 UID 不可以。
