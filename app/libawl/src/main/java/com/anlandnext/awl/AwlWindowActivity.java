package com.anlandnext.awl;

import android.app.Activity;
import android.hardware.display.DisplayManager;
import android.view.Display;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.PointerIcon;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.CompletionInfo;
import android.view.inputmethod.CorrectionInfo;
import android.view.inputmethod.CursorAnchorInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.view.inputmethod.SurroundingText;
import android.view.inputmethod.TextAttribute;
import android.widget.EditText;
import android.widget.FrameLayout;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One wayland window = one Activity instance (id passed as extra), running
 * INSIDE the consuming app: the Android window/task identity, process, uid
 * and binder credentials are the third-party app's — the anland host APK
 * takes no part. The Surface is reported to the daemon over binder (the
 * daemon holds the rendering resources and renders straight into this
 * window; its uid pass accepts the report because the wayland connection
 * came from {@link Awl#getWaylandFd} under the same uid).
 *
 * Lifecycle (single-attach model: this side only reports facts, all
 * decisions live in the daemon):
 *   onPause → PAUSE(id,host): daemon full detach (minimize: the wayland
 *   window stays alive); onResume / surfaceChanged → re-send SURFACE to
 *   re-attach (the daemon evicts the previous holder).
 *   Killed-from-recents / swiped away = minimize-and-keep-alive (onPause +
 *   binder death already cover it, no onDestroy report).
 *   The window is closed via Awl.closeWindow (daemon T_CLOSE). Client
 *   closed its own window / evicted by a newer instance → daemon ctrl
 *   C_CLOSE → finish.
 *
 * IME bridge (text-input protocol ↔ Android IME): hidden EditText display
 * side + a full InputConnection table bridged to the text-input protocol
 * over binder; the daemon pushes the client's editor state.
 */
public class AwlWindowActivity extends Activity {
    private static final String TAG = "anland-awlwin";
    private static final ConcurrentHashMap<Long, AwlWindowActivity> LIVE = new ConcurrentHashMap<>();

    /** Control-channel descriptor (daemon AIBinder_Class_define "anland.ICtrl") */
    private static final String CTRL_DESC = "anland.ICtrl";
    /** daemon → Activity command codes */
    private static final int C_CLOSE = 1;      /* wayland window destroyed → exit */
    private static final int C_TITLE = 2;      /* (title:string16) title update → Recents label */
    private static final int C_IME_SHOW = 3;   /* (hint purpose:i32) text field focused → show soft keyboard */
    private static final int C_IME_HIDE = 4;   /* () text field unfocused → hide soft keyboard */
    private static final int C_IME_STATE = 5;  /* (hint purpose cursor anchor cx cy cw ch flags
                                                  + text:string16) editor state snapshot */
    private static final int C_CLIP_WRITE = 6; /* (text:string16) wl set_selection → write
                                                  the Android clipboard (empty = clear) */
    private static final int C_CAPTURE = 7;    /* (mode x y w h:i32×5) pointer-constraints
                                                  state sync (zwp lock/confine):
                                                  mode = 1 confine / 2 lock →
                                                  requestPointerCapture
                                                  (x,y,w,h = confine region
                                                  in view px, zeros = whole
                                                  window), 0 → release;
                                                  re-sent on set_region and
                                                  re-attach */
    private static final int C_CURSOR = 8;     /* (hidden:i32) wl client took over the
                                                  cursor (image composited by the
                                                  daemon renderer on top of the
                                                  window, or NULL = invisible)
                                                  → hide the Android pointer; 0 → restore */
    private static final int C_KEEPON = 9;     /* (on:i32) zwp_idle_inhibit_manager_v1
                                                  aggregate flipped: 1 →
                                                  FLAG_KEEP_SCREEN_ON, 0 → clear;
                                                  re-sent on re-attach */
    private static final int C_ICON = 10;      /* (has:i32) toplevel icon applied/reset
                                                  → re-fetch the pixels and re-apply
                                                  the task description */
    private static final int STATE_RESET = 0x1;   /* v1 reset → clear composing state + restartInput */
    private static final int CAPTURE_NONE = 0;
    private static final int CAPTURE_CONFINE = 1;
    private static final int CAPTURE_LOCK = 2;

    /** Unique Activity instance id (trailing host field of SURFACE/PAUSE: daemon eviction criterion) */
    private static final AtomicLong HOST_SEQ = new AtomicLong();

    private long id = -1;   /* -1 = unbound (bindWindowId's firstBind test; a plain long would read 0 = "bound to window 0") */
    private long host;
    private SurfaceView sv;
    private int[] svOffset = new int[2];
    private FrameLayout root;
    private EditText hiddenInput;
    private InputMethodManager imm;
    private CtrlBinder ctrl;
    private boolean audioResumed;
    private int lastW, lastH;
    private int lastImeMargin = -1;
    private boolean attached;
    private boolean refreshListening;
    private boolean finishingByGone;   /* client closed the window / evicted, nothing left to report */
    private boolean deathLinked;       /* daemon death monitoring attached */
    private String taskTitle;          /* last known client title (Recents label) */
    private android.graphics.Bitmap taskIcon;   /* last fetched toplevel icon */

    /* ---- Clipboard bridge (static shared = consistent across windows,
     *      single process) ----
     * lastClipWritten: text we wrote via C_CLIP_WRITE — setPrimaryClip fires
     * the listener too, so compare-and-suppress the echo push (otherwise
     * wl↔Android loops forever).
     * lastClipPushed:  text last pushed to the daemon (repeated focus changes
     * don't re-push). */
    private static String sLastClipWritten;
    private static String sLastClipPushed;
    private ClipboardManager clipMgr;

    /* ---- IME state (pushed by daemon ctrl + written by InputConnection; all on the UI thread) ---- */

    private String surText = "";        /* client surrounding (no preedit) */
    private int surCursor, surAnchor;   /* char indices into surText */
    private int imeHint, imePurpose;    /* zwp_text_input content type */
    private final int[] imeRect = new int[4];   /* cursor rect (surface coords) */
    private boolean imeWanted;          /* input wanted (kept across detach, basis for reopening) */
    private String compText = "";       /* mirror of the preedit we sent (inserted at surCursor) */
    private int compCursor;             /* char cursor inside the preedit */

    /* Consumer hosting hooks (Awl.attachWindow(ctx, win, HostCallbacks)):
     * fetched once per instance below; null = started by the daemon /
     * attached without hooks. Fired on the main thread inside the matching
     * lifecycle method; consumer exceptions are contained (logged, never
     * propagated into the host). */
    private Awl.HostCallbacks hostCbs;
    private Awl.WlWindow hostWin;

    private interface HostFire {
        void fire(Awl.HostCallbacks cbs, Awl.WlWindow win, Activity activity);
    }

    private void fireHost(HostFire f) {
        if (hostCbs != null) {
            try {
                f.fire(hostCbs, hostWin, this);
            } catch (Throwable t) {
                Log.e(TAG, "host lifecycle callback threw", t);
            }
        }
    }

    /** Window events while resumed: a sibling window of this app destroyed
     *  (its Activity paused, ctrl already torn down at detach) → finish that
     *  instance; own window's destroy also arrives over ctrl (C_CLOSE) —
     *  finishById is id-addressed and finish()-guarded, double delivery is
     *  harmless. */
    private final Awl.Callback winEvents = new Awl.Callback() {
        @Override public void onWindowCreated(long wid, String title) { }
        @Override public void onWindowAttached(long wid) { }
        @Override public void onWindowDetached(long wid) { }
        @Override public void onWindowDestroyed(long wid) { finishById(wid); }
    };

    /**
     * Local end of the control channel: reported to the daemon with SURFACE —
     * it is both the death token (app killed → the daemon's binder death
     * detaches automatically) and the endpoint the daemon sends commands to
     * (CLOSE / IME).
     */
    class CtrlBinder extends Binder {
        final AwlCamera camera = new AwlCamera(AwlWindowActivity.this);
        final AwlAudio audio = new AwlAudio(AwlWindowActivity.this);
        final AwlAnw anw = new AwlAnw(AwlWindowActivity.this);
        CtrlBinder() {
            /* Publish the descriptor: the daemon's libbinder_ndk
             * AIBinder_associateClass() queries it (INTERFACE_TRANSACTION)
             * and AIBinder_prepareTransaction() refuses any transaction on a
             * mismatch. */
            attachInterface(null, CTRL_DESC);
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws android.os.RemoteException {
            if (code < FIRST_CALL_TRANSACTION || code > LAST_CALL_TRANSACTION)
                return super.onTransact(code, data, reply, flags);   /* INTERFACE_TRANSACTION / PING / DUMP: no interface token in the parcel */
            try {
                data.enforceInterface(CTRL_DESC);
            } catch (Exception e) {
                return false;   /* descriptor mismatch (not from the daemon) — reject */
            }
            if (code == 11 || code == 12 || code == 16) {
                if (Binder.getCallingUid() != 0 || reply == null) return false;
                long identity = Binder.clearCallingIdentity();
                try { if (code == 11) audio.transact(data, reply); else if (code == 12) camera.transact(data, reply); else anw.transact(data, reply); }
                finally { Binder.restoreCallingIdentity(identity); }
                return true;
            }
            if (code == 14) {
                if (Binder.getCallingUid() != 0) return false;
                long revision = Integer.toUnsignedLong(data.readInt()) | ((long)data.readInt() << 32);
                int serial = data.readInt(); String json = data.readString();
                runOnUiThread(() -> { if (ctrl == this) configureExtraKeys(revision, serial, json); });
                return true;
            }
            if (code == 13) {
                if (Binder.getCallingUid() != 0) return false;
                final boolean on = data.readInt() != 0;
                runOnUiThread(() -> { if (ctrl == this) setVirtualTouchpad(on); });
                return true;
            }
            if (code == C_CLOSE) {
                audio.setActive(false); camera.setActive(false); anw.setActive(false);
                Log.i(TAG, "win " + id + ": CLOSE via ctrl channel");
                finishingByGone = true;
                runOnUiThread(() -> finishAndDropTask());
                return true;
            }
            if (code == C_TITLE) {
                String t = data.readString();
                if (t != null && !t.isEmpty()) {
                    taskTitle = t;
                    runOnUiThread(() -> applyTaskDescription());
                }
                return true;
            }
            if (code == C_IME_SHOW) {
                int hint = data.readInt();
                int purpose = data.readInt();
                runOnUiThread(() -> onImeShow(hint, purpose));
                return true;
            }
            if (code == C_IME_HIDE) {
                runOnUiThread(this::onImeHideCmd);
                return true;
            }
            if (code == C_IME_STATE) {
                int hint = data.readInt(), purpose = data.readInt();
                int curB = data.readInt(), ancB = data.readInt();
                int cx = data.readInt(), cy = data.readInt();
                int cw = data.readInt(), ch = data.readInt();
                int fl = data.readInt();
                String text = data.readString();
                runOnUiThread(() -> onImeState(text, curB, ancB, hint, purpose,
                                              cx, cy, cw, ch, fl));
                return true;
            }
            if (code == C_CLIP_WRITE) {
                String t = data.readString();
                final String text = t == null ? "" : t;
                runOnUiThread(() -> writeClipboard(text));
                return true;
            }
            if (code == C_CAPTURE) {
                final int mode = data.readInt();
                final int rx = data.readInt(), ry = data.readInt();
                final int rw = data.readInt(), rh = data.readInt();
                runOnUiThread(() -> setPointerCaptureMode(mode, rx, ry, rw, rh));
                return true;
            }
            if (code == C_CURSOR) {
                final boolean hidden = data.readInt() != 0;
                runOnUiThread(() -> setPointerHidden(hidden));
                return true;
            }
            if (code == C_KEEPON) {
                final boolean on = data.readInt() != 0;
                runOnUiThread(() -> applyKeepOn(on));
                return true;
            }
            if (code == C_ICON) {
                data.readInt();   /* has flag — always re-fetch (reset ⇒ fetch returns none) */
                applyTaskIconAsync();
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }

        private void onImeHideCmd() {
            onImeHide();
        }
    }

    /** Daemon (peer of the long-lived binder connection) death → this window
     *  lost its host, exit */
    private final IBinder.DeathRecipient daemonDeath = new IBinder.DeathRecipient() {
        @Override
        public void binderDied() {
            Log.e(TAG, "win " + id + ": daemon gone (binder death) -> finish");
            AwlCamera.peerGone();
            if (ctrl != null) { ctrl.audio.setActive(false); ctrl.camera.setActive(false); ctrl.anw.setActive(false); }
            finishingByGone = true;   /* DETACH has nowhere to go now */
            /* the wl-side selection died with the daemon — clear the push
             * bookkeeping; once a new daemon is up, the focused window
             * re-pushes the current clipboard */
            sLastClipPushed = null;
            sLastClipWritten = null;
            runOnUiThread(() -> finishAndDropTask());
        }
    };

    /** Leave for good, Recents card included. Every finish of this host
     *  means its window cannot be shown again (client quit, daemon dead,
     *  SURFACE rejected at onCreate/onResume re-attach, no id): a card left
     *  behind would relaunch onto a dead window id and exit at once. The
     *  removal is explicit rather than left to the manifest's
     *  autoRemoveFromRecents — that flag is evaluated at Task.setIntent
     *  time, so a task created before it existed, or re-entered without a
     *  setIntent re-evaluation, still carries autoRemoveRecents=false and
     *  a plain finish() would retain it. finishAndRemoveTask on the task's
     *  root activity removes the task (ActivityClientController:
     *  FINISH_TASK_WITH_ROOT_ACTIVITY → removeTask(REMOVE_FROM_RECENTS)). */
    private void finishAndDropTask() {
        if (!isFinishing()) finishAndRemoveTask();
    }

    public static void finishById(long id) {
        AwlWindowActivity a = LIVE.get(id);
        if (a != null) {
            if (a.ctrl != null) { a.ctrl.audio.setActive(false); a.ctrl.camera.setActive(false); a.ctrl.anw.setActive(false); }
            a.finishingByGone = true;
            a.finishAndDropTask();
            Log.i(TAG, "win " + id + " finished (client gone)");
        }
    }

    /** Same, plus a Recents sweep for a host whose PROCESS is already gone
     *  (LMK / force-stop while the window lived on in the daemon): there is
     *  no instance to finish, yet the task — root ActivityRecord, no process
     *  — still sits in Recents and would relaunch onto a dead window id.
     *  The manifest's autoRemoveFromRecents only fires on finish(), so the
     *  task whose base intent carries this window's URI is removed by hand.
     *  For the host APK's WINDOW_GONE receiver: a component broadcast, so
     *  it has a Context and is delivered even with the app process dead. */
    public static void finishById(android.content.Context ctx, long id) {
        finishById(id);
        removeTaskById(ctx, id);
    }

    private static void removeTaskById(android.content.Context ctx, long id) {
        if (ctx == null || id < 0) return;
        android.app.ActivityManager am =
                ctx.getSystemService(android.app.ActivityManager.class);
        if (am == null) return;
        final String uri = "anland://win/" + id;   /* Awl.attachWindow / daemon am start -d */
        try {
            for (android.app.ActivityManager.AppTask t : am.getAppTasks()) {
                android.app.ActivityManager.RecentTaskInfo ti = t.getTaskInfo();
                android.content.Intent base = ti != null ? ti.baseIntent : null;
                if (base == null || base.getData() == null) continue;
                if (!uri.equals(base.getData().toString())) continue;
                t.finishAndRemoveTask();
                Log.i(TAG, "win " + id + " task removed from recents (no live host)");
            }
        } catch (Exception e) {
            Log.w(TAG, "win " + id + ": recents sweep failed", e);
        }
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        /* defensive id switch when documentLaunchMode reuses this instance for the same data URI */
        long nid = intent.getLongExtra("id", id);
        if (nid != id)
            bindWindowId(nid, intent.getStringExtra("title"), null, true);
    }

    /* ---- window binding ----
     * Everything id-dependent. Two entry flavors:
     *   fromRegistry  onCreate/onNewIntent (attachWindow / daemon am-start):
     *                 hooks come from Awl's attach registry (hostEntry)
     *   explicit      subclass late binding (hostWindow): hooks given inline
     * A re-bind to a different window switches cleanly (the onNewIntent
     * defensive path); firstBind additionally arms the daemon-death watch. */
    private void bindWindowId(long newId, String title, Awl.HostCallbacks cbs,
                              boolean fromRegistry) {
        if (newId == id || newId < 0) return;
        clearExtraKeys();
        keyboardRevision = 0;
        setVirtualTouchpad(false);
        virtualX = virtualY = Float.NaN;
        stopRefreshListener();
        boolean firstBind = id < 0;
        if (ctrl != null) { ctrl.audio.setActive(false); ctrl.camera.ownerGone(); ctrl.anw.close(); }
        if (!firstBind) {   /* switching away from a bound window */
            if (attached) AwlClient.pause(id, host);   /* daemon detaches the old id */
            setPointerCaptureMode(CAPTURE_NONE, 0, 0, 0, 0);   /* the old window's constraint does not carry over */
            LIVE.remove(id);
            attached = false;
        }
        id = newId;
        host = HOST_SEQ.incrementAndGet();
        ctrl = new CtrlBinder();
        ctrl.audio.setActive(audioResumed);
        ctrl.camera.setActive(audioResumed);
        ctrl.anw.setActive(audioResumed);
        /* lastW/H keep the surface size (an Android-window property, not a
         * wayland-window one): if surfaceChanged already fired while awaiting,
         * they are exactly what the catch-up below needs — resetting them
         * would deadlock the late bind (no further surfaceChanged comes for
         * an unchanged size) */
        surText = ""; surCursor = surAnchor = 0;
        compText = ""; compCursor = 0;
        imeWanted = false;
        LIVE.put(id, this);

        if (fromRegistry) {
            Awl.hostArrived(id);
            Awl.HostEntry he = Awl.hostEntry(id);
            hostCbs = he != null ? he.cbs : null;
            hostWin = he != null ? he.win : null;
        } else {
            hostWin = new Awl.WlWindow(id, true, title);
            hostCbs = cbs;
        }

        /* Recents shows the wayland window's real title (the UI itself has no title bar, only the task label) */
        if (title != null && !title.isEmpty()) {
            taskTitle = title;
            applyTaskDescription();
        }

        if (firstBind) {
            /* Long-lived binder death monitoring: daemon gone (module restart / killed) → exit, no dead windows left behind */
            deathLinked = AwlClient.monitorDeath(daemonDeath);
            if (!deathLinked && !AwlClient.available()) {
                Log.e(TAG, "win " + id + ": daemon unreachable -> finish");
                finishAndDropTask();
                return;
            }
        } else {
            Log.i(TAG, "win re-bound to id=" + id);
        }

        /* the surface may already be up (late binding: UI was built while
         * awaiting, surfaceChanged recorded its size) — report it now;
         * hosting then proceeds exactly like the started-with-id path */
        if (!attached && lastW > 0 && sv != null
                && sv.getHolder().getSurface() != null
                && sv.getHolder().getSurface().isValid())
            sendSurface(sv.getHolder(), lastW, lastH);

        fireHost((c2, w2, a2) -> c2.onHostCreate(w2, a2));
    }

    /** Subclass opt-in for LATE BINDING: return true to keep this activity
     *  alive when started WITHOUT a window id — the subclass then starts its
     *  wayland app (onCreate) and calls {@link #hostWindow} when the window
     *  appears (e.g. from {@link Awl.Callback#onWindowCreated}). super cannot
     *  be deferred until then (the platform lifecycle waits for no async
     *  event) — the bind happens inside the library instead, and hosting
     *  proceeds identically afterwards. Default false keeps the legacy
     *  behavior (no id → finish at once). */
    protected boolean onAwaitWindow() { return false; }

    /** Late-bind the hosted window (await mode only; main thread): bind THIS
     *  activity to the window — task/identity = your app — install the
     *  hosting callbacks (null = none) and, if the surface is already up,
     *  report it to the daemon immediately. */
    protected final void hostWindow(long windowId, String title, Awl.HostCallbacks cbs) {
        bindWindowId(windowId, title, cbs, false);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        /* the manifest theme belongs to THIS class's declaration — a SUBCLASS
         * declared without a theme falls back to the app default (title bar
         * and all). Kill the title programmatically so subclasses inherit
         * the chrome-free look with zero manifest work. */
        try {
            requestWindowFeature(Window.FEATURE_NO_TITLE);
        } catch (Exception e) {
            Log.w(TAG, "FEATURE_NO_TITLE (content already set by a subclass?)", e);
        }
        imm = getSystemService(InputMethodManager.class);
        clipMgr = getSystemService(ClipboardManager.class);

        /* Local, NOT the field: bindWindowId's first line is
         * `if (newId == id) return;` — pre-assigning the field made the bind a
         * no-op for every daemon/attachWindow-started instance (no ctrl, no
         * death token, no LIVE entry, host=0 → SURFACE attached without a
         * ctrl channel, so C_CLOSE / WINDOW_GONE could never finish it; the
         * window stayed on its last frame after the client quit). */
        long startId = getIntent().getLongExtra("id", -1);
        if (startId >= 0) {
            bindWindowId(startId, getIntent().getStringExtra("title"), null, true);
        } else if (onAwaitWindow()) {
            /* awaiting mode: no daemon-death watch yet (armed at first bind);
             * but with the daemon GONE there is nothing to wait for */
            if (!AwlClient.available()) {
                Log.e(TAG, "await: daemon unreachable -> finish");
                finishAndDropTask();
                return;
            }
            Log.i(TAG, "awaiting a wayland window (unbound)");
        } else {
            finishAndDropTask();   /* started without a window id: nothing to host, nothing to resume */
            return;
        }

        sv = new SurfaceView(this);
        sv.getHolder().setFormat(android.graphics.PixelFormat.RGBX_8888);
        sv.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) { }
            @Override public void surfaceChanged(SurfaceHolder holder, int format,
                                                 int width, int height) {
                sv.getLocationInWindow(svOffset);
                if (id < 0) {
                    /* still awaiting: remember the surface, report after bind */
                    Log.i(TAG, "awaiting: surface ready " + width + "x" + height);
                    lastW = width;
                    lastH = height;
                    return;
                }
                Log.i(TAG, "win " + id + " surface " + width + "x" + height);
                if (!attached)
                    sendSurface(holder, width, height);
                else if (width != lastW || height != lastH) {
                    /* window resize (rotation/split-screen/IME inset) → configure the client to follow */
                    AwlClient.resize(id, width, height);
                    lastW = width;
                    lastH = height;
                }
            }
            @Override public void surfaceDestroyed(SurfaceHolder holder) {
                /* the daemon already detached at PAUSE; here we only clear the fact flag */
                attached = false;
                stopRefreshListener();
            }
        });

        initHiddenInput();

        /* freeform windows report the bottom resize bar as a content inset;
         * with decor-fits enabled the DecorView pads the content up and the
         * bar strip exposes the black window background. Take over inset
         * handling so the surface draws under the bar. */
        if (android.os.Build.VERSION.SDK_INT >= 30)
            getWindow().setDecorFitsSystemWindows(false);

        root = new FrameLayout(this);
        root.setFitsSystemWindows(false);
        root.addView(sv, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        root.addView(hiddenInput, new FrameLayout.LayoutParams(1, 1));
        /* IME inset: in inset mode the surface yields (client reflows); in overlay mode the keyboard floats above */
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            applyImeInset(insets);
            return insets;
        });
        root.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> {
            if (b-t != ob-ot) applyKeyboardLayout();
        });
        setContentView(root);

        getSharedPreferences("awl",MODE_PRIVATE).registerOnSharedPreferenceChangeListener(keyboardSettings);
        setupFullscreen();   /* immersive */
    }

    FrameLayout anwRoot() { return root; }

    /* Immersive fullscreen: hide status bar + navigation bar, swipe-revealed
     * as transient overlays, extend into the display cutout area. */
    private void setupFullscreen() {
        android.view.WindowInsetsController ic = getWindow().getInsetsController();
        if (ic != null) {
            ic.hide(android.view.WindowInsets.Type.statusBars()
                  | android.view.WindowInsets.Type.navigationBars());
            ic.setSystemBarsBehavior(
                android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
        getWindow().getAttributes().layoutInDisplayCutoutMode =
            android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
    }

    /** Recents entry: last known client title + last fetched toplevel icon.
     *  TaskDescription is atomic — every label update must re-carry the icon
     *  or it is silently dropped. */
    private void applyTaskDescription() {
        if (taskTitle == null && taskIcon == null) return;
        android.app.ActivityManager.TaskDescription td = taskIcon != null
                ? new android.app.ActivityManager.TaskDescription(taskTitle, taskIcon)
                : new android.app.ActivityManager.TaskDescription(taskTitle);
        setTaskDescription(td);
    }

    /** Pull the daemon's stored toplevel icon (xdg-toplevel-icon-v1 pixels)
     *  off the UI thread, then swap the task description. */
    private void applyTaskIconAsync() {
        final long fid = id;
        new Thread(() -> {
            int[] wh = new int[2];
            byte[] px = AwlClient.icon(fid, wh);
            android.graphics.Bitmap bmp = null;
            if (px != null && wh[0] > 0 && wh[1] > 0) {
                try {
                    bmp = android.graphics.Bitmap.createBitmap(
                            wh[0], wh[1], android.graphics.Bitmap.Config.ARGB_8888);
                    bmp.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(px));
                } catch (Exception e) {
                    Log.w(TAG, "toplevel icon decode failed", e);
                    bmp = null;
                }
            }
            final android.graphics.Bitmap fb = bmp;
            runOnUiThread(() -> { taskIcon = fb; applyTaskDescription(); });
        }, "awl-icon").start();
    }

    /** Report the Surface to the daemon (shared by first attach / resume re-attach).
     *  rc != 0 (service gone / window missing / attach failed / uid rejected)
     *  → exit AND drop the Recents card: a rejected attach is exactly the
     *  "window id no longer exists" case (client quit while this host was
     *  paused or its process dead, daemon restarted, stale card tapped) —
     *  no placeholder instance and no dead card left behind */
    private void sendSurface(SurfaceHolder holder, int w, int h) {
        int rc = AwlClient.surface(id, w, h, holder.getSurface(), ctrl, host);
        attached = rc == 0;
        lastW = w;
        lastH = h;
        if (!attached) {
            Log.e(TAG, "win " + id + " surface binder rc=" + rc + " -> finish + remove task");
            finishAndDropTask();
            return;
        }
        syncRefreshListener();
        pushRefreshRate();
        applyTaskIconAsync();   /* the daemon may already hold an icon (re-attach / set before map) */
    }

    private Display refreshDisplay() {
        return android.os.Build.VERSION.SDK_INT >= 30 ? getDisplay() : getWindowManager().getDefaultDisplay();
    }
    private final DisplayManager.DisplayListener refreshListener = new DisplayManager.DisplayListener() {
        public void onDisplayAdded(int displayId) { }
        public void onDisplayRemoved(int displayId) { }
        public void onDisplayChanged(int displayId) {
            Display d = refreshDisplay();
            if (d != null && d.getDisplayId() == displayId) pushRefreshRate();
        }
    };
    private void stopRefreshListener() {
        if (!refreshListening) return;
        DisplayManager dm = getSystemService(DisplayManager.class);
        if (dm != null) dm.unregisterDisplayListener(refreshListener);
        refreshListening = false;
    }
    private void syncRefreshListener() {
        if (!attached || !audioResumed) { stopRefreshListener(); return; }
        if (refreshListening) return;
        DisplayManager dm = getSystemService(DisplayManager.class);
        if (dm == null) return;
        if (android.os.Build.VERSION.SDK_INT >= 36) {
            dm.registerDisplayListener(getMainExecutor(), DisplayManager.EVENT_TYPE_DISPLAY_CHANGED |
                    DisplayManager.EVENT_TYPE_DISPLAY_REFRESH_RATE, refreshListener);
        } else dm.registerDisplayListener(refreshListener, null);
        refreshListening = true;
    }
    private void pushRefreshRate() {
        if (!refreshListening || !attached) return;
        Display d = refreshDisplay();
        if (d == null || !d.isValid()) return;
        float hz = d.getRefreshRate();
        long mhz = Float.isFinite(hz) && hz > 0 ? Math.round((double)hz * 1000) : 0;
        AwlClient.refreshRate(id, host, mhz <= Integer.MAX_VALUE ? (int)mhz : 0);
    }

    /* ---- Clipboard bridge ----
     * Android→wl: read while focused (background reads restricted on
     * Android 10+) → T_CLIPBOARD push; three entry points — listener +
     * focus-gained + onResume (the latter two cover "listener missed the
     * change" cases such as a daemon restart). Plain-text bridge only. */

    private final ClipboardManager.OnPrimaryClipChangedListener clipListener =
            new ClipboardManager.OnPrimaryClipChangedListener() {
        @Override
        public void onPrimaryClipChanged() {
            pushClipboard();
        }
    };

    /** Read the current clipboard as text; null when absent / not coercible
     *  to text / read restricted. Any item is coerced (coerceToText handles
     *  HTML/URI/Intent items). */
    private String readClipText() {
        if (clipMgr == null) return null;
        try {
            ClipData cd = clipMgr.getPrimaryClip();
            if (cd == null || cd.getItemCount() == 0) return null;
            ClipDescription d = cd.getDescription();
            if (d != null && d.hasMimeType("image/*") && !d.hasMimeType("text/*"))
                return null;   /* pure image clip: nothing to bridge */
            CharSequence cs = cd.getItemAt(0).coerceToText(this);
            if (cs == null || cs.length() == 0) return null;
            return cs.toString();
        } catch (SecurityException e) {
            Log.w(TAG, "win " + id + ": clipboard read denied");
            return null;
        }
    }

    private void pushClipboard() {
        if (!hasWindowFocus()) return;   /* background reads restricted; re-pushed on focus-gained */
        String t = readClipText();
        if (t == null) return;
        if (t.length() > 256 * 1024) t = t.substring(0, 256 * 1024);
        if (t.equals(sLastClipWritten) || t.equals(sLastClipPushed)) return;
        sLastClipPushed = t;
        AwlClient.clipboard(id, t);
    }

    /** wl client set_selection → write the Android clipboard (UI thread; sent by daemon ctrl) */
    private void writeClipboard(String t) {
        sLastClipWritten = t;   /* record first: setPrimaryClip fires our own listener */
        if (clipMgr == null) return;
        if (t.isEmpty()) clipMgr.clearPrimaryClip();
        else clipMgr.setPrimaryClip(ClipData.newPlainText("anland", t));
    }

    /* ---- Lifecycle → control-channel reports ---- */

    @Override
    protected void onStart() {
        super.onStart();
        fireHost((cbs, win, act) -> cbs.onHostStart(win, act));
    }

    @Override
    protected void onStop() {
        fireHost((cbs, win, act) -> cbs.onHostStop(win, act));
        super.onStop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        boolean wasAttached = attached;
        audioResumed = true;
        if (ctrl != null) { ctrl.audio.setActive(true); ctrl.camera.setActive(true); ctrl.anw.setActive(true); }
        setupFullscreen();   /* the system may reset immersive mode */
        Awl.registerCallback(winEvents);
        Awl.acquire();   /* process event subscription (sibling windows dying while this one is foreground) */
        if (clipMgr != null)
            clipMgr.addPrimaryClipChangedListener(clipListener);
        /* pause without stop (quick round-trip) → the surface survived and
         * surfaceChanged won't fire again: re-sending SURFACE here is the
         * re-attach. If the surface was rebuilt, surfaceChanged handles it */
        if (!attached && lastW > 0 && sv != null
                && sv.getHolder().getSurface() != null
                && sv.getHolder().getSurface().isValid())
            sendSurface(sv.getHolder(), lastW, lastH);
        if (wasAttached) { syncRefreshListener(); pushRefreshRate(); }
        fireHost((cbs, win, act) -> cbs.onHostResume(win, act));
        Log.i(TAG, "win " + id + " RESUME");
        /* capture state is daemon-owned: the SURFACE re-attach re-pushes
         * C_CAPTURE (a persistent constraint survives the pause) */
    }

    @Override
    protected void onPause() {
        if (extraKeys != null) extraKeys.cancel();
        cancelScreenInput();
        audioResumed = false;
        stopRefreshListener();
        if (ctrl != null) { ctrl.audio.setActive(false); ctrl.camera.setActive(false); ctrl.anw.setActive(false); }
        fireHost((cbs, win, act) -> cbs.onHostPause(win, act));
        if (clipMgr != null)
            clipMgr.removePrimaryClipChangedListener(clipListener);
        setPointerCaptureMode(CAPTURE_NONE, 0, 0, 0, 0);   /* release + local mode reset (the daemon mirror survives; re-pushed on re-attach) */
        if (id >= 0) endPadStream();   /* the touchpad pointer stream may be interrupted by lifecycle: make up leave/button releases */
        /* treat as minimize: daemon full detach (rendering resources freed,
         * wayland window kept alive). Clear attached locally too —
         * onResume/surfaceChanged re-attach from there */
        AwlClient.pause(id, host);
        attached = false;
        Awl.release();
        Awl.unregisterCallback(winEvents);
        Log.i(TAG, "win " + id + " PAUSE");
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (id < 0) return;   /* awaiting: nothing to report focus for */
        if (!hasFocus) { if (extraKeys != null) extraKeys.cancel(); hardwareKeys.clear(); hardwareMeta = 0; cancelScreenInput(); endPadStream(); }
        AwlClient.focus(id, hasFocus);   /* focus notifies the wayland client (configure ACTIVATED) */
        if (hasFocus) {
            tryShowIme();        /* C_IME_SHOW may arrive before focus does (input state kept across re-attach) */
            pushClipboard();     /* daemon restart / listener missed the change → re-push while focused */
            applyPointerCapture();   /* the system broke the capture silently on focus loss — re-request (mode unchanged) */
        }
        Log.i(TAG, "win " + id + " focus=" + hasFocus);
    }

    /* ---- IME bridge ----
     * hidden-EditText display side: 1x1 invisible, disabled by default;
     * enable+focus+show when needed. The InputConnection below bridges the
     * full table (text → text-input protocol; queries ← state cache). */

    private void initHiddenInput() {
        hiddenInput = new EditText(this) {
            @Override
            public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
                super.onCreateInputConnection(outAttrs);
                int sel = editorSelStart();
                outAttrs.initialSelStart = sel;
                outAttrs.initialSelEnd = sel;
                outAttrs.initialCapsMode = TextUtils.getCapsMode(editorText(), sel,
                        TextUtils.CAP_MODE_SENTENCES | TextUtils.CAP_MODE_WORDS
                        | TextUtils.CAP_MODE_CHARACTERS);
                return new WlInputConnection(this);
            }
        };
        hiddenInput.setBackgroundColor(android.graphics.Color.TRANSPARENT);
        hiddenInput.setCursorVisible(false);
        hiddenInput.setAlpha(0f);
        hiddenInput.setEnabled(false);
        hiddenInput.setFocusable(false);
        hiddenInput.setFocusableInTouchMode(false);
        hiddenInput.setClickable(false);
        hiddenInput.setLongClickable(false);
        hiddenInput.setImeOptions(EditorInfo.IME_ACTION_GO
                | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        hiddenInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_NORMAL);
    }

    /** zwp_text_input content hint/purpose → Android InputType (keyboard layout / segmentation style) */
    private int imeInputType() {
        int t;
        switch (imePurpose) {
            case 2: case 3: case 10: case 11: case 12:   /* digits number date time datetime */
                t = InputType.TYPE_CLASS_NUMBER; break;
            case 9:                                      /* pin */
                t = InputType.TYPE_CLASS_NUMBER
                        | InputType.TYPE_NUMBER_VARIATION_PASSWORD; break;
            case 4:
                t = InputType.TYPE_CLASS_PHONE; break;
            case 5:
                t = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI; break;
            case 6:
                t = InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS; break;
            case 7:
                t = InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_VARIATION_PERSON_NAME; break;
            case 8:                                      /* password */
                t = InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_VARIATION_PASSWORD; break;
            default:
                t = InputType.TYPE_CLASS_TEXT; break;
        }
        if ((imeHint & 0x200) != 0) t |= InputType.TYPE_TEXT_FLAG_MULTI_LINE;
        if ((imeHint & 0x1) != 0) t |= InputType.TYPE_TEXT_FLAG_AUTO_COMPLETE;
        if ((imeHint & 0x2) != 0) t |= InputType.TYPE_TEXT_FLAG_AUTO_CORRECT;
        if ((imeHint & 0x4) != 0) t |= InputType.TYPE_TEXT_FLAG_CAP_SENTENCES;
        if ((imeHint & 0x10) != 0) t |= InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS;
        if ((imeHint & 0x40) != 0
                && (t & InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT
                && imePurpose != 8)
            t = (t & ~InputType.TYPE_MASK_VARIATION)
                | InputType.TYPE_TEXT_VARIATION_PASSWORD;   /* hidden_text */
        return t;
    }

    /** IME display mode: 0 = inset (surface yields), 1 = overlay (floating above) */
    private boolean imeOverlayMode() {
        return keyboardImeMode != null ? keyboardImeMode : getSharedPreferences("awl", MODE_PRIVATE).getInt("ime_mode", 0) != 0;
    }

    private void applyImeInset(WindowInsets insets) {
        imeBottom = insets.getInsets(WindowInsets.Type.ime()).bottom;
        applyKeyboardLayout();
    }

    private final android.content.SharedPreferences.OnSharedPreferenceChangeListener keyboardSettings =
        (preferences,key) -> { if("ime_mode".equals(key))runOnUiThread(this::applyKeyboardLayout); };
    private AwlExtraKeys extraKeys;
    private Boolean keyboardImeMode;
    private long keyboardRevision;
    private int imeBottom;
    private boolean barTouchOwned;
    private final android.util.SparseBooleanArray hardwareKeys = new android.util.SparseBooleanArray();
    private int hardwareMeta;

    private void clearExtraKeys() {
        if (extraKeys != null) { extraKeys.cancel(); if(root != null)root.removeView(extraKeys); extraKeys=null; }
        keyboardImeMode=null;
        applyKeyboardLayout();
    }
    private void configureExtraKeys(long revision, int serial, String json) {
        if (revision <= keyboardRevision || root == null) return;
        try {
            org.json.JSONObject config = new org.json.JSONObject(json);
            org.json.JSONObject bar = config.optJSONObject("bar");
            AwlExtraKeys next = bar == null ? null : new AwlExtraKeys(this, bar, new AwlExtraKeys.Output() {
                public void key(int code, int[] modifiers) { if(hasWindowFocus())sendExtraKey(code,modifiers); }
                public void text(String text,int mods) { if(hasWindowFocus())AwlClient.virtualKey(id,host,revision,0,mods,text); }
                public void customKey(int keyId) { if(hasWindowFocus())AwlClient.virtualKey(id,host,revision,1,keyId,""); }
                public void keyboard() {
                    if(!hasWindowFocus() || !imeWanted || imm == null)return;
                    WindowInsets insets=root.getRootWindowInsets();
                    if(insets!=null && insets.isVisible(WindowInsets.Type.ime()))imm.hideSoftInputFromWindow(hiddenInput.getWindowToken(),0);
                    else tryShowIme();
                }
            });
            clearExtraKeys(); extraKeys=next;keyboardRevision=revision;
            keyboardImeMode=config.has("ime_mode")?config.getString("ime_mode").equals("overlay"):null;
            if(next!=null)root.addView(next,new FrameLayout.LayoutParams(-1,next.desiredHeight,android.view.Gravity.BOTTOM));
            applyKeyboardLayout();
            Log.i(TAG,"win " + id + " keyboard config " + Integer.toUnsignedString(serial));
        } catch(org.json.JSONException e) { Log.e(TAG,"invalid daemon keyboard config",e); }
    }
    private void applyKeyboardLayout() {
        if(root==null||sv==null)return;
        int barHeight=extraKeys==null?0:extraKeys.desiredHeight;
        if(extraKeys!=null){
            FrameLayout.LayoutParams bar=(FrameLayout.LayoutParams)extraKeys.getLayoutParams();
            int bottom=Math.min(imeBottom,Math.max(0,root.getHeight()));
            if(bar.bottomMargin!=bottom){bar.bottomMargin=bottom;extraKeys.setLayoutParams(bar);}
        }
        int margin=extraKeys!=null&&!extraKeys.overlay?imeBottom+barHeight:imeOverlayMode()?0:imeBottom;
        margin=Math.min(margin,Math.max(0,root.getHeight()-1));
        if(margin==lastImeMargin)return;lastImeMargin=margin;
        FrameLayout.LayoutParams lp=(FrameLayout.LayoutParams)sv.getLayoutParams();lp.bottomMargin=margin;sv.setLayoutParams(lp);
    }
    private static int keyMeta(int code) {
        switch(code){case 29:case 97:return KeyEvent.META_CTRL_ON;case 42:case 54:return KeyEvent.META_SHIFT_ON;
        case 56:return KeyEvent.META_ALT_ON;case 100:return KeyEvent.META_ALT_ON|KeyEvent.META_ALT_RIGHT_ON;
        case 125:case 126:return KeyEvent.META_META_ON;default:return 0;}
    }
    private void sendExtraKey(int code,int[] modifiers) {
        int meta=hardwareMeta;
        for(int m:modifiers)meta|=keyMeta(m);
        for(int m:modifiers)if(!hardwareKeys.get(m))AwlClient.input(id,KEY,m,0,0,1,0,meta);
        boolean targetOwned=hardwareKeys.get(code);
        for(int m:modifiers)if(m==code)targetOwned=true;
        if(!targetOwned){AwlClient.input(id,KEY,code,0,0,1,0,meta);AwlClient.input(id,KEY,code,0,0,0,0,meta);}
        for(int i=modifiers.length-1;i>=0;i--){
            int m=modifiers[i];meta=hardwareMeta;
            for(int j=0;j<i;j++)meta|=keyMeta(modifiers[j]);
            if(!hardwareKeys.get(m))AwlClient.input(id,KEY,m,0,0,0,0,meta);
        }
    }
    private boolean dispatchExtraKeys(MotionEvent ev) {
        int action=ev.getActionMasked();
        int[] location=new int[2];
        if(action==MotionEvent.ACTION_DOWN){
            barTouchOwned=false;
            if(extraKeys!=null){extraKeys.getLocationInWindow(location);
                barTouchOwned=ev.getX()>=location[0] && ev.getX()<location[0]+extraKeys.getWidth()
                    && ev.getY()>=location[1] && ev.getY()<location[1]+extraKeys.getHeight();}
        }
        if(!barTouchOwned)return false;
        if(extraKeys!=null){
            extraKeys.getLocationInWindow(location);MotionEvent local=MotionEvent.obtain(ev);
            local.offsetLocation(-location[0],-location[1]);
            try{extraKeys.dispatchTouchEvent(local);}finally{local.recycle();}
        }
        if(action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL)barTouchOwned=false;
        return true;
    }

    private void onImeShow(int hint, int purpose) {
        imeWanted = true;
        if (hint != imeHint || purpose != imePurpose) {
            imeHint = hint;
            imePurpose = purpose;
            hiddenInput.setInputType(imeInputType());
        }
        tryShowIme();
    }

    /** Focus may arrive late (surfaceChanged precedes onWindowFocusChanged) → show as soon as ready */
    private void tryShowIme() {
        if (!imeWanted || !hasWindowFocus() || imm == null) {
            Log.i(TAG, "win " + id + ": ime show deferred (wanted=" + imeWanted
                    + " focus=" + hasWindowFocus() + ")");
            return;
        }
        hiddenInput.setEnabled(true);
        hiddenInput.setFocusable(true);
        hiddenInput.setFocusableInTouchMode(true);
        boolean focused = hiddenInput.requestFocus();
        /* explicit (flags=0), not SHOW_IMPLICIT: the wl client asked for the
         * panel; InputMethodService.onShowInputRequested refuses implicit
         * requests while a hard keyboard is attached. */
        boolean shown = imm.showSoftInput(hiddenInput, 0);
        Log.i(TAG, "win " + id + ": ime show requestFocus=" + focused + " showSoftInput=" + shown
                + " type=0x" + Integer.toHexString(hiddenInput.getInputType()));
    }

    private void onImeHide() {
        Log.i(TAG, "win " + id + ": ime hide");
        imeWanted = false;
        if (imm != null)
            imm.hideSoftInputFromWindow(hiddenInput.getWindowToken(), 0);
        if (hiddenInput.isEnabled()) {
            hiddenInput.clearFocus();
            hiddenInput.setFocusable(false);
            hiddenInput.setFocusableInTouchMode(false);
            hiddenInput.setEnabled(false);
        }
    }

    /** Editor state pushed by the daemon (the client's set_surrounding/cursor_rect take effect with the commit) */
    private void onImeState(String text, int curB, int ancB, int hint, int purpose,
                            int cx, int cy, int cw, int ch, int flags) {
        boolean typeChanged = hint != imeHint || purpose != imePurpose;
        surText = text == null ? "" : text;
        surCursor = Math.min(surText.length(), byteToChar(surText, curB));
        surAnchor = Math.min(surText.length(), byteToChar(surText, ancB));
        imeHint = hint;
        imePurpose = purpose;
        imeRect[0] = cx; imeRect[1] = cy; imeRect[2] = cw; imeRect[3] = ch;
        if ((flags & STATE_RESET) != 0) {
            compText = "";
            compCursor = 0;
            if (imm != null) imm.restartInput(hiddenInput);
            return;
        }
        if (typeChanged) hiddenInput.setInputType(imeInputType());
        notifyImeState();
    }

    /** Push selection/composing region/cursor anchor (IME candidate window follows the cursor, context stays in sync) */
    private void notifyImeState() {
        if (imm == null) return;
        int sel = editorSelStart();
        int candStart = -1, candEnd = -1;
        int compAt = Math.min(surCursor, surText.length());
        if (!compText.isEmpty()) {
            candStart = compAt;
            candEnd = compAt + compText.length();
        }
        imm.updateSelection(hiddenInput, sel, sel, candStart, candEnd);
        if (imeRect[2] > 0 && imeRect[3] > 0 && sv != null) {
            /* Positional parameters require a local→screen matrix
             * (CursorAnchorInfo.Builder.build throws IllegalArgumentException
             * otherwise). The daemon's rect is in surface-view pixels; the
             * IME wants screen coordinates. */
            int[] loc = new int[2];
            sv.getLocationOnScreen(loc);
            android.graphics.Matrix m = new android.graphics.Matrix();
            m.setTranslate(loc[0], loc[1]);
            CursorAnchorInfo.Builder b = new CursorAnchorInfo.Builder()
                    .setMatrix(m)
                    .setInsertionMarkerLocation(imeRect[0], imeRect[1],
                                                imeRect[1] + imeRect[3],
                                                imeRect[1] + imeRect[3],
                                                CursorAnchorInfo.FLAG_HAS_VISIBLE_REGION);
            if (!compText.isEmpty()) {
                b.setComposingText(compAt, compText);
                b.setSelectionRange(compCursor, compCursor);
            }
            try {
                imm.updateCursorAnchorInfo(hiddenInput, b.build());
            } catch (IllegalArgumentException e) {
                Log.w(TAG, "win " + id + ": cursor anchor info rejected: " + e.getMessage());
            }
        }
    }

    private void clearComposing() {
        compText = "";
        compCursor = 0;
        notifyImeState();
    }

    /* ---- Virtual editor (IME's view: surText + compText inserted at surCursor) ---- */

    private String editorText() {
        int c = Math.min(surCursor, surText.length());
        if (compText.isEmpty()) return surText;
        return surText.substring(0, c) + compText + surText.substring(c);
    }

    private int editorSelStart() {
        return Math.min(surCursor, surText.length()) + compCursor;
    }

    /** Editor index → client surrounding index (subtract the composing-length offset) */
    private int toSurroundingIndex(int editorIdx) {
        int c = Math.min(surCursor, surText.length());
        if (editorIdx <= c) return editorIdx;
        return Math.max(c, editorIdx - compText.length());
    }

    /* ---- UTF-16 ↔ UTF-8 conversion (protocol byte offsets ↔ Java char indices) ---- */

    private static int utf8Len(String s) {
        int n = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            n += cp <= 0x7F ? 1 : cp <= 0x7FF ? 2 : cp <= 0xFFFF ? 3 : 4;
            i += Character.charCount(cp);
        }
        return n;
    }

    /** Byte offset → char index (stops on a code point boundary) */
    private static int byteToChar(String s, int byteOff) {
        if (byteOff <= 0) return 0;
        int chars = 0, bytes = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            int b = cp <= 0x7F ? 1 : cp <= 0x7FF ? 2 : cp <= 0xFFFF ? 3 : 4;
            if (bytes + b > byteOff) return chars;
            bytes += b;
            int c = Character.charCount(cp);
            chars += c;
            i += c;
        }
        return chars;
    }

    /** Preedit cursor byte offset (newCp is relative to the end of the composing text, 1 = past the end; counted in code points) */
    private static int preeditCursorBytes(String text, int newCp) {
        int total = text.codePointCount(0, text.length());
        int pos = Math.max(0, Math.min(total, total + 1 - newCp));
        int bytes = 0, seen = 0;
        for (int i = 0; i < text.length() && seen < pos; ) {
            int cp = text.codePointAt(i);
            bytes += cp <= 0x7F ? 1 : cp <= 0x7FF ? 2 : cp <= 0xFFFF ? 3 : 4;
            seen++;
            i += Character.charCount(cp);
        }
        return bytes;
    }

    /** Preedit cursor char offset (for the local mirror) */
    private static int composingCursorChars(String text, int newCp) {
        int total = text.codePointCount(0, text.length());
        int pos = Math.max(0, Math.min(total, total + 1 - newCp));
        int chars = 0, seen = 0;
        for (int i = 0; i < text.length() && seen < pos; ) {
            int cp = text.codePointAt(i);
            int c = Character.charCount(cp);
            chars += c;
            seen++;
            i += c;
        }
        return chars;
    }

    /* Step n code points backward / forward from idx (surrogate-pair safe) */
    private static int cpBack(String s, int idx, int n) {
        for (int i = 0; i < n && idx > 0; i++)
            idx = snapBack(s, idx - 1);
        return idx;
    }
    private static int cpFwd(String s, int idx, int n) {
        for (int i = 0; i < n && idx < s.length(); i++)
            idx = snap(s, idx + Character.charCount(s.codePointAt(idx)));
        return idx;
    }

    /** Snap an index to a code point boundary (forward: absorb the second half of a surrogate pair) */
    private static int snap(String s, int idx) {
        if (idx <= 0) return 0;
        if (idx >= s.length()) return s.length();
        if (Character.isHighSurrogate(s.charAt(idx - 1))
                && Character.isLowSurrogate(s.charAt(idx)))
            return idx + 1;
        return idx;
    }

    /** Snap an index to a code point boundary (backward: retreat to the first half of a surrogate pair) */
    private static int snapBack(String s, int idx) {
        if (idx <= 0) return 0;
        if (idx >= s.length()) return s.length();
        if (Character.isHighSurrogate(s.charAt(idx - 1))
                && Character.isLowSurrogate(s.charAt(idx)))
            return idx - 1;
        return idx;
    }

    /* chars / code points around the cursor → bytes (converted on the client's surrounding) */
    private int bytesBefore(int units) {
        if (units <= 0) return 0;
        int start = snapBack(surText, Math.max(0, surCursor - units));
        return utf8Len(surText.substring(start, surCursor));
    }
    private int bytesAfter(int units) {
        if (units <= 0) return 0;
        int end = snap(surText, Math.min(surText.length(), surCursor + units));
        return utf8Len(surText.substring(surCursor, end));
    }
    private int bytesBeforeCp(int cps) {
        if (cps <= 0) return 0;
        int i = surCursor, cnt = 0;
        while (i > 0 && cnt < cps) {
            i = snapBack(surText, i - 1);
            cnt++;
        }
        return utf8Len(surText.substring(i, surCursor));
    }
    private int bytesAfterCp(int cps) {
        if (cps <= 0) return 0;
        int i = surCursor, cnt = 0;
        while (i < surText.length() && cnt < cps) {
            i = snap(surText, i + Character.charCount(surText.codePointAt(i)));
            cnt++;
        }
        return utf8Len(surText.substring(surCursor, i));
    }

    /**
     * Full-table InputConnection bridge (Android IME ↔ binder passthrough to
     * the text-input protocol). Output: commitText/setComposingText/
     * deleteSurrounding… → ime ONEWAY; queries: getTextBeforeCursor/
     * getCursorCapsMode/… ← state cache (segmentation/prediction context).
     */
    private class WlInputConnection extends BaseInputConnection {
        WlInputConnection(View target) {
            super(target, false);
        }

        /* --- text output --- */

        @Override
        public boolean commitText(CharSequence text, int newCursorPosition) {
            String t = text == null ? "" : text.toString();
            AwlClient.ime(id, AwlClient.IME_COMMIT, 0, 0, t);
            /* keep the virtual editor in step: without this a commit-only
             * session (English typing) leaves surText stale and the next
             * backspace converts to a zero-byte delete (client-side no-op) */
            if (!t.isEmpty()) {
                int c = Math.min(surCursor, surText.length());
                surText = surText.substring(0, c) + t + surText.substring(c);
                surCursor = surAnchor = c + t.length();
            }
            clearComposing();
            return true;
        }

        @Override
        public boolean setComposingText(CharSequence text, int newCursorPosition) {
            String t = text == null ? "" : text.toString();
            int cb = preeditCursorBytes(t, newCursorPosition);
            AwlClient.ime(id, AwlClient.IME_PREEDIT, cb, cb, t);
            compText = t;
            compCursor = composingCursorChars(t, newCursorPosition);
            notifyImeState();
            return true;
        }

        @Override
        public boolean finishComposingText() {
            if (!compText.isEmpty()) {
                AwlClient.ime(id, AwlClient.IME_PREEDIT, 0, 0, "");
                clearComposing();
            }
            return true;
        }

        @Override
        public boolean deleteSurroundingText(int beforeLength, int afterLength) {
            deleteAround(beforeLength, afterLength, false);
            return true;
        }

        @Override
        public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
            deleteAround(beforeLength, afterLength, true);
            return true;
        }

        /* The editor must report the new selection after a successful delete
         * (imm.updateSelection from notifyImeState). LatinIME re-issues a
         * delete that produced no selection update — returning true while the
         * state cache still shows the pre-delete editor makes it delete again,
         * each retry eating another char until the field is empty. */
        private void deleteAround(int beforeChars, int afterChars, boolean codePoints) {
            AwlClient.ime(id, AwlClient.IME_DELETE,
                    codePoints ? bytesBeforeCp(beforeChars) : bytesBefore(beforeChars),
                    codePoints ? bytesAfterCp(afterChars) : bytesAfter(afterChars), "");
            int c = Math.min(surCursor, surText.length());
            int a = codePoints ? cpBack(surText, c, beforeChars)
                               : snapBack(surText, Math.max(0, c - beforeChars));
            int b = codePoints ? cpFwd(surText, c, afterChars)
                               : snap(surText, Math.min(surText.length(), c + afterChars));
            if (b > a) {
                surText = surText.substring(0, a) + surText.substring(b);
                surCursor = surAnchor = a;
                notifyImeState();
            }
        }

        @Override
        public boolean commitCompletion(CompletionInfo text) {
            if (text != null) return commitText(text.getText(), 1);
            return true;
        }

        @Override
        public boolean commitCorrection(CorrectionInfo correctionInfo) {
            /* advisory only: the IME already delivered the corrected text via
             * commitText (LatinIME sends both on autocorrect/auto-capitalize)
             * — re-applying it here would duplicate the word. TextView also
             * just records the CorrectionInfo span, no text change. */
            return true;
        }

        @Override
        public boolean setComposingRegion(int start, int end) {
            if (!compText.isEmpty()) {
                AwlClient.ime(id, AwlClient.IME_PREEDIT, 0, 0, "");
                compText = "";
                compCursor = 0;
            }
            /* the region becomes preedit (long-press re-segmentation / transform); the deletion is computed around the cursor */
            String et = editorText();
            int a = snap(et, Math.max(0, Math.min(start, end)));
            int b = snap(et, Math.min(et.length(), Math.max(start, end)));
            if (a >= b) return true;
            String region = et.substring(a, b);
            int c = Math.min(surCursor, surText.length());
            AwlClient.ime(id, AwlClient.IME_DELETE,
                    utf8Len(et.substring(Math.min(a, c), Math.min(b, c))),
                    utf8Len(et.substring(Math.max(a, c), Math.max(b, c))), "");
            AwlClient.ime(id, AwlClient.IME_PREEDIT,
                    utf8Len(region), utf8Len(region), region);
            /* the field no longer holds the region (deleted above, resent as
             * preedit) — strip it from the model too, or every query would
             * report it twice (editorText = surText + compText) and the IME,
             * seeing the stale copy after commit, re-applies its correction */
            surText = surText.substring(0, a) + surText.substring(b);
            surCursor = surAnchor = a;
            compText = region;
            compCursor = region.length();
            notifyImeState();
            return true;
        }

        @Override
        public boolean setSelection(int start, int end) {
            /* v1 cursor_position; v3 has no matching event (the client's state push self-heals) */
            String et = editorText();
            int a = toSurroundingIndex(snap(et, Math.max(0, Math.min(start, end))));
            int b = toSurroundingIndex(snap(et, Math.min(et.length(), Math.max(start, end))));
            AwlClient.ime(id, AwlClient.IME_CURSOR, a, b, "");
            surCursor = a;
            surAnchor = b;
            notifyImeState();
            return true;
        }

        @Override
        public boolean replaceText(int start, int end, CharSequence text,
                                   int newCursorPosition, TextAttribute textAttribute) {
            finishComposingText();
            String et = editorText();
            int a = snap(et, Math.max(0, Math.min(start, end)));
            int b = snap(et, Math.min(et.length(), Math.max(start, end)));
            int c = Math.min(surCursor, surText.length());
            if (b > a) {
                AwlClient.ime(id, AwlClient.IME_DELETE,
                        utf8Len(et.substring(Math.min(a, c), Math.min(b, c))),
                        utf8Len(et.substring(Math.max(a, c), Math.max(b, c))), "");
                surCursor = surAnchor = toSurroundingIndex(a);
            }
            return commitText(text, newCursorPosition);
        }

        /* --- context queries (data source for IME segmentation/prediction; answered locally) --- */

        @Override
        public CharSequence getTextBeforeCursor(int length, int flags) {
            String et = editorText();
            int sel = editorSelStart();
            int start = snapBack(et, Math.max(0, sel - Math.max(0, length)));
            return et.subSequence(start, sel);
        }

        @Override
        public CharSequence getTextAfterCursor(int length, int flags) {
            String et = editorText();
            int sel = editorSelStart();
            int end = snap(et, Math.min(et.length(), sel + Math.max(0, length)));
            return et.subSequence(sel, end);
        }

        @Override
        public CharSequence getSelectedText(int flags) {
            if (surCursor == surAnchor || surText.isEmpty()) return null;
            int a = Math.min(surCursor, surAnchor), b = Math.max(surCursor, surAnchor);
            return surText.substring(a, b);
        }

        @Override
        public SurroundingText getSurroundingText(int beforeLength, int afterLength, int flags) {
            String et = editorText();
            int sel = editorSelStart();
            int startPos = snapBack(et, Math.max(0, sel - Math.max(0, beforeLength)));
            int endPos = snap(et, Math.min(et.length(), sel + Math.max(0, afterLength)));
            return new SurroundingText(et.substring(startPos, endPos),
                                       sel - startPos, sel - startPos, startPos);
        }

        @Override
        public ExtractedText getExtractedText(ExtractedTextRequest request, int flags) {
            ExtractedText t = new ExtractedText();
            t.text = editorText();
            t.startOffset = 0;
            t.selectionStart = editorSelStart();
            t.selectionEnd = editorSelStart();
            return t;
        }

        @Override
        public int getCursorCapsMode(int reqModes) {
            return TextUtils.getCapsMode(editorText(), editorSelStart(), reqModes);
        }

        /* --- misc --- */

        @Override
        public boolean requestCursorUpdates(int cursorUpdateMode) {
            return true;   /* every state push already does updateCursorAnchorInfo */
        }

        @Override
        public void closeConnection() {
            compText = "";
            compCursor = 0;
            super.closeConnection();
        }
    }

    /* ---- Input passthrough: Android dispatch callbacks → binder literal
     *      translation into wayland events ----
     * Routing authority = Android (an event reaching this Activity belongs to
     * this window); the daemon keeps zero routing state.
     * Event type values = the daemon's AWL_IN_* (do not change); BTN_* = evdev codes. */

    private static final int PTR_ENTER = 1, PTR_LEAVE = 2, PTR_MOTION = 3,
            PTR_BUTTON = 4, PTR_AXIS = 5, PTR_REL = 6,
            KEY = 9, TOUCH_DOWN = 11, TOUCH_MOTION = 12, TOUCH_UP = 13,
            TOUCH_CANCEL = 14;

    /* ---- Pointer capture (zwp_pointer_constraints_v1 state sync) ----
     * The daemon only mirrors the client's constraint state (C_CAPTURE:
     * mode + confine rect in view px); activation and limiting are local:
     *   NONE    — normal mode: absolute positions, rel = absolute-position diff
     *   CONFINE — requestPointerCapture + a virtual clamped position
     *   LOCK    — requestPointerCapture, relative-only (cursor frozen)
     * The system silently breaks capture on focus loss; onWindowFocusChanged
     * re-requests it. */
    private int captureMode = CAPTURE_NONE;
    private final int[] capRect = new int[4];   /* confine region, view px (zeros = whole window) */
    private float confinex, confiney;           /* virtual clamped position (CONFINE) */

    /* confine box = capRect ∩ live window (invalid/zero rect = whole window;
     * a degenerate intersection collapses to its lower edge) */
    private float confLoX() { return capRect[2] > 0 ? Math.max(0, capRect[0]) : 0f; }
    private float confLoY() { return capRect[3] > 0 ? Math.max(0, capRect[1]) : 0f; }
    private float confHiX() {
        return capRect[2] > 0 ? Math.max(confLoX(),
                Math.min(lastW - 1f, capRect[0] + capRect[2] - 1f)) : lastW - 1f;
    }
    private float confHiY() {
        return capRect[3] > 0 ? Math.max(confLoY(),
                Math.min(lastH - 1f, capRect[1] + capRect[3] - 1f)) : lastH - 1f;
    }

    /** New constraint state from the daemon (request / set_region / destroy):
     *  adopt the mode + rect, anchor the virtual position, (re)capture. */
    private void setPointerCaptureMode(int mode, int rx, int ry, int rw, int rh) {
        captureMode = mode;
        capRect[0] = rx; capRect[1] = ry; capRect[2] = rw; capRect[3] = rh;
        if (mode == CAPTURE_CONFINE) {
            /* anchor inside the box: the current pointer when known, else the box center */
            float ax = Float.isNaN(lastMouseX) ? (confLoX() + confHiX()) / 2f : lastMouseX;
            float ay = Float.isNaN(lastMouseY) ? (confLoY() + confHiY()) / 2f : lastMouseY;
            confinex = limitRange(confLoX(), confHiX(), ax);
            confiney = limitRange(confLoY(), confHiY(), ay);
        } else if (mode == CAPTURE_LOCK) {
            /* buttons anchor at the frozen position (window center if unknown) */
            if (Float.isNaN(lastMouseX)) lastMouseX = lastW / 2f;
            if (Float.isNaN(lastMouseY)) lastMouseY = lastH / 2f;
        }
        applyPointerCapture();
        Log.i(TAG, "win " + id + ": pointer capture mode=" + mode
                + " rect=" + rx + "," + ry + " " + rw + "x" + rh);
    }

    /** (Re-)request/release the system capture without touching the anchor
     *  (focus regained: capture broke silently, the mode is unchanged). */
    private void applyPointerCapture() {
        android.view.View v = getWindow().getDecorView();
        if (captureMode != CAPTURE_NONE) v.requestPointerCapture();
        else v.releasePointerCapture();
    }

    @Override
    public void onPointerCaptureChanged(boolean hasCapture) {
        super.onPointerCaptureChanged(hasCapture);
        Log.i(TAG, "win " + id + ": pointer capture " + (hasCapture ? "granted" : "lost")
                + " (mode=" + captureMode + ")");   /* log-only: the daemon owns the mode */
    }

    /* ---- Client cursor (wl_pointer.set_cursor) ----
     * While the wl client drives the cursor the daemon composites the
     * client's cursor image itself — the Android system pointer must not be
     * drawn on top of it. TYPE_NULL on the views under the pointer hides it;
     * restored when the daemon reports the client cursor gone. */
    private boolean ptrHidden;

    private void setPointerHidden(boolean hidden) {
        if (ptrHidden == hidden) return;
        ptrHidden = hidden;
        PointerIcon icon = hidden ? PointerIcon.getSystemIcon(this, PointerIcon.TYPE_NULL) : null;
        if (sv != null) sv.setPointerIcon(icon);
        if (root != null) root.setPointerIcon(icon);
        Log.i(TAG, "win " + id + ": android pointer " + (hidden ? "hidden (client cursor)" : "restored"));
    }

    /* ---- Idle inhibitor (zwp_idle_inhibit_manager_v1, C_KEEPON) ----
     * daemon-owned state (pure mirror sync): the FLAG_KEEP_SCREEN_ON window
     * flag is the whole implementation (honored only while visible = the
     * protocol's visible-surface semantics). */
    private void applyKeepOn(boolean on) {
        if (isFinishing()) return;
        if (on) getWindow().addFlags(
                android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(
                android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        Log.i(TAG, "win " + id + ": keep-screen-on " + (on ? "on (idle inhibitor)" : "off"));
    }

    private static final int BTN_LEFT = 0x110, BTN_RIGHT = 0x111,
            BTN_MIDDLE = 0x112, BTN_FORWARD = 0x115, BTN_BACK = 0x116;

    /* Mouse detection (pure source bits, no tool check) — some devices'
     * mouse hover events report TOOL_TYPE_FINGER; filtering by TOOL_TYPE_MOUSE
     * would drop them. */
    private static boolean isMouse(MotionEvent ev) {
        return (ev.getSource() & InputDevice.SOURCE_CLASS_POINTER) != 0
                && ev.getSource() != InputDevice.SOURCE_TOUCHSCREEN;
    }

    /* Screen contacts use the legacy recognizer only while the root window
     * owns a virtual-touchpad declaration. Output stays on the normal seat. */
    private boolean virtualTouchpad, screenContact, ignoreScreenUntilDown, virtualScroll;
    private int directTouchIds;
    private Touchpad screenPad;
    private float virtualX = Float.NaN, virtualY = Float.NaN;

    private void virtualEnter() {
        if (Float.isNaN(virtualX)) virtualX = Math.max(0, lastW / 2f);
        if (Float.isNaN(virtualY)) virtualY = Math.max(0, lastH / 2f);
        virtualX = limitRange(0, Math.max(0, lastW - 1), virtualX);
        virtualY = limitRange(0, Math.max(0, lastH - 1), virtualY);
        if (!padInWin) {
            padInWin = true;
            AwlClient.input(id, PTR_ENTER, 0, virtualX, virtualY, 0, 0, 0);
        }
        lastMouseX = virtualX; lastMouseY = virtualY;
    }

    private void finishVirtualScroll() {
        if (virtualScroll) {
            AwlClient.input(id, PTR_AXIS, 1, 0, 0, 0, 0, 0);
            virtualScroll = false;
        }
    }

    private void cancelScreenInput() {
        if (screenPad != null) screenPad.cancel();
        finishVirtualScroll();
        for (int i = 0; i < 32; i++)
            if ((directTouchIds & (1 << i)) != 0)
                AwlClient.input(id, TOUCH_CANCEL, i, 0, 0, 0, 0, 0);
        directTouchIds = 0;
        if (screenContact) ignoreScreenUntilDown = true;
        screenContact = false;
    }

    private void setVirtualTouchpad(boolean on) {
        if (virtualTouchpad == on) return;
        cancelScreenInput();
        endPadStream();
        virtualTouchpad = on;
        if (on && screenPad == null) {
            screenPad = new Touchpad(this, new Touchpad.Output() {
                public void onMotion(float dx, float dy) {
                    virtualEnter();
                    AwlClient.input(id, PTR_REL, 0, dx, dy, 0, 0, 0);
                    if (captureMode == CAPTURE_LOCK) return;
                    virtualX = limitRange(captureMode == CAPTURE_CONFINE ? confLoX() : 0,
                            captureMode == CAPTURE_CONFINE ? confHiX() : Math.max(0, lastW - 1), virtualX + dx);
                    virtualY = limitRange(captureMode == CAPTURE_CONFINE ? confLoY() : 0,
                            captureMode == CAPTURE_CONFINE ? confHiY() : Math.max(0, lastH - 1), virtualY + dy);
                    lastMouseX = virtualX; lastMouseY = virtualY;
                    if (captureMode == CAPTURE_CONFINE) { confinex = virtualX; confiney = virtualY; }
                    AwlClient.input(id, PTR_MOTION, 0, virtualX, virtualY, 0, 0, 0);
                }
                public void onScroll(int axis, float value) {
                    virtualEnter(); virtualScroll = true;
                    AwlClient.input(id, PTR_AXIS, 1, axis == 0 ? value : 0, axis == 1 ? value : 0, 0, 0, 0);
                }
                public void onButton(int button, boolean pressed) {
                    virtualEnter();
                    AwlClient.input(id, PTR_BUTTON, button, virtualX, virtualY, pressed ? 1 : 0, 0, 0);
                }
                public void onTouch(int action, int pointerId, float x, float y) {
                    finishVirtualScroll();
                    int type = action == Touchpad.TOUCH_DOWN ? TOUCH_DOWN : action == Touchpad.TOUCH_UP ? TOUCH_UP : TOUCH_MOTION;
                    AwlClient.input(id, type, pointerId, x, y, 0, 0, 0);
                }
                public void onTouchFrame() { /* input bridge frames each contact */ }
                public float cursorX() { virtualEnter(); return virtualX; }
                public float cursorY() { virtualEnter(); return virtualY; }
            }, true);
        }
        Log.i(TAG, "win " + id + ": virtual touchpad " + on);
    }

    private boolean screenTouch(MotionEvent ev) {
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            if (screenContact) cancelScreenInput();
            screenContact = true; ignoreScreenUntilDown = false;
        }
        if (ignoreScreenUntilDown || !screenContact) return true;
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) screenContact = false;
        if (!virtualTouchpad) return false;
        virtualEnter();
        screenPad.setTapFilter(true, 0, Log.isLoggable("AnlandTouchpad", Log.DEBUG));
        screenPad.setInputBounds(0, 0, lastW, lastH);
        screenPad.setOutputSize(lastW, lastH);
        MotionEvent local = MotionEvent.obtain(ev);
        local.offsetLocation(-svOffset[0], -svOffset[1]);
        try { screenPad.onTouch(local); } finally { local.recycle(); }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL ||
                (action == MotionEvent.ACTION_POINTER_UP && ev.getPointerCount() == 2)) finishVirtualScroll();
        return true;
    }

    /* ---- Touchpad gestures (classified within the shared pointer stream) ----
     * System gesture classification (MotionEvent.getClassification), dispatched
     * BEFORE the virtual-mouse default so a classified gesture never falls
     * into pointer emulation:
     *   two-finger swipe (3) → scroll (AXIS_GESTURE_SCROLL_*_DISTANCE px)
     *   multi-finger swipe (4) / pinch (5) → touch passthrough
     *   rest (single contact / physical mouse) → virtual mouse */
    private static final int CLS_TWO_FINGER_SWIPE = 3;
    private static final int CLS_MULTI_FINGER_SWIPE = 4;
    private static final int CLS_PINCH = 5;

    private boolean padInWin;      /* pointer enter/leave pairing (protocol requires enter first) */

    private static boolean isTouchpad(MotionEvent ev) {
        return (ev.getSource() & InputDevice.SOURCE_CLASS_POINTER) != 0
                && ev.getSource() != InputDevice.SOURCE_TOUCHSCREEN
                && ev.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER;
    }

    /** Pointer stream teardown: release leftover buttons + leave (shared by
     *  classification switches to touch passthrough, gesture end, hover
     *  exit, and lifecycle interruptions). */
    private void endPadStream() {
        if (mouseSavedBS != 0) {
            int diff = mouseSavedBS;
            mouseSavedBS = 0;
            for (int[] b : PAD_BUTTON_MAP)
                if ((diff & b[0]) != 0)
                    AwlClient.input(id, PTR_BUTTON, b[1], lastMouseX, lastMouseY, 0, 0, 0);
        }
        if (padInWin) {
            padInWin = false;
            AwlClient.input(id, PTR_LEAVE, 0, 0, 0, 0, 0, 0);
        }
        lastMouseX = lastMouseY = Float.NaN;   /* no rel diff across a leave */
    }

    private float getEvtRelX(MotionEvent ev, int idx) {
        return ev.getX(idx) - svOffset[0];
    }

    private float getEvtRelY(MotionEvent ev, int idx) {
        return ev.getY(idx) - svOffset[1];
    }

    /** Make up the pointer enter at the mode-valid position (NONE = raw event
     *  position, CONFINE = the virtual clamped position, LOCK = the frozen
     *  anchor, window center when unknown) — protocol requires enter before
     *  motion/button/axis. */
    private void padEnter(MotionEvent ev) {
        padInWin = true;
        switch (captureMode) {
        case CAPTURE_LOCK:
            if (Float.isNaN(lastMouseX)) lastMouseX = lastW / 2f;
            if (Float.isNaN(lastMouseY)) lastMouseY = lastH / 2f;
            break;
        case CAPTURE_CONFINE:
            lastMouseX = confinex;
            lastMouseY = confiney;
            break;
        default:
            lastMouseX = getEvtRelX(ev, 0);
            lastMouseY = getEvtRelY(ev, 0);
            break;
        }
        AwlClient.input(id, PTR_ENTER, 0, lastMouseX, lastMouseY, 0, 0, 0);
    }

    /* ---- Main pointer handling (the virtual mouse for physical-mouse
     *      events AND single-finger touchpad contact) ----
     * dx/dy = this event's endpoint - the last delivered endpoint (diff over
     * the sent event stream) — the telescoping sum ≡ total displacement,
     * independent of how Android batches/coalesces samples.
     * Enter pairing: enters on the first event (a touchpad tap has no
     * preceding hover-enter) and stays after lift — leave happens only on
     * hover-exit / classification switches / teardown.
     * Buttons = buttonState diff (savedBS XOR current) — the touch stream
     * and the generic stream are two input paths sharing one differ. */
    private int mouseSavedBS;
    private float lastMouseX = Float.NaN, lastMouseY = Float.NaN;

    private float limitRange(float a, float b, float val){
        if(val<a) return a;
        if(val>b) return b;
        return val;
    }

    /* Three-mode dispatch (see the capture block above): NONE = absolute +
     * abs-diff rel; LOCK = AXIS_RELATIVE_* only, position frozen at the
     * capture point; CONFINE = AXIS_RELATIVE_* accumulated into the clamped
     * virtual position, sent as absolute motion. lastMouseX/Y always hold
     * the position the client believes the pointer is at. */
    private void handleMouseEvent(MotionEvent ev) {
        float ex = getEvtRelX(ev, 0), ey = getEvtRelY(ev, 0);
        float dx, dy;
        boolean sendabs;
        float x, y;
        switch (captureMode) {
        case CAPTURE_LOCK:
            /* captured: only the relative axes are populated (sum over the
             * batch); no absolute motion — the client cursor stays frozen */
            dx = sumAxis(ev, MotionEvent.AXIS_RELATIVE_X);
            dy = sumAxis(ev, MotionEvent.AXIS_RELATIVE_Y);
            if (Float.isNaN(lastMouseX)) lastMouseX = lastW / 2f;
            if (Float.isNaN(lastMouseY)) lastMouseY = lastH / 2f;
            sendabs = false;
            x = lastMouseX; y = lastMouseY;
            break;
        case CAPTURE_CONFINE:
            dx = sumAxis(ev, MotionEvent.AXIS_RELATIVE_X);
            dy = sumAxis(ev, MotionEvent.AXIS_RELATIVE_Y);
            confinex = limitRange(confLoX(), confHiX(), confinex + dx);
            confiney = limitRange(confLoY(), confHiY(), confiney + dy);
            sendabs = true;
            x = lastMouseX = confinex;
            y = lastMouseY = confiney;
            break;
        default:   /* CAPTURE_NONE — uncaptured AXIS_RELATIVE_* is always 0 */
            dx = Float.isNaN(lastMouseX) ? 0f : ex - lastMouseX;
            dy = Float.isNaN(lastMouseY) ? 0f : ey - lastMouseY;
            sendabs = true;
            x = lastMouseX = ex;
            y = lastMouseY = ey;
            break;
        }
        if (!padInWin)
            padEnter(ev);   /* no prior hover (touchpad tap without hover) → make up the enter */
        if (dx != 0f || dy != 0f)
            AwlClient.input(id, PTR_REL, 0, dx, dy, 0, 0, 0);
        if (sendabs)
            AwlClient.input(id, PTR_MOTION, 0, x, y, 0, 0, 0);
        int bs = ev.getButtonState();
        int diff = mouseSavedBS ^ bs;
        if (diff != 0) {
            for (int[] b : PAD_BUTTON_MAP)
                if ((diff & b[0]) != 0)
                    AwlClient.input(id, PTR_BUTTON, b[1], x, y,
                            (bs & b[0]) != 0 ? 1 : 0, 0, 0);
            mouseSavedBS = bs;
        }
    }

    private static final int[][] PAD_BUTTON_MAP = {   /* {android bit, evdev code} */
        {MotionEvent.BUTTON_PRIMARY,   BTN_LEFT},
        {MotionEvent.BUTTON_SECONDARY, BTN_RIGHT},
        {MotionEvent.BUTTON_TERTIARY,  BTN_MIDDLE},
        {MotionEvent.BUTTON_BACK,      BTN_BACK},
        {MotionEvent.BUTTON_FORWARD,   BTN_FORWARD},
    };

    /** Sum of an axis over the batched historical samples + the current one.
     *  AXIS_GESTURE_SCROLL_*_DISTANCE is per-sample, not accumulated —
     *  reading only the current sample drops distance whenever Android
     *  coalesces MOVEs. */
    private static float sumAxis(MotionEvent ev, int axis) {
        float s = 0f;
        for (int i = 0; i < ev.getHistorySize(); i++)
            s += ev.getHistoricalAxisValue(axis, 0, i);
        return s + ev.getAxisValue(axis);
    }

    /** Two-finger scroll (classification 3): MOVE yields pixel distances;
     *  UP/CANCEL = gesture end → a zero-delta finger axis event (axis_stop =
     *  fling start on the client). The pointer stream is NOT torn down.
     *  Sign: AXIS_GESTURE_SCROLL_*_DISTANCE is a scroll-position delta
     *  (positive = page scrolls down/right) — identical to the wayland axis
     *  convention, forwarded verbatim. Position is NOT passed: the fake
     *  finger the gesture converter synthesizes drifts from the cursor.
     *  The classifier may tag cls=3 from the very first event → make up an
     *  enter before the axis (protocol requires axis to follow enter). */
    private void handleTouchpadScroll(MotionEvent ev) {
        int a = ev.getActionMasked();
        if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
            if (padInWin)
                AwlClient.input(id, PTR_AXIS, 1, 0, 0, 0, 0, 0);   /* v=h=0 finger → axis_stop */
            return;
        }
        if (a != MotionEvent.ACTION_MOVE) return;
        if (!padInWin)
            padEnter(ev);
        float v = sumAxis(ev, MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE);
        float h = sumAxis(ev, MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE);
        if (v != 0 || h != 0)
            AwlClient.input(id, PTR_AXIS, 1, v, h, 0, 0, 0);
    }

    /** Touchscreen (touch id = code; coordinates = SurfaceView-local).
     * Pointer-class non-touchscreen (mouse/touchpad, one stream on many
     * devices): dispatch by gesture classification FIRST, virtual mouse as
     * the default — two-finger = scroll, multi-finger/pinch = touch
     * passthrough, else (single contact / physical mouse) =
     * handleMouseEvent. */
    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (id < 0) return super.dispatchTouchEvent(ev);   /* awaiting */
        if (!isMouse(ev) && dispatchExtraKeys(ev)) return true;
        if (!isMouse(ev) && screenTouch(ev)) return true;
        if (isMouse(ev)) {
            int cls = ev.getClassification();
            if (cls == CLS_TWO_FINGER_SWIPE) {
                handleTouchpadScroll(ev);
                return true;
            }
            if (cls != CLS_MULTI_FINGER_SWIPE && cls != CLS_PINCH) {
                handleMouseEvent(ev);   /* whole drag/tap: motion + rel diff + button diff */
                return true;
            }
            /* multi-finger swipe / pinch → touch passthrough. The first finger
             * already went through pointer emulation's enter/motion: send its
             * touch down (the client gets a complete touch stream) and then
             * close the pointer stream. */
            if (padInWin) {
                AwlClient.input(id, TOUCH_DOWN, ev.getPointerId(0),
                        getEvtRelX(ev, 0), getEvtRelY(ev, 0), 0, 0, 0);
                endPadStream();
            }
        }
        switch (ev.getActionMasked()) {
        case MotionEvent.ACTION_DOWN:
            sendTouch(TOUCH_DOWN, ev, ev.getActionIndex());
            return true;
        case MotionEvent.ACTION_POINTER_DOWN:
            sendTouch(TOUCH_DOWN, ev, ev.getActionIndex());
            return true;
        case MotionEvent.ACTION_MOVE:
            for (int i = 0; i < ev.getPointerCount(); i++)
                sendTouch(TOUCH_MOTION, ev, i);
            return true;
        case MotionEvent.ACTION_POINTER_UP:
            sendTouch(TOUCH_UP, ev, ev.getActionIndex());
            return true;
        case MotionEvent.ACTION_UP:
            sendTouch(TOUCH_UP, ev, ev.getActionIndex());
            return true;
        case MotionEvent.ACTION_CANCEL:
            directTouchIds = 0;
            for (int i = 0; i < ev.getPointerCount(); i++)
                AwlClient.input(id, TOUCH_CANCEL, ev.getPointerId(i), 0, 0, 0, 0, 0);
            return true;
        default:
            return super.dispatchTouchEvent(ev);
        }
    }

    private void sendTouch(int type, MotionEvent ev, int idx) {
        int bit = 1 << ev.getPointerId(idx);
        if (type == TOUCH_DOWN) directTouchIds |= bit;
        if (type == TOUCH_UP) directTouchIds &= ~bit;
        AwlClient.input(id, type, ev.getPointerId(idx),
                       getEvtRelX(ev, idx), getEvtRelY(ev, idx), 0, 0, 0);
    }

    /** Mouse/touchpad generic events: hover enter/move/exit + all buttons
     *  + wheel/finger scroll.
     *  Wheel (physical mouse): Android AXIS_VSCROLL is normalized -1.0 (down)
     *  .. 1.0 (up) and AXIS_HSCROLL -1.0 (left) .. 1.0 (right); wayland axis
     *  values live in the motion coordinate space (positive = down / right)
     *  → the vertical notch is negated, the horizontal one forwarded
     *  verbatim (code=0, notches; the daemon does ×10 + axis_discrete).
     *  An ACTION_SCROLL carrying AXIS_GESTURE_SCROLL_*_DISTANCE (touchpad
     *  scroll semantics) is forwarded as raw pixel distances (code=1).
     *  Under pointer capture the system stops hover synthesis; the raw
     *  touchpad stream arrives as ACTION_MOVE + SOURCE_TOUCHPAD with the
     *  relative axes — routed by capture state (NONE keeps ignoring it, the
     *  two streams never double-process). */
    @Override
    public boolean onGenericMotionEvent(MotionEvent ev) {
        if (id < 0) return super.onGenericMotionEvent(ev);   /* awaiting */
        boolean capturedPad = captureMode != CAPTURE_NONE
                && ev.isFromSource(InputDevice.SOURCE_TOUCHPAD);
        if (!isMouse(ev) && !capturedPad)
            return super.onGenericMotionEvent(ev);
        switch (ev.getActionMasked()) {
        case MotionEvent.ACTION_MOVE:
            /* captured raw touchpad stream (single finger = virtual mouse; two = scroll) */
            if (ev.getClassification() == CLS_TWO_FINGER_SWIPE) {
                handleTouchpadScroll(ev);
                return true;
            }
            if (ev.getClassification() == CLS_MULTI_FINGER_SWIPE
                    || ev.getClassification() == CLS_PINCH)
                return true;   /* captured: no touch-passthrough stream, swallow */
            handleMouseEvent(ev);
            return true;
        case MotionEvent.ACTION_HOVER_ENTER:
            if (padInWin) {   /* pointer already inside (made up by a scroll/tap) → protocol forbids a 2nd enter, treat as motion */
                handleMouseEvent(ev);
                return true;
            }
            padEnter(ev);
            return true;
        case MotionEvent.ACTION_HOVER_MOVE:
            handleMouseEvent(ev);   /* motion + rel diff + button diff (enter already paired by HOVER_ENTER) */
            return true;
        case MotionEvent.ACTION_HOVER_EXIT:
            if (captureMode != CAPTURE_NONE)
                return true;   /* captured: the pointer cannot leave the window (this exit is capture-start churn) */
            endPadStream();   /* leave + release leftovers + reset the rel anchor */
            return true;
        case MotionEvent.ACTION_SCROLL: {
            if (!padInWin)   /* same as the scroll-classification path: enter before the axis */
                padEnter(ev);
            float fv = sumAxis(ev, MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE);
            float fh = sumAxis(ev, MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE);
            if (fv != 0 || fh != 0) {   /* touchpad pixel distances: finger source, no position */
                AwlClient.input(id, PTR_AXIS, 1, fv, fh, 0, 0, 0);
                return true;
            }
            float v = ev.getAxisValue(MotionEvent.AXIS_VSCROLL);
            float h = ev.getAxisValue(MotionEvent.AXIS_HSCROLL);
            if (v != 0 || h != 0) {
                /* wheel notches; v1/v2 = pointer position for the synthesized
                 * surface-coord motion in the axis frame: LOCK = 0,0 (no
                 * motion — the client cursor is frozen), CONFINE = the
                 * clamped virtual position, NONE = raw */
                float px = 0f, py = 0f;
                if (captureMode == CAPTURE_CONFINE) { px = confinex; py = confiney; }
                else if (captureMode == CAPTURE_NONE) { px = getEvtRelX(ev, 0); py = getEvtRelY(ev, 0); }
                AwlClient.input(id, PTR_AXIS, 0, -v, h, px, py, 0);
            }
            return true;
        }
        case MotionEvent.ACTION_BUTTON_PRESS:
        case MotionEvent.ACTION_BUTTON_RELEASE:
            handleMouseEvent(ev);   /* ensure-enter + savedBS differ (dedups with the touch stream) */
            return true;
        default:
            return super.onGenericMotionEvent(ev);
        }
    }

    /** Keyboard: evdev scan code forwarded verbatim (matches the embedded
     *  keymap), meta as-is (the daemon decodes the Android meta bits).
     *  Volume keys stay with the system. Android's synthetic key repeats
     *  are swallowed (repeat is the client's own job under wayland;
     *  forwarding them would re-press a held key).
     *  Soft-keyboard/IME synthesized keys have scanCode=0 → map the keycode
     *  to an evdev code.
     *
     *  Backspace while the IME is open is delivered as an instant
     *  press+release tap: LatinIME acts on the DEL ACTION_UP and consumes
     *  it, so a forwarded press would never see its release — the client
     *  then holds the key down and its own key repeat drains the field
     *  (Android apps delete on ACTION_DOWN and never depend on the UP;
     *  wayland receivers key off the release instead). Repeats each become
     *  one more tap, so held-key auto-repeat still works. */
    @Override
    public boolean dispatchKeyEvent(KeyEvent ev) {
        if (id < 0) return super.dispatchKeyEvent(ev);   /* awaiting */
        int kc = ev.getKeyCode();
        if (kc == KeyEvent.KEYCODE_VOLUME_UP || kc == KeyEvent.KEYCODE_VOLUME_DOWN
                || kc == KeyEvent.KEYCODE_VOLUME_MUTE)
            return super.dispatchKeyEvent(ev);
        if (kc == KeyEvent.KEYCODE_DEL && imeWanted) {
            if (ev.getAction() == KeyEvent.ACTION_DOWN) {
                int bs = ev.getScanCode() != 0 ? ev.getScanCode() : fallbackSc(kc);
                if (bs > 0) {
                    AwlClient.input(id, KEY, bs, 0, 0, 1, 0, ev.getMetaState());
                    AwlClient.input(id, KEY, bs, 0, 0, 0, 0, 0);
                }
            }
            return true;   /* UP swallowed — already released with the tap */
        }
        if (ev.getAction() == KeyEvent.ACTION_DOWN && ev.getRepeatCount() > 0)
            return true;   /* synthetic repeat — swallow (see above) */
        int sc = ev.getScanCode();
        if (sc == 0) sc = fallbackSc(kc);
        if (sc > 0) {
            hardwareMeta=ev.getMetaState();
            if(ev.getAction()==KeyEvent.ACTION_DOWN)hardwareKeys.put(sc,true);else hardwareKeys.delete(sc);
            AwlClient.input(id, KEY, sc, 0, 0,
                           ev.getAction() == KeyEvent.ACTION_DOWN ? 1 : 0, 0,
                           ev.getMetaState());
            return true;
        }
        return super.dispatchKeyEvent(ev);
    }

    /** IME-synthesized key (scanCode=0) → evdev code (matches the embedded keymap) */
    private static int fallbackSc(int keyCode) {
        switch (keyCode) {
        case KeyEvent.KEYCODE_ENTER:
        case KeyEvent.KEYCODE_NUMPAD_ENTER: return 0x1c;
        case KeyEvent.KEYCODE_DEL:          return 0x0e;   /* Android DEL = backspace */
        case KeyEvent.KEYCODE_FORWARD_DEL:  return 0x6f;
        case KeyEvent.KEYCODE_TAB:          return 0x0f;
        case KeyEvent.KEYCODE_ESCAPE:       return 0x01;
        case KeyEvent.KEYCODE_SPACE:        return 0x39;
        case KeyEvent.KEYCODE_DPAD_UP:      return 0x67;
        case KeyEvent.KEYCODE_DPAD_DOWN:    return 0x6c;
        case KeyEvent.KEYCODE_DPAD_LEFT:    return 0x69;
        case KeyEvent.KEYCODE_DPAD_RIGHT:   return 0x6a;
        case KeyEvent.KEYCODE_PAGE_UP:      return 0x68;
        case KeyEvent.KEYCODE_PAGE_DOWN:    return 0x6d;
        case KeyEvent.KEYCODE_MOVE_HOME:    return 0x66;
        case KeyEvent.KEYCODE_MOVE_END:     return 0x6b;
        default:                            return 0;
        }
    }

    @Override
    protected void onDestroy() {
        stopRefreshListener();
        getSharedPreferences("awl",MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(keyboardSettings);
        clearExtraKeys();
        if (ctrl != null) { ctrl.audio.setActive(false); ctrl.camera.ownerGone(); ctrl.anw.close(); }
        fireHost((cbs, win, act) -> cbs.onHostDestroy(win, act));
        if (isFinishing() && id >= 0) Awl.hostGone(id);   /* keep the entry across re-creation */
        LIVE.remove(id);
        if (deathLinked) {
            AwlClient.unmonitorDeath(daemonDeath);
            deathLinked = false;
        }
        /* No detach report: swiping away / killing the background always
         * minimizes and keeps the window alive (onPause already sent PAUSE;
         * process death is backstopped by the daemon-side binder death).
         * Closing = Awl.closeWindow (daemon T_CLOSE) → client closes the
         * window → C_CLOSE → finish */
        attached = false;
        super.onDestroy();
    }
}
