package com.anlandnext.bridge;

import android.os.Parcel;
import android.view.Surface;

/** Entry point for API 33. Its only class path is the module's own dex jar. */
public final class Bridge {
    private Bridge() {}
    private static native int run();
    private static native boolean copyRemaining(long source, Parcel copy);
    private static native long acquire(long source, Surface surface, int consumed);

    // source is a borrowed AParcel pointer valid only during this callback.
    private static long read(long source) {
        Parcel copy = Parcel.obtain();
        try {
            if (!copyRemaining(source, copy)) return 0;
            copy.setDataPosition(0);
            Surface surface = Surface.CREATOR.createFromParcel(copy);
            if (surface == null) return 0;
            try {
                return surface.isValid() ? acquire(source, surface, copy.dataPosition()) : 0;
            } finally {
                surface.release();
            }
        } finally {
            copy.recycle();
        }
    }

    public static void main(String[] args) {
        System.load(args[0]);
        System.exit(run());
    }
}
