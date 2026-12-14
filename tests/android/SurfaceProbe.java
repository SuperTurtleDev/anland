package com.anlandnext.bridge;

import android.graphics.SurfaceTexture;
import android.os.Binder;
import android.os.Build;
import android.os.Parcel;
import android.view.Surface;
import java.lang.reflect.Method;

/** Runs on a disposable emulator in app_process64, without a host APK. */
public final class SurfaceProbe {
    private static final int WIDTH = 91, HEIGHT = 63;
    private static final long WINDOW = 0x1020304050607080L;
    private static final long HOST = 0x7abc5678edcb4321L;

    private static native boolean hasNativeReader();
    private static native void decode(Parcel parcel, boolean useNative, boolean worker,
            int width, int height, int expectedEnd);

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void valid(Surface source, boolean child, boolean useNative, boolean worker) {
        Parcel data = Parcel.obtain();
        try {
            Binder token = new Binder();
            if (child) {
                data.writeInt(0); // ANW reply status and origin
                data.writeInt(-17);
                data.writeInt(24);
            } else data.writeLong(WINDOW);
            data.writeInt(WIDTH);
            data.writeInt(HEIGHT);
            int start = data.dataPosition();
            source.writeToParcel(data, 0);
            int end = data.dataPosition();
            if (!child) {
                data.writeStrongBinder(token);
                data.writeLong(HOST);
            }
            data.setDataPosition(0);
            if (child) {
                check(data.readInt() == 0 && data.readInt() == -17 && data.readInt() == 24, "ANW header");
            } else check(data.readLong() == WINDOW, "window ID");
            check(data.readInt() == WIDTH && data.readInt() == HEIGHT && data.dataPosition() == start, "prefix");
            decode(data, useNative, worker, WIDTH, HEIGHT, end);
            check(data.dataPosition() == end, "wrong Surface length");
            if (!child) {
                check(data.readStrongBinder() == token, "trailing Binder lost");
                check(data.readLong() == HOST, "trailing 64-bit host lost");
            }
            check(data.dataAvail() == 0, "trailing bytes");
            check(source.isValid(), "reader consumed the original Surface");
        } finally {
            data.recycle();
        }
    }

    private static void invalid(boolean useNative, boolean worker, boolean truncated) {
        Parcel data = Parcel.obtain();
        try {
            data.writeLong(WINDOW);
            int start = data.dataPosition();
            if (truncated) data.writeString("unfinished");
            data.setDataPosition(start);
            decode(data, useNative, worker, 0, 0, -1);
            if (!useNative) check(data.dataPosition() == start, "failed fallback advanced the caller");
        } finally {
            data.recycle();
        }
    }

    public static void main(String[] args) {
        try {
            int api = Integer.parseInt(args[1]);
            check(Build.VERSION.SDK_INT == api, "unexpected API level");
            System.load(args[0]);
            Method run = Bridge.class.getDeclaredMethod("run");
            run.setAccessible(true);
            check((Integer)run.invoke(null) == 0, "Bridge initialization");
            check(hasNativeReader() == (api >= 34), "unexpected system reader availability");
            SurfaceTexture texture = new SurfaceTexture(false);
            try {
                texture.setDefaultBufferSize(WIDTH, HEIGHT);
                Surface source = new Surface(texture);
                try {
                    for (boolean useNative : new boolean[]{false, true}) {
                        if (useNative && !hasNativeReader()) continue;
                        for (boolean worker : new boolean[]{false, true}) {
                            System.out.println("reader=" + (useNative ? "native" : "compat") + " worker=" + worker);
                            valid(source, false, useNative, worker);
                            valid(source, true, useNative, worker);
                            invalid(useNative, worker, false);
                            invalid(useNative, worker, true);
                            valid(source, false, useNative, worker);
                        }
                    }
                } finally { source.release(); }
            } finally { texture.release(); }
            System.out.println("PASS SurfaceProbe API " + api);
            System.out.flush();
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace(System.err);
            System.exit(1);
        }
    }
}
