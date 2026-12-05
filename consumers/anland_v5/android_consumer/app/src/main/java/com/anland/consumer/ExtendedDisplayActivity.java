package com.anland.consumer;

import android.app.Activity;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.PointerIcon;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** A touch-capable external output. The primary Activity owns the session. */
public final class ExtendedDisplayActivity extends Activity implements SurfaceHolder.Callback {
    static final String EXTRA_TOKEN = "anland_external_output";
    private static final Map<Long, ExtendedDisplayController.Output> pending = new HashMap<>();
    private static final Map<Long, ExtendedDisplayActivity> active = new HashMap<>();
    private static long nextToken;

    static long register(ExtendedDisplayController.Output output) {
        long token = ++nextToken;
        pending.put(token, output);
        return token;
    }

    static void close(long token) {
        pending.remove(token);
        ExtendedDisplayActivity window = active.remove(token);
        if (window != null)
            window.finishAndRemoveTask();
    }

    static void setPreferredMode(long token, int mode) {
        ExtendedDisplayActivity window = active.get(token);
        if (window != null)
            ExternalDisplayRefreshRate.applyWindowMode(window.getWindow(), mode);
    }

    static void resetInput(long token) {
        ExtendedDisplayActivity window = active.get(token);
        if (window != null)
            window.releaseInput();
    }

    private long token;
    private ExtendedDisplayController.Output output;
    private final Set<Integer> keys = new HashSet<>();
    private int mouseButtons;
    private static final int[] MOUSE_MASK = {MotionEvent.BUTTON_PRIMARY, MotionEvent.BUTTON_SECONDARY,
            MotionEvent.BUTTON_TERTIARY, MotionEvent.BUTTON_BACK, MotionEvent.BUTTON_FORWARD};
    private static final int[] MOUSE_CODE = {0x110, 0x111, 0x112, 0x113, 0x114};

    private Native pipeline() { return output == null ? null : output.pipeline(); }

    private final RelativePointerMotion mouse = new RelativePointerMotion((x, y, dx, dy) -> {
        Native pipeline = pipeline();
        if (pipeline != null && Float.isFinite(x) && Float.isFinite(y))
            pipeline.sendMouseMotion(x, y, dx, dy);
    });

    private final TouchLedger touches = new TouchLedger(new TouchLedger.Sender() {
        @Override public void touch(int action, int id, float x, float y) {
            Native pipeline = pipeline();
            if (pipeline != null)
                pipeline.sendTouch(action, x, y, id);
        }
        @Override public void frame() {
            Native pipeline = pipeline();
            if (pipeline != null)
                pipeline.sendTouchFrame();
        }
    });

    private final TabletInput tablet = new TabletInput(frame -> {
        Native pipeline = pipeline();
        if (pipeline != null)
            pipeline.sendTabletSample(frame.toolId, frame.toolType, frame.capabilities, frame.deviceId,
                    frame.x, frame.y, frame.pressure, frame.tiltX, frame.tiltY,
                    frame.distance, frame.flags, frame.buttons, frame.timeMsec);
    });

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        token = getIntent().getLongExtra(EXTRA_TOKEN, 0);
        // Peek instead of consume: close(token) is the only release point, so a
        // configuration change can recreate this Activity and re-attach the very same
        // output instead of being refused and downgraded to a Presentation.
        ExtendedDisplayController.Output request = pending.get(token);
        if (request == null || !request.acceptsActivity() || getDisplay() == null
                || getDisplay().getDisplayId() != request.id()) {
            finishAndRemoveTask();
            if (request != null)
                request.activityLost();
            return;
        }
        output = request;
        active.put(token, this);

        getWindow().setDecorFitsSystemWindows(false);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WindowManager.LayoutParams attrs = getWindow().getAttributes();
        attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        attrs.preferredDisplayModeId = output.preferredMode();
        getWindow().setAttributes(attrs);

        SurfaceView view = new SurfaceView(this);
        view.setPointerIcon(PointerIcon.getSystemIcon(this, PointerIcon.TYPE_NULL));
        view.getHolder().addCallback(this);
        view.setOnTouchListener((v, event) -> routeMotion(event));
        view.setOnGenericMotionListener((v, event) -> routeMotion(event));
        view.setOnHoverListener((v, event) -> routeMotion(event));
        setContentView(view);
        view.post(this::hideSystemBars);
    }

    private void hideSystemBars() {
        WindowInsetsController ctrl = getWindow().getInsetsController();
        if (ctrl != null) {
            ctrl.hide(WindowInsets.Type.systemBars());
            ctrl.setSystemBarsBehavior(
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused)
            hideSystemBars();
        else
            releaseInput();
    }

    @Override public void surfaceCreated(SurfaceHolder holder) {}
    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        if (active.get(token) == this)
            output.surfaceChanged(holder.getSurface(), width, height);
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        releaseInput();
        if (active.get(token) == this)
            output.surfaceDestroyed();
    }

    @Override protected void onStop() {
        releaseInput();
        if (!isFinishing() && !isChangingConfigurations() && active.remove(token, this)) {
            finishAndRemoveTask();
            output.activityLost();
        }
        super.onStop();
    }

    @Override protected void onDestroy() {
        // Always drop the static reference, otherwise a destroyed instance lingers there
        // until the recreated one overwrites it. A configuration change recreates this
        // Activity and the new instance re-registers itself, so only a real teardown
        // reports the output as lost.
        boolean owned = active.remove(token, this);
        if (owned && !isChangingConfigurations())
            output.activityLost();
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        // Swallow system Back so gesture navigation does not finish the external Activity
        // and silently downgrade it to a non-touchable Presentation.
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        Native pipeline = pipeline();
        if (pipeline == null)
            return event.getKeyCode() == KeyEvent.KEYCODE_BACK || super.dispatchKeyEvent(event);
        if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (event.isFromSource(InputDevice.SOURCE_MOUSE)
                    || event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE)
                    || !MainActivity.isKeyboardBackKey(event))
                return true;
        }
        int key = KeyResolver.resolveEvdevCode(event.getKeyCode(), event.getScanCode(), false);
        if (key <= 0)
            return super.dispatchKeyEvent(event);
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (keys.add(key))
                pipeline.sendKey(0, key);
            return true;
        }
        if (event.getAction() == KeyEvent.ACTION_UP) {
            if (keys.remove(key))
                pipeline.sendKey(1, key);
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private boolean routeMotion(MotionEvent event) {
        Native pipeline = pipeline();
        if (pipeline == null)
            return true;
        if (event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
            releaseInput();
            return true;
        }
        int action = event.getActionMasked();
        boolean relativeMouse = event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE);
        if (relativeMouse || MainActivity.isMouseEvent(event)) {
            if (event.getPointerCount() == 1) {
                if (action == MotionEvent.ACTION_HOVER_ENTER || action == MotionEvent.ACTION_HOVER_EXIT)
                    mouse.reset();
                if (action == MotionEvent.ACTION_HOVER_ENTER || action == MotionEvent.ACTION_DOWN
                        || action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_HOVER_MOVE) {
                    if (relativeMouse) {
                        mouse.reset();
                        for (int i = 0; i < event.getHistorySize(); i++)
                            pipeline.sendRelativeMouseMotion(event.getHistoricalX(0, i),
                                    event.getHistoricalY(0, i));
                        pipeline.sendRelativeMouseMotion(event.getX(), event.getY());
                    } else {
                        mouse.accept(event);
                    }
                }
                updateMouseButtons(pipeline, MainActivity.effectiveButtonState(event));
                if (action == MotionEvent.ACTION_SCROLL) {
                    float vertical = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
                    float horizontal = event.getAxisValue(MotionEvent.AXIS_HSCROLL);
                    if (vertical != 0)
                        pipeline.sendMouseScroll(0, -vertical * 10);
                    if (horizontal != 0)
                        pipeline.sendMouseScroll(1, horizontal * 10);
                }
            }
            return true;
        }

        boolean down = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN;
        boolean up = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP;
        boolean batching = action == MotionEvent.ACTION_MOVE
                || action == MotionEvent.ACTION_HOVER_MOVE;
        for (int i = 0; i < event.getPointerCount(); i++) {
            boolean changed = i == event.getActionIndex();
            int tool = event.getToolType(i);
            if (tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER) {
                // A pen can travel between frames; commit every batched sample so the
                // stroke keeps its shape instead of only its latest endpoint.
                if (batching) {
                    for (int history = 0; history < event.getHistorySize(); history++)
                        sendTablet(event, i, history, tool, false, false);
                }
                if ((!down && !up) || changed)
                    sendTablet(event, i, -1, tool, down, up);
            } else if (action == MotionEvent.ACTION_MOVE || ((down || up) && changed)) {
                touches.send(down ? 0 : up ? 1 : 2, event.getPointerId(i), event.getX(i), event.getY(i));
            }
        }
        touches.frame();
        return true;
    }

    private void sendTablet(MotionEvent event, int pointer, int history, int tool,
                            boolean down, boolean up) {
        boolean current = history < 0;
        int action = event.getActionMasked();
        boolean hovering = action == MotionEvent.ACTION_HOVER_ENTER || action == MotionEvent.ACTION_HOVER_MOVE
                || action == MotionEvent.ACTION_HOVER_EXIT;
        int type = tool == MotionEvent.TOOL_TYPE_ERASER ? TabletInput.TOOL_ERASER : TabletInput.TOOL_PEN;
        int capabilities = MainActivity.tabletCapabilities(event);
        float pressure = MainActivity.normalizedTabletAxis(event, MotionEvent.AXIS_PRESSURE, pointer, history);
        float distance = (capabilities & TabletInput.CAP_DISTANCE) != 0
                ? MainActivity.normalizedTabletAxis(event, MotionEvent.AXIS_DISTANCE, pointer, history) : 0f;
        float tiltX = 0f;
        float tiltY = 0f;
        if ((capabilities & TabletInput.CAP_TILT) != 0) {
            float[] tilt = TabletInput.projectTilt(tabletAxis(event, MotionEvent.AXIS_TILT, pointer, history),
                    tabletAxis(event, MotionEvent.AXIS_ORIENTATION, pointer, history));
            tiltX = tilt[0];
            tiltY = tilt[1];
        }
        int tip = down ? TabletInput.TIP_STATE_DOWN : up || hovering
                ? TabletInput.TIP_STATE_UP : TabletInput.TIP_STATE_UNKNOWN;
        tablet.update(new TabletInput.Sample(event.getDeviceId(), event.getPointerId(pointer), type,
                capabilities,
                current ? event.getX(pointer) : event.getHistoricalX(pointer, history),
                current ? event.getY(pointer) : event.getHistoricalY(pointer, history),
                pressure, tiltX, tiltY, distance, action != MotionEvent.ACTION_HOVER_EXIT,
                !hovering && !up && (down || pressure > 0), tip, false, MainActivity.tabletButtons(event),
                current ? event.getEventTime() : event.getHistoricalEventTime(history)));
    }

    private static float tabletAxis(MotionEvent event, int axis, int pointer, int history) {
        return history < 0 ? event.getAxisValue(axis, pointer)
                : event.getHistoricalAxisValue(axis, pointer, history);
    }

    private void updateMouseButtons(Native pipeline, int current) {
        for (int i = 0; i < MOUSE_MASK.length; i++) {
            if (((mouseButtons ^ current) & MOUSE_MASK[i]) != 0)
                pipeline.sendMouseButton(MOUSE_CODE[i], (current & MOUSE_MASK[i]) != 0);
        }
        mouseButtons = current;
    }

    private void releaseInput() {
        mouse.reset();
        Native pipeline = pipeline();
        if (pipeline != null) {
            for (int key : keys)
                pipeline.sendKey(1, key);
            updateMouseButtons(pipeline, 0);
        }
        keys.clear();
        mouseButtons = 0;
        touches.releaseAll();
        tablet.cancelAll(SystemClock.uptimeMillis());
    }
}
