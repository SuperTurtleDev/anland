package com.anlandnext.awl;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraAccessException;
import android.os.Build;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import java.io.IOException;

/** Window ownership/permissions stay in the Activity; capture is NDK Camera2. */
final class AwlCamera {
    static { System.loadLibrary("awlcam"); }
    private final Activity activity;
    private final long handle;
    private boolean requested, active;
    AwlCamera(Activity activity) { this.activity = activity; handle = create(); }
    synchronized void setActive(boolean active) { this.active = active; setActive(handle, active); }
    synchronized void ownerGone() { active = false; ownerGone(handle); }

    // Called from OPEN with the native service lock held, before disrupting any active stream.
    private boolean supportsConcurrent(String[] ids) {
        if (Build.VERSION.SDK_INT < 30) return false;
        try {
            CameraManager manager = activity.getSystemService(CameraManager.class);
            return manager != null && CameraPolicy.supports(ids, manager.getConcurrentCameraIds());
        } catch (CameraAccessException | RuntimeException unavailable) { return false; }
    }
    synchronized void transact(Parcel data, Parcel reply) {
        int pos = data.dataPosition();
        int op = data.readInt(); data.setDataPosition(pos);
        if (op == 5 && !active) { reply.writeInt(1); return; }
        if (op == 5 && activity.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            reply.writeInt(4);
            if (!requested) {
                requested = true;
                activity.runOnUiThread(() -> {
                    synchronized (AwlCamera.this) {
                        if (!active || activity.isFinishing() || activity.isDestroyed()) {
                            requested = false;
                            return;
                        }
                        activity.requestPermissions(new String[]{Manifest.permission.CAMERA}, 702);
                    }
                });
            }
            return;
        }
        if (op == 5 || op == 8) {
            data.setDataPosition(pos + 9 * 4);
            if (data.readInt() != 1) { reply.writeInt(8); return; }
            try (ParcelFileDescriptor fd = ParcelFileDescriptor.CREATOR.createFromParcel(data)) {
                data.setDataPosition(pos);
                if (fd == null) reply.writeInt(8);
                else transact(handle, data, reply, fd.getFd());
            } catch (IOException e) { reply.setDataPosition(0); reply.writeInt(6); }
        } else transact(handle, data, reply, -1);
    }
    static native void peerGone();
    private static native long create();
    private static native void setActive(long handle, boolean active);
    private static native void ownerGone(long handle);
    private native void transact(long handle, Parcel data, Parcel reply, int fd);
}
