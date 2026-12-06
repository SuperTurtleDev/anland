package com.anlandnext.awl;

import android.os.Parcel;
import android.widget.Toast;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;
import org.json.JSONTokener;

/** Registered Activity actions only; no reflection, Intents or command execution. */
final class AwlFeatures {
    static void transact(AwlWindowActivity activity, BooleanSupplier available, Parcel in, Parcel out) {
        int enabled = in.readInt();
        String id = in.readString(), args = in.readString();
        if (id == null || id.isEmpty() || bytes(id) > 128 || args == null || bytes(args) > 3072) {
            out.writeInt(4); return;
        }
        if (!id.equals("awl:toast")) { out.writeInt(2); return; }
        if (enabled == 0) { out.writeInt(3); return; }
        if (enabled != 1) { out.writeInt(4); return; }
        final String text, duration;
        try {
            JSONTokener parser = new JSONTokener(args);
            Object value = parser.nextValue();
            if (!(value instanceof JSONObject) || parser.nextClean() != 0) { out.writeInt(4); return; }
            JSONObject config = (JSONObject)value;
            for (Iterator<String> keys = config.keys(); keys.hasNext();) {
                String key = keys.next();
                if (!key.equals("text") && !key.equals("duration")) { out.writeInt(4); return; }
            }
            Object message = config.get("text");
            Object length = config.has("duration") ? config.get("duration") : "short";
            if (!(message instanceof String) || !(length instanceof String)) { out.writeInt(4); return; }
            text = (String)message; duration = (String)length;
            if (text.isEmpty() || bytes(text) > 1024 || text.indexOf('\0') >= 0 ||
                    (!duration.equals("short") && !duration.equals("long"))) { out.writeInt(4); return; }
        } catch (org.json.JSONException e) { out.writeInt(4); return; }
        FutureTask<Integer> task = new FutureTask<>(() -> {
            if (!available.getAsBoolean() || activity.isFinishing() || activity.isDestroyed()) return 5;
            Toast.makeText(activity, text, duration.equals("long") ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT).show();
            return 0;
        });
        activity.runOnUiThread(task);
        int status;
        try { status = task.get(3, TimeUnit.SECONDS); }
        catch (java.util.concurrent.TimeoutException e) { task.cancel(false); status = 5; }
        catch (InterruptedException e) { task.cancel(false); Thread.currentThread().interrupt(); status = 5; }
        catch (java.util.concurrent.ExecutionException e) { status = 7; }
        out.writeInt(status);
    }
    private static int bytes(String value) { return value.getBytes(StandardCharsets.UTF_8).length; }
}
