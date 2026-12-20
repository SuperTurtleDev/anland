# Anland Settings Guide

> [中文版](anland_settings_guide_zh.md)

This guide corresponds to the **Settings** screen in the Anland Android app. Here, "desktop" means the Linux desktop displayed by Anland, not the Android home screen.

Settings are saved automatically; HUD layouts must be saved in the editor.

Some options apply only after the desktop reconnects. Returning from Settings to the Anland desktop normally triggers a reconnect.

- Input, HUD, and display layout settings take effect when you return to the desktop view.
- Connection, audio, and output resolution settings take effect on the next connection. Returning from Settings to the desktop normally triggers one.
- Screen orientation takes effect after you exit and reopen Anland.
- Changing the 10-bit HDR switch requires closing and reopening the desktop window. The adjacent brightness setting applies live.

<a id="settings-nav"></a>
## 🧭 Quick navigation

- [⌨️ Keyboard & Keys](#keyboard)
- [🖱️ Touchpad & Mouse](#touchpad-mouse)
- [🔌 Connection](#connection)
- [Desktop sharing](#desktop-sharing)
- [🖥️ Display Resolution](#resolution)
- [10-bit HDR](#hdr-output)
- [🎮 Immersive Mode](#immersive)
- [⚙️ General](#general)

The version number at the bottom of the Settings home screen is only for identifying the installed APK version and cannot be changed.

<a id="keyboard"></a>
## ⌨️ Keyboard & Keys

<a id="soft-keyboard"></a>
### Soft Keyboard Toggle Key

<a id="bind-soft-keyboard"></a>
#### Bind Soft Keyboard Toggle Key

To bind the shortcut, tap the button and start pressing keys within five seconds. Hold one to three physical keys on the same keyboard, then release them to save. To clear the binding, tap the button and let the countdown finish without pressing a key.

While the Anland desktop has focus and Android receives the keyboard's input, press all the bound keys together in any order to show or hide the system soft keyboard. Earlier keys reach Linux normally. Anland consumes the key that completes the shortcut.

<a id="raise-desktop"></a>
#### Raise desktop when soft keyboard opens

- **On:** the keyboard occupies space at the bottom. The desktop shrinks and moves up, keeping the typing area visible.
- **Off:** the desktop stays full size, with the keyboard overlaid on top. It may cover content near the bottom.

<a id="accessibility"></a>
### Accessibility Key Interception

When enabled, Anland uses an Android accessibility service to receive hardware keys that a normal window may not see, such as Fn combinations and F1-F12.

It also converts Esc keys that some tablet keyboards report as Back or Browser Back into a Linux Esc.

**When to use it:** try this option if function keys, Esc, or key combinations from an external keyboard do not reach the Linux desktop correctly.

**First use:** enable the `Anland KeyInterceptor` service under Android **Settings > Accessibility**. If the option has no effect, check this permission first.

**Scope:** the service intercepts keys only while the Anland desktop window is in the foreground and has focus. It does not take over keys in other apps.

<a id="hud"></a>
### Floating HUD controls

The HUD provides configurable touch controls over the Linux desktop for shortcuts, mouse operations, and game controls. The former custom extra keys bar has been removed; HUD buttons can replace it. See the [HUD Controls User Guide](hud_guide.md) for each button and gesture.

1. Open **Settings → Keyboard & Keys**, enable **Show floating HUD controls**, and tap **Edit floating control layout**. Opening the editor also enables the switch.
2. The editor opens on a separate black canvas. Tap **ADD** to choose a control, drag it into position, and tap it to open its properties. Available properties depend on the control and include size, opacity, color, and actions; the panel also offers duplicate, delete, and position adjustments.
3. Controls snap into alignment while dragging. Use **LAYOUT** to switch among three custom layouts, apply a preset, copy the other orientation's regular HUD layout, or clear the active layout. Presets and clearing replace the current layout, so check before applying them.
4. Tap **SAVE** to save the layout. If there are unsaved layout changes when you tap **EXIT** or Back, choose to save and exit, discard, or cancel.

Portrait and landscape layouts are saved separately. Rotate the device to edit each orientation, or use **LAYOUT** to copy from the other orientation. The HUD and keyboard layers also have separate layouts; check each orientation and layer.

#### Add and configure controls

- **Standard Key Button:** assign a key, modifier, system action, or a combination of up to three keys. Configure a main action and a swipe-up popup action; enable **Repeat while held** when needed.
- **Super Gesture Nub:** assign actions to different swipe directions.
- **TrackPoint, trackpad, scroll bar, and D-pad:** control the pointer, scrolling, or direction; options depend on the control.
- **Group container:** arrange several keys together and move them as a group. Add keys in its properties, choose **Move existing key in**, or drag a standalone key into it. Child keys can be detached or deleted in the properties panel.

On the desktop, tap or operate a control to send its configured action. Swipe up on a button with a popup action to trigger it. Tap a **KB** key assigned to the virtual keyboard to toggle the keyboard; hold it to hide the HUD and hold it again to restore it. The hidden state is remembered.

#### Keyboard layer

In the editor, tap **Edit keyboard** to adjust the floating virtual keyboard and its dedicated HUD keyboard layer. This layer starts empty and accepts the same controls as the regular HUD. It is used while the virtual keyboard is visible; hiding the keyboard restores the regular HUD layer. Tap **Back to HUD** to return to the regular layer in the editor.

Tap **Keyboard settings** on the keyboard layer to configure landscape split mode, handedness, appearance, and wing keys. In landscape split mode, drag the blank area near each half separately in the editor; its position is saved. Tap **HIDE** during use to dismiss the keyboard. The portrait floating keyboard can be moved using its drag handle.

#### Export, import, and immersive mode

Under **Settings → Keyboard & Keys**, choose **Export HUD layout…**, select one layout, and save the JSON file. It includes portrait, landscape, and keyboard layers for that layout. For **Import HUD layout…**, select a file and one destination layout to replace; other layouts are preserved. For an older full-profile backup, first choose the source layout in the backup. Import enables HUD controls.

Under **Settings → Immersive Mode → Immersive Input**, **Touch HUD controls in immersive mode** is enabled by default. When disabled, touches go directly to the desktop while the touchscreen is grabbed and the HUD is display-only. If the HUD is missing or unresponsive, check the display switch, KB hidden state, current orientation and layer, and this immersive-mode option.

<a id="immersive"></a>
## 🎮 Immersive Mode

<a id="enable-immersive"></a>
### Enable Immersive Mode

This is the master switch for immersive mode. There are two ways to enter:

- **Manual toggle:** bind the key below, then press it once in the Anland desktop to enter.
- **Automatic entry:** select **Gold keyboard directly to desktop** and enable **Automatically enter immersive mode**. Anland enters when it returns to the foreground.

While active, the selected input source is sent to the Linux desktop, reducing Android's interception of those input events. This is useful for games, full-screen applications, and other cases that need complete keyboard and mouse behavior.

- **Input sources:** Anland can take selected Android input devices, forward Gold's remapped keyboard, or combine the two.

- **Requirements and exit behavior:** working root access and at least one usable input source are required. Anland exits automatically and returns input to Android when you switch apps, the window loses focus, or the screen is locked or turned off.

- **How input is handled:** for a direct device source, the root helper takes exclusive control of selected devices and forwards their raw events. For a Gold source, Anland reads Gold's remapped keyboard output. Immersive mode does more than hide the Android system bars.

<a id="bind-immersive"></a>
### Bind Immersive Mode Key

Bind one to three physical keys on the same keyboard. Hold all the desired keys, then release them to save. Examples include A+B, Ctrl+Alt, and Ctrl+Alt+Esc. Press order is flexible. The shortcut fires when all of its keys are down. Use it once to enter and again to exit. Individual keys reach the desktop normally until the shortcut is complete.

Use a volume key or another hardware key that reports a scan code; avoid Android on-screen navigation gestures. Gold keyboard auto-entry does not need a bound key.

If the status says the key reports no scan code, bind a different physical key. Android does not receive normal key events in immersive mode, so the helper recognizes the toggle by its raw scan code.

<a id="oplus-refresh-rate"></a>
### Keep OnePlus refresh rate fixed

This option is off by default and works only on some OnePlus devices.

When enabled, Anland asks the system to stop the low-refresh-rate policy triggered by a lack of input events during immersive input. Try it if the refresh rate drops during immersive mode; ignore it on other devices.

<a id="immersive-input"></a>
### Immersive input

Choose the input source for immersive mode here. Every source requires working root access.

Sources that use Gold also require the Gold Keyboard Remaps module to be installed and running. Those choices are disabled when the module is unavailable.

<a id="immersive-input-source"></a>
#### Input source

- **Anland takes the devices (direct):** Anland takes the selected Android input devices and forwards their events to Linux. Android cannot use them while they are taken.

- **Gold keyboard directly to desktop:** sends Gold Keyboard Remaps' keyboard input to the desktop. Touch, mouse, and Android gestures remain available.

- **Direct touch and pointers + Gold keyboard:** Anland takes the touchscreen and pointer devices; Gold's remapped keyboard input goes to the desktop.

<a id="immersive-device-selection"></a>
#### Device selection

When the selected source requires Anland to take input devices, turn on **Choose devices automatically** to let the app select usable devices. Turn it off to choose event nodes individually.

Devices held by Gold cannot be selected. Power-button devices stay with Android so you retain power-button control.

<a id="immersive-auto-enter"></a>
#### Automatically enter immersive mode

This option appears with **Gold keyboard directly to desktop**.

When enabled, the Gold keyboard is sent to the desktop automatically when Anland returns to the foreground. Touch input and Android gestures remain available.

The immersive mode master switch must still be enabled, and the Gold Keyboard Remaps module must be available.

<a id="touchpad-mouse"></a>
## 🖱️ Touchpad & Mouse

<a id="touchpad-mode"></a>
### Touchpad Mode (relative movement)

- **On:** sliding a finger moves the pointer like a laptop touchpad. Use one finger to move, tap for left click, two fingers to scroll or tap for right click, and long-press before moving to drag.

- **Off:** screen touches go to Linux as absolute-position multitouch input. Use this for touch-optimized apps, drawing, or direct positioning.

<a id="pointer-capture"></a>
### Capture external pointer

When enabled, an external mouse or physical touchpad uses relative movement and stays locked to the Anland desktop. Reaching a screen edge will not reveal the Android system bars.

This is useful for games and continuous pointer movement. Press Android Back to release capture, then click the desktop to capture again. Screen touch is unaffected.

Linux apps can still request pointer lock temporarily when this option is off. Normal behavior resumes when the app releases the lock.

<a id="pointer-sensitivity"></a>
### Touchpad Pointer Sensitivity (Acceleration)

The range is 0.5x to 10x. Higher values move the pointer farther during fast movement; lower values help with precise positioning.

This affects the on-screen touchpad, captured physical touchpads, and external mice in relative mode. It does not affect absolute touch.

Acceleration varies with movement speed: slow adjustments stay controlled, while fast movement accelerates more.

<a id="reverse-scroll"></a>
### Reverse scroll direction

When enabled, scrolling is "natural": pushing your fingers up moves the content up. When disabled, it follows the traditional mouse-wheel direction.

This applies to both the on-screen and captured physical touchpads.

<a id="disable-multifinger"></a>
### Disable pinch and multi-finger gestures

- **On:** ignore pinch/spread and gestures with three or more fingers. Two-finger scrolling and two-finger tap for right click continue to work.

  Use this if Linux mistakes gestures for zoom or window switching.

- **Off:** forward multi-finger gestures other than scrolling to Linux as multitouch input.

<a id="scroll-speed"></a>
### Two-finger scroll speed

Controls how much scrolling two-finger movement produces. Raise the value if scrolling feels too slow; lower it if it feels too fast.

<a id="scroll-threshold"></a>
### Scroll detection threshold

Controls how far two fingers must travel before scrolling starts. Lower it if pinches are mistaken for scrolling; raise it if slight jitter triggers scrolling.

<a id="gesture-threshold"></a>
### Gesture commit threshold

Controls when Anland classifies an ambiguous two-finger movement as scrolling or another gesture. Lower it if scrolling starts too late; raise it if gestures are often misclassified.

<a id="gesture-scale"></a>
### Gesture magnitude

When multi-finger gestures are enabled, Anland forwards pinch/spread and three-or-more-finger gestures as Linux multitouch input. They map to a square centered on the pointer.

This setting controls the square's side length. A larger value makes the same finger movement travel farther in Linux.

It does not affect one-finger pointer movement or two-finger scrolling.

<a id="connection"></a>
## 🔌 Connection

<a id="socket-path"></a>
### Daemon socket path

This is the Unix domain socket path the Android app uses to connect to the display daemon. The default is:

```text
/data/local/tmp/display_daemon.sock
```

You normally do not need to change it. Enter another path only if the desktop startup script uses a different location or you run multiple independent daemons.

This is a local filesystem path, not an IP address or network URL.

If the path is wrong, the daemon is not running, or the target is not a Unix socket, Anland cannot open the desktop. On first launch, the app may open Settings directly so you can correct the path.

<a id="second-window"></a>
### Open a second window (own daemon & title)

Use this section to start another Anland window, for example in Android freeform or split-screen mode, or to view two independent Linux desktop sessions at the same time.

- **Window name** is used only as the Android window title in Recents or freeform mode, for example `work`. It does not create or rename a Linux daemon.

- **Socket path** selects the daemon for the new window. To get a truly independent second desktop, enter the socket of another running daemon.

- **Open second window** launches it with the values currently entered. The name and socket apply only to this launch and do not replace the main window's saved connection path.

If the selected socket is already open, Anland switches to the existing window instead of connecting to the same daemon twice.

If the path does not exist, the new window reports the failure and closes.

<a id="root-connection"></a>
### Connect with root (helper)

- **On:** Anland uses `su` to launch a root helper, which connects to the daemon and passes the connection back to the app.

- **Use it when:** the socket is in a location a normal app cannot access, such as a root-owned directory. Grant permission in your root manager.

- **Off:** Anland can connect only to sockets the app itself has permission to access.

This does not change the permissions of the Linux desktop itself. Root is used only for the restricted Android-side connection. Changes take effect on the next connection.

<a id="foreground-scheduling"></a>
### Enable foreground scheduling (root)

When enabled, Anland puts related Linux desktop processes in Android's foreground scheduling group to raise their CPU priority. Try it if the desktop stutters under system load.

This feature requires working `su` and increases power use. It adjusts CPU scheduling; it cannot fix issues caused by the GPU, network, or an application itself.

Leave it off if the desktop is already smooth. Anland restores the normal scheduling scope when the connection ends.

> [!IMPORTANT]
>
> `CONFIG_UNIX_DIAG` locates the process at the other end of the Unix domain socket. `CONFIG_PROC_CHILDREN` lets Anland walk the desktop session's process tree.
>
> Without either option, foreground scheduling may not handle the target processes correctly. The basic display connection is unaffected.

<a id="foreground-scope"></a>
#### Foreground scheduling scope

- **1 - Focused application:** raises the compositor and the Linux application in use. When focus changes, the previous application returns to normal priority. This is suitable for everyday use and has a smaller impact.

- **2 - Whole desktop session:** raises the entire Anland Linux process tree, including background applications and services, for the duration of the connection. This prioritizes performance but uses more power and affects other system tasks more.

<a id="scan-stop-processes"></a>
#### Scan stop process names (optional)

This advanced option is for nonstandard container or session structures. It does **not** stop processes.

The names tell the root helper where to stop while walking up the Linux desktop's parent processes, so it can find the session boundary.

Separate names with colons, for example `systemd:init`.

Leave the field empty to use the built-in list. A custom value replaces that list. Most users should leave it empty; incorrect names can make the boosted scope too broad, too narrow, or ineffective.

<a id="microphone"></a>
### Forward microphone to desktop

When enabled, the Android microphone becomes a recording input for the Linux desktop, for meetings, recording, and voice chat. Android requests microphone permission the first time you enable it.

Turning this off stops only the phone-to-Linux microphone path. Desktop audio will still play through the phone or tablet. Leave it off when you are not recording to limit access and save power.

<a id="camera"></a>
### Forward camera to desktop

When enabled, the Linux desktop can use the Android cameras as video sources. Android requests camera permission the first time you enable it.

A camera opens only while a Linux application requests a video stream.

If multiple Anland windows request the same camera, Android opens one capture stream and shares it with those windows.

<a id="audio-keepalive"></a>
### Audio keep-alive

- **On:** keep the phone's audio output active so short Linux sounds, such as volume ticks and key clicks, play immediately. This uses slightly more standby power.
- **Off:** after about 1.5 seconds of desktop silence, the audio path sleeps to save power. It wakes for the next sound, but short sounds may have a slight start delay.

<a id="audio-latency"></a>
### Audio latency

The speaker and microphone have separate target-buffer settings:

| Option | Audio direction | Affects |
| --- | --- | --- |
| **Speaker (desktop → phone)** | Linux desktop to Android speaker/headphones | Playback latency for games, video, and system sounds |
| **Microphone (phone → desktop)** | Android microphone to Linux desktop | Input latency for calls, recording, and voice chat |

Presets are **Auto (engine default)** and approximately 1, 3, 5, 10, or 20 milliseconds.

Smaller buffers usually reduce latency but can crackle or drop audio when the device is busy. Larger buffers are more stable. These are buffer targets, not guaranteed end-to-end latency.

<a id="desktop-sharing"></a>
## Desktop sharing

1. Check that the controller can reach the Android device and start the Linux desktop. For DroidSpaces, enable Anland in the container and allow root access for container discovery.
2. Open **Settings → Desktop sharing**. Choose a reachable LAN IPv4 address and port (default 8080). Enter a dedicated password and tap **Start sharing**. Optionally select **Remember password** to encrypt it with a key held in Android Keystore and fill it in next time.
3. Open the displayed address, for example `http://192.168.1.20:8080/`, in a WebRTC browser. Enter the password and select **登录并选择桌面**. After five consecutive failed attempts, wait 30 seconds. Signed-in users can select any available desktop, including running DroidSpaces containers and the configured standalone desktop. Click **刷新桌面列表** to refresh, then **连接桌面** to connect. Switch desktops in **画质与声音**.
4. Use the mouse, wheel, physical keyboard or touch gestures for clicks and drags. Some system shortcuts remain local. Click **全屏** for fullscreen and use the upper-right button to exit.
5. **断开** disconnects and restores the local window while keeping this page signed in. **退出登录并忘记密码** signs out and revokes this browser's saved login. Select **Stop sharing** in Android settings or the notification to close the listener and end current sessions.

On a private device, select **记住密码** when signing in. A browser cookie allows automatic login at the same address for up to 30 days. Select Remember password in both the app and browser to retain this ability across sharing restarts. With only the browser option enabled, it lasts until sharing stops. To revoke all remembered browsers, uncheck the app option or change the password and restart sharing.

Choose **All IPv4 interfaces (0.0.0.0)** to listen on each IPv4 address. The app checks for interface changes about every three seconds. Use an actual URL from the status display. Choose a specific address to limit sharing to one network.

IPv6 is off by default. Enable **Also bind an IPv6 address** to select a global or unique local IPv6 address independently, even on another interface. Keep brackets around the address, for example `http://[2001:db8::20]:8080/`. Each address uses the same port and password. Browsers remember logins separately. Both protocols allow connections across subnets. Restart sharing if a selected fixed address expires.

One browser can control the selected desktop at a time. Its local Android window pauses during the session. Stop external projection or extension of the same desktop before connecting.

### Quality and sound

By default, the Linux output matches the controller screen including its device pixel ratio. Dimensions are even, with 320–4096 pixels per side and a maximum total of 3840 × 2160 pixels. Larger screens scale down proportionally. Use **画质与声音** in the browser to change settings. A resolution change briefly reconnects the Linux output.

Video defaults to a 12 Mbps ceiling at up to 60 fps. WebRTC uses direct UDP, prefers H.264 and can encode GPU textures on supported hardware. Actual throughput depends on the compositor, encoder and network.

**仅使用 UDP 传输** (UDP only) is enabled by default. Turn it off to allow WebRTC to select UDP or TCP where available. Applying a change reconnects the desktop and saves the preference in this browser. The toolbar and performance overlay show the selected video transport when the browser reports it.

In the browser, open **画质与声音 → 传输模式** to change modes during a session. The browser remembers your choice when you apply it.

- **清晰低延迟** (default) prioritizes resolution and requests minimal playback buffering. The sender checks encoding and packet queue times once a second. Two consecutive high readings reduce the target frame rate. For moderate queuing alone, a bitrate cut gets one extra sample to take effect before the frame rate drops. The frame rate recovers gradually when the load drops. At 60 fps this adjustment stops at 30 fps.
- **流畅低延迟** prioritizes frame rate and allows WebRTC to reduce resolution under load.
- **清晰稳定** prioritizes resolution and lets the browser manage playback buffering. Try it on unstable networks. Browsers that previously disabled **低延迟优先** start in this mode.

The toolbar shows received dimensions, decoded frame rate and video bitrate. Open **画质与声音** for the current sender target and recent timings. **编码** and **解码** average encoding and decoding time per frame. **发送排队** averages send queue time per packet. **往返** shows network round-trip time and **缓冲** shows average browser jitter-buffer time per frame. Missing readings appear as “—”. Adding these numbers does not give end-to-end input latency.

**Hardware acceleration** is preferred automatically. At connection time the browser prioritizes formats with Android hardware encoders. When WebRTC decoding capability queries are available, it also favors smooth, power-efficient decoding at the selected dimensions, frame rate and bitrate. The browser and OS select the actual decoder. Reconnect to renegotiate after a major resolution change.

**视频编码格式** defaults to automatic selection. Choose H.264, H.265, VP8, VP9 or AV1 before connecting or open **画质与声音** and select **切换格式并重连**. Switching briefly interrupts video and sound, reusing the session, desktop and quality settings on the current page. Reloading restores automatic selection. Formats unsupported by either end are disabled. Manual mode negotiates only the chosen format. If it fails, choose another format or switch back to automatic. The encoder can still fall back to software within the same format.

The toolbar shows the actual video format, processing paths and recent average decoding time. Open **画质与声音** to see reported implementation names and dropped frames in the latest interval. **推测** indicates an estimate based on runtime power efficiency. If the browser hides decoder details, the page tries to query decoding capabilities for the current format and dimensions. A capability prediction cannot confirm the active decoder, so the toolbar can still show **解码方式未确认**.

After connecting, open **画质与声音 → 自动测试与编码对比 → 开始测试**. Each mutually supported format uses the same requested size, frame rate, bitrate cap and transmission mode. Allow four seconds of warm-up and ten seconds of measurement per format, plus connection time. Audio and remote input pause during testing. Keep the page visible. Stopping manually or hiding the page ends the test. The browser then attempts to restore the original connection. Select **使用** to apply a result.

The default scene draws repeating text and window motion directly onto the Android video capture surface, bypassing Linux rendering. Clear **使用统一动态测试画面** to stream the actual desktop. Loop the same video in Linux for comparable motion. Static content can lower the measured frame rate and bitrate.

Encode and decode times are averages per frame. Picture delay estimates remote capture to expected browser display, excluding mouse input transit. The table shows valid timestamp counts and uses “—” for missing measurements. It reports decoded frames per second, received video bitrate and frames dropped by the receiver during sampling. Packet loss is a separate metric.

Recommendations require at least two formats with the requested dimensions at both sample boundaries, at least ten valid picture timestamps and dropped frames at or below 2% of decoded frames. Among those within 10% of the highest frame rate, the browser highlights the lowest average picture delay. Check text and motion detail visually.

For small text, start at the controller's native resolution. If encoding consistently exceeds about 17 ms at 60 fps, try 45 or 30 fps. If the send queue stays high, improve the wireless connection or lower the bitrate cap slightly. For 1920 × 1080, try 60 fps and 12 Mbps as a starting point.

### Mouse and touch

In **画质与声音 → 鼠标与触控**, choose a mode and click **应用设置**. The browser saves the preference for this site.

- **本地即时指针** (default) shows a local crosshair immediately and supports direct touch.
- **虚拟触控板** moves a local pointer when you slide one finger. Tap to click. Hold one finger still for one second until the pointer lights up, slide to drag and lift to release. Tap with two fingers to right-click or slide them to scroll.
- **仅显示 Linux 光标** hides the local pointer. Use this when the compositor includes its own cursor in the video and you prefer to see just that cursor.

The local pointer moves without waiting for a video frame. The results of clicks and drags still travel through the Linux desktop and the video stream.

### Live performance

Click **性能监控** in the toolbar or enable **实时性能悬浮窗** under **画质与声音**. Drag the overlay to move it, including in fullscreen. The browser remembers the switch for this site. Receiver drops cover the last sample interval. Capture skips and refresh submissions accumulate until the capture surface is replaced. The capture-to-display estimate requires browser timestamps and excludes input travel.

Both low-latency modes skip frames older than two frame periods or 35 ms, whichever is longer, with periodic delivery under sustained overload. After updates stop, the sender resubmits the final texture after about 350 ms and one second to refine still details. WebRTC may suppress duplicate frames.

During live desktop sessions, two consecutive send queue readings of at least 25 ms lower the active bitrate limit by a quarter. Three quiet readings or readings below 12 ms allow gradual recovery up to the configured cap. The synthetic benchmark bypasses this extra bitrate adjustment.

### Browser clipboard

Open **剪贴板** in the toolbar. Text copied in Linux arrives in the connected page. Select **复制到本机** to copy it locally. To send text, paste into the lower box, select **发送到 Linux**, then paste in the Linux app. Each transfer supports up to 48 KiB of UTF-8 text. Disconnecting or changing desktops clears both boxes.

Enable **同步复制与粘贴快捷键** to paste local text with Ctrl+V or Ctrl+Shift+V while the remote desktop has focus. Where permitted, Linux copies also update the local clipboard. Use the manual controls when HTTP clipboard restrictions apply. The Linux backend must support Anland text clipboard events. This feature leaves the Android system clipboard alone.

### Sound

Linux desktop audio is on by default and requires Anland audio output in Linux. Stereo 48 kHz PCM adds about 1.54 Mbps plus transport overhead outside the video limit. Turn off sound to save bandwidth. The sharing pipeline does not capture the Android microphone, camera or clipboard.

While playing audio in Linux, check the browser toolbar. Click **点击恢复声音** or tap the desktop if browser playback is suspended. **Linux 无音频输入** means the host has no desktop audio samples. **收到静音** indicates that packets contain silence. Check the Linux application volume and its output device (Anland remote speaker). If **声音播放中** appears, check the browser tab mute setting and the controller's audio output.

**Remote access.** HTTP carries the page, password and session credentials in clear text. Use a dedicated password and an encrypted VPN to avoid exposing HTTP directly. WebRTC encrypts video, audio, input and clipboard text. Even if the page opens, media requires direct connectivity. Firewalls, carrier restrictions or NAT can prevent this. There is no bundled TURN relay.

<a id="resolution"></a>
## 🖥️ Display Resolution

<a id="resolution-values"></a>
### Presets, width, and height

This page sets the Linux desktop's logical output resolution; it does not change the Android panel's physical resolution.

Lower resolutions usually reduce rendering, memory, and bandwidth load. Higher resolutions show more detail and desktop space at a higher cost.

- **Presets:** Auto (`0×0`), 4K, 2K, 1080p, 720p, 480p, and **Screen × 1.0 / 0.8 / 0.75 / 0.5 / 0.25**. Choosing a preset fills in the width and height. **Preset…** itself does not change the values.

- **Screen ×:** calculates concrete pixel dimensions from the panel's long and short sides in landscape. It is not a scale factor that follows later screen changes.

- **Custom:** enter two positive integers. Use `0×0` to return to the Anland view's automatic native size.

The resolution is sent to Linux on the next connection.

<a id="auto-stretch"></a>
### Auto-stretch display

- **On:** fill the Anland window. The image may stretch if the aspect ratios differ.

- **Off:** preserve the image's aspect ratio and center it with black bars. Anland maps touch and mouse coordinates automatically.

Black bars normally do not appear with automatic native resolution.

<a id="hdr-output"></a>
### 10-bit HDR (experimental)

Off by default. When enabled, Anland uses 10-bit RGBA buffers and displays BT.2020/PQ output from an updated KDE, GNOME, Hyprland, Gamescope, or Denial Anland backend. The current Android display must support HDR10.

Update both the APK and the desktop backend. The daemon, Magisk module, and display protocol do not need an update. niri and Mango are not supported: their current renderers cannot correctly compose native HDR content, so they reject HDR buffers. Use SDR for those desktops.

To change the output mode:

1. Turn **10-bit HDR (experimental)** on or off under **Settings → Display Resolution**.
2. Close the current Anland desktop window, then reopen it. Droidspaces users should continue to use the container's **Launch Anland** action.

Use the adjacent **Brightness · 203 nit** button to adjust SDR desktop reference white inside HDR. Its range is **80–500 nit**, with a default of **203 nit**. Try **300** or **400 nit** if the whole desktop looks dim; the dialog offers these three presets and a reset button. Changes are saved and applied immediately to open HDR windows with updated backends, without reconnecting. The button is disabled when HDR is off, and SDR windows are unaffected. This changes neither black level nor Android system brightness; the output peak limit stays at 1000 nit. Raising reference white reduces the brightness difference between ordinary white and HDR highlights, while each desktop retains its native HDR content mapping.

The **HDR brightness gain · 1.00×** button below the HDR switch independently adjusts native HDR content from **0.50× to 2.00×**, in **0.05×** steps, with a default of **1.00×**. Presets offer 0.5×, 1.0×, 1.5× and 2.0×, plus a reset button. Changes are saved, applied live to HDR windows using updated backends, and restored after reconnecting. Gain applies to HDR inputs before composition, leaving ordinary SDR desktop content and SDR reference white unchanged. Menus and subtitles drawn by an app inside the same HDR surface also change. The target output peak remains 1000 nit; excess highlights are mapped or clipped by the backend. The button is disabled when HDR is off.

Reference white and HDR gain use existing ACTION messages, with no message-layout or version change and no daemon update. Update both the APK and the desktop backend; older backends ignore optional parameters they do not support. HDR gain is sent as integer percent through the `HDRG` ACTION (50–200, default 100), independently of the `HDRW` reference white.

The supported backends automatically follow the buffers supplied by the app when it reconnects. Existing windows retain their mode until they are closed. With the app setting off, output stays SDR even if `ANLAND_HDR=1` is present in the desktop environment. Denial recreates its Flutter engine when the color mode changes to select the correct floating-point scene format; the desktop session remains running.

`ANLAND_HDR` is optional and only provides an explicit HDR-disable policy for the supported backends. Values `0`, `false`, `no`, and `off` disable HDR, ignoring case and surrounding whitespace. All other values, including unset, empty, `1`, and `auto`, allow the backend to follow the app. If this policy disables HDR while the app requests it, the backend rejects the HDR buffers and logs the reason; the app does not display that backend rejection reason. Restart the desktop backend after changing this environment policy.

This mode defaults to a 203-nit SDR reference white, adjustable from 80 to 500 nit using the brightness button. The HDR target peak remains 1000 nit and black remains zero. Panel brightness capabilities and content metadata are not exchanged over the protocol. If HDR10 is unavailable, 10-bit buffer allocation fails, or the backend cannot import the buffers, the HDR connection fails without automatically falling back to SDR. To return to SDR, turn off the app setting and close and reopen the desktop window.

Each backend uses its native HDR content color management. Denial retains its native floating-point sRGB scene; saturated wide-gamut colors can still incur quantization error in the intermediate FP16 buffers. This is not lossless PQ passthrough.

A 10-bit buffer does not guarantee that the final display path preserves 10-bit precision. Vendor drivers, system composition, brightness, and power-saving settings can affect the result; validate it on the target device.

<a id="general"></a>
## ⚙️ General

<a id="orientation"></a>
### Screen Orientation

<a id="force-orientation"></a>
#### Force screen orientation

- **Default (system)** lets Android auto-rotation and system settings decide.

- **Force landscape** keeps Anland in landscape; rotating the device can still switch between the two landscape orientations.

- **Force portrait** keeps Anland in portrait; rotating the device can still switch between the two portrait orientations.

This controls the orientation of the Anland Android window; it does not change the resolution configured inside the Linux desktop. Exit and reopen Anland after changing it.

<a id="notification"></a>
### Settings Notification

<a id="show-notification"></a>
#### Show settings notification

When enabled, a persistent **Anland — Tap to open Settings** notification appears while the desktop window is in the foreground. Tap it to open Settings. Turning this off hides the notification.

Android 13 and later also require notification permission. The notification will not appear if its system channel has been disabled.

This notification is only a Settings shortcut. It does not keep the daemon or Linux desktop running in the background, and Anland removes it when you leave the app.
