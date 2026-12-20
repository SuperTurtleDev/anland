package com.anland.consumer;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.graphics.SurfaceTexture;
import android.hardware.display.DisplayManager;
import android.hardware.input.InputManager;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.SparseArray;
import android.view.Display;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.PointerIcon;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.util.DisplayMetrics;   // ADDED

import com.anland.consumer.hud.HudOverlayView;
import com.anland.consumer.hud.ProjectionAction;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public class MainActivity extends Activity
        implements SurfaceHolder.Callback, SystemIME.Host, ImmersiveMode.Host {
    private static final String TAG = "Anland";
    private static final String KEY_USE_HUD_OVERLAY = "use_hud_overlay";

    private SurfaceView surfaceView;
    private android.widget.Button shareNotice;
    private TextureView extendedDesktopView;
    private SurfaceTexture extendedDesktopTexture;
    private Surface extendedDesktopSurface;
    private boolean surfaceReady = false;
    // Snapshotted for this window: changing the setting must never switch only
    // the Android end while its paired KDE compositor is still running.
    private boolean hdrEnabled;
    private boolean displayFailed;
    static final String KEY_EXPERIMENTAL_HDR = "experimental_hdr";
    // System-clipboard bridge; also the target for the native clipboard callbacks.
    private Clipboard clipboard;
    private static final String PREFS_NAME = "anland_settings";
    private int customScreenWidth = 0;
    private int customScreenHeight = 0;
    private int viewWidth = 0;
    private int viewHeight = 0;
    private static final long RECONNECT_DEBOUNCE_MS = 350L;
    private static final long RECONNECT_COOLDOWN_MS = 1200L;
    private Runnable pendingReconnect;
    private long lastReconnectTimeMs;
    private int connectedW;
    private int connectedH;
    static final String KEY_BOUND_KEYCODE = "bound_keycode";
    static final String KEY_BOUND_SCANCODE = "bound_scancode";
    static final String KEY_BOUND_CHORD = "bound_chord";
    static final String KEY_BOUND_CHORD_LABEL = "bound_chord_label";
    private static final String KEY_SOCKET_PATH = "socket_path";
    private static final String KEY_USE_ROOT = "use_root";
    static final String KEY_TOPAPP = "topapp_scheduling";
    static final String KEY_TOPAPP_MODE = "topapp_mode";
    static final String KEY_TOPAPP_STOPS = "topapp_stops";
    private static final String KEY_MIC_ENABLED = "mic_enabled";
    private static final String KEY_CAMERA_ENABLED = "camera_enabled";
    // Latency presets in ms; 0 = engine default. Shared with SettingsActivity.
    static final String KEY_SPEAKER_LATENCY_MS = "speaker_latency_ms";
    static final String KEY_MIC_LATENCY_MS = "mic_latency_ms";
    // Audio keep-alive toggle. Shared with SettingsActivity.
    static final String KEY_AUDIO_KEEPALIVE = "audio_keepalive";
    private static final int REQ_RECORD_AUDIO = 1001;
    private static final int REQ_CAMERA = 1002;
    // Camera service fds/threads are created once and persist across reconnects;
    // this guards that one-time init (see applyCameraState).
    private boolean cameraInited = false;
    private static final String DEFAULT_SOCKET_PATH = "/data/local/tmp/display_daemon.sock";
    // Multi-instance launch parameters. A secondary window is started with these
    // Intent extras (see SecondaryActivity / SettingsActivity); the launcher icon
    // starts MainActivity with none, i.e. the default socket and window name "anland".
    static final String EXTRA_SOCKET_PATH = "socket_path";
    static final String EXTRA_WINDOW_NAME = "window_name";
    // This window's own native transport instance (its own consumer_state handle).
    private Native mNative;
    private ProjectionController projection;
    private ExtendedDisplayController extendedDisplays;
    private float brightnessBeforeProjectionLock;
    private boolean projectionFrameTouch;
    private boolean projectionFrameMultiFinger;
    private final KeyPresses projectionBackPresses = new KeyPresses();
    private volatile int outputGeneration;
    // Keep the listener strongly referenced for this window's entire lifetime.
    // Paused HDR windows must also receive changes made from Settings.
    private final SharedPreferences.OnSharedPreferenceChangeListener displayPreferenceListener =
            (prefs, key) -> {
                if (HdrBrightness.KEY_SDR_WHITE_NITS.equals(key)
                        || HdrContentGain.KEY_PERCENT.equals(key))
                    applyHdrBrightness(prefs);
                else if (ProjectionSettings.KEY_USE_HUD.equals(key)) {
                    if (projectionDimLocked() && !prefs.getBoolean(key, true))
                        projection.setDimLocked(false);
                    else
                        applyHudVisibility();
                }
            };

    private void applyHdrBrightness(SharedPreferences prefs) {
        if (!hdrEnabled)
            return;
        if (mNative != null)
            applyHdrBrightness(mNative, prefs);
        if (extendedDisplays != null)
            extendedDisplays.applyHdrBrightness(prefs);
    }

    void applyHdrBrightness(Native output) {
        applyHdrBrightness(output, getSharedPreferences(PREFS_NAME, MODE_PRIVATE));
    }

    static void applyHdrBrightness(Native output, SharedPreferences prefs) {
        output.setHdrSdrWhiteNits(HdrBrightness.clamp(prefs.getInt(
                HdrBrightness.KEY_SDR_WHITE_NITS, HdrBrightness.DEFAULT_NITS)));
        output.setHdrContentGainPercent(HdrContentGain.clamp(prefs.getInt(
                HdrContentGain.KEY_PERCENT, HdrContentGain.DEFAULT_PERCENT)));
    }
    private final TabletInput tabletInput = new TabletInput(frame -> {
        if (mNative != null) {
            mNative.sendTabletSample(frame.toolId, frame.toolType, frame.capabilities,
                    frame.deviceId, frame.x, frame.y, frame.pressure,
                    frame.tiltX, frame.tiltY, frame.distance,
                    frame.flags, frame.buttons, frame.timeMsec);
        }
    });
    private final InputManager.InputDeviceListener tabletDeviceListener =
            new InputManager.InputDeviceListener() {
                @Override public void onInputDeviceAdded(int deviceId) { }

                @Override public void onInputDeviceRemoved(int deviceId) {
                    tabletInput.cancelDevice(deviceId, SystemClock.uptimeMillis());
                }

                @Override public void onInputDeviceChanged(int deviceId) {
                    tabletInput.cancelDevice(deviceId, SystemClock.uptimeMillis());
                }
            };
    private InputManager tabletInputManager;
    private boolean tabletDeviceListenerRegistered;
    private static final int MAX_RAW_TABLET_DEVICES = 32;
    private final int[] rawTabletDeviceIds = new int[MAX_RAW_TABLET_DEVICES];
    private int nextRawTabletDeviceId = 1;
    private final TouchLedger forwardedTouches = new TouchLedger(new TouchLedger.Sender() {
        @Override public void touch(int action, int id, float x, float y) {
            if (mNative != null)
                mNative.sendTouch(action, x, y, id);
        }
        @Override public void frame() {
            if (mNative != null)
                mNative.sendTouchFrame();
        }
    });
    // Media audio focus for this window (volume keys + playback priority).
    private AudioManager mAudioManager;
    private AudioFocusRequest mAudioFocusRequest;
    // Socket path from the launch Intent; overrides the saved pref when non-null.
    private String mSocketOverride = null;
    // Title shown in recents / freeform (setTaskDescription); default "anland".
    private String mWindowName = "anland";
    // Live windows keyed by their resolved socket path, so a launch that targets a
    // socket already on screen can focus that window instead of opening a duplicate.
    // Only touched on the main thread (onCreate / onResume / onDestroy).
    private static final java.util.Map<String, MainActivity> sWindowsBySocket =
            new java.util.HashMap<>();
    // The socket path this window is currently registered under in sWindowsBySocket.
    private String mRegisteredSocket = null;
    // Set when onCreate found the target socket missing and bounced to Settings
    // (no pipeline was ever initialized). Makes onPause/onResume no-op-and-exit.
    private boolean mForceSettings = false;
    private static final String KEY_ACCESSIBILITY_ENABLED = "accessibility_key_intercept";
    // Linux input-event-codes.h: KEY_BACK (the browser-back key).
    // When on, the soft keyboard floats over the display instead of shrinking
    // it, so the surface keeps its full size. See relayout().
    private static final String KEY_KEYBOARD_FLOATING = "keyboard_floating";
    private boolean mKeyboardFloating = false;
    // Persistent "tap to open Settings" notification, toggleable in Settings > General.
    private static final String KEY_NOTIFICATION_ENABLED = "settings_notification";
    private static final String KEY_AUTO_STRETCH = "auto_stretch";
    private boolean autoStretch = true;
    private float surfaceOffsetX = 0f;
    private float surfaceOffsetY = 0f;
    private float surfaceScale = 1f;
    // System soft-keyboard bridge: hidden input, text forwarding and toggle.
    private SystemIME systemIme;
    private int mImeBottom = 0;   // last IME bottom inset
    private HudOverlayView mHudOverlay;
    private FrameLayout mRoot;    // content root, host of the HUD overlay
    // Pointer ids of the grabbed evdev stream that belong to the HUD or the
    // floating keyboard rather than to the desktop.
    private final java.util.HashSet<Integer> grabbedOverlayPointers = new java.util.HashSet<>();
    // Cached "immersive_hud_touch" preference: read once per session instead of
    // once per evdev frame.
    private boolean immersiveHudTouch = ImmersiveMode.DEFAULT_HUD_TOUCH;
    // Layout JSON the current bar was built from; used to detect edits on resume.

    public static MainActivity sInstance;

    // ADDED: VirtualKeyboardView instance
    private VirtualKeyboardView virtualKeyboardView;

    // ==================== 触摸板相关设置 ====================
    public static final String KEY_TOUCHPAD_MODE = "touchpad_mode";
    public static final String KEY_MOUSE_ACCEL = "mouse_speed"; // 名称仍为 speed，实际控制加速度强度
    // Two-finger scroll tuning, shared by the on-screen and captured touchpads.
    public static final String KEY_SCROLL_SPEED = "scroll_speed";
    public static final String KEY_SCROLL_REVERSE = "scroll_reverse";
    // Multiples of touchSlop; see Touchpad.setGestureThresholds.
    public static final String KEY_SCROLL_THRESHOLD = "touchpad_scroll_threshold";
    public static final String KEY_MOVE_THRESHOLD = "touchpad_move_threshold";
    // Magnifies declined gestures forwarded as touch; see Touchpad.setGestureScale.
    public static final String KEY_GESTURE_SCALE = "touchpad_gesture_scale";
    // Disable pinch (two-finger spread) and three-or-more-finger gestures: they
    // are swallowed instead of being forwarded to the desktop as touch.
    public static final String KEY_DISABLE_MULTI_FINGER_GESTURES =
            "disable_multi_finger_gestures";
    // Physical touchpad tap filtering. The scroll guard is measured from the
    // last scrolling event until the next deliberate tap.
    public static final String KEY_PAD_TAP = "pad_tap";
    public static final String KEY_PAD_SCROLL_GUARD_MS = "pad_scroll_guard_ms";
    public static final String KEY_PAD_DEBUG = "pad_debug";
    // Capture an external mouse/touchpad as a relative pointer so it cannot reach
    // the Android screen edges. This is deliberately opt-in: existing installations
    // keep the old absolute-pointer behaviour until the user enables it.
    public static final String KEY_POINTER_CAPTURE = "pointer_capture";

    // Routing gate: when on, non-mouse touches go to the on-screen touchpad.
    private boolean isTouchpadMode = true;
    // The two touch devices, same gesture logic, different input space (see
    // Touchpad): the on-screen one reads the screen, the captured one reads a
    // physical pad's own coordinate range.
    private Touchpad screenTouchpad;
    // Its movement output is intentionally dropped: a captured pad reports reliable
    // relative axes, which drive the cursor from handleCapturedTouchpadEvent below.
    private Touchpad capturedTouchpad;
    // Device the captured instance's input bounds were taken from, so the motion
    // ranges are only looked up when the pad actually changes.
    private int capturedPadDeviceId = -1;

    // Pointer-capture state. Android delivers captured mouse/touchpad events
    // directly to the view hierarchy, bypassing
    // Activity.onGenericMotionEvent/onTouchEvent.  Keep a virtual absolute cursor
    // for the compositor protocol, which requires both an absolute position and a
    // relative delta for every motion event.
    private boolean pointerCaptureEnabled = false;
    private boolean pointerCaptureSuppressed = false;
    // Forced by the producer via CONSUMER_VAR_CAPTURE_MOUSE while a Wayland client
    // holds an active pointer lock (a game grabbed the mouse for relative motion).
    // Interaction with the user setting (see pointerCaptureWanted()): if the setting
    // is ON, capture stays on the whole time and the var is ignored; if the setting
    // is OFF, capture follows the var (on while asserted, off when 0). A manual
    // Back-key release still suppresses either source. Regressed to false on consumer
    // fallback; the producer resends the current value on reconnect.
    private volatile boolean captureMouseForced = false;
    private static final int CONSUMER_VAR_CAPTURE_MOUSE = 1;
    // Tracks the Back key whose DOWN released pointer capture, so only its matching
    // UP is swallowed. Device/downTime matching prevents a stale missing UP from
    // consuming a later, unrelated Back press.
    private boolean pointerCaptureBackUpPending = false;
    private boolean pointerCaptureBackWildcard = false;
    private int pointerCaptureBackDeviceId = 0;
    private long pointerCaptureBackDownTime = 0L;
    private float pointerX = Float.NaN;
    private float pointerY = Float.NaN;
    private final RelativePointerMotion extendedMouse = new RelativePointerMotion(this::movePointerBy);

    // Raw hardware-touchpad coordinate state while pointer capture is active.
    // Gesture recognition itself belongs to Touchpad above.
    private float capturedTouchpadAccel = 1.0f;
    /** Raw mouse speed at which half of the configured acceleration is applied. */
    private static final float RELATIVE_ACCEL_REFERENCE_COUNTS_PER_S = 1000f;
    private boolean capturedTouchpadBaselineValid = false;
    private int capturedTouchpadBaselinePointers = 0;
    private float capturedTouchpadLastCentroidX = 0f;
    private float capturedTouchpadLastCentroidY = 0f;
    private final float[] capturedTouchpadResolvedDelta = new float[2];

    // Touchpad click-drag: while a mouse button is physically held, the pressing
    // finger rests and another moves. These hold each contact's last pad position
    // by pointer id so the moving finger can be isolated and driven as the cursor.
    private final SparseArray<Float> buttonDragLastX = new SparseArray<>();
    private final SparseArray<Float> buttonDragLastY = new SparseArray<>();

    // Single-button (clickpad) touchpads report every physical press as
    // BUTTON_PRIMARY and cannot tell left from right. On press we ask the
    // Touchpad for the pressing finger (the slowest contact, held still to click)
    // and pick left/right from its position, latching the choice here for the
    // whole press. Release always drops the latched button, so a finger drifting
    // across the midline before lift-off cannot strand a held button.
    private int lastTouchpadBtnPressed = 0;

    // Immersive mode: a root helper grabs the physical input devices so nothing
    // reaches Android at all, and their events are replayed onto the desktop
    // through the same paths as the on-screen ones. Off unless the user both
    // enables it in Settings and presses the key they bound to it.
    private ImmersiveInputController immersive;
    private boolean immersiveActive = false;
    private boolean mResumed = false;
    private boolean touchscreenGrabbed;
    // Cached display rotation. A grabbed touchscreen reports in the panel's own
    // fixed frame, so the rotation has to be undone before its coordinates mean
    // anything on screen; reading it per contact would be wasteful.
    private int displayRotation = Surface.ROTATION_0;

    static {
        // Loads the single shared .so backing MainActivity, Native and
        // CameraServices; the last two only declare their natives.
        System.loadLibrary("anland_consumer");
    }
    // Forwards the current display refresh rate to the daemon so KWin can repace
    // its RenderLoop. Re-fires on every onDisplayChanged (e.g. 60/90/120 switch).
    private final DisplayManager.DisplayListener displayListener =
        new DisplayManager.DisplayListener() {
            @Override public void onDisplayAdded(int displayId) { maybeExtendAutomatically(); }
            @Override public void onDisplayRemoved(int displayId) {
                ExtendedDisplayController.forgetDisconnectedDisplay(displayId);
            }
            @Override public void onDisplayChanged(int displayId) {
                Display d = getDisplay();
                if (d != null && d.getDisplayId() == displayId) {
                    pushRefreshRate();
                    updateDisplayRotation();
                    if (hdrEnabled && !supportsHdr10())
                        onDisplayError(1);
                } else
                    maybeExtendAutomatically();
            }
        };

    /** Keep the cached rotation current; see {@link #displayRotation}. */
    private void updateDisplayRotation() {
        Display d = getDisplay();
        if (d != null)
            displayRotation = d.getRotation();
    }

    // Called from native on_fallback (display lib dropped the connection). Always
    // enqueue the UI work: this can be called inline from push_input_event while a
    // JNI sender holds input_lock, and cancelAll sends back through that same lock.
    // The display transport already has a reconnect path; only close this window
    // after repeated root probes agree that the producer socket is really gone.
    public void onFallback(){
        Log.w(TAG, "display transport fallback");
        int generation = outputGeneration;
        lifecycleHandler.post(() -> {
            if (generation != outputGeneration || isDestroyed())
                return;
            if (extendedDisplays != null && mNative.activeTransportEpoch() == 0)
                extendedDisplays.transportChanged(0, false);
            // The producer connection is gone: every consumer var regresses to 0.
            // The producer resends the current value once it reconnects.
            cancelProjectionTabletInput();
            resetTabletIdentitySession();
            captureMouseForced = false;
            if (mRoot != null)
                mRoot.post(this::syncPointerCapture);
            probeDaemonAsync();
        });
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            lifecycleHandler.removeCallbacks(delayedFocusStop);
            scheduleAutomaticImmersiveEntry();
            // Become the accessibility-key target and the focused instance, so real
            // camera frames route to this window (others get blank frames).
            sInstance = this;
            if (mNative != null) mNative.setFocused(true);
            // Automatic immersive entry can happen from onResume() before the
            // window has received its first focus callback. Retry the policy lease
            // here when that session is still active.
            if (immersiveActive && mResumed && isOplusRefreshRateLockEnabled())
                OplusRefreshRateLease.acquire(this);
        } else if (immersive != null && mResumed) {
            // Focus can flicker during a SurfaceView/display transition. Give the
            // window a short chance to regain focus before releasing input; a real
            // pause still tears the session down in onPause().
            Log.i(TAG, "window focus lost; delaying immersive stop");
            lifecycleHandler.removeCallbacks(delayedFocusStop);
            lifecycleHandler.postDelayed(delayedFocusStop, FOCUS_STOP_DELAY_MS);
        }
        if (!hasFocus) {
            if (projection != null)
                projection.resetMouse();
            extendedMouse.reset();
            if (systemIme != null)
                systemIme.resetTransportInput();
            softKeyboardChord.clearHeld();
            cancelOverlayTouches();
            // Same pen-overlay cleanup as onPause/onFallback: a pen hovering when
            // focus goes away must not leave the crosshair over a hidden cursor.
            cancelProjectionTabletInput();
            releaseAllMouseButtons();
        }
        if (hasFocus && clipboard != null) {
            clipboard.pushClipboard();
            maybeExtendAutomatically();
        }
        if (mRoot != null) {
            if (hasFocus)
                mRoot.post(this::syncPointerCapture);
            else {
                clearPointerCaptureBackTracking();
                releasePointerCapture(false);
            }
        }
    }

    private void pushRefreshRate() {
        Display d = projection == null ? getDisplay() : projection.outputDisplay();
        if (d != null)
            mNative.setRefreshRate(projecting() ? projection.outputRefreshRate() : d.getRefreshRate());
    }

    private boolean supportsHdr10() {
        return supportsHdr10(projection == null ? getDisplay() : projection.outputDisplay());
    }

    @SuppressWarnings("deprecation")
    static boolean supportsHdr10(Display display) {
        if (display == null || !display.isValid())
            return false;
        int[] types;
        if (Build.VERSION.SDK_INT >= 34) {
            types = display.getMode().getSupportedHdrTypes();
        } else {
            Display.HdrCapabilities caps = display.getHdrCapabilities();
            types = caps == null ? new int[0] : caps.getSupportedHdrTypes();
        }
        return hasHdr10(types);
    }

    private static boolean hasHdr10(int[] types) {
        for (int type : types) {
            if (type == Display.HdrCapabilities.HDR_TYPE_HDR10)
                return true;
        }
        return false;
    }

    // Called by the native render thread. A failed HDR request is terminal for
    // this window; falling back independently would mislabel KDE's PQ pixels.
    public void onDisplayError(int error) {
        int generation = outputGeneration;
        lifecycleHandler.post(() -> {
            if (generation != outputGeneration || displayFailed || isFinishing() || isDestroyed())
                return;
            if (projecting()) {
                if (error == 3) {
                    projection.failRotation();
                    return;
                }
                projection.fail(error == 1 ? R.string.projection_hdr_unsupported : R.string.projection_failed);
                return;
            }
            if (extendedDesktopSurface != null && extendedDisplays != null) {
                extendedDisplays.fail(error == 1 ? R.string.projection_hdr_unsupported
                        : R.string.projection_extend_failed);
                return;
            }
            displayFailed = true;
            Log.e(TAG, "HDR display connection rejected: " + error);
            stopNativePipeline();
            new android.app.AlertDialog.Builder(this)
                    .setTitle(R.string.hdr_error_title)
                    .setMessage(error == 1 ? R.string.hdr_error_unsupported
                                          : R.string.hdr_error_surface)
                    .setCancelable(false)
                    .setPositiveButton(android.R.string.ok, (dialog, which) -> finish())
                    .show();
        });
    }

    // Push the current connection settings (socket path / root mode) to native
    // before (re)connecting. The root helper is the executable bundled in the
    // app's native lib dir; the bridge is a unix socket in our cache dir that
    // the helper, launched via su, uses to hand back the daemon fd.
    private void applyConnectionConfig(Display output) {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        String sock = resolveSocketPath();
        boolean useRoot = prefs.getBoolean(KEY_USE_ROOT, true);
        String helperPath = getApplicationInfo().nativeLibraryDir + "/libfdhelper.so";
        String bridgePath = getCacheDir().getAbsolutePath() + "/anland_fdbridge.sock";
        boolean topApp = prefs.getBoolean(KEY_TOPAPP, false);
        int topAppMode = prefs.getInt(KEY_TOPAPP_MODE, 1);
        if (topAppMode != 1 && topAppMode != 2)
            topAppMode = 1;
        String topAppStops = prefs.getString(KEY_TOPAPP_STOPS, "").trim();
        String topAppPath = getApplicationInfo().nativeLibraryDir + "/libsettopapp.so";
        mNative.configure(sock, useRoot, helperPath, bridgePath, topApp, topAppPath,
                topAppMode, topAppStops, hdrEnabled, supportsHdr10(output));
        applyHdrBrightness(prefs);
        customScreenWidth = prefs.getInt("custom_width", 0);
        customScreenHeight = prefs.getInt("custom_height", 0);
        mNative.setCustomResolution(projecting() ? 0 : customScreenWidth,
                projecting() ? 0 : customScreenHeight);
    }

    // The daemon socket this window targets: the launch-Intent override if any,
    // else the saved pref, else the built-in default. Never null/blank. This is
    // both the native connection target and this window's dedup key.
    String resolveSocketPath() {
        String sock = mSocketOverride;
        if (sock == null || sock.trim().isEmpty())
            return configuredSocket(this);
        return sock.trim();
    }

    static String configuredSocket(Context context) {
        String socket = context.getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getString(KEY_SOCKET_PATH, DEFAULT_SOCKET_PATH);
        return socket == null || socket.trim().isEmpty() ? DEFAULT_SOCKET_PATH : socket.trim();
    }

    // Start (or restart) this window's native pipeline, but only if the daemon
    // socket is still a live socket. The daemon can go down after launch, so
    // re-check on every (re)connect; if it is gone, report it and exit the window.
    private boolean projecting() {
        return projection != null && projection.isProjecting();
    }

    private boolean projectionRequested() {
        return projection != null && projection.isRequested();
    }

    static MainActivity windowForSocket(String socket) {
        MainActivity window = sWindowsBySocket.get(socket);
        return window != null && !window.isFinishing() ? window : null;
    }

    static void addOpenProjectionSources(java.util.Map<String, String> sources) {
        sWindowsBySocket.forEach((socket, window) -> {
            if (window.projection != null && window.projection.isAvailable())
                sources.putIfAbsent(socket, window.mWindowName);
        });
    }

    void startProjection(Context visibleContext, int displayId) {
        if (projection != null)
            projection.start(visibleContext, displayId, preferredProjectionRefreshRate());
    }

    void startExtension(Context visibleContext, int displayId) {
        if (extendedDisplays != null && !displayFailed && !isFinishing())
            extendedDisplays.start(visibleContext, displayId, preferredProjectionRefreshRate());
    }

    private void maybeExtendAutomatically() {
        Display local = getDisplay();
        if (!mResumed || isFinishing() || displayFailed || local == null
                || local.getDisplayId() != Display.DEFAULT_DISPLAY
                || extendedDisplays == null || !extendedDisplays.canExtend())
            return;
        int id = ExtendedDisplayController.claimAutomaticDisplay(this, local,
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE));
        if (id != Display.INVALID_DISPLAY)
            startExtension(this, id);
    }

    private int preferredProjectionRefreshRate() {
        return getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getInt(ProjectionRefreshRate.KEY, 0);
    }

    static void openDesktop(Activity from, MainActivity desktop) {
        if (from == desktop)
            return;
        if (from.getTaskId() == desktop.getTaskId()) {
            from.finish();
        } else {
            ActivityManager manager = from.getSystemService(ActivityManager.class);
            if (manager != null)
                manager.moveTaskToFront(desktop.getTaskId(), 0);
        }
    }

    private boolean openExtendedDesktopFromLauncher(Intent intent) {
        ExtendedDisplayController active = ExtendedDisplayController.current();
        if (getClass() != MainActivity.class || intent == null || active == null || active.owner() == this
                || !Intent.ACTION_MAIN.equals(intent.getAction()) || !intent.hasCategory(Intent.CATEGORY_LAUNCHER)
                || intent.hasExtra(EXTRA_SOCKET_PATH))
            return false;
        openDesktop(this, active.owner());
        return true;
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        openExtendedDesktopFromLauncher(intent);
    }

    private Surface localSurface() {
        return extendedDesktopSurface != null ? extendedDesktopSurface : surfaceView.getHolder().getSurface();
    }

    void setExtendedDesktop(boolean enabled) {
        if (enabled) {
            // Keep the BufferQueue alive independently of the Activity's window Surface.
            extendedDesktopView = new TextureView(this);
            extendedDesktopView.setPointerIcon(PointerIcon.getSystemIcon(this, PointerIcon.TYPE_NULL));
            extendedDesktopTexture = new SurfaceTexture(false);
            extendedDesktopView.setSurfaceTexture(extendedDesktopTexture);
            extendedDesktopView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
                @Override public void onSurfaceTextureAvailable(SurfaceTexture texture, int w, int h) {}
                @Override public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int w, int h) {}
                @Override public void onSurfaceTextureUpdated(SurfaceTexture texture) {}
                @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
                    return false;
                }
            });
            extendedDesktopSurface = new Surface(extendedDesktopTexture);
            stopNativePipeline();
            mRoot.addView(extendedDesktopView, 1,
                    new FrameLayout.LayoutParams((FrameLayout.LayoutParams) surfaceView.getLayoutParams()));
            // Starting from Settings also works before the local window has drawn.
            android.graphics.Rect bounds = getWindowManager().getCurrentWindowMetrics().getBounds();
            int width = viewWidth > 0 ? viewWidth : bounds.width();
            int height = viewHeight > 0 ? viewHeight : bounds.height();
            reconnectOutput(extendedDesktopSurface, getDisplay(), width, height, -1);
            requestMediaAudioFocus();
        } else {
            if (extendedDesktopView == null)
                return;
            stopNativePipeline();
            mRoot.removeView(extendedDesktopView);
            extendedDesktopView = null;
            if (extendedDesktopSurface != null)
                extendedDesktopSurface.release();
            extendedDesktopSurface = null;
            if (extendedDesktopTexture != null)
                extendedDesktopTexture.release();
            extendedDesktopTexture = null;
            if (!mResumed)
                abandonMediaAudioFocus();
        }
        if (!enabled && mResumed && surfaceReady && !isFinishing())
            scheduleReconnect();
    }

    boolean canProjectTo(Display display) {
        return !displayFailed && !isFinishing() && display != null && display.isValid()
                && (!hdrEnabled || supportsHdr10(display));
    }

    boolean canUseProjectionMode(Display.Mode mode) {
        return !hdrEnabled || Build.VERSION.SDK_INT < 34 || hasHdr10(mode.getSupportedHdrTypes());
    }

    boolean allowsProjectionRoot() {
        return getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getBoolean(KEY_USE_ROOT, true);
    }

    String projectionSourceName() { return mWindowName; }
    boolean isProjectionHdrEnabled() { return hdrEnabled; }

    void useProjectionSurface(Surface surface, Display display, int width, int height, int bufferTurns) {
        cancelPendingReconnect();
        mHudOverlay.reset();
        if (immersive != null)
            immersive.stop();
        reconnectOutput(surface, display, width, height, bufferTurns);
        probeDaemonAsync();
        requestMediaAudioFocus();
    }

    void releaseProjectionSurface() {
        mHudOverlay.reset();
        releaseAllForwardedKeys();
        releaseScreenTouches();
        releasePointerCapture(false);
        stopNativePipeline();
        if (!mResumed)
            abandonMediaAudioFocus();
    }

    private boolean projectionDimLocked() {
        return projection != null && projection.isDimLocked();
    }

    void cancelProjectionTabletInput() {
        tabletInput.cancelAll(SystemClock.uptimeMillis());
        if (projection != null) projection.updatePen(0, 0, false, false);
    }

    void setProjectionDimmed(boolean dimmed) {
        WindowManager.LayoutParams attrs = getWindow().getAttributes();
        if (dimmed) {
            cancelProjectionTabletInput();
            releaseScreenTouches();
            mHudOverlay.reset();
            if (virtualKeyboardView != null && virtualKeyboardView.getVisibility() == View.VISIBLE)
                virtualKeyboardView.setVisibility(View.GONE);
            if (systemIme != null) systemIme.hideSystemKeyboard();
            brightnessBeforeProjectionLock = attrs.screenBrightness;
        }
        attrs.screenBrightness = dimmed ? 0.01f : brightnessBeforeProjectionLock;
        getWindow().setAttributes(attrs);
    }

    private void runProjectionAction(ProjectionAction action) {
        if (projection == null || isFinishing() || isDestroyed()) return;
        if (action == ProjectionAction.SETTINGS) {
            startActivity(projection.projectionSettingsIntent());
            return;
        }
        if (action == ProjectionAction.DIM_LOCK && projection.isDimLocked()) {
            projection.setDimLocked(false);
            return;
        }
        if (!projecting()) return;
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        switch (action) {
            case ROTATE: projection.rotateOutput(); break;
            case DIM_LOCK: projection.setDimLocked(true); break;
            case HDR_PANEL: projection.showHdrDialog(prefs); break;
            case CENTER_CURSOR: projection.centerPointer(); break;
            case STOP: projection.stop(); break;
            default: break;
        }
    }

    void restoreLocalSurface() {
        if (mResumed && !isFinishing() && surfaceReady
                && (connectedW != viewWidth || connectedH != viewHeight)) {
            Surface surface = localSurface();
            if (surface.isValid() && canProjectTo(getDisplay())) {
                cancelPendingReconnect();
                reconnectOutput(surface, getDisplay(), viewWidth, viewHeight, -1);
                probeDaemonAsync();
            } else if (hdrEnabled && !supportsHdr10()) {
                onDisplayError(1);
            }
        }
        scheduleAutomaticImmersiveEntry();
    }

    private void cancelPendingReconnect() {
        if (pendingReconnect != null) {
            lifecycleHandler.removeCallbacks(pendingReconnect);
            pendingReconnect = null;
        }
    }

    private void stopNativePipeline() {
        tabletInput.cancelAll(SystemClock.uptimeMillis());
        cancelOverlayTouches();
        cancelPendingReconnect();
        if (systemIme != null)
            systemIme.resetTransportInput();
        if (extendedDisplays != null)
            extendedDisplays.transportChanged(0, false);
        if (mNative != null)
            mNative.stop();
        outputGeneration++;
        captureMouseForced = false;
        resetTabletIdentitySession();
        connectedW = 0;
        connectedH = 0;
    }

    private void scheduleReconnect() {
        if (displayFailed || projectionRequested())
            return;
        final Surface surface = localSurface();
        if (surface == null || !surface.isValid())
            return;
        cancelPendingReconnect();
        pendingReconnect = () -> {
            pendingReconnect = null;
            reconnectNow(surface);
        };
        if (connectedW == 0 && connectedH == 0)
            lifecycleHandler.post(pendingReconnect);
        else
            lifecycleHandler.postDelayed(pendingReconnect, RECONNECT_DEBOUNCE_MS);
    }

    private void reconnectNow(android.view.Surface surface) {
        if (displayFailed || projectionRequested() || !surfaceReady
                || mNative == null || surface == null || !surface.isValid())
            return;
        long now = android.os.SystemClock.uptimeMillis();
        if (viewWidth == connectedW && viewHeight == connectedH
                && (extendedDesktopSurface != null || now - lastReconnectTimeMs < RECONNECT_COOLDOWN_MS))
            return;
        if (hdrEnabled && !supportsHdr10()) {
            onDisplayError(1);
            return;
        }
        if (!isSocketFile(resolveSocketPath())) {
            android.widget.Toast.makeText(this, "Deamon Down",
                    android.widget.Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        reconnectOutput(surface, getDisplay(), viewWidth, viewHeight, -1);
    }

    private void reconnectOutput(Surface surface, Display display, int width, int height, int bufferTurns) {
        if (ShareService.reserved(resolveSocketPath())) {
            sharingChanged();
            return;
        }
        updateDisplayRotation();
        ensurePointerPosition();
        if (mResumed)
            applyCameraState();
        cancelProjectionTabletInput();
        releaseAllForwardedKeys();
        releaseScreenTouches();
        releaseAllMouseButtons();
        if (systemIme != null)
            systemIme.resetTransportInput();
        if (extendedDisplays != null)
            extendedDisplays.transportChanged(0, false);
        mNative.stop();
        outputGeneration++;
        captureMouseForced = false;
        syncPointerCapture();
        resetTabletIdentitySession();
        applyConnectionConfig(display);
        mNative.setScreenSize(width, height);
        if (display != null)
            mNative.setRefreshRate(projecting() ? projection.outputRefreshRate() : display.getRefreshRate());
        mNative.start(surface, clipboard, this, bufferTurns, surface == extendedDesktopSurface);
        connectedW = width;
        connectedH = height;
        lastReconnectTimeMs = SystemClock.uptimeMillis();
        if (mResumed)
            applyMicState();
        applyAudioLatency();
        applyAudioKeepalive();
    }

    void sharingChanged() {
        if (mRoot == null || isFinishing()) return;
        if (ShareService.reserved(resolveSocketPath())) {
            if (shareNotice != null) return;
            releaseAllForwardedKeys();
            releaseAllMouseButtons();
            releaseScreenTouches();
            releasePointerCapture(false);
            if (immersive != null) immersive.stop();
            stopNativePipeline();
            shareNotice = new android.widget.Button(this);
            shareNotice.setText(R.string.share_local);
            shareNotice.setOnClickListener(v -> startActivity(new Intent(this, SettingsActivity.class)
                    .putExtra(ShareService.SETTINGS, true)));
            mRoot.addView(shareNotice, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        } else if (shareNotice != null) {
            mRoot.removeView(shareNotice);
            shareNotice = null;
            if (mResumed && surfaceReady) {
                scheduleReconnect();
                armAutomaticImmersiveEntry();
            }
        }
    }

    private void syncScreenSizeToSurface() {
        if (!surfaceReady || mNative == null || surfaceView == null)
            return;
        int width = surfaceView.getWidth();
        int height = surfaceView.getHeight();
        if (width <= 0 || height <= 0 || (width == viewWidth && height == viewHeight))
            return;
        viewWidth = width;
        viewHeight = height;
        if (!projectionRequested())
            mNative.setScreenSize(width, height);
        updateDisplayRotation();
        updateTouchpadBounds(null);
        scheduleReconnect();
    }

    // True only when `path` exists and is a unix-domain socket. In root mode the
    // daemon socket usually lives in a root-only location (e.g. /data/local/tmp),
    // which this untrusted_app process cannot stat() directly -- a direct stat
    // would EACCES and wrongly report "no socket". So when root mode is on we run
    // the bundled helper as root (`su -c "<helper> <path> test"`) and read its
    // exit code instead; otherwise we stat() locally.
    private boolean isSocketFile(String path) {
        boolean useRoot = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getBoolean(KEY_USE_ROOT, true);
        return isSocketFile(this, path, useRoot);
    }

    static boolean isSocketFile(Context context, String path, boolean useRoot) {
        return useRoot ? Boolean.TRUE.equals(probeSocketRoot(context, path)) : isSocketFileLocal(path);
    }

    // stat(2) both resolves existence and reports the file type, so a stale
    // regular file / dir (or an unreadable / missing path -> ErrnoException)
    // counts as "no socket".
    private static boolean isSocketFileLocal(String path) {
        try {
            android.system.StructStat st = android.system.Os.stat(path);
            return android.system.OsConstants.S_ISSOCK(st.st_mode);
        } catch (android.system.ErrnoException e) {
            return false;
        }
    }

    /** How long a rooted socket probe may take before it is abandoned. */
    private static final long SU_PROBE_TIMEOUT_MS = 3000L;

    // Probe the socket from root context via the bundled helper's "test" mode.
    // Exit 0 means the path exists and is a unix socket; a clean non-zero exit
    // means it is gone.
    //
    // A probe that cannot answer -- su slow, refused, or waiting on a permission
    // prompt -- is *not* the same as a socket that is gone, which is why this
    // answers in three states rather than two. Treating "could not tell" as
    // "gone" closes a window that was working perfectly.
    private static Boolean probeSocketRoot(Context context, String path) {
        String helperPath = context.getApplicationInfo().nativeLibraryDir + "/libfdhelper.so";
        Process p = null;
        try {
            // `path` is not ours: it comes from the saved preference, which is
            // editable, or from the launch Intent, which any app can send to
            // this exported activity. Quoted, or a path containing a shell
            // metacharacter is a command run as root.
            p = new ProcessBuilder("su", "-c",
                    SuCommand.shellQuote(helperPath) + " " + SuCommand.shellQuote(path)
                            + " test")
                    .redirectErrorStream(true)
                    .start();
            // Bounded on purpose. Unbounded, a wedged su pins whichever thread
            // called this for as long as it likes.
            if (!p.waitFor(SU_PROBE_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS))
                return null;
            return p.exitValue() == 0;
        } catch (Exception e) {
            Log.w(TAG, "root socket probe failed: " + e);
            return null;
        } finally {
            if (p != null) p.destroy();
        }
    }

    /** Guards against probes piling up while focus flips back and forth. */
    private volatile boolean socketProbeInFlight;
    private final Handler lifecycleHandler = new Handler(Looper.getMainLooper());
    private static final long FOCUS_STOP_DELAY_MS = 750L;
    private static final long SURFACE_STOP_DELAY_MS = 750L;
    private static final long SOCKET_PROBE_RETRY_MS = 400L;
    private static final int SOCKET_PROBE_FAILURES_TO_CLOSE = 3;
    private int socketProbeFailures;
    private final AutomaticImmersiveEntry automaticImmersive = new AutomaticImmersiveEntry();
    private final Runnable automaticImmersiveEntry = this::tryAutomaticImmersiveEntry;

    private void armAutomaticImmersiveEntry() {
        automaticImmersive.arm(android.os.SystemClock.uptimeMillis());
        scheduleAutomaticImmersiveEntry();
    }

    private void scheduleAutomaticImmersiveEntry() {
        lifecycleHandler.removeCallbacks(automaticImmersiveEntry);
        if (!projecting() && automaticImmersive.canAttempt(mResumed, surfaceReady, hasWindowFocus()))
            lifecycleHandler.post(automaticImmersiveEntry);
    }

    private void tryAutomaticImmersiveEntry() {
        if (shareNotice != null || projecting() || !automaticImmersive.canAttempt(mResumed, surfaceReady, hasWindowFocus())
                || immersive == null)
            return;
        boolean completed = immersive.enterAutomatically();
        if (automaticImmersive.retry(completed, android.os.SystemClock.uptimeMillis()))
            lifecycleHandler.postDelayed(automaticImmersiveEntry, 500L);
        else if (!completed)
            Log.w(TAG, "automatic immersive entry: input did not become ready");
    }

    private final Runnable delayedFocusStop = () -> {
        if (!hasWindowFocus() && mResumed && immersive != null) {
            Log.i(TAG, "focus remained lost; stopping immersive input");
            if (immersive.isActive())
                armAutomaticImmersiveEntry();
            immersive.stop();
            releaseAllForwardedKeys();
            releaseScreenTouches();
            OplusRefreshRateLease.release(this);
        }
    };
    private final Runnable delayedSurfaceStop = () -> {
        if (!surfaceReady && mResumed && immersive != null) {
            Log.i(TAG, "surface remained unavailable; stopping immersive input");
            if (immersive.isActive())
                armAutomaticImmersiveEntry();
            immersive.stop();
            releaseAllForwardedKeys();
            releaseScreenTouches();
            OplusRefreshRateLease.release(this);
        }
    };

    /**
     * Checks the daemon socket without blocking the UI thread. A single failed
     * root probe is not proof that the daemon is gone: su/SELinux and socket
     * namespace visibility can fail transiently during a display reconnect.
     */
    private void probeDaemonAsync() {
        if (socketProbeInFlight)
            return;
        socketProbeInFlight = true;
        final int generation = outputGeneration;
        final String path = resolveSocketPath();
        final boolean useRoot = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getBoolean(KEY_USE_ROOT, true);
        Thread worker = new Thread(() -> {
            final Boolean present = useRoot ? probeSocketRoot(this, path)
                    : Boolean.valueOf(isSocketFileLocal(path));
            runOnUiThread(() -> {
                socketProbeInFlight = false;
                if (generation != outputGeneration || isFinishing() || isDestroyed())
                    return;
                if (present == null) {
                    Log.w(TAG, "daemon socket probe inconclusive");
                    lifecycleHandler.postDelayed(MainActivity.this::probeDaemonAsync,
                            SOCKET_PROBE_RETRY_MS);
                    return;
                }
                if (present) {
                    socketProbeFailures = 0;
                    return;
                }
                socketProbeFailures++;
                Log.w(TAG, "daemon socket probe says missing (" + socketProbeFailures
                        + "/" + SOCKET_PROBE_FAILURES_TO_CLOSE + ")");
                if (socketProbeFailures < SOCKET_PROBE_FAILURES_TO_CLOSE) {
                    lifecycleHandler.postDelayed(MainActivity.this::probeDaemonAsync,
                            SOCKET_PROBE_RETRY_MS);
                    return;
                }
                android.widget.Toast.makeText(this, "Deamon Down",
                        android.widget.Toast.LENGTH_SHORT).show();
                finish();
            });
        }, "anland-socket-probe");
        worker.setDaemon(true);
        worker.start();
    }

    // (Re)register this window under its current socket in sWindowsBySocket. A
    // window with no Intent override resolves its socket from the saved pref, which
    // the user can change in Settings, so re-key whenever it may have moved.
    private void registerWindow() {
        String sock = resolveSocketPath();
        if (sock.equals(mRegisteredSocket)) return;
        if (mRegisteredSocket != null)
            sWindowsBySocket.remove(mRegisteredSocket, this);
        sWindowsBySocket.put(sock, this);
        mRegisteredSocket = sock;
        sharingChanged();
        ProjectionController.changed();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        if (openExtendedDesktopFromLauncher(getIntent())) {
            finish();
            return;
        }

        hdrEnabled = savedInstanceState != null
                ? savedInstanceState.getBoolean(KEY_EXPERIMENTAL_HDR, false)
                : getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                        .getBoolean(KEY_EXPERIMENTAL_HDR, false);

        setupMediaAudio();
        applyOrientation();

        // Apply the launch parameters: socket path (overrides the saved pref) and
        // window name (task title). Read them before anything else so the dedup
        // check below sees this window's target socket.
        Intent launch = getIntent();
        if (launch != null) {
            String sock = launch.getStringExtra(EXTRA_SOCKET_PATH);
            if (sock != null && !sock.trim().isEmpty())
                mSocketOverride = sock.trim();
            String name = launch.getStringExtra(EXTRA_WINDOW_NAME);
            if (name != null && !name.trim().isEmpty())
                mWindowName = name.trim();
        }

        // Skip opening a duplicate: if another live window already targets this
        // socket, bring it to the front and drop this (freshly spawned) task.
        MainActivity existing = windowForSocket(resolveSocketPath());
        if (existing != null && existing != this) {
            if (this instanceof SecondaryActivity.Projection)
                ((SecondaryActivity.Projection) this).startIfPending(existing);
            else {
                ActivityManager am = getSystemService(ActivityManager.class);
                if (am != null) am.moveTaskToFront(existing.getTaskId(), 0);
            }
            finishAndRemoveTask();
            return;
        }

        // The target must exist AND be a unix-domain socket before we bring up any
        // pipeline. If it is not: a parameter launch has nowhere to fall back to
        // (toast and quit); a plain launcher start bounces to Settings so the user
        // can fix the path.
        if (!isSocketFile(resolveSocketPath())) {
            if (mSocketOverride != null) {
                android.widget.Toast.makeText(this, "Socket Not Found",
                        android.widget.Toast.LENGTH_SHORT).show();
                finishAndRemoveTask();
                return;
            }
            mForceSettings = true;
            startActivity(new Intent(this, SettingsActivity.class));
            return;
        }

        sInstance = this;

        // Each window owns its own native pipeline.
        mNative = new Native();
        SharedPreferences hdrPrefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        hdrPrefs.registerOnSharedPreferenceChangeListener(displayPreferenceListener);
        applyHdrBrightness(hdrPrefs);
        setTaskDescription(new ActivityManager.TaskDescription(mWindowName));

        clipboard = new Clipboard(this, mNative);

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        // Take over inset handling: the IME insets are dispatched to our
        // OnApplyWindowInsetsListener (so we can resize the surface) instead of
        // the system auto-panning the fullscreen window.
        getWindow().setDecorFitsSystemWindows(false);

        surfaceView = new SurfaceView(this);
        // Give the content view an explicit focus target. Pointer-captured events
        // are routed along the focused-view path; the root override below then
        // intercepts them before the focused child handles them.
        surfaceView.setFocusable(true);
        surfaceView.setFocusableInTouchMode(true);
        systemIme = new SystemIME(this, this, mNative);

        // Pointer-captured mouse/touchpad events are dispatched by ViewRootImpl to the
        // focused view hierarchy, not to Activity.onGenericMotionEvent(). Intercept
        // them at the root before they are routed to the hidden IME or any overlay;
        // this keeps capture working even while the soft keyboard owns focus.
        FrameLayout root = new FrameLayout(this) {
            @Override
            public boolean dispatchTouchEvent(MotionEvent event) {
                if (projectionDimLocked() && isMouseEvent(event))
                    return MainActivity.this.onTouchEvent(event);
                if (!containsTabletPointer(event))
                    return super.dispatchTouchEvent(event);

                // HUD children otherwise receive stylus DOWN first and can
                // turn it into a mouse click. Route the pen at the window edge,
                // then let only the remaining finger pointers reach the views.
                handleTabletMotionEvent(event);
                MotionEvent fingers = filterTabletPointers(event, false);
                if (fingers == null)
                    return true;
                try {
                    // Activity.dispatchTouchEvent normally falls back to
                    // Activity.onTouchEvent with the original event when the
                    // window returns false. The original still contains the pen,
                    // which would submit the same native sample a second time.
                    // Reproduce that fallback with the finger-only event here.
                    if (!super.dispatchTouchEvent(fingers))
                        MainActivity.this.onTouchEvent(fingers);
                    return true;
                } finally {
                    fingers.recycle();
                }
            }

            @Override
            public boolean dispatchGenericMotionEvent(MotionEvent event) {
                if (projectionDimLocked()) {
                    if (containsTabletPointer(event)) return true;
                    if (isMouseEvent(event)) return MainActivity.this.onGenericMotionEvent(event);
                }
                if (!containsTabletPointer(event))
                    return super.dispatchGenericMotionEvent(event);

                // Hover and button samples can be consumed by a HUD child just
                // like touch DOWN; deliver the pen first at the window edge.
                handleTabletMotionEvent(event);
                MotionEvent fingers = filterTabletPointers(event, false);
                if (fingers == null)
                    return true;
                try {
                    // Keep Activity's fallback on the filtered event too, so
                    // generic pen motion cannot be delivered twice.
                    if (!super.dispatchGenericMotionEvent(fingers))
                        MainActivity.this.onGenericMotionEvent(fingers);
                    return true;
                } finally {
                    fingers.recycle();
                }
            }

            @Override
            public boolean dispatchCapturedPointerEvent(MotionEvent event) {
                if (handleCapturedPointerEvent(event))
                    return true;
                return super.dispatchCapturedPointerEvent(event);
            }

            @Override
            public void dispatchPointerCaptureChanged(boolean hasCapture) {
                super.dispatchPointerCaptureChanged(hasCapture);
                extendedMouse.reset();
                if (projection != null)
                    projection.resetMouse();
                cancelProjectionTabletInput();
                if (!hasCapture) {
                    releaseAllMouseButtons();
                    resetCapturedTouchpadGesture();
                }
            }
        };
        root.addView(surfaceView, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT));
        projection = new ProjectionController(this, mNative);
        extendedDisplays = new ExtendedDisplayController(this, mNative);
        root.addView(projection.backdrop(), new FrameLayout.LayoutParams(-1, -1));
        // 1x1 so the IME target never overlaps the surface and steals touches.
        root.addView(systemIme.getInputView(), new FrameLayout.LayoutParams(1, 1));

        mRoot = root;
        mKeyboardFloating = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getBoolean(KEY_KEYBOARD_FLOATING, false);

        SharedPreferences hudPrefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        mHudOverlay = new HudOverlayView(this, hudPrefs,
                new HudOverlayView.HudHost() {
            @Override public void sendKey(int action, int evdevCode) {
                if (mNative != null) mNative.sendKey(action, evdevCode);
            }
            @Override public void sendTextInput(byte[] utf8) {
                if (mNative != null) mNative.sendTextInput(utf8);
            }
            @Override public void sendMouseMotion(float dx, float dy) {
                sendCapturedTouchpadMotion(dx, dy);
            }
            @Override public void sendMouseButton(int button, boolean pressed) {
                if (mNative != null) mNative.sendMouseButton(button, pressed);
            }

            @Override public void sendMouseScroll(int axis, float value) {
                if (mNative != null) mNative.sendMouseScroll(axis, value);
            }
            @Override public void toggleSystemKeyboard() {
                if (systemIme != null && !projectionDimLocked()) systemIme.toggleSystemKeyboard();
            }
            @Override public void toggleVirtualKeyboard() {
                MainActivity.this.toggleVirtualKeyboard();
            }
            @Override public void openSettings() {
                startActivity(ProjectionController.settingsIntent(MainActivity.this));
            }
            @Override public void onLayoutSaved() {
                if (mRoot != null) relayout();
            }
            @Override public boolean isNativeReady() {
                return mNative != null && (surfaceReady || projecting());
            }
            @Override public void onEditModeExited() {}
            @Override public void onProjectionAction(ProjectionAction action) {
                runProjectionAction(action);
            }
            @Override public void onProjectionUnlockUnavailable() {
                if (projection != null) projection.setDimLocked(false);
            }
        });
        root.addView(mHudOverlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        mHudOverlay.post(() -> {
            if (mHudOverlay != null) mHudOverlay.rebuildActiveLayout();
        });

        // ADDED: Create VirtualKeyboardView (hidden initially)
        virtualKeyboardView = new VirtualKeyboardView(this);
        virtualKeyboardView.setVisibility(View.GONE);
        // Hiding the keyboard hands the floating layer back to the HUD.
        virtualKeyboardView.setOnDismissListener(this::applyHudVisibility);
        virtualKeyboardView.setOnKeyEventListener(new VirtualKeyboardView.OnKeyEventListener() {
            @Override
            public void onKeyDown(int scanCode) {
                if (mNative != null) mNative.sendKey(0, scanCode);
            }
            @Override
            public void onKeyUp(int scanCode) {
                if (mNative != null) mNative.sendKey(1, scanCode);
            }
            @Override
            public void onTextInput(String text) {
                if (mNative != null && text != null && !text.isEmpty()) {
                    mNative.sendTextInput(text.getBytes(StandardCharsets.UTF_8));
                }
            }
            @Override
            public void onScroll(float dy) {
                if (mNative != null) mNative.sendMouseScroll(0, -dy * 0.5f);
            }
        });
        // Add to root with no gravity – we will position manually.
        root.addView(virtualKeyboardView, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.NO_GRAVITY
        ));
        // Reposition the virtual keyboard when the root layout size changes
        // (e.g. freeform / small-window mode resize).
        root.addOnLayoutChangeListener((v, left, top, right, bottom,
                oldLeft, oldTop, oldRight, oldBottom) -> {
            int newW = right - left;
            int newH = bottom - top;
            int oldW = oldRight - oldLeft;
            int oldH = oldBottom - oldTop;
            Log.d("VirtualKeyboard", "root layout changed: " + newW + "x" + newH
                    + " (was " + oldW + "x" + oldH + ")");
            if (newW != oldW || newH != oldH) {
                if (virtualKeyboardView != null
                        && virtualKeyboardView.getVisibility() == View.VISIBLE) {
                    positionVirtualKeyboard();
                }
            }
        });
        // Positioning happens lazily the first time the keyboard is shown
        // (see toggleVirtualKeyboard). Positioning it here would spin forever:
        // the view starts GONE and a GONE view is never measured.

        setContentView(root);
        // Establish a focused descendant after attachment so the DecorView routes
        // captured-pointer events through our content root.
        surfaceView.requestFocus();
        surfaceView.getHolder().addCallback(this);

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            // When the IME hides by any means (toggle, system back, or the IME's
            // own close button), release the hidden input so its focus state
            // stays in sync — otherwise reopening needs a second press.
            // Ignore the initial hidden-inset dispatch while a show request is
            // settling.  That dispatch can arrive between requestFocus() and
            // showSoftInput(), and disabling the target there makes the first
            // bound-key press appear to do nothing.
            boolean imeWasVisible = mImeBottom > 0;
            if (!insets.isVisible(WindowInsets.Type.ime()) && imeWasVisible) {
                View focused = getCurrentFocus();
                systemIme.releaseHiddenInput();
                if (focused == systemIme.getInputView() || getCurrentFocus() == null)
                    surfaceView.requestFocus();
            }
            applyImeInset(insets);
            return v.onApplyWindowInsets(insets);
        });

        setupFullscreen();
        setupCursorHiding();

        // ===== 加载触摸板设置 =====
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        isTouchpadMode = prefs.getBoolean(KEY_TOUCHPAD_MODE, false);
        screenTouchpad = new Touchpad(this, new TouchpadOutput(true), true);
        capturedTouchpad = new Touchpad(this, new TouchpadOutput(false), false);
        applyTouchpadPrefs(prefs);
        pointerCaptureEnabled = prefs.getBoolean(KEY_POINTER_CAPTURE, false);
        updateDisplayRotation();
        // Never starts a session by itself: the user has to enable it in Settings
        // and press the key they bound to it.
        immersive = new ImmersiveInputController(this);

        // Requesting capture before the window is attached is a no-op. The post
        // below covers the initial attach; onWindowFocusChanged() retries after a
        // focus transition (including returning from Settings).
        root.post(this::syncPointerCapture);

        registerWindow();
    }

    private static final String NOTIFICATION_CHANNEL = "anland_channel";
    private static final int NOTIFICATION_ID = 1;

    private void showSettingsNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;

        NotificationChannel channel = new NotificationChannel(
                NOTIFICATION_CHANNEL, getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription(getString(R.string.notification_channel_desc));
        channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        nm.createNotificationChannel(channel);

        Intent intent = ProjectionController.settingsIntent(this).setIdentifier(Integer.toString(getTaskId()));
        intent.setAction(Intent.ACTION_MAIN);
        PendingIntent pi = PendingIntent.getActivity(this, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification notification = new Notification.Builder(this, NOTIFICATION_CHANNEL)
                .setContentTitle(getString(R.string.notification_title))
                .setContentText(getString(R.string.notification_text))
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentIntent(pi)
                .setOngoing(true)
                .setShowWhen(false)
                .build();

        nm.notify(NOTIFICATION_ID, notification);
    }

    // ADDED: Helper to position virtual keyboard at bottom-center
    private void positionVirtualKeyboard() {
        if (virtualKeyboardView == null || mRoot == null) return;
        virtualKeyboardView.updateScreenSize();
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams)
                virtualKeyboardView.getLayoutParams();
        if (lp == null) return;

        if (virtualKeyboardView.isSplitArcMode()) {
            if (lp.width != FrameLayout.LayoutParams.MATCH_PARENT
                    || lp.height != FrameLayout.LayoutParams.MATCH_PARENT) {
                lp.width = FrameLayout.LayoutParams.MATCH_PARENT;
                lp.height = FrameLayout.LayoutParams.MATCH_PARENT;
                virtualKeyboardView.setLayoutParams(lp);
            }
            virtualKeyboardView.setTranslationX(0f);
            virtualKeyboardView.setTranslationY(0f);
            return;
        }

        if (lp.width != FrameLayout.LayoutParams.WRAP_CONTENT
                || lp.height != FrameLayout.LayoutParams.WRAP_CONTENT) {
            lp.width = FrameLayout.LayoutParams.WRAP_CONTENT;
            lp.height = FrameLayout.LayoutParams.WRAP_CONTENT;
            virtualKeyboardView.setLayoutParams(lp);
            if (virtualKeyboardView.getVisibility() == View.VISIBLE)
                virtualKeyboardView.post(this::positionVirtualKeyboard);
            return;
        }

        int w = virtualKeyboardView.getMeasuredWidth();
        int h = virtualKeyboardView.getMeasuredHeight();
        if (w <= 0 || h <= 0) {
            // Only retry while the keyboard is actually visible. A GONE view is
            // never measured (width/height stay 0), so reposting unconditionally
            // would re-queue this Runnable on the main thread every frame forever
            // and cause global jank/卡顿 even while the keyboard is hidden.
            if (virtualKeyboardView.getVisibility() == View.VISIBLE) {
                virtualKeyboardView.post(this::positionVirtualKeyboard);
            }
            return;
        }
        // Use the root layout's dimensions instead of DisplayMetrics so that
        // positioning is correct in freeform / small-window mode.
        int parentW = mRoot.getWidth();
        int parentH = mRoot.getHeight();
        if (parentW <= 0 || parentH <= 0) {
            // Root not laid out yet — retry next frame.
            if (virtualKeyboardView.getVisibility() == View.VISIBLE) {
                virtualKeyboardView.post(this::positionVirtualKeyboard);
            }
            return;
        }
        float x = (parentW - w) / 2f;
        float y = parentH - h - dpToPx(50);
        // Clamp to visible area.
        x = Math.max(0, Math.min(x, parentW - w));
        y = Math.max(0, Math.min(y, parentH - h));
        virtualKeyboardView.setTranslationX(x);
        virtualKeyboardView.setTranslationY(y);
        Log.d("VirtualKeyboard", "positionVirtualKeyboard: x=" + x + ", y=" + y
                + " parent=" + parentW + "x" + parentH + " view=" + w + "x" + h);
    }

    private int dpToPx(int dp) {
        return (int) (dp * getResources().getDisplayMetrics().density);
    }

    private void setupFullscreen() {
        WindowInsetsController ctrl = getWindow().getInsetsController();
        if (ctrl != null) {
            ctrl.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
            ctrl.setSystemBarsBehavior(
                WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
        getWindow().getAttributes().layoutInDisplayCutoutMode =
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
    }

    private void setupCursorHiding() {
        surfaceView.setPointerIcon(PointerIcon.getSystemIcon(this, PointerIcon.TYPE_NULL));
    }

    /**
     * Everything a {@link Touchpad} produces, for either instance: both act on the
     * same cursor and the same remote.
     *
     * emitMotion is the one difference. A captured pad's cursor comes from its
     * relative axes (see processCapturedTouchpadMotionSample), which are reported in
     * screen pixels and do not depend on the pad's own coordinate range, so that
     * instance's recognized motion is dropped rather than applied twice.
     */
    private final class TouchpadOutput implements Touchpad.Output {
        private final boolean emitMotion;

        TouchpadOutput(boolean emitMotion) {
            this.emitMotion = emitMotion;
        }

        @Override
        public void onMotion(float dx, float dy) {
            if (emitMotion && !(projecting() && projectionFrameTouch))
                movePointerBy(dx, dy);
        }

        @Override
        public void onScroll(int axis, float value) {
            if (mNative != null)
                mNative.sendMouseScroll(axis, value);
        }

        @Override
        public void onButton(int button, boolean pressed) {
            if (mNative != null)
                mNative.sendMouseButton(button, pressed);
        }

        @Override
        public void onTouch(int action, int pointerId, float x, float y) {
            if (mNative == null || projecting())
                return;
            float[] coords = convertToNativeCoords(x, y);
            mNative.sendTouch(action, coords[0], coords[1], pointerId);
        }

        @Override
        public void onTouchFrame() {
            if (mNative != null && !projecting())
                mNative.sendTouchFrame();
        }

        @Override
        public float cursorX() {
            ensurePointerPosition();
            return pointerX;
        }

        @Override
        public float cursorY() {
            ensurePointerPosition();
            return pointerY;
        }
    }

    /**
     * Push the touchpad tuning preferences to both instances. Called from onCreate
     * and again on resume, so edits made in Settings take effect on return.
     */
    private void applyTouchpadPrefs(SharedPreferences prefs) {
        capturedTouchpadAccel = Math.max(0.5f,
                Math.min(10.0f, prefs.getFloat(KEY_MOUSE_ACCEL, 1.0f)));
        applyTouchpadPrefs(prefs, screenTouchpad);
        applyTouchpadPrefs(prefs, capturedTouchpad);
    }

    /** The same tuning for one pad, so an immersive session's pad shares it. */
    private void applyTouchpadPrefs(SharedPreferences prefs, Touchpad pad) {
        if (pad == null)
            return;
        // Physical pads retain taps by default. Only a stream committed to
        // scrolling (or explicitly disabled taps) suppresses synthetic clicks.
        if (pad != screenTouchpad)
            pad.setTapFilter(prefs.getBoolean(KEY_PAD_TAP, true),
                    prefs.getInt(KEY_PAD_SCROLL_GUARD_MS, 0),
                    prefs.getBoolean(KEY_PAD_DEBUG, false));
        pad.setAccelStrength(Math.max(0.5f,
                Math.min(10.0f, prefs.getFloat(KEY_MOUSE_ACCEL, 1.0f))));
        pad.setScrollSpeed(prefs.getFloat(KEY_SCROLL_SPEED,
                Touchpad.DEFAULT_SCROLL_SPEED));
        pad.setScrollReversed(prefs.getBoolean(KEY_SCROLL_REVERSE, false));
        pad.setGestureThresholds(
                prefs.getFloat(KEY_SCROLL_THRESHOLD,
                        Touchpad.DEFAULT_SCROLL_THRESHOLD_FACTOR),
                prefs.getFloat(KEY_MOVE_THRESHOLD,
                        Touchpad.DEFAULT_MOVE_THRESHOLD_FACTOR));
        pad.setGestureScale(prefs.getFloat(KEY_GESTURE_SCALE,
                Touchpad.DEFAULT_GESTURE_SCALE));
        pad.setMultiFingerGesturesDisabled(
                prefs.getBoolean(KEY_DISABLE_MULTI_FINGER_GESTURES, false));
    }

    /**
     * Keep both instances' coordinate spaces current. The on-screen touchpad reads
     * the view itself, so its input space is the output; a physical pad's is its own
     * motion range, looked up once per device.
     */
    private void updateTouchpadBounds(MotionEvent capturedEvent) {
        int width = pointerViewWidth();
        int height = pointerViewHeight();
        if (screenTouchpad != null) {
            screenTouchpad.setInputBounds(0f, 0f, width, height);
            screenTouchpad.setOutputSize(width, height);
        }
        if (capturedTouchpad == null)
            return;
        capturedTouchpad.setOutputSize(width, height);
        if (capturedEvent == null || capturedEvent.getDeviceId() == capturedPadDeviceId)
            return;
        InputDevice.MotionRange xRange = capturedPadRange(capturedEvent,
                MotionEvent.AXIS_X);
        InputDevice.MotionRange yRange = capturedPadRange(capturedEvent,
                MotionEvent.AXIS_Y);
        if (xRange == null || yRange == null
                || xRange.getRange() <= 0f || yRange.getRange() <= 0f)
            return;
        capturedPadDeviceId = capturedEvent.getDeviceId();
        capturedTouchpad.setInputBounds(xRange.getMin(), yRange.getMin(),
                xRange.getRange(), yRange.getRange());
    }

    /** Whether pointer capture should be active. Setting ON -> always on (the var is
     *  ignored); setting OFF -> follows the producer's CONSUMER_VAR_CAPTURE_MOUSE.
     *  An immersive session overrides both: the pointer is already grabbed at the
     *  evdev level, so Android's capture would only fight with it. */
    private boolean pointerCaptureWanted() {
        return shareNotice == null && !immersiveActive && (pointerCaptureEnabled || captureMouseForced);
    }

    /** Called from the native event thread when the producer sets a consumer var.
     *  CONSUMER_VAR_CAPTURE_MOUSE forces pointer capture on (value != 0) for as long
     *  as a Wayland client holds a pointer lock; 0 releases it back to the setting. */
    public void nativeSetConsumerVar(int var, int value) {
        int generation = outputGeneration;
        runOnUiThread(() -> {
            if (generation == outputGeneration && var == CONSUMER_VAR_CAPTURE_MOUSE) {
                captureMouseForced = (value != 0);
                if (mRoot != null)
                    mRoot.post(this::syncPointerCapture);
            }
        });
    }

    public void nativeExtendedDisplayAvailable(long epoch, boolean hdr10) {
        int generation = outputGeneration;
        lifecycleHandler.post(() -> {
            if (generation == outputGeneration && extendedDisplays != null) {
                extendedMouse.reset();
                extendedDisplays.transportChanged(epoch, hdr10);
                if (epoch != 0)
                    maybeExtendAutomatically();
            }
        });
    }

    public void nativeExtendedDisplayRequest(long epoch, int displayId, int serial, int announcement) {
        int generation = outputGeneration;
        lifecycleHandler.post(() -> {
            if (generation == outputGeneration && extendedDisplays != null)
                extendedDisplays.request(epoch, displayId, serial, announcement);
        });
    }

    /** Keep the window's pointer-capture state in sync with the saved setting. */
    private void syncPointerCapture() {
        if (mRoot == null)
            return;

        boolean shouldCapture = pointerCaptureWanted()
                && !pointerCaptureSuppressed
                && mRoot.hasWindowFocus();
        if (shouldCapture) {
            if (!mRoot.hasPointerCapture()) {
                // The request is window-wide.  Calling it on the root is safe even
                // when the hidden IME currently owns focus; the root override above
                // intercepts the resulting captured events first.
                mRoot.requestPointerCapture();
            }
        } else if (mRoot.hasPointerCapture()) {
            mRoot.releasePointerCapture();
        }
    }

    /** Release capture, optionally keeping it off until the next pointer click. */
    private void releasePointerCapture(boolean suppressUntilClick) {
        if (suppressUntilClick)
            pointerCaptureSuppressed = true;
        releaseAllMouseButtons();
        resetCapturedTouchpadGesture();
        if (mRoot != null && mRoot.hasPointerCapture())
            mRoot.releasePointerCapture();
    }

    private void clearPointerCaptureBackTracking() {
        pointerCaptureBackUpPending = false;
        pointerCaptureBackWildcard = false;
        pointerCaptureBackDeviceId = 0;
        pointerCaptureBackDownTime = 0L;
    }

    private void trackPointerCaptureBack(KeyEvent event) {
        pointerCaptureBackUpPending = true;
        pointerCaptureBackWildcard = event == null;
        if (event != null) {
            pointerCaptureBackDeviceId = event.getDeviceId();
            pointerCaptureBackDownTime = event.getDownTime();
        }
    }

    private boolean matchesTrackedPointerCaptureBack(KeyEvent event) {
        return pointerCaptureBackUpPending
                && (pointerCaptureBackWildcard
                    || (pointerCaptureBackDeviceId == event.getDeviceId()
                        && pointerCaptureBackDownTime == event.getDownTime()));
    }

    /**
     * Whether a Back key comes from a real keyboard key rather than from Android's
     * navigation. An external keyboard often reports its physical Esc as Back, and
     * that key belongs to the desktop, not to the pointer-capture release. The
     * gesture / three-button navigation Back is a virtual key with no scan code,
     * so it stays the one way to release the capture.
     */
    static boolean isKeyboardBackKey(KeyEvent event) {
        if (event.getScanCode() == 0)
            return false;
        InputDevice device = InputDevice.getDevice(event.getDeviceId());
        return device != null && !device.isVirtual()
                && device.getKeyboardType() == InputDevice.KEYBOARD_TYPE_ALPHABETIC;
    }

    /**
     * Release capture for a non-mouse Android Back key and consume exactly the
     * matching DOWN/UP pair. Shared by the normal Activity and accessibility-key
     * paths so the setting behaves identically with interception enabled.
     */
    private boolean handlePointerCaptureBackKey(KeyEvent event) {
        if (event.getKeyCode() != KeyEvent.KEYCODE_BACK || isMouseKeyEvent(event)
                || isKeyboardBackKey(event))
            return false;

        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (event.getRepeatCount() > 0)
                return matchesTrackedPointerCaptureBack(event);

            // A fresh DOWN invalidates any pending state left by an OEM that did
            // not deliver the previous UP.
            clearPointerCaptureBackTracking();
            if (mRoot != null && mRoot.hasPointerCapture()) {
                releasePointerCapture(true);
                trackPointerCaptureBack(event);
                showPointerCaptureReleasedToast();
                return true;
            }
            return false;
        }

        if (event.getAction() == KeyEvent.ACTION_UP
                && matchesTrackedPointerCaptureBack(event)) {
            clearPointerCaptureBackTracking();
            return true;
        }
        return false;
    }

    private void showPointerCaptureReleasedToast() {
        android.widget.Toast.makeText(this, R.string.pointer_capture_released,
                android.widget.Toast.LENGTH_SHORT).show();
    }

    private void requestPointerCaptureAfterClick() {
        if (!pointerCaptureWanted() || mRoot == null)
            return;
        pointerCaptureSuppressed = false;
        mRoot.post(this::syncPointerCapture);
    }

    private int pointerViewWidth() {
        if (viewWidth > 0)
            return viewWidth;
        if (surfaceView != null && surfaceView.getWidth() > 0)
            return surfaceView.getWidth();
        return mRoot != null ? mRoot.getWidth() : 0;
    }

    private int pointerViewHeight() {
        if (viewHeight > 0)
            return viewHeight;
        if (surfaceView != null && surfaceView.getHeight() > 0)
            return surfaceView.getHeight();
        return mRoot != null ? mRoot.getHeight() : 0;
    }

    // pointerX/pointerY live in root-view coordinates, the same space MotionEvent
    // reports. With auto-stretch the surface fills the root, so that space starts at
    // 0; letterboxed, it starts at the surface's centering offset.
    private float pointerOriginX() {
        return autoStretch ? 0f : surfaceOffsetX;
    }

    private float pointerOriginY() {
        return autoStretch ? 0f : surfaceOffsetY;
    }

    private void ensurePointerPosition() {
        int width = pointerViewWidth();
        int height = pointerViewHeight();
        if (width <= 0 || height <= 0)
            return;
        float originX = pointerOriginX();
        float originY = pointerOriginY();
        if (!Float.isFinite(pointerX))
            pointerX = originX + width / 2f;
        if (!Float.isFinite(pointerY))
            pointerY = originY + height / 2f;
        pointerX = Math.max(originX, Math.min(pointerX, originX + width));
        pointerY = Math.max(originY, Math.min(pointerY, originY + height));
    }

    private float pointerScaleX() {
        return (customScreenWidth > 0 && pointerViewWidth() > 0)
                ? (float) customScreenWidth / pointerViewWidth() : 1.0f;
    }

    private float pointerScaleY() {
        return (customScreenHeight > 0 && pointerViewHeight() > 0)
                ? (float) customScreenHeight / pointerViewHeight() : 1.0f;
    }

    /** Handle mouse and hardware-touchpad events delivered through pointer capture. */
    private boolean handleCapturedPointerEvent(MotionEvent event) {
        if (containsTabletPointer(event)) {
            handleTabletMotionEvent(event);
            return true;
        }
        // A few OEMs combine source capability bits. Prefer the touchpad path
        // whenever SOURCE_TOUCHPAD is present so raw multi-pointer events still
        // reach the gesture state machine.
        boolean touchpad = event.isFromSource(InputDevice.SOURCE_TOUCHPAD);
        boolean relativeMouse = !touchpad
                && event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE);
        if (!relativeMouse && !touchpad)
            return false;
        if (mNative == null)
            return true;

        if (touchpad)
            return handleCapturedTouchpadEvent(event);

        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_HOVER_MOVE) {
            // Relative mouse samples can be batched.  Consume every historical
            // sample so fast movements do not lose deltas between frames.
            // Same acceleration curve as the touchpads: a Bluetooth mouse is
            // SOURCE_MOUSE_RELATIVE, and without this it would bypass the
            // sensitivity setting entirely.
            for (int i = 0; i < event.getHistorySize(); i++) {
                sendCapturedTouchpadMotion(event.getHistoricalX(0, i),
                        event.getHistoricalY(0, i));
            }
            sendCapturedTouchpadMotion(event.getX(), event.getY());
        }

        if (action == MotionEvent.ACTION_SCROLL) {
            float vScroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
            float hScroll = event.getAxisValue(MotionEvent.AXIS_HSCROLL);
            if (vScroll != 0f)
                mNative.sendMouseScroll(0, -vScroll * 10f);
            if (hScroll != 0f)
                mNative.sendMouseScroll(1, hScroll * 10f);
        }

        // Button state is present on motion, button, and down/up events.  Keeping
        // this diff in one place also handles mice that report button actions as
        // ACTION_BUTTON_PRESS/RELEASE instead of ACTION_DOWN/UP.
        if (action == MotionEvent.ACTION_CANCEL)
            releaseAllMouseButtons();
        else
            updateMouseButtonStateFromEvent(event);
        return true;
    }

    /**
     * Feed raw capture events to the captured {@link Touchpad}, while keeping raw
     * relative-axis motion in the capture-specific cursor backend.
     */
    private boolean handleCapturedTouchpadEvent(MotionEvent event) {
        int action = event.getActionMasked();
        int pointerCount = event.getPointerCount();
        boolean hasButton = event.getButtonState() != 0
                || action == MotionEvent.ACTION_BUTTON_PRESS
                || action == MotionEvent.ACTION_BUTTON_RELEASE;
        boolean canceled = action == MotionEvent.ACTION_CANCEL
                || ((action == MotionEvent.ACTION_POINTER_UP
                    || action == MotionEvent.ACTION_UP)
                    && (event.getFlags() & MotionEvent.FLAG_CANCELED) != 0);
        boolean explicitScroll = (action == MotionEvent.ACTION_MOVE
                || action == MotionEvent.ACTION_HOVER_MOVE)
                && hasCapturedTouchpadScrollAxes(event);
        boolean scrollEvent = action == MotionEvent.ACTION_SCROLL || explicitScroll;

        // A touchpad click-drag is driven by the maintained mouse-button state:
        // when a left/right button is physically held, one finger rests (the
        // presser) and another moves, and that moving finger must drive the
        // cursor. While no such button is held the per-finger drag tracker stays
        // empty, leaving ordinary two-finger gestures untouched.
        boolean leftOrRightHeld = (effectiveButtonState(event)
                & (MotionEvent.BUTTON_PRIMARY | MotionEvent.BUTTON_SECONDARY)) != 0;
        if (!leftOrRightHeld) {
            buttonDragLastX.clear();
            buttonDragLastY.clear();
        }

        // Multi-finger gestures are not filtered out here: the Touchpad sees every
        // contact count and forwards whatever it does not implement as touch itself.
        // cancel() also releases any touches it has already forwarded, which the
        // first three branches all need.
        if (canceled) {
            if (capturedTouchpad != null)
                capturedTouchpad.cancel();
            capturedTouchpadBaselineValid = false;
        } else if (scrollEvent) {
            // Absolute capture normally supplies raw pointer coordinates, but a
            // few drivers still emit scroll axes. They must cancel a pending tap
            // before its final ACTION_UP.
            if (capturedTouchpad != null)
                capturedTouchpad.cancel();
            for (int i = 0; i < event.getHistorySize(); i++)
                sendCapturedTouchpadScrollAxes(event, i);
            sendCapturedTouchpadScrollAxes(event, -1);
            capturedTouchpadBaselineValid = false;
        } else if (hasButton) {
            if (capturedTouchpad != null)
                capturedTouchpad.cancel();
        } else if (capturedTouchpad != null) {
            updateTouchpadBounds(event);
            capturedTouchpad.onTouch(event);
        }

        // A physical button cancels tap recognition, but it must not stop the
        // relative cursor stream: touchpad click-drag still needs motion. While a
        // declined gesture is being forwarded as touch the cursor stays put, so its
        // tail (fingers lifting back to one) cannot drag it away.
        if (!canceled && !scrollEvent
                && (capturedTouchpad == null || !capturedTouchpad.isForwardingTouch())) {
            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    setCapturedTouchpadBaseline(event, -1);
                    buttonDragLastX.clear();
                    buttonDragLastY.clear();
                    break;
                case MotionEvent.ACTION_POINTER_DOWN:
                case MotionEvent.ACTION_POINTER_UP:
                    // A pointer-count transition must not create a cursor jump.
                    capturedTouchpadBaselineValid = false;
                    buttonDragLastX.clear();
                    buttonDragLastY.clear();
                    break;
                case MotionEvent.ACTION_MOVE:
                case MotionEvent.ACTION_HOVER_MOVE:
                    if (pointerCount == 1) {
                        for (int i = 0; i < event.getHistorySize(); i++)
                            processCapturedTouchpadMotionSample(event, i);
                        processCapturedTouchpadMotionSample(event, -1);
                    } else if (leftOrRightHeld) {
                        // Click-drag: a button is held while one finger rests and
                        // another moves. Drive the cursor from the moving finger;
                        // the held button is forwarded by updateMouseButtonState.
                        processCapturedTouchpadButtonDrag(event);
                    }
                    break;
                case MotionEvent.ACTION_UP:
                    capturedTouchpadBaselineValid = false;
                    buttonDragLastX.clear();
                    buttonDragLastY.clear();
                    break;
            }
        }

        if (action == MotionEvent.ACTION_CANCEL) {
            lastTouchpadBtnPressed = 0;
            releaseAllMouseButtons();
        } else {
            // Resolve clickpad left/right from the pressing finger's position
            // and latch it, instead of trusting the hardware's generic primary.
            updateTouchpadButtonStateFromEvent(event);
        }
        return true;
    }

    private void processCapturedTouchpadMotionSample(MotionEvent event,
                                                      int historyPos) {
        if (event.getPointerCount() != 1)
            return;
        float dx = capturedTouchpadAxis(event, MotionEvent.AXIS_RELATIVE_X,
                0, historyPos);
        float dy = capturedTouchpadAxis(event, MotionEvent.AXIS_RELATIVE_Y,
                0, historyPos);
        float[] fallback = applyCapturedTouchpadAbsoluteFallback(
                event, historyPos, dx, dy);
        sendCapturedTouchpadMotion(fallback[0], fallback[1]);
    }

    /**
     * Touchpad click-drag motion: a mouse button is physically held while one
     * finger rests and another travels. Isolate the contact that moved the most
     * this sample (the traveller) and drive the cursor with its delta, ignoring
     * the resting finger. The held button is forwarded separately by
     * updateMouseButtonState, so this emits relative motion only. Per-finger
     * positions are kept by pointer id and reset on every pointer-count change.
     */
    private void processCapturedTouchpadButtonDrag(MotionEvent event) {
        int pointerCount = event.getPointerCount();
        if (pointerCount < 2)
            return;
        float scaleX = capturedTouchpadCoordinateScale(event, MotionEvent.AXIS_X, true);
        float scaleY = capturedTouchpadCoordinateScale(event, MotionEvent.AXIS_Y, false);

        // Drop contacts that have lifted since the last sample.
        for (int i = buttonDragLastX.size() - 1; i >= 0; i--) {
            int id = buttonDragLastX.keyAt(i);
            if (event.findPointerIndex(id) < 0) {
                buttonDragLastX.removeAt(i);
                buttonDragLastY.delete(id);
            }
        }

        // The moving finger is the one with the largest travel since the last
        // sample; the resting finger contributes ~zero and is ignored.
        float bestDx = 0f, bestDy = 0f;
        float bestMag = -1f;
        for (int i = 0; i < pointerCount; i++) {
            int id = event.getPointerId(i);
            float lastX = buttonDragLastX.get(id, Float.NaN);
            float lastY = buttonDragLastY.get(id, Float.NaN);
            if (Float.isNaN(lastX) || Float.isNaN(lastY))
                continue; // new contact this sample: no delta yet
            float dx = (event.getX(i) - lastX) * scaleX;
            float dy = (event.getY(i) - lastY) * scaleY;
            float mag = dx * dx + dy * dy;
            if (mag > bestMag) {
                bestMag = mag;
                bestDx = dx;
                bestDy = dy;
            }
        }

        // Record every current contact so the next sample has a baseline.
        for (int i = 0; i < pointerCount; i++) {
            int id = event.getPointerId(i);
            buttonDragLastX.put(id, event.getX(i));
            buttonDragLastY.put(id, event.getY(i));
        }

        if (bestMag > 0f)
            sendCapturedTouchpadMotion(bestDx, bestDy);
    }

    /** Pad axis range, preferring the touchpad source over the device-wide one. */
    private InputDevice.MotionRange capturedPadRange(MotionEvent event, int axis) {
        InputDevice device = event.getDevice();
        if (device == null)
            return null;
        InputDevice.MotionRange range = device.getMotionRange(
                axis, InputDevice.SOURCE_TOUCHPAD);
        return range != null ? range : device.getMotionRange(axis);
    }

    /** Use absolute pad coordinates only when a driver omits the relative axes. */
    private float[] applyCapturedTouchpadAbsoluteFallback(MotionEvent event,
                                                           int historyPos,
                                                           float dx, float dy) {
        int pointerCount = event.getPointerCount();
        float centroidX = capturedTouchpadCentroid(event, historyPos, true);
        float centroidY = capturedTouchpadCentroid(event, historyPos, false);
        if (dx == 0f && dy == 0f
                && capturedTouchpadBaselineValid
                && capturedTouchpadBaselinePointers == pointerCount) {
            // AXIS_X/Y are device-dependent touchpad units. Normalize the
            // low-reliability fallback through the device motion ranges before
            // treating it as a display-pixel delta.
            dx = (centroidX - capturedTouchpadLastCentroidX)
                    * capturedTouchpadCoordinateScale(event, MotionEvent.AXIS_X, true);
            dy = (centroidY - capturedTouchpadLastCentroidY)
                    * capturedTouchpadCoordinateScale(event, MotionEvent.AXIS_Y, false);
        }
        capturedTouchpadLastCentroidX = centroidX;
        capturedTouchpadLastCentroidY = centroidY;
        capturedTouchpadBaselinePointers = pointerCount;
        capturedTouchpadBaselineValid = true;
        capturedTouchpadResolvedDelta[0] = dx;
        capturedTouchpadResolvedDelta[1] = dy;
        return capturedTouchpadResolvedDelta;
    }

    private float capturedTouchpadCoordinateScale(MotionEvent event, int axis,
                                                   boolean xAxis) {
        InputDevice device = event.getDevice();
        if (device == null)
            return 0f;
        InputDevice.MotionRange range = device.getMotionRange(
                axis, InputDevice.SOURCE_TOUCHPAD);
        if (range == null)
            range = device.getMotionRange(axis);
        float span = range == null ? 0f : range.getRange();
        int size = xAxis ? pointerViewWidth() : pointerViewHeight();
        return span > 0f && size > 0 ? size / span : 0f;
    }

    private void sendCapturedTouchpadMotion(float dx, float dy) {
        if (dx == 0f && dy == 0f)
            return;
        float distance = (float) Math.hypot(dx, dy);
        float speed = distance / 10.0f;
        float scale = 1.0f + (capturedTouchpadAccel - 1.0f)
                * (speed / (1.0f + speed));
        scale = Math.max(0.3f, Math.min(10.0f, scale));
        movePointerBy(dx * scale, dy * scale);
    }

    private void sendCapturedTouchpadScrollAxes(MotionEvent event, int historyPos) {
        if (event.getPointerCount() <= 0)
            return;
        float vScroll = capturedTouchpadAxis(event, MotionEvent.AXIS_VSCROLL,
                0, historyPos);
        float hScroll = capturedTouchpadAxis(event, MotionEvent.AXIS_HSCROLL,
                0, historyPos);
        if (vScroll != 0f || hScroll != 0f) {
            if (vScroll != 0f)
                mNative.sendMouseScroll(0, -vScroll * 10f);
            if (hScroll != 0f)
                mNative.sendMouseScroll(1, hScroll * 10f);
            return;
        }

        float gestureX = capturedTouchpadAxis(event,
                MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE, 0, historyPos);
        float gestureY = capturedTouchpadAxis(event,
                MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE, 0, historyPos);
        if (gestureY != 0f)
            mNative.sendMouseScroll(0, gestureY);
        if (gestureX != 0f)
            mNative.sendMouseScroll(1, -gestureX);
    }

    private boolean hasCapturedTouchpadScrollAxes(MotionEvent event) {
        if (event.getPointerCount() <= 0)
            return false;
        for (int i = 0; i < event.getHistorySize(); i++) {
            if (capturedTouchpadAxis(event, MotionEvent.AXIS_VSCROLL, 0, i) != 0f
                    || capturedTouchpadAxis(event, MotionEvent.AXIS_HSCROLL, 0, i) != 0f
                    || capturedTouchpadAxis(event,
                            MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE, 0, i) != 0f
                    || capturedTouchpadAxis(event,
                            MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE, 0, i) != 0f)
                return true;
        }
        return capturedTouchpadAxis(event, MotionEvent.AXIS_VSCROLL, 0, -1) != 0f
                || capturedTouchpadAxis(event, MotionEvent.AXIS_HSCROLL, 0, -1) != 0f
                || capturedTouchpadAxis(event,
                        MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE, 0, -1) != 0f
                || capturedTouchpadAxis(event,
                        MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE, 0, -1) != 0f;
    }

    private float capturedTouchpadAxis(MotionEvent event, int axis,
                                       int pointerIndex, int historyPos) {
        return historyPos >= 0
                ? event.getHistoricalAxisValue(axis, pointerIndex, historyPos)
                : event.getAxisValue(axis, pointerIndex);
    }

    private float capturedTouchpadCentroid(MotionEvent event, int historyPos,
                                           boolean xAxis) {
        int pointerCount = event.getPointerCount();
        if (pointerCount <= 0)
            return 0f;
        float total = 0f;
        for (int i = 0; i < pointerCount; i++) {
            if (historyPos >= 0) {
                total += xAxis ? event.getHistoricalX(i, historyPos)
                        : event.getHistoricalY(i, historyPos);
            } else {
                total += xAxis ? event.getX(i) : event.getY(i);
            }
        }
        return total / pointerCount;
    }

    private void setCapturedTouchpadBaseline(MotionEvent event, int historyPos) {
        capturedTouchpadLastCentroidX = capturedTouchpadCentroid(
                event, historyPos, true);
        capturedTouchpadLastCentroidY = capturedTouchpadCentroid(
                event, historyPos, false);
        capturedTouchpadBaselinePointers = event.getPointerCount();
        capturedTouchpadBaselineValid = capturedTouchpadBaselinePointers > 0;
    }

    private void resetCapturedTouchpadGesture() {
        if (capturedTouchpad != null)
            capturedTouchpad.cancel();
        capturedTouchpadBaselineValid = false;
        capturedTouchpadBaselinePointers = 0;
        capturedTouchpadLastCentroidX = 0f;
        capturedTouchpadLastCentroidY = 0f;
        lastTouchpadBtnPressed = 0;
    }

    /**
     * Move the shared cursor by a delta in view pixels and report it to the remote.
     * Both touchpads and a captured mouse end up here.
     */
    private void movePointerBy(float dx, float dy) {
        if (!Float.isFinite(dx) || !Float.isFinite(dy)
                || (dx == 0f && dy == 0f))
            return;
        if (projecting()) {
            projection.movePointer(dx, dy);
            return;
        }
        ensurePointerPosition();
        int width = pointerViewWidth();
        int height = pointerViewHeight();
        if (width <= 0 || height <= 0)
            return;

        float originX = pointerOriginX();
        float originY = pointerOriginY();
        pointerX = Math.max(originX, Math.min(pointerX + dx, originX + width));
        pointerY = Math.max(originY, Math.min(pointerY + dy, originY + height));
        float scaleX = pointerScaleX();
        float scaleY = pointerScaleY();
        // Keep the absolute position clamped, but preserve the raw relative delta
        // (scaled into the output coordinate space).  This is important for games:
        // movement continues to be reported even while the virtual cursor is at an
        // output edge.
        if (usesExtendedPointer())
            mNative.sendRelativeMouseMotion(dx * scaleX, dy * scaleY);
        else
            mNative.sendMouseMotion((pointerX - originX) * scaleX, (pointerY - originY) * scaleY,
                    dx * scaleX, dy * scaleY);
    }

    /*
     * Bind hardware/system volume and media audio focus to the MUSIC stream while
     * this window is focused. Without focus, short Linux UI sounds (volume ticks,
     * key clicks) can be throttled or silenced by the audio policy; with
     * STREAM_MUSIC + USAGE_MEDIA the volume keys adjust the media stream and the
     * AAudio output keeps priority alongside music/video playback.
     */
    private void setupMediaAudio() {
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        mAudioManager = getSystemService(AudioManager.class);
        if (mAudioManager == null)
            return;

        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
        mAudioFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(change ->
                        Log.i(TAG, "audio focus change: " + change))
                .build();
    }

    private void requestMediaAudioFocus() {
        if (mAudioManager == null || mAudioFocusRequest == null)
            return;
        int result = mAudioManager.requestAudioFocus(mAudioFocusRequest);
        if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            Log.w(TAG, "media audio focus not granted: " + result);
    }

    private void abandonMediaAudioFocus() {
        if (mAudioManager != null && mAudioFocusRequest != null)
            mAudioManager.abandonAudioFocusRequest(mAudioFocusRequest);
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (extendedDesktopView != null && extendedDesktopView.getSurfaceTexture() == null)
            extendedDesktopView.setSurfaceTexture(extendedDesktopTexture);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (isFinishing())
            return;
        mResumed = true;
        // Cached while the screen is up: the immersive routing must never read
        // shared preferences from an evdev frame.
        immersiveHudTouch = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getBoolean(ImmersiveMode.KEY_HUD_TOUCH, ImmersiveMode.DEFAULT_HUD_TOUCH);

        // Bounced to Settings from onCreate (socket missing): nothing was set up, so
        // just exit this window instead of running the connect logic.
        if (mForceSettings) {
            finish();
            return;
        }

        tabletInputManager = getSystemService(InputManager.class);
        if (tabletInputManager != null && !tabletDeviceListenerRegistered) {
            tabletInputManager.registerInputDeviceListener(tabletDeviceListener, lifecycleHandler);
            tabletDeviceListenerRegistered = true;
        }

        applyOrientation();

        requestMediaAudioFocus();

        // Show settings notification while in foreground, unless disabled in Settings.
        if (getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getBoolean(KEY_NOTIFICATION_ENABLED, true)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                            != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1003);
            } else {
                showSettingsNotification();
            }
        } else {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIFICATION_ID);
        }

        // Re-check accessibility service state on resume
        KeyInterceptor.recheck();

        // If the user edited the layout JSON in Settings, rebuild the bar so the
        // change takes effect on return to the desktop.

        // Pick up a Keyboard-floating toggle made in Settings: update the bar's
        // backdrop and re-run the layout so the surface margin tracks the new mode.
        mKeyboardFloating = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getBoolean(KEY_KEYBOARD_FLOATING, false);
        refreshHudOverlay();
        if (virtualKeyboardView != null) {
            virtualKeyboardView.refreshKeyboardPreferences();
            if (virtualKeyboardView.getVisibility() == View.VISIBLE)
                virtualKeyboardView.post(this::positionVirtualKeyboard);
        }
        relayout();

        setupFullscreen();
        DisplayManager dm = getSystemService(DisplayManager.class);
        if (dm != null)
            dm.registerDisplayListener(displayListener, null);
        updateDisplayRotation();
        if (hdrEnabled && !supportsHdr10())
            onDisplayError(1);
        // Bring the camera service up (or confirm it disabled) BEFORE nativeStart, so
        // the render thread's do_connect() sees a settled camera_service_is_ready()
        // and registers SERVICE_TYPE_CAMERA on the very first connect rather than a
        // later reconnect. Idempotent, so safe to call on every resume.
        applyCameraState();
        if (surfaceReady && !projectionRequested()) {
            int width = surfaceView.getWidth();
            int height = surfaceView.getHeight();
            if (width > 0 && height > 0) {
                viewWidth = width;
                viewHeight = height;
                mNative.setScreenSize(width, height);
            }
            if (connectedW != viewWidth || connectedH != viewHeight) {
                cancelPendingReconnect();
                reconnectNow(localSurface());
            }
        }
        if (surfaceReady || projecting()) {
            pushRefreshRate();
            applyMicState();
            applyAudioLatency();
            applyAudioKeepalive();
        }

        // ===== 重新读取触摸板设置 =====
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        isTouchpadMode = prefs.getBoolean(KEY_TOUCHPAD_MODE, false);
        applyTouchpadPrefs(prefs);
        pointerCaptureEnabled = prefs.getBoolean(KEY_POINTER_CAPTURE, false);
        // A manual Back-key release lasts until the next click or lifecycle
        // transition. Returning from Settings starts a fresh capture session.
        pointerCaptureSuppressed = false;
        if (mRoot != null)
            mRoot.post(this::syncPointerCapture);
        autoStretch = prefs.getBoolean(KEY_AUTO_STRETCH, true);
        relayout();

        // Warm the occupancy cache off the critical path, so the immersive
        // toggle never has to wait on an su round trip to know what Gold holds.
        if (immersive != null) {
            immersive.refreshGoldStatus();
            armAutomaticImmersiveEntry();
        }

        // The socket pref may have been edited in Settings; keep our dedup key current.
        registerWindow();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        outState.putBoolean(KEY_EXPERIMENTAL_HDR, hdrEnabled);
        super.onSaveInstanceState(outState);
    }

    @Override
    protected void onPause() {
        super.onPause();
        Log.i(TAG, "onPause: releasing immersive input");
        mResumed = false;
        automaticImmersive.cancel();
        lifecycleHandler.removeCallbacks(automaticImmersiveEntry);
        cancelProjectionTabletInput();
        if (tabletInputManager != null && tabletDeviceListenerRegistered) {
            tabletInputManager.unregisterInputDeviceListener(tabletDeviceListener);
            tabletDeviceListenerRegistered = false;
        }
        lifecycleHandler.removeCallbacks(delayedFocusStop);
        lifecycleHandler.removeCallbacks(delayedSurfaceStop);
        // Socket-missing bounce: no pipeline exists, so skip teardown (mNative is
        // null) and don't let the jump to Settings trigger any of it.
        if (mForceSettings) return;
        // A session must never outlive the foreground: leaving the input devices
        // grabbed for a window the user has left is how a tablet gets bricked.
        if (immersive != null) immersive.stop();
        OplusRefreshRateLease.release(this);
        // Before the pipeline stops: a key this window forwarded and never saw
        // released has to be lifted, or the desktop holds it until the user
        // presses that key again.
        releaseAllForwardedKeys();
        releaseScreenTouches();
        clearPointerCaptureBackTracking();
        releasePointerCapture(false);
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (mForceSettings) return;
        // IMEs can pause the activity while remaining visible. Keep the display
        // pipeline alive until the whole window leaves the screen.
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(NOTIFICATION_ID);
        DisplayManager dm = getSystemService(DisplayManager.class);
        if (dm != null)
            dm.unregisterDisplayListener(displayListener);
        if (!projecting() && extendedDesktopSurface == null) {
            stopNativePipeline();
            abandonMediaAudioFocus();
        }
    }

    @Override
    protected void onDestroy() {
        Log.i(TAG, "onDestroy: releasing native and immersive input");
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .unregisterOnSharedPreferenceChangeListener(displayPreferenceListener);
        cancelPendingReconnect();
        lifecycleHandler.removeCallbacks(delayedFocusStop);
        lifecycleHandler.removeCallbacks(delayedSurfaceStop);
        mResumed = false;
        automaticImmersive.cancel();
        lifecycleHandler.removeCallbacks(automaticImmersiveEntry);
        abandonMediaAudioFocus();
        tabletInput.cancelAll(SystemClock.uptimeMillis());
        if (tabletInputManager != null && tabletDeviceListenerRegistered) {
            tabletInputManager.unregisterInputDeviceListener(tabletDeviceListener);
            tabletDeviceListenerRegistered = false;
        }
        if (immersive != null) immersive.stop();
        OplusRefreshRateLease.release(this);
        // Before the pipeline stops: a key this window forwarded and never saw
        // released has to be lifted, or the desktop holds it until the user
        // presses that key again.
        releaseAllForwardedKeys();
        releaseScreenTouches();
        releasePointerCapture(false);
        if (mRegisteredSocket != null) {
            sWindowsBySocket.remove(mRegisteredSocket, this);
            mRegisteredSocket = null;
        }
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(NOTIFICATION_ID);
        // Release only THIS window's native pipeline (its consumer_state, audio bridge
        // and camera client). The camera service itself is a process-global shared by
        // every window, so it is intentionally not torn down here -- destroying it
        // would cut the camera for the other open windows.
        if (projection != null) {
            projection.close();
            projection = null;
        }
        if (extendedDisplays != null) {
            extendedDisplays.stop();
            extendedDisplays = null;
        }
        if (mNative != null) {
            mNative.destroy();
            mNative = null;
        }
        cameraInited = false;
        super.onDestroy();
    }

    /*
     * Bring the camera service up only when the user enabled it AND CAMERA is
     * granted. The native fds/threads are created once and persist across transport
     * restarts, so this is idempotent (guarded by cameraInited). When the toggle is
     * off we never init, so do_connect() never registers SERVICE_TYPE_CAMERA and the
     * producer never sees it. Request the permission if enabled but not yet granted;
     * onRequestPermissionsResult finishes the init.
     */
    private void applyCameraState() {
        boolean want = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getBoolean(KEY_CAMERA_ENABLED, false);
        if (!want || cameraInited)
            return;
        if (checkSelfPermission(Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED) {
            CameraServices.nativeInitCameraService(this);
            cameraInited = true;
        } else {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
        }
    }

    /*
     * Forward the mic only when the user enabled it AND RECORD_AUDIO is granted.
     * If enabled but not yet granted, request it; onRequestPermissionsResult applies
     * the result. Safe to call after every nativeStart (re)connect.
     */
    /* Push the speaker/mic latency presets to native (which forwards them to the
     * producer's PipeWire nodes). Safe to call after every (re)connect and whenever
     * the user changes a preset. */
    private void applyAudioLatency() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        int speakerMs = prefs.getInt(KEY_SPEAKER_LATENCY_MS, 0);
        int micMs = prefs.getInt(KEY_MIC_LATENCY_MS, 0);
        mNative.setAudioLatency(speakerMs, micMs);
    }

    private void applyAudioKeepalive() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        mNative.setAudioKeepalive(prefs.getBoolean(KEY_AUDIO_KEEPALIVE, false));
    }

    private void applyMicState() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        boolean want = prefs.getBoolean(KEY_MIC_ENABLED, false);
        if (!want) {
            mNative.setMicEnabled(false);
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED) {
            mNative.setMicEnabled(true);
        } else {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},
                               REQ_RECORD_AUDIO);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_RECORD_AUDIO) {
            boolean granted = grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            mNative.setMicEnabled(granted);
        } else if (requestCode == REQ_CAMERA) {
            boolean granted = grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (granted && !cameraInited && getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                    .getBoolean(KEY_CAMERA_ENABLED, false)) {
                CameraServices.nativeInitCameraService(this);
                cameraInited = true;
            }
        } else if (requestCode == 1003) {
            if (getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                    .getBoolean(KEY_NOTIFICATION_ENABLED, true)) {
                showSettingsNotification();
            }
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        Log.i(TAG, "surfaceChanged: " + width + "x" + height);
        lifecycleHandler.removeCallbacks(delayedSurfaceStop);
        viewWidth = width;
        viewHeight = height;
        if (!projectionRequested() && width > 0 && height > 0)
            mNative.setScreenSize(width, height);
        updateDisplayRotation();
        ensurePointerPosition();
        surfaceReady = true;
        scheduleReconnect();
        scheduleAutomaticImmersiveEntry();

        // ===== 更新屏幕尺寸并重置平滑状态 =====
        updateTouchpadBounds(null);
        if (mRoot != null) {
            mRoot.post(this::syncPointerCapture);
            mRoot.postDelayed(this::syncScreenSizeToSurface, 500L);
        }
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        Log.i(TAG, "surfaceDestroyed: delaying immersive teardown");
        surfaceReady = false;
        if (mResumed && immersive != null) {
            lifecycleHandler.removeCallbacks(delayedSurfaceStop);
            lifecycleHandler.postDelayed(delayedSurfaceStop, SURFACE_STOP_DELAY_MS);
        } else {
            if (immersive != null) immersive.stop();
            OplusRefreshRateLease.release(this);
            releaseAllForwardedKeys();
            releaseScreenTouches();
        }
        releasePointerCapture(false);
        if (!projecting() && extendedDesktopSurface == null)
            stopNativePipeline();
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        updateDisplayRotation();
        if (hdrEnabled && !supportsHdr10())
            onDisplayError(1);
        if (mRoot != null) {
            mRoot.post(() -> {
                WindowInsets insets = mRoot.getRootWindowInsets();
                if (insets != null)
                    applyImeInset(insets);
                else
                    relayout();
                updateTouchpadBounds(null);
                if (mHudOverlay != null)
                    mHudOverlay.rebuildActiveLayout();
                if (virtualKeyboardView != null)
                    virtualKeyboardView.updateScreenSize();
                if (virtualKeyboardView != null
                        && virtualKeyboardView.getVisibility() == View.VISIBLE) {
                    positionVirtualKeyboard();
                }
            });
            mRoot.postDelayed(this::syncScreenSizeToSurface, 400L);
        } else {
            relayout();
        }
    }

    // Shrink the surface to the area above the soft keyboard by giving it a
    // bottom margin. The size change flows through
    // surfaceChanged -> nativeStart and the producer's resize path, so the
    // focused window relayouts into the upper region instead of hiding behind
    // the keyboard. Reset when the IME goes away.
    private void applyImeInset(WindowInsets insets) {
        mImeBottom = insets.getInsets(WindowInsets.Type.ime()).bottom;
        if (projection != null) projection.backdrop().applySystemInsets(insets);
        // The HUD is a floating layer: it deliberately does NOT follow the IME,
        // so its controls stay where the user placed them.
        if (mHudOverlay != null) {
            mHudOverlay.applySystemInsets(insets);
        }
    
        relayout();
    }

    private void refreshHudOverlay() {
        if (mHudOverlay == null) return;
        mHudOverlay.loadProfile();
        applyHudVisibility();
    }

    /**
     * The floating keyboard gets its own HUD layer instead of burying the main
     * one: while the keyboard is up the overlay switches to the keyboard layout,
     * which holds whatever the user put next to the keys (modifiers, arrows, …)
     * and is empty until they add something.
     */
    void applyHudVisibility() {
        if (mHudOverlay == null) return;
        boolean controller = projection != null && projection.hasController();
        boolean locked = projectionDimLocked();
        boolean keyboardUp = !locked && virtualKeyboardView != null
                && virtualKeyboardView.getVisibility() == View.VISIBLE;
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        boolean wantHud = controller ? prefs.getBoolean(ProjectionSettings.KEY_USE_HUD, true)
                : prefs.getBoolean(KEY_USE_HUD_OVERLAY, true);
        int layer = keyboardUp ? HudOverlayView.LAYER_KEYBOARD
                : controller ? HudOverlayView.LAYER_PROJECTION : HudOverlayView.LAYER_HUD;
        mHudOverlay.setDisplayLayer(layer, controller, locked);
        int next = wantHud || locked ? View.VISIBLE : View.GONE;
        if (next == View.GONE && mHudOverlay.getVisibility() != View.GONE) {
            // A widget hidden under the finger never sees its ACTION_UP, so the
            // gesture has to be cancelled here instead of ending in limbo.
            cancelOverlayTouches();
        }
        mHudOverlay.setVisibility(next);
    }

    // Recompute the surface bottom margin from the current IME inset.
    // Floating mode: the soft keyboard overlays the display, so the surface
    // keeps its full size (target 0). Default mode: shrink it above the IME.
    private void relayout() {
        int target = mKeyboardFloating ? 0 : mImeBottom;

        FrameLayout.LayoutParams lp =
            (FrameLayout.LayoutParams) surfaceView.getLayoutParams();
        
        if (autoStretch) {
            lp.width = FrameLayout.LayoutParams.MATCH_PARENT;
            lp.height = FrameLayout.LayoutParams.MATCH_PARENT;
            lp.gravity = Gravity.NO_GRAVITY;
            lp.leftMargin = 0;
            lp.topMargin = 0;
            if (lp.bottomMargin != target) {
                lp.bottomMargin = target;
                layoutDesktopSurface(lp);
            }
        } else {
            lp.bottomMargin = target;
            adjustSurfaceViewLayout(lp);
        }
        
    }

    private void layoutDesktopSurface(FrameLayout.LayoutParams params) {
        surfaceView.setLayoutParams(params);
        if (extendedDesktopView != null)
            extendedDesktopView.setLayoutParams(new FrameLayout.LayoutParams(params));
    }
    
    private void adjustSurfaceViewLayout(FrameLayout.LayoutParams lp) {
        if (customScreenWidth <= 0 || customScreenHeight <= 0 || mRoot == null) {
            lp.width = FrameLayout.LayoutParams.MATCH_PARENT;
            lp.height = FrameLayout.LayoutParams.MATCH_PARENT;
            lp.gravity = Gravity.NO_GRAVITY;
            lp.leftMargin = 0;
            lp.topMargin = 0;
            layoutDesktopSurface(lp);
            surfaceOffsetX = 0f;
            surfaceOffsetY = 0f;
            surfaceScale = 1f;
            return;
        }
        
        int parentW = mRoot.getWidth();
        int parentH = mRoot.getHeight();
        if (parentW <= 0 || parentH <= 0) {
            return;
        }
        
        float customRatio = (float) customScreenWidth / customScreenHeight;
        float screenRatio = (float) parentW / parentH;
        
        int surfaceW, surfaceH;
        if (customRatio > screenRatio) {
            surfaceW = parentW;
            surfaceH = (int) (parentW / customRatio);
        } else {
            surfaceH = parentH;
            surfaceW = (int) (parentH * customRatio);
        }
        
        lp.width = surfaceW;
        lp.height = surfaceH;
        lp.gravity = Gravity.CENTER;
        lp.leftMargin = 0;
        lp.topMargin = 0;
        layoutDesktopSurface(lp);
        
        surfaceOffsetX = (parentW - surfaceW) / 2f;
        surfaceOffsetY = (parentH - surfaceH) / 2f;
        surfaceScale = (float) surfaceW / customScreenWidth;
    }

    private void toggleVirtualKeyboard() {
        if (virtualKeyboardView == null || projectionDimLocked()) return;
        if (virtualKeyboardView.getVisibility() == View.VISIBLE) {
            virtualKeyboardView.hideWithAnimation(null);
            return;
        }

        virtualKeyboardView.updateScreenSize();
        virtualKeyboardView.bringToFront();
        positionVirtualKeyboard();
        virtualKeyboardView.showWithAnimation();
        applyHudVisibility();

        InputMethodManager imm = getSystemService(InputMethodManager.class);
        if (imm != null && getCurrentFocus() != null) {
            imm.hideSoftInputFromWindow(getCurrentFocus().getWindowToken(), 0);
        }
    }

    private String softKeyboardChordPreference = "";
    private KeyChord softKeyboardChord = KeyChord.parse("");
    private final KeyPresses softKeyboardPresses = new KeyPresses();

    private boolean updateSoftKeyboardShortcut(KeyEvent event) {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        String saved = prefs.getString(KEY_BOUND_CHORD, "");
        if (!saved.equals(softKeyboardChordPreference)) {
            softKeyboardChordPreference = saved;
            softKeyboardChord = KeyChord.parse(saved);
        }
        if (softKeyboardChord.isBound())
            return softKeyboardChord.update(event);
        if (!KeyPresses.isFreshDown(event))
            return false;
        int scan = prefs.getInt(KEY_BOUND_SCANCODE, -1);
        int code = prefs.getInt(KEY_BOUND_KEYCODE, -1);
        return scan > 0 ? event.getScanCode() == scan : event.getKeyCode() == code;
    }

    private void toggleSoftKeyboard(KeyEvent event) {
        softKeyboardPresses.add(event);
        if (softKeyboardChord.isBound()) {
            // The IME can take focus before Android delivers the prefix keys' UPs.
            java.util.List<Long> held = new java.util.ArrayList<>(forwardedKeys.keySet());
            for (int i = held.size() - 1; i >= 0; i--) {
                long key = held.get(i);
                if ((int) (key >> 32) != event.getDeviceId()
                        || softKeyboardChord.keyBit((int) key) == 0)
                    continue;
                int evdev = forwardedKeys.remove(key);
                softKeyboardPresses.add(key);
                if (mNative != null && !forwardedKeys.containsValue(evdev))
                    mNative.sendKey(1, evdev);
            }
        }
        systemIme.toggleSystemKeyboard();
    }

    // Apply the screen-orientation preference (default / landscape / portrait).
    private void applyOrientation() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        String mode = prefs.getString("screen_orientation", "default");
        switch (mode) {
            case "landscape":
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
                break;
            case "portrait":
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
                break;
            default:
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
                break;
        }
    }

    // ---- SystemIME.Host ----

    @Override
    public com.anland.consumer.hud.IModifierProvider getModifierProvider() {
        return mHudOverlay;
    }

    // The IME was shown/hidden via SystemIME's toggle. In freeform mode the inset
    // callback may not fire, so re-focus the surface here.
    @Override
    public void onImeVisibilityChanged(boolean visible) {
        if (!visible && surfaceView != null) {
            surfaceView.requestFocus();
            if (mRoot != null)
                mRoot.post(this::syncPointerCapture);
        }
    }

    // ---- ImmersiveMode.Host ----
    //
    // Immersive mode replays grabbed devices through the paths the on-screen
    // input already uses, so touchpad mode, the pointer sensitivity and the
    // gesture tuning apply to it without any of it being reimplemented.

    @Override
    public Context context() {
        return this;
    }

    @Override
    public int outputWidth() {
        return pointerViewWidth();
    }

    @Override
    public int outputHeight() {
        return pointerViewHeight();
    }

    /** The panel's current rate, for the session's telemetry line. */
    @Override
    public float displayRefreshHz() {
        Display d = getDisplay();
        return d != null ? d.getRefreshRate() : 0f;
    }

    // Letterboxed output starts at the surface's centering offset, the same
    // origin the virtual cursor is clamped to.
    @Override
    public float outputOriginX() {
        return pointerOriginX();
    }

    @Override
    public float outputOriginY() {
        return pointerOriginY();
    }

    @Override
    public int displayRotation() {
        return displayRotation;
    }

    /**
     * A frame from the grabbed touchscreen, already in view pixels. This is the
     * non-mouse branch of {@link #onTouchEvent} verbatim, which is the point:
     * with touchpad mode on the finger drives the cursor relatively, with it off
     * the touch maps straight onto the desktop.
     */
    @Override
    public void onGrabbedTouch(MotionEvent ev) {
        if (mNative == null || projectionDimLocked())
            return;
        routeGrabbedTouch(ev);
    }

    private int rawTabletDeviceId(int helperDevice) {
        // Android InputDevice ids are nonnegative. Allocate a new high-bit id
        // when the helper reuses a slot for a hotplugged physical device.
        if (helperDevice < 0 || helperDevice >= rawTabletDeviceIds.length)
            return 0x80000000 | (helperDevice & 0x7fffffff);
        if (rawTabletDeviceIds[helperDevice] == 0) {
            if (nextRawTabletDeviceId <= 0)
                return 0;
            rawTabletDeviceIds[helperDevice] = 0x80000000 | nextRawTabletDeviceId++;
        }
        return rawTabletDeviceIds[helperDevice];
    }

    @Override
    public void onEvdevTabletSample(int helperDevice, EvdevTabletState.Sample sample,
                                   float viewX, float viewY) {
        if (mNative == null || sample == null || !acceptTabletInput())
            return;
        float[] nativeCoords = tabletCoords(viewX, viewY);
        if (nativeCoords == null) return;
        if (projecting())
            projection.updatePen(nativeCoords[0], nativeCoords[1], sample.proximity, sample.tipDown);
        tabletInput.update(new TabletInput.Sample(rawTabletDeviceId(helperDevice),
                sample.pointerId, sample.toolType, sample.capabilities,
                nativeCoords[0], nativeCoords[1], sample.pressure,
                sample.tiltX, sample.tiltY, sample.distance,
                sample.proximity, sample.tipDown, sample.tipState, false,
                sample.buttons, sample.timeMsec));
    }

    @Override
    public void cancelEvdevTabletDevice(int helperDevice, long timeMsec) {
        if (helperDevice < 0 || helperDevice >= rawTabletDeviceIds.length)
            return;
        int deviceId = rawTabletDeviceIds[helperDevice];
        if (deviceId != 0)
            tabletInput.cancelDevice(deviceId, timeMsec);
        rawTabletDeviceIds[helperDevice] = 0;
    }

    @Override
    public void cancelEvdevTabletTools(long timeMsec) {
        for (int deviceId : rawTabletDeviceIds) {
            if (deviceId != 0)
                tabletInput.cancelDevice(deviceId, timeMsec);
        }
    }

    private void resetTabletIdentitySession() {
        tabletInput.resetSession();
        Arrays.fill(rawTabletDeviceIds, 0);
        nextRawTabletDeviceId = 1;
    }

    /**
     * Hands a grabbed touch frame to whoever owns each of its pointers.
     *
     * Immersive mode takes the panel away from Android with EVIOCGRAB, so these
     * frames never travel through the window: without this the HUD and the
     * floating keyboard would be dead for the whole session. Ownership is
     * decided per pointer, where it first touches down — a thumb resting on a
     * HUD key must not stop the other thumb from dragging the desktop, and the
     * desktop stream must not be left open when a key is pressed mid-drag.
     */
    private void routeGrabbedTouch(MotionEvent ev) {
        handleTabletMotionEvent(ev);
        if (!immersiveHudTouch) {
            // Setting off: the grabbed stream belongs to the desktop alone,
            // exactly like it did before the HUD could be reached here.
            grabbedOverlayPointers.clear();
            if (isTouchpadMode) {
                updateTouchpadBounds(null);
                dispatchTouchpadWithoutTablet(ev);
            } else {
                handleTouchEvent(ev);
            }
            return;
        }
        final int action = ev.getActionMasked();
        final int index = ev.getActionIndex();
        final int pointerId = ev.getPointerId(index);
        final boolean isDown = action == MotionEvent.ACTION_DOWN
                || action == MotionEvent.ACTION_POINTER_DOWN;

        if (isDown) {
            if (!isTabletTool(ev.getToolType(index))
                    && isOverlayControlAt(ev.getX(index), ev.getY(index)))
                grabbedOverlayPointers.add(pointerId);
            else
                grabbedOverlayPointers.remove(pointerId);
        }

        if (anyOverlayPointer(ev)) {
            MotionEvent overlay = anyDesktopPointer(ev) ? splitGrabbedEvent(ev, true) : ev;
            boolean handled = false;
            if (overlay != null) {
                try {
                    handled = mRoot != null && mRoot.dispatchTouchEvent(overlay);
                } finally {
                    if (overlay != ev) overlay.recycle();
                }
            }
            if (!handled && isDown) {
                // The control went away between the hit test and the dispatch
                // (layout rebuilt, keyboard dismissed, ...). Give the pointer
                // back to the desktop instead of swallowing it.
                grabbedOverlayPointers.remove(pointerId);
            }
        }

        if (anyDesktopPointer(ev)) {
            MotionEvent desktop = anyOverlayPointer(ev) ? splitGrabbedEvent(ev, false) : ev;
            if (desktop != null) {
                try {
                    if (isTouchpadMode) {
                        updateTouchpadBounds(null);
                        dispatchTouchpadWithoutTablet(desktop);
                    } else {
                        handleTouchEvent(desktop);
                    }
                } finally {
                    if (desktop != ev) desktop.recycle();
                }
            }
        }

        if (action == MotionEvent.ACTION_CANCEL)
            grabbedOverlayPointers.clear();   // every pointer of the stream died
        else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP)
            grabbedOverlayPointers.remove(pointerId);
    }

    private boolean anyOverlayPointer(MotionEvent ev) {
        for (int i = 0; i < ev.getPointerCount(); i++)
            if (grabbedOverlayPointers.contains(ev.getPointerId(i))) return true;
        return false;
    }

    private boolean anyDesktopPointer(MotionEvent ev) {
        for (int i = 0; i < ev.getPointerCount(); i++)
            if (!grabbedOverlayPointers.contains(ev.getPointerId(i))) return true;
        return false;
    }

    /**
     * True when a HUD control (or the floating keyboard) would take a touch at
     * this window-space point. Coordinates already are view pixels, the same
     * space the overlay lays its widgets out in.
     */
    private boolean isOverlayControlAt(float x, float y) {
        if (mHudOverlay != null && mHudOverlay.isControlAt(x, y)) return true;
        View kb = virtualKeyboardView;
        return kb != null && kb.getVisibility() == View.VISIBLE
                && x >= kb.getX() && y >= kb.getY()
                && x < kb.getX() + kb.getWidth() && y < kb.getY() + kb.getHeight();
    }

    /**
     * Copies the pointers that belong to one side of the split into a new
     * event, rewriting the action so each side sees a well-formed stream
     * (DOWN for its first pointer, POINTER_DOWN / POINTER_UP afterwards, MOVE
     * for the frames that merely pass by).
     */
    private MotionEvent splitGrabbedEvent(MotionEvent src, boolean overlay) {
        final int count = src.getPointerCount();
        final int[] keep = new int[count];
        int n = 0;
        for (int i = 0; i < count; i++) {
            if (grabbedOverlayPointers.contains(src.getPointerId(i)) == overlay)
                keep[n++] = i;
        }
        if (n == 0) return null;

        final int masked = src.getActionMasked();
        final int srcIndex = src.getActionIndex();
        int newIndex = -1;
        for (int k = 0; k < n; k++) {
            if (keep[k] == srcIndex) { newIndex = k; break; }
        }

        int outAction;
        switch (masked) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
                outAction = newIndex < 0 ? MotionEvent.ACTION_MOVE
                        : newIndex == 0 && n == 1 ? MotionEvent.ACTION_DOWN
                        : MotionEvent.ACTION_POINTER_DOWN
                                | (newIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
                outAction = newIndex < 0 ? MotionEvent.ACTION_MOVE
                        : n == 1 ? MotionEvent.ACTION_UP
                        : MotionEvent.ACTION_POINTER_UP
                                | (newIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
                break;
            case MotionEvent.ACTION_MOVE:
                outAction = MotionEvent.ACTION_MOVE;
                break;
            case MotionEvent.ACTION_CANCEL:
                outAction = MotionEvent.ACTION_CANCEL;
                break;
            default:
                return null;
        }

        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[n];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[n];
        for (int k = 0; k < n; k++) {
            props[k] = new MotionEvent.PointerProperties();
            src.getPointerProperties(keep[k], props[k]);
            coords[k] = new MotionEvent.PointerCoords();
            src.getPointerCoords(keep[k], coords[k]);
        }
        return MotionEvent.obtain(src.getDownTime(), src.getEventTime(), outAction, n,
                props, coords, src.getMetaState(), src.getButtonState(),
                src.getXPrecision(), src.getYPrecision(), src.getDeviceId(),
                src.getEdgeFlags(), src.getSource(), src.getFlags());
    }

    /**
     * Drops any HUD / keyboard gesture that was in flight when the immersive
     * session ended. Without this the widget that was held would never see an
     * ACTION_UP and would keep its modifier latched.
     */
    private void cancelOverlayTouches() {
        grabbedOverlayPointers.clear();
        if (mRoot == null)
            return;
        long now = SystemClock.uptimeMillis();
        MotionEvent cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL,
                0f, 0f, 0);
        try {
            mRoot.dispatchTouchEvent(cancel);
        } finally {
            cancel.recycle();
        }
    }

    @Override
    public void onTouchscreenGrabChanged(boolean grabbed) {
        if (touchscreenGrabbed == grabbed)
            return;
        tabletInput.cancelAll(SystemClock.uptimeMillis());
        // The Android contact ids and the helper's slots belong to different
        // streams. End the old stream before accepting any of the new one.
        releaseScreenTouches();
        touchscreenGrabbed = grabbed;
    }

    private void releaseScreenTouches() {
        // The grab flapped: both streams start over, so no pointer id from the
        // previous one may keep a HUD control latched.
        projectionFrameTouch = false;
        projectionFrameMultiFinger = false;
        cancelOverlayTouches();
        forwardedTouches.releaseAll();
        if (screenTouchpad != null)
            screenTouchpad.cancel();
    }

    /**
     * A {@link Touchpad} for a grabbed physical pad. Its recognized motion is the
     * cursor here (emitMotion), unlike Android's captured pad, whose movement
     * comes from the driver's own relative axes; and its taps are the only click
     * source, since the tap-to-click Android would have done is bypassed.
     */
    @Override
    public Touchpad newGrabbedPad() {
        Touchpad pad = new Touchpad(this, new TouchpadOutput(true), true);
        applyTouchpadPrefs(getSharedPreferences(PREFS_NAME, MODE_PRIVATE), pad);
        pad.setOutputSize(pointerViewWidth(), pointerViewHeight());
        return pad;
    }

    @Override
    public void movePointerRelative(float dx, float dy, float speedCountsPerSecond) {
        if (dx == 0f && dy == 0f)
            return;
        // The speed comes from the device's timestamps, never main-thread timing.
        float speed = speedCountsPerSecond / RELATIVE_ACCEL_REFERENCE_COUNTS_PER_S;
        float scale = 1.0f + (capturedTouchpadAccel - 1.0f) * (speed / (1.0f + speed));
        scale = Math.max(0.3f, Math.min(10.0f, scale));
        movePointerBy(dx * scale, dy * scale);
    }

    @Override
    public void sendKey(int action, int evdev) {
        if (mNative != null)
            mNative.sendKey(action, evdev);
    }

    @Override
    public void sendMouseButton(int button, boolean pressed) {
        if (mNative != null)
            mNative.sendMouseButton(button, pressed);
    }

    @Override
    public void sendMouseScroll(int axis, float value) {
        if (mNative != null)
            mNative.sendMouseScroll(axis, value);
    }

    @Override
    public void onImmersiveChanged(boolean active) {
        tabletInput.cancelAll(SystemClock.uptimeMillis());
        immersiveActive = active;
        // This is the one place both sources report a session starting or
        // ending, so it is where Gold is told to switch profiles and back.
        if (immersive != null)
            immersive.onSessionActiveChanged(active);
        if (active) {
            // A manual start consumes a pending automatic attempt too. Its exit
            // must not be undone by an availability retry already on the queue.
            automaticImmersive.cancel();
            lifecycleHandler.removeCallbacks(automaticImmersiveEntry);
            immersiveHudTouch = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                    .getBoolean(ImmersiveMode.KEY_HUD_TOUCH, ImmersiveMode.DEFAULT_HUD_TOUCH);
            // The pointer is grabbed at the evdev level for the whole session, so
            // Android's capture is dropped for its duration. The user's "capture
            // external pointer" setting is left alone and takes effect again as
            // soon as the session ends.
            releasePointerCapture(false);
            if (mResumed && hasWindowFocus() && isOplusRefreshRateLockEnabled())
                OplusRefreshRateLease.acquire(this);
            else
                OplusRefreshRateLease.release(this);
        } else {
            OplusRefreshRateLease.release(this);
            // A control held through the grabbed stream will never get its
            // ACTION_UP once Android owns the panel again.
            cancelOverlayTouches();
            if (mRoot != null)
                mRoot.post(this::syncPointerCapture);
        }
    }

    private boolean isOplusRefreshRateLockEnabled() {
        return getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getBoolean(OplusRefreshRateLease.KEY_ENABLED,
                        OplusRefreshRateLease.DEFAULT_ENABLED);
    }

    // ================================================================
    // Route touchscreen gestures and ordinary (non-captured) mouse events.
    // ================================================================
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (touchscreenGrabbed && event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN))
            return true; // Android may still dispatch the tail queued before EVIOCGRAB.
        boolean mouseEvent = isMouseEvent(event);
        if (!mouseEvent && projection != null && projection.hasController()) {
            if (projecting() && !projectionDimLocked()) {
                updateTouchpadBounds(null);
                dispatchTouchpadWithoutTablet(event);
            }
            return true;
        }
        handleTabletMotionEvent(event);
        if (mouseEvent && event.getActionMasked() == MotionEvent.ACTION_DOWN
                && pointerCaptureWanted() && mRoot != null
                && !mRoot.hasPointerCapture()) {
            // A Back-key release leaves the pointer free long enough for the user
            // to move/click normally; the next click starts a new capture session.
            requestPointerCaptureAfterClick();
        }

        // ===== 触摸板模式优先处理（仅针对非鼠标触摸事件） =====
        if (isTouchpadMode && !mouseEvent) {
            // Bounds are refreshed here as well as in surfaceChanged: the IME inset
            // resizes the surface without going through it on every path.
            updateTouchpadBounds(null);
            dispatchTouchpadWithoutTablet(event);
            return true;
        }

        if (mouseEvent) {
            int cls = event.getClassification();
            if (cls == CLASSIFICATION_TWO_FINGER_SWIPE)
                return handleTouchpadScroll(event);
            if (cls == CLASSIFICATION_MULTI_FINGER_SWIPE || cls == CLASSIFICATION_PINCH)
                return projecting() || handleTouchEvent(event);
            return handleMouseEvent(event);
        }
        return handleTouchEvent(event);
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if (containsTabletPointer(event)) {
            handleTabletMotionEvent(event);
            return true;
        }
        if (isMouseEvent(event)) {
            int action = event.getActionMasked();
            // Both edges of a hover start a new absolute stream: a stale last
            // position would make the first frame jump on the external output.
            if (projecting() && (action == MotionEvent.ACTION_HOVER_ENTER
                    || action == MotionEvent.ACTION_HOVER_EXIT))
                projection.resetMouse();
            if (action == MotionEvent.ACTION_HOVER_ENTER || action == MotionEvent.ACTION_HOVER_EXIT)
                extendedMouse.reset();
            if (action == MotionEvent.ACTION_BUTTON_PRESS
                    && pointerCaptureWanted() && mRoot != null
                    && !mRoot.hasPointerCapture()) {
                requestPointerCaptureAfterClick();
            }
            if (action == MotionEvent.ACTION_HOVER_MOVE) {
                if (projecting()) {
                    projection.acceptMouse(event);
                    return true;
                }
                if (usesExtendedPointer()) {
                    // Android's cursor coordinates stop at the window edge.
                    // Feed the motion deltas to KWin's shared cursor instead.
                    extendedMouse.accept(event);
                    return true;
                }
                extendedMouse.reset();
                float nativeX, nativeY;
                if (autoStretch) {
                    float scaleX = (customScreenWidth > 0 && viewWidth > 0) ? 
                            (float)customScreenWidth / viewWidth : 1.0f;
                    float scaleY = (customScreenHeight > 0 && viewHeight > 0) ? 
                            (float)customScreenHeight / viewHeight : 1.0f;
                    nativeX = event.getX() * scaleX;
                    nativeY = event.getY() * scaleY;
                } else {
                    nativeX = (event.getX() - surfaceOffsetX) / surfaceScale;
                    nativeY = (event.getY() - surfaceOffsetY) / surfaceScale;
                }
        
                pointerX = event.getX();
                pointerY = event.getY();
                ensurePointerPosition();
                mNative.sendMouseMotion(nativeX, nativeY,
                                      event.getAxisValue(MotionEvent.AXIS_RELATIVE_X),
                                      event.getAxisValue(MotionEvent.AXIS_RELATIVE_Y));
                return true;
            }
            if (action == MotionEvent.ACTION_SCROLL) {
                float vScroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
                float hScroll = event.getAxisValue(MotionEvent.AXIS_HSCROLL);
                if (vScroll != 0)
                    mNative.sendMouseScroll(0, -vScroll * 10);
                if (hScroll != 0)
                    mNative.sendMouseScroll(1, hScroll * 10);
                return true;
            }
            if (action == MotionEvent.ACTION_BUTTON_PRESS
                    || action == MotionEvent.ACTION_BUTTON_RELEASE) {
                updateMouseButtonStateFromEvent(event);
                return true;
            }
        }
        return super.onGenericMotionEvent(event);
    }

    /**
     * The source-aware part of every key decision, in the one order all three
     * ingresses must use. Keeping it in one place is what makes the Activity and
     * the accessibility service behave identically — with interception on, the
     * service eats keys before the window ever sees them.
     *
     * @return true when the event was consumed
     */
    private boolean handleSourceAwareKey(KeyEvent event) {
        if (projectionBackPresses.consumeTail(event)) return true;
        if (projectionDimLocked() && event.getKeyCode() == KeyEvent.KEYCODE_BACK
                && !isMouseKeyEvent(event) && !isKeyboardBackKey(event)) {
            if (KeyPresses.isFreshDown(event)) {
                projectionBackPresses.add(event);
                projection.setDimLocked(false);
            }
            return true;
        }
        boolean softShortcut = updateSoftKeyboardShortcut(event);
        boolean softTail = softKeyboardPresses.consumeTail(event);
        // First: the immersive toggle is the way out of a session that has taken
        // every input device, so nothing else may consume it.
        if (!projecting() && immersive != null && immersive.handleKey(event))
            return true;
        if (softTail)
            return true;
        // Android can deliver the matching UP after a keyboard's grab began.
        if (event.getAction() == KeyEvent.ACTION_UP
                && forwardedKeys.containsKey(KeyPresses.identity(event)))
            return false;
        InputDevice controller = event.getDevice();
        if (immersive != null && immersive.usesDirectControllers() && controller != null
                && (controller.supportsSource(InputDevice.SOURCE_GAMEPAD)
                    || controller.supportsSource(InputDevice.SOURCE_JOYSTICK)))
            return true; // Desktop reads evdev; queued Android buttons must not become keys.
        if (handlePointerCaptureBackKey(event))
            return true;
        // Mouse Back is already forwarded as BTN_SIDE from the MotionEvent path.
        // Swallow Android's duplicate KEYCODE_BACK so it does not release capture.
        if (event.getKeyCode() == KeyEvent.KEYCODE_BACK && isMouseKeyEvent(event))
            return true;
        if (softShortcut && !projectionDimLocked()) {
            toggleSoftKeyboard(event);
            return true;
        }
        // Discard Android events queued just before the helper's exclusive grab.
        return immersive != null && immersive.ownsGoldKeyboard()
                && GoldKeyboard.matches(event.getDevice());
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        // The focused EditText can consume keys while the soft keyboard is open.
        return handleSourceAwareKey(event) || super.dispatchKeyEvent(event);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        // Before the repeat swallow: each repeat must become one more tap, so
        // held-key auto-repeat still works (see handleImeDelTap).
        if (handleImeDelTap(event))
            return true;
        if (event.getRepeatCount() > 0)
            return true;

        forwardKeyToLinux(event);
        return true;
    }

    // Some OEM ROMs (notably Xiaomi/HyperOS) dispatch Back via onBackPressed()
    // instead of onKeyDown(). Release an active pointer capture here; otherwise
    // keep swallowing Back (same approach as Termux-X11) so the Activity does not
    // unexpectedly finish via gesture navigation.
    @Override
    public void onBackPressed() {
        if (projectionDimLocked()) {
            projection.setDimLocked(false);
            return;
        }
        if (mHudOverlay != null && mHudOverlay.isEditMode()) {
            mHudOverlay.requestExit();
            return;
        }
        if (mRoot != null && mRoot.hasPointerCapture()) {
            releasePointerCapture(true);
            // There is no KeyEvent on this OEM path. Use a wildcard so a trailing
            // Back UP, if one still arrives, is consumed; a fresh DOWN clears it.
            trackPointerCaptureBack(null);
            showPointerCaptureReleasedToast();
            return;
        }
    }

    // Called from KeyInterceptor (accessibility service) to handle keys that
    // the normal onKeyDown/onKeyUp might miss (e.g. Fn combos).
    public boolean handleAccessibilityKey(KeyEvent event) {
        // The same decision boundary as the Activity paths: with interception on
        // this is the only ingress, and the two must not diverge.
        if (handleSourceAwareKey(event))
            return true;
        if (event.getRepeatCount() > 0)
            return true;

        // Some tablet keyboard layouts expose their physical Esc key as
        // Android Back (Linux KEY_BACK / Browser Back).  Convert it only on
        // the accessibility-interception path so the normal Android Back
        // behaviour is unchanged when interception is off.
        return forwardKeyToLinux(event, true);
    }

    /**
     * Backspace while the soft keyboard is open is delivered as an instant
     * press+release tap: LatinIME acts on the DEL ACTION_UP and consumes it,
     * so a forwarded press would never see its release — the desktop then
     * holds the key down and its own key repeat drains the field (Android
     * apps delete on ACTION_DOWN and never depend on the UP; the desktop
     * keys off the release instead). Repeats each become one more tap, so
     * held-key auto-repeat still works.
     *
     * <p>Activity paths only: the accessibility interception receives both the
     * DOWN and the UP itself (the IME never sees the key), so it keeps the
     * ordinary press/release forwarding.
     *
     * @return true when the event was consumed
     */
    private boolean handleImeDelTap(KeyEvent event) {
        // Same gate as SystemIME.sendBackspaceTap(): only swallow Backspace when
        // the IME path can really deliver it, so a stale "IME wanted" latch falls
        // back to the ordinary key forwarding instead of eating the key.
        if (event.getKeyCode() != KeyEvent.KEYCODE_DEL || !systemIme.canSendImeInput())
            return false;
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int evdev = KeyResolver.resolveEvdevCode(event.getKeyCode(),
                    event.getScanCode(), false);
            if (evdev > 0)
                systemIme.sendBackspaceTap(evdev);
        }
        return true;   /* UP swallowed — already released with the tap */
    }

    private boolean forwardKeyToLinux(KeyEvent event) {
        return forwardKeyToLinux(event, false);
    }

    /**
     * evdev codes this window forwarded through the ordinary path and has not
     * released.
     *
     * <p>The immersive sessions keep ledgers of their own, and those cover only
     * their own keys. Nothing covered this path, so a key forwarded here and
     * still held when the window went away stayed held on the desktop -- until
     * the user pressed and released that same key again.
     */
    private final java.util.LinkedHashMap<Long, Integer> forwardedKeys =
            new java.util.LinkedHashMap<>();

    /**
     * Releases every key this window forwarded and never saw released, in
     * reverse press order so a modifier is lifted after the key it modified.
     *
     * <p>Called everywhere the window stops being the one the user is typing
     * into, for the same reason the mouse buttons are.
     */
    private void releaseAllForwardedKeys() {
        softKeyboardChord.clearHeld();
        softKeyboardPresses.clear();
        if (forwardedKeys.isEmpty())
            return;
        if (mNative != null) {
            java.util.List<Integer> held = new java.util.ArrayList<>(
                    new java.util.LinkedHashSet<>(forwardedKeys.values()));
            for (int index = held.size() - 1; index >= 0; index--)
                mNative.sendKey(1, held.get(index));
        }
        forwardedKeys.clear();
    }

    private boolean forwardKeyToLinux(KeyEvent event, boolean convertBackToEscape) {
        int evdev = KeyResolver.resolveEvdevCode(event.getKeyCode(), event.getScanCode(),
                convertBackToEscape);
        if (evdev < 0)
            return false;
        long key = KeyPresses.identity(event);
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            boolean alreadyHeld = forwardedKeys.containsValue(evdev);
            forwardedKeys.put(key, evdev);
            if (!alreadyHeld)
                mNative.sendKey(0, evdev);
        } else {
            Integer downCode = forwardedKeys.remove(key);
            if (downCode != null && !forwardedKeys.containsValue(downCode))
                mNative.sendKey(1, downCode);
        }
        return true;
    }

    public boolean isAccessibilityInterceptEnabled() {
        return getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getBoolean(KEY_ACCESSIBILITY_ENABLED, false);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (handleImeDelTap(event))
            return true;
        forwardKeyToLinux(event);
        return true;
    }

    private static final int CLASSIFICATION_TWO_FINGER_SWIPE = 3;
    private static final int CLASSIFICATION_MULTI_FINGER_SWIPE = 4;
    private static final int CLASSIFICATION_PINCH = 5;

    private int savedBS = 0;

    private static final int[][] BUTTON_MAP = {
        {MotionEvent.BUTTON_PRIMARY,   0x110}, // BTN_LEFT
        {MotionEvent.BUTTON_SECONDARY, 0x111}, // BTN_RIGHT
        {MotionEvent.BUTTON_TERTIARY,  0x112}, // BTN_MIDDLE
        {MotionEvent.BUTTON_BACK,      0x113}, // BTN_SIDE
        {MotionEvent.BUTTON_FORWARD,   0x114}, // BTN_EXTRA
    };

    private void updateMouseButtonState(int currentBS) {
        for (int[] btn : BUTTON_MAP) {
            boolean wasDown = (savedBS & btn[0]) != 0;
            boolean isDown  = (currentBS & btn[0]) != 0;
            if (wasDown != isDown && mNative != null)
                mNative.sendMouseButton(btn[1], isDown);
        }
        savedBS = currentBS;
    }

    // ACTION_BUTTON_RELEASE may report a stale buttonState on some touchpad
    // drivers. Use the explicit action button as a correction when available.
    /** Effective button bitmask, correcting PRESS/RELEASE actions against getButtonState. */
    static int effectiveButtonState(MotionEvent event) {
        int buttonState = event.getButtonState();
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_BUTTON_PRESS)
            buttonState |= event.getActionButton();
        else if (action == MotionEvent.ACTION_BUTTON_RELEASE)
            buttonState &= ~event.getActionButton();
        return buttonState;
    }

    private void updateMouseButtonStateFromEvent(MotionEvent event) {
        updateMouseButtonState(effectiveButtonState(event));
    }

    /**
     * Touchpad button state with clickpad left/right resolution. Reached only for
     * SOURCE_TOUCHPAD events in capture mode. A single-button pad reports every
     * press as BUTTON_PRIMARY, so on PRESS the Touchpad picks the pressing finger
     * (the slowest contact) and returns left/right from its position; that choice
     * is latched in {@link #lastTouchpadBtnPressed}. On RELEASE the latch is
     * dropped regardless of where the finger now rests, so a finger drifting
     * across the midline cannot strand a held button.
     */
    private void updateTouchpadButtonStateFromEvent(MotionEvent event) {
        int action = event.getActionMasked();
        int bs = event.getButtonState();
        if (action == MotionEvent.ACTION_BUTTON_PRESS) {
            int wire = (capturedTouchpad != null)
                    ? capturedTouchpad.clickpadButton(event) : 0x110; // BTN_LEFT
            lastTouchpadBtnPressed = (wire == 0x111) // BTN_RIGHT
                    ? MotionEvent.BUTTON_SECONDARY : MotionEvent.BUTTON_PRIMARY;
            bs &= ~(MotionEvent.BUTTON_PRIMARY | MotionEvent.BUTTON_SECONDARY);
            bs |= lastTouchpadBtnPressed;
        } else if (action == MotionEvent.ACTION_BUTTON_RELEASE) {
            // Release exactly what we pressed: the latch, not the current position.
            bs &= ~(MotionEvent.BUTTON_PRIMARY | MotionEvent.BUTTON_SECONDARY);
            lastTouchpadBtnPressed = 0;
        } else if (lastTouchpadBtnPressed != 0) {
            // While held, keep the latched button instead of the hardware's
            // generic primary so the compositor sees a consistent left/right.
            bs &= ~(MotionEvent.BUTTON_PRIMARY | MotionEvent.BUTTON_SECONDARY);
            bs |= lastTouchpadBtnPressed;
        }
        updateMouseButtonState(bs);
    }

    private static boolean isTabletTool(int toolType) {
        return toolType == MotionEvent.TOOL_TYPE_STYLUS
                || toolType == MotionEvent.TOOL_TYPE_ERASER;
    }

    private static boolean containsTabletPointer(MotionEvent event) {
        for (int i = 0; i < event.getPointerCount(); i++) {
            if (isTabletTool(event.getToolType(i)))
                return true;
        }
        return false;
    }

    private boolean acceptTabletInput() {
        return projection == null || !projection.hasController()
                || (projecting() && !projectionDimLocked());
    }

    private float[] tabletCoords(float x, float y) {
        return projecting() ? projection.mapTabletPoint(x, y) : convertToNativeCoords(x, y);
    }

    /** Convert every pen pointer, including historical samples, without mouse emulation. */
    private void handleTabletMotionEvent(MotionEvent event) {
        if (!acceptTabletInput()) return;
        int action = event.getActionMasked();
        long eventTime = event.getEventTime();
        if (action == MotionEvent.ACTION_CANCEL) {
            tabletInput.cancelDevice(event.getDeviceId(), eventTime);
            if (projecting()) projection.updatePen(0, 0, false, false);
            return;
        }
        if (!containsTabletPointer(event))
            return;

        int capabilities = tabletCapabilities(event);
        int buttons = tabletButtons(event);
        if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_HOVER_MOVE) {
            for (int history = 0; history < event.getHistorySize(); history++) {
                long time = event.getHistoricalEventTime(history);
                for (int pointer = 0; pointer < event.getPointerCount(); pointer++) {
                    if (isTabletTool(event.getToolType(pointer)))
                        sendTabletPointerSample(event, pointer, history, capabilities,
                                buttons, action, time);
                }
            }
        }
        for (int pointer = 0; pointer < event.getPointerCount(); pointer++) {
            if (isTabletTool(event.getToolType(pointer)))
                sendTabletPointerSample(event, pointer, -1, capabilities,
                        buttons, action, eventTime);
        }
    }

    private void dispatchTouchpadWithoutTablet(MotionEvent event) {
        if (!containsTabletPointer(event) || event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
            dispatchProjectionOrTouchpad(event);
            return;
        }
        MotionEvent fingers = filterTabletPointers(event, false);
        if (fingers == null)
            return;
        try {
            dispatchProjectionOrTouchpad(fingers);
        } finally {
            fingers.recycle();
        }
    }

    /**
     * Inside the external-display frame, a single finger drives the cursor in
     * 1:1 absolute coordinates so the pointer dot stays locked under the finger,
     * while Touchpad still handles tap, long-press drag, and two-finger gestures.
     * Strokes started outside the frame stay relative touchpad motion.
     */
    private void dispatchProjectionOrTouchpad(MotionEvent event) {
        if (projecting()) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                projectionFrameTouch = projection.containsFrame(event.getX(), event.getY());
                projectionFrameMultiFinger = false;
                if (projectionFrameTouch)
                    projection.movePointerToLocal(event.getX(), event.getY());
            } else if (action == MotionEvent.ACTION_POINTER_DOWN) {
                if (projectionFrameTouch)
                    projectionFrameMultiFinger = true;
            } else if (action == MotionEvent.ACTION_MOVE) {
                if (projectionFrameTouch && !projectionFrameMultiFinger && event.getPointerCount() == 1)
                    projection.movePointerToLocal(event.getX(), event.getY());
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (action == MotionEvent.ACTION_UP && projectionFrameTouch
                        && !projectionFrameMultiFinger && event.getPointerCount() == 1)
                    projection.movePointerToLocal(event.getX(), event.getY());
                screenTouchpad.onTouch(event);
                projectionFrameTouch = false;
                projectionFrameMultiFinger = false;
                return;
            }
        } else {
            projectionFrameTouch = false;
            projectionFrameMultiFinger = false;
        }
        screenTouchpad.onTouch(event);
    }

    /** Makes a well-formed event for one tool class while preserving batched samples. */
    private MotionEvent filterTabletPointers(MotionEvent source, boolean keepTablet) {
        int pointerCount = source.getPointerCount();
        int[] keep = new int[pointerCount];
        int count = 0;
        for (int i = 0; i < pointerCount; i++) {
            if (isTabletTool(source.getToolType(i)) == keepTablet)
                keep[count++] = i;
        }
        if (count == 0)
            return null;

        int action = source.getActionMasked();
        int sourceIndex = source.getActionIndex();
        int newActionIndex = -1;
        for (int i = 0; i < count; i++) {
            if (keep[i] == sourceIndex) {
                newActionIndex = i;
                break;
            }
        }

        int filteredAction;
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
                filteredAction = newActionIndex < 0 ? MotionEvent.ACTION_MOVE
                        : newActionIndex == 0 && count == 1 ? MotionEvent.ACTION_DOWN
                        : MotionEvent.ACTION_POINTER_DOWN
                                | (newActionIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
                filteredAction = newActionIndex < 0 ? MotionEvent.ACTION_MOVE
                        : count == 1 ? MotionEvent.ACTION_UP
                        : MotionEvent.ACTION_POINTER_UP
                                | (newActionIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
                break;
            case MotionEvent.ACTION_MOVE:
                filteredAction = MotionEvent.ACTION_MOVE;
                break;
            case MotionEvent.ACTION_CANCEL:
                filteredAction = MotionEvent.ACTION_CANCEL;
                break;
            case MotionEvent.ACTION_HOVER_ENTER:
            case MotionEvent.ACTION_HOVER_MOVE:
            case MotionEvent.ACTION_HOVER_EXIT:
            case MotionEvent.ACTION_SCROLL:
                filteredAction = action;
                break;
            case MotionEvent.ACTION_BUTTON_PRESS:
            case MotionEvent.ACTION_BUTTON_RELEASE:
                // Stylus buttons were already routed through the tablet frame.
                // Represent their accompanying finger sample as motion so this
                // filtered event cannot turn the same side button into a mouse
                // click in a child view or the Activity fallback.
                int actionButton = source.getActionButton();
                boolean tabletButton = actionButton == MotionEvent.BUTTON_STYLUS_PRIMARY
                        || actionButton == MotionEvent.BUTTON_STYLUS_SECONDARY;
                filteredAction = tabletButton ? MotionEvent.ACTION_MOVE : action;
                break;
            default:
                return null;
        }

        MotionEvent.PointerProperties[] properties =
                new MotionEvent.PointerProperties[count];
        MotionEvent.PointerCoords[] coordinates = new MotionEvent.PointerCoords[count];
        for (int i = 0; i < count; i++) {
            properties[i] = new MotionEvent.PointerProperties();
            source.getPointerProperties(keep[i], properties[i]);
            coordinates[i] = new MotionEvent.PointerCoords();
        }

        int historyCount = source.getHistorySize();
        boolean hasHistory = historyCount > 0;
        long firstTime = hasHistory ? source.getHistoricalEventTime(0) : source.getEventTime();
        for (int i = 0; i < count; i++) {
            if (hasHistory)
                source.getHistoricalPointerCoords(keep[i], 0, coordinates[i]);
            else
                source.getPointerCoords(keep[i], coordinates[i]);
        }
        MotionEvent result = MotionEvent.obtain(source.getDownTime(), firstTime,
                hasHistory ? MotionEvent.ACTION_MOVE : filteredAction, count,
                properties, coordinates, source.getMetaState(),
                keepTablet ? source.getButtonState() : source.getButtonState()
                        & ~(MotionEvent.BUTTON_STYLUS_PRIMARY
                                | MotionEvent.BUTTON_STYLUS_SECONDARY),
                source.getXPrecision(), source.getYPrecision(), source.getDeviceId(),
                source.getEdgeFlags(), source.getSource(), source.getFlags());
        if (hasHistory) {
            for (int history = 1; history < historyCount; history++) {
                for (int i = 0; i < count; i++)
                    source.getHistoricalPointerCoords(keep[i], history, coordinates[i]);
                result.addBatch(source.getHistoricalEventTime(history), coordinates,
                        source.getMetaState());
            }
            for (int i = 0; i < count; i++)
                source.getPointerCoords(keep[i], coordinates[i]);
            result.addBatch(source.getEventTime(), coordinates, source.getMetaState());
            result.setAction(filteredAction);
        }
        return result;
    }

    private void sendTabletPointerSample(MotionEvent event, int pointer, int history,
                                         int capabilities, int buttons, int action,
                                         long timeMsec) {
        int tool = event.getToolType(pointer) == MotionEvent.TOOL_TYPE_ERASER
                ? TabletInput.TOOL_ERASER : TabletInput.TOOL_PEN;
        boolean current = history < 0;
        int actionIndex = event.getActionIndex();
        float pressure = normalizedTabletAxis(event, MotionEvent.AXIS_PRESSURE,
                pointer, history);
        boolean hoveringAction = action == MotionEvent.ACTION_HOVER_ENTER
                || action == MotionEvent.ACTION_HOVER_MOVE
                || action == MotionEvent.ACTION_HOVER_EXIT;
        boolean tipDown = !hoveringAction && pressure > 0f;
        if (current && pointer == actionIndex) {
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN)
                tipDown = true;
            else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP)
                tipDown = false;
        }
        boolean proximity = !(current && pointer == actionIndex
                && action == MotionEvent.ACTION_HOVER_EXIT);
        int sampleButtons = proximity ? buttons : 0;

        float x = current ? event.getX(pointer) : event.getHistoricalX(pointer, history);
        float y = current ? event.getY(pointer) : event.getHistoricalY(pointer, history);
        float[] nativeCoords = tabletCoords(x, y);
        if (nativeCoords == null) return;
        if (current && projecting())
            projection.updatePen(nativeCoords[0], nativeCoords[1], proximity, tipDown);

        float tiltX = 0f;
        float tiltY = 0f;
        if ((capabilities & TabletInput.CAP_TILT) != 0) {
            float tilt = tabletAxis(event, MotionEvent.AXIS_TILT, pointer, history);
            float orientation = tabletAxis(event, MotionEvent.AXIS_ORIENTATION, pointer, history);
            float[] projected = TabletInput.projectTilt(tilt, orientation);
            tiltX = projected[0];
            tiltY = projected[1];
        }
        float distance = (capabilities & TabletInput.CAP_DISTANCE) != 0
                ? normalizedTabletAxis(event, MotionEvent.AXIS_DISTANCE, pointer, history) : 0f;

        int tipState = TabletInput.TIP_STATE_UNKNOWN;
        if (hoveringAction)
            tipState = TabletInput.TIP_STATE_UP;
        else if (current && pointer == actionIndex
                && (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN))
            tipState = TabletInput.TIP_STATE_DOWN;
        else if (current && pointer == actionIndex
                && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP))
            tipState = TabletInput.TIP_STATE_UP;

        tabletInput.update(new TabletInput.Sample(event.getDeviceId(), event.getPointerId(pointer),
                tool, capabilities, nativeCoords[0], nativeCoords[1], pressure,
                tiltX, tiltY, distance, proximity, tipDown, tipState,
                false, sampleButtons, timeMsec));
    }

    static int tabletButtons(MotionEvent event) {
        int state = event.getButtonState();
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_BUTTON_PRESS)
            state |= event.getActionButton();
        else if (action == MotionEvent.ACTION_BUTTON_RELEASE)
            state &= ~event.getActionButton();
        int buttons = 0;
        if ((state & MotionEvent.BUTTON_STYLUS_PRIMARY) != 0)
            buttons |= TabletInput.BUTTON_PRIMARY;
        if ((state & MotionEvent.BUTTON_STYLUS_SECONDARY) != 0)
            buttons |= TabletInput.BUTTON_SECONDARY;
        return buttons;
    }

    static int tabletCapabilities(MotionEvent event) {
        int capabilities = 0;
        if (tabletMotionRange(event, MotionEvent.AXIS_PRESSURE) != null)
            capabilities |= TabletInput.CAP_PRESSURE;
        if (tabletMotionRange(event, MotionEvent.AXIS_TILT) != null
                && tabletMotionRange(event, MotionEvent.AXIS_ORIENTATION) != null)
            capabilities |= TabletInput.CAP_TILT;
        if (tabletMotionRange(event, MotionEvent.AXIS_DISTANCE) != null)
            capabilities |= TabletInput.CAP_DISTANCE;
        return capabilities;
    }

    private static InputDevice.MotionRange tabletMotionRange(MotionEvent event, int axis) {
        InputDevice device = event.getDevice();
        if (device == null)
            return null;
        InputDevice.MotionRange range = device.getMotionRange(axis, event.getSource());
        return range != null ? range : device.getMotionRange(axis);
    }

    private static float tabletAxis(MotionEvent event, int axis, int pointer, int history) {
        return history < 0 ? event.getAxisValue(axis, pointer)
                : event.getHistoricalAxisValue(axis, pointer, history);
    }

    static float normalizedTabletAxis(MotionEvent event, int axis, int pointer,
                                              int history) {
        float value = tabletAxis(event, axis, pointer, history);
        InputDevice.MotionRange range = tabletMotionRange(event, axis);
        if (range != null && range.getMax() > range.getMin())
            value = (value - range.getMin()) / (range.getMax() - range.getMin());
        return Float.isFinite(value) ? Math.max(0f, Math.min(1f, value)) : 0f;
    }

    private void releaseAllMouseButtons() {
        if (savedBS == 0)
            return;
        for (int[] btn : BUTTON_MAP) {
            if ((savedBS & btn[0]) != 0 && mNative != null)
                mNative.sendMouseButton(btn[1], false);
        }
        savedBS = 0;
    }

    /**
     * Releases keys this window forwarded, for callers that end interception
     * without a lifecycle transition to hang it off.
     *
     * <p>The accessibility service can stop -- the switch turned off, the
     * activity going away, the system reclaiming it -- between a key's press and
     * its release. Nothing else lifts a key in that window, so the desktop holds
     * it down until the user presses that same key again.
     */
    public void releaseForwardedKeys() {
        releaseAllForwardedKeys();
    }

    static boolean isMouseEvent(MotionEvent event) {
        int source = event.getSource();
        if (event.getPointerCount() == 0)
            return false;
        int toolType = event.getToolType(Math.min(event.getActionIndex(),
                event.getPointerCount() - 1));
        // Pens are sent through the tablet protocol before this mouse/touch split.
        if (toolType == MotionEvent.TOOL_TYPE_STYLUS
                || toolType == MotionEvent.TOOL_TYPE_ERASER)
            return false;
        if ((source & InputDevice.SOURCE_TOUCHSCREEN) == InputDevice.SOURCE_TOUCHSCREEN)
            return false;
        if ((source & InputDevice.SOURCE_MOUSE) != InputDevice.SOURCE_MOUSE)
            return false;
        return toolType == MotionEvent.TOOL_TYPE_MOUSE
            || toolType == MotionEvent.TOOL_TYPE_FINGER;
    }

    private boolean isMouseKeyEvent(KeyEvent event) {
        return event.isFromSource(InputDevice.SOURCE_MOUSE)
                || event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE);
    }

    private boolean usesExtendedPointer() {
        return extendedDisplays != null && extendedDisplays.usesRelativePointer();
    }

    private boolean handleMouseEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (projecting()) {
            if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_DOWN)
                projection.acceptMouse(event);
            updateMouseButtonStateFromEvent(event);
            return true;
        }
        if (usesExtendedPointer()) {
            if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_DOWN)
                extendedMouse.accept(event);
            if (action == MotionEvent.ACTION_CANCEL) {
                extendedMouse.reset();
                releaseAllMouseButtons();
            } else {
                updateMouseButtonStateFromEvent(event);
            }
            return true;
        }
        extendedMouse.reset();
        float dx = 0f;
        float dy = 0f;
        
        float nativeX, nativeY;
        if (autoStretch) {
            float scaleX = (customScreenWidth > 0 && viewWidth > 0) ? 
                       (float)customScreenWidth / viewWidth : 1.0f;
            float scaleY = (customScreenHeight > 0 && viewHeight > 0) ? 
                       (float)customScreenHeight / viewHeight : 1.0f;
            nativeX = event.getX() * scaleX;
            nativeY = event.getY() * scaleY;
            if (event.getHistorySize() > 0) {
                int last = event.getHistorySize() - 1;
                dx = (event.getX() - event.getHistoricalX(0, last))*scaleX;
                dy = (event.getY() - event.getHistoricalY(0, last))*scaleY;
            }
        } else {
            nativeX = (event.getX() - surfaceOffsetX) / surfaceScale;
            nativeY = (event.getY() - surfaceOffsetY) / surfaceScale;
            if (event.getHistorySize() > 0) {
                int last = event.getHistorySize() - 1;
                dx = (event.getX() - event.getHistoricalX(0, last)) / surfaceScale;
                dy = (event.getY() - event.getHistoricalY(0, last)) / surfaceScale;
            }
        }
        if (Float.isFinite(event.getX()) && Float.isFinite(event.getY())) {
            pointerX = event.getX();
            pointerY = event.getY();
            ensurePointerPosition();
        }
        mNative.sendMouseMotion(nativeX, nativeY, dx, dy);

        updateMouseButtonStateFromEvent(event);
        return true;
    }

    private boolean handleTouchpadScroll(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_MOVE) {
            float scrollX = event.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE);
            float scrollY = event.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE);
            if (scrollY != 0)
                mNative.sendMouseScroll(0, scrollY);
            if (scrollX != 0)
                mNative.sendMouseScroll(1, -scrollX);
        }
        return true;
    }

    private boolean handleTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        int pointerIdx = event.getActionIndex();
        int pointerId = event.getPointerId(pointerIdx);
    
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                forwardedTouches.releaseAll();
                if (isTabletTool(event.getToolType(pointerIdx)))
                    return true;
                // fall through
            case MotionEvent.ACTION_POINTER_DOWN:
                if (isTabletTool(event.getToolType(pointerIdx)))
                    return true;
                float[] downCoords = convertToNativeCoords(event.getX(pointerIdx), event.getY(pointerIdx));
                forwardedTouches.send(0, pointerId, downCoords[0], downCoords[1]);
                forwardedTouches.frame();
                return true;
            
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
                if (isTabletTool(event.getToolType(pointerIdx)))
                    return true;
                float[] upCoords = convertToNativeCoords(event.getX(pointerIdx), event.getY(pointerIdx));
                forwardedTouches.send(1, pointerId, upCoords[0], upCoords[1]);
                if (action == MotionEvent.ACTION_UP)
                    forwardedTouches.releaseAll();
                forwardedTouches.frame();
                return true;
            
            case MotionEvent.ACTION_MOVE:
                for (int i = 0; i < event.getPointerCount(); i++) {
                    if (isTabletTool(event.getToolType(i)))
                        continue;
                    float[] moveCoords = convertToNativeCoords(event.getX(i), event.getY(i));
                    forwardedTouches.send(2, event.getPointerId(i), moveCoords[0], moveCoords[1]);
                }
                forwardedTouches.frame();
                return true;
            
            case MotionEvent.ACTION_CANCEL:
                forwardedTouches.releaseAll();
                return true;
        }
        return false;
    }
    
    private float[] convertToNativeCoords(float x, float y) {
        if (autoStretch) {
            float scaleX = (customScreenWidth > 0 && viewWidth > 0) ? 
                           (float)customScreenWidth / viewWidth : 1.0f;
            float scaleY = (customScreenHeight > 0 && viewHeight > 0) ? 
                           (float)customScreenHeight / viewHeight : 1.0f;
            return new float[]{x * scaleX, y * scaleY};
        } else {
            return new float[]{(x - surfaceOffsetX) / surfaceScale, (y - surfaceOffsetY) / surfaceScale};
        }
    }
    
}
