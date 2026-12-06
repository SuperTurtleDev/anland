package com.anlandnext.awl.plugin;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.view.KeyEvent;
import android.view.View;
import android.widget.FrameLayout;
import java.util.function.Supplier;
import org.json.JSONObject;

/** API 1 for trusted, Activity-local .awlplug packages. All calls run on the UI thread. */
public interface AwlPlugin {
    int API_VERSION = 1;
    String id();
    String title(Context context);
    default int apiVersion() { return API_VERSION; }
    void register(Registration registration) throws Exception;

    interface Registration {
        Context context();
        SharedPreferences preferences();
        void value(String key, Supplier<String> value);
        void settings(String id, String title, SettingsPage page);
        void service(String id, ServiceFactory factory);
        /** Missing endpoints become virtual services; a later factory fills the node. */
        void dependsOn(String service, String dependency);
    }
    interface SettingsPage { View create(Activity activity, SharedPreferences preferences); }
    interface ServiceFactory { Service create(Session session) throws Exception; }
    interface Service {
        void start(JSONObject args) throws Exception;
        void stop() throws Exception;
        default boolean canStop() { return true; }
    }
    /** Optional Service capability reached through request_fd. The host takes
     *  ownership of a non-negative descriptor and closes it after delivery;
     *  -1 means no descriptor for this key (reported as unsupported). */
    interface FdRequestHandler {
        int fd(String key) throws Exception;
    }
    interface Handle extends AutoCloseable { @Override void close(); }
    /** Original/replacement KeyEvent passes on; null consumes. Events are borrowed. */
    interface KeyHook { KeyEvent onKey(KeyEvent event); }
    interface Session {
        Activity activity();
        SharedPreferences preferences();
        int width();
        int height();
        /** Ordinary Android child: native bounds, Z order, hit testing and touch dispatch. */
        Handle view(View view, FrameLayout.LayoutParams layout);
        Handle keyboard(KeyHook hook);
        void pointerMotion(float x, float y, float dx, float dy);
        void pointerButton(int evdevButton, boolean pressed);
        void scroll(float vertical, float horizontal); // zero/zero ends finger scroll
        void touchContact(int action, int id, float x, float y); // 0 down, 1 up, 2 move, 3 cancel
        void key(int evdevCode, boolean pressed, int androidMetaState);
    }
}
