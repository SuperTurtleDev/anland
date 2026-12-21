package com.anlandnext.awl;

import android.os.Parcel;
import android.os.IBinder;
import android.os.RemoteException;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.FrameLayout;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.FutureTask;

/** Independent presentation Surface below Android UI, above the AWL EGL Surface. */
final class AwlAnw {
    private final AwlWindowActivity activity;
    private volatile boolean active, ended;
    private volatile SurfaceView view;
    private volatile int instance, x, y, width, height;
    private int requestedX, requestedY, requestedW, requestedH;
    private CountDownLatch ready;
    private IBinder events;
    private android.view.View.OnLayoutChangeListener resize;
    AwlAnw(AwlWindowActivity activity) { this.activity = activity; }
    void setActive(boolean value) { active = value; if (!value) close(); }
    void close() {
        activity.runOnUiThread(() -> {
            if (!ended) { ended = true; notifyState(); }
            events = null;
            FrameLayout root = activity.anwRoot();
            if (root != null && resize != null) root.removeOnLayoutChangeListener(resize);
            resize = null;
            SurfaceView old = view; view = null;
            if (old != null && old.getParent() instanceof FrameLayout)
                ((FrameLayout)old.getParent()).removeView(old);
            if (ready != null) ready.countDown();
        });
    }
    private void notifyState() {
        if (events == null) return;
        Parcel p = Parcel.obtain();
        try {
            p.writeInterfaceToken("anland.IAnwEvents");
            p.writeInt(ended ? 1 : 0);
            p.writeInt(x); p.writeInt(y); p.writeInt(width); p.writeInt(height);
            events.transact(1, p, null, IBinder.FLAG_ONEWAY);
        } catch (RemoteException ignored) {
            close();
        } finally { p.recycle(); }
    }
    private void layout() {
        SurfaceView v = view; FrameLayout root = activity.anwRoot();
        if (v == null || root == null) return;
        int w = root.getWidth(), h = root.getHeight();
        x = Math.min(requestedX, Math.max(0, w - 1));
        y = Math.min(requestedY, Math.max(0, h - 1));
        width = Math.max(1, Math.min(requestedW == 0 ? w : requestedW, w - x));
        height = Math.max(1, Math.min(requestedH == 0 ? h : requestedH, h - y));
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(width, height);
        p.leftMargin = x; p.topMargin = y; v.setLayoutParams(p);
        notifyState();
    }
    void transact(Parcel in, Parcel out) {
        int op = in.readInt(), id = in.readInt();
        int a = in.readInt(), b = in.readInt(), c = in.readInt(), d = in.readInt();
        try {
            if (op == 9) { // Display capabilities, independent of any ANW instance.
                FutureTask<int[]> task = new FutureTask<>(() -> {
                    FrameLayout root = activity.anwRoot();
                    android.view.Display display = root == null ? null : root.getDisplay();
                    if (!active || display == null || root.getWidth() <= 0 || root.getHeight() <= 0)
                        return null;
                    int colors = 1; // sRGB
                    if (display.isWideColorGamut()) colors |= 2;
                    android.view.Display.HdrCapabilities hdr = display.getHdrCapabilities();
                    if (hdr != null) for (int type : hdr.getSupportedHdrTypes()) {
                        if (type == android.view.Display.HdrCapabilities.HDR_TYPE_HDR10) colors |= 4;
                        if (type == android.view.Display.HdrCapabilities.HDR_TYPE_HLG) colors |= 8;
                    }
                    return new int[]{colors, 0, root.getWidth(), root.getHeight()};
                });
                activity.runOnUiThread(task);
                int[] caps = task.get(3, TimeUnit.SECONDS);
                out.writeInt(caps == null ? 1 : 0);
                if (caps != null) for (int value : caps) out.writeInt(value);
                return;
            }
            if (op == 1) {
                IBinder sink = in.readStrongBinder();
                if (sink == null) { out.writeInt(5); return; }
                CountDownLatch signal = new CountDownLatch(1);
                FutureTask<Integer> task = new FutureTask<>(() -> {
                    FrameLayout root = activity.anwRoot();
                    if (!active || root == null || id <= 0 || id > 65535) return 1;
                    if (view != null) return 3;
                    instance = id; ended = false; ready = signal; events = sink;
                    requestedX = requestedY = requestedW = requestedH = 0;
                    SurfaceView v = new SurfaceView(activity); view = v;
                    v.setZOrderMediaOverlay(true);
                    v.setClickable(false); v.setFocusable(false);
                    v.getHolder().setFormat(a); // Exact HAL format validated by daemon before creation.
                    v.getHolder().addCallback(new SurfaceHolder.Callback() {
                        public void surfaceCreated(SurfaceHolder h) { }
                        public void surfaceChanged(SurfaceHolder h, int f, int w, int z) { signal.countDown(); }
                        public void surfaceDestroyed(SurfaceHolder h) {
                            if (view == v && !ended) { ended = true; notifyState(); }
                            signal.countDown();
                        }
                    });
                    root.addView(v, 1); layout();
                    resize = new android.view.View.OnLayoutChangeListener() {
                        public void onLayoutChange(android.view.View r, int l, int t, int rr, int bb, int ol, int ot, int or, int ob) {
                            if (view != v) {root.removeOnLayoutChangeListener(this);return;}
                            if (rr-l != or-ol || bb-t != ob-ot) layout();
                        }
                    };
                    root.addOnLayoutChangeListener(resize);
                    return 0;
                });
                activity.runOnUiThread(task);
                int status = task.get(3, TimeUnit.SECONDS);
                if (status != 0) { out.writeInt(status); return; }
                if (!signal.await(3, TimeUnit.SECONDS) || ended || view == null || !view.getHolder().getSurface().isValid()) {
                    close(); out.writeInt(1); return;
                }
                out.writeInt(0); out.writeInt(x); out.writeInt(y); out.writeInt(width); out.writeInt(height);
                view.getHolder().getSurface().writeToParcel(out, 0);
                return;
            }
            if (id != instance) {out.writeInt(1);return;}
            if (op == 4) {close();out.writeInt(0);return;}
            if (ended || !active || view == null) {out.writeInt(6);return;}
            if (op == 2) {
                FutureTask<Integer> task = new FutureTask<>(() -> {
                    FrameLayout root = activity.anwRoot();
                    if (root == null || ended) return 6;
                    boolean automatic = a == 0 && b == 0 && c == 0 && d == 0;
                    if (!automatic && (a<0 || b<0 || c<1 || d<1 || c>16384 || d>16384 ||
                        (long)a+c>root.getWidth() || (long)b+d>root.getHeight())) return 2;
                    requestedX=a;requestedY=b;requestedW=c;requestedH=d;layout();return 0;
                });
                activity.runOnUiThread(task);int status=task.get(3,TimeUnit.SECONDS);
                if(status!=0){out.writeInt(status);return;}
            }
            out.writeInt(0);out.writeInt(x);out.writeInt(y);out.writeInt(width);out.writeInt(height);
        } catch (Exception e) { if (op != 9) close(); out.setDataPosition(0);out.writeInt(5); }
    }
}
