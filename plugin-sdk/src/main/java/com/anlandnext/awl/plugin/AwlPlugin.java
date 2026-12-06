package com.anlandnext.awl.plugin;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;

/** API 3 for trusted, Activity-local .awlplug packages sharing one class loader. All calls run on the UI thread. */
public interface AwlPlugin {
    int API_VERSION = 3;
    String id();
    String title(Context context);
    default int apiVersion() { return API_VERSION; }
    /** Declarations only; the same object then routes the plugin's own calls. */
    void register(PluginApi api) throws Exception;

    /** Registration handle and, once register has returned, the router as a client request sees it. */
    interface PluginApi {
        Context context();
        SharedPreferences preferences();
        void settings(String id, String title, SettingsPage page);
        /** Keys starting with "id:" are offered to the handler, longest id first; an unconsumed key falls to a shorter id. */
        void getvar(String id, KeyRoutes.Getvar<Activity> handler);
        void setvar(String id, KeyRoutes.Setvar<Activity> handler);
        void getFd(String id, KeyRoutes.GetFd<Activity> handler);
        /** A null factory only declares the id: it has no start of its own. */
        void service(String id, ServiceFactory factory);
        /** Puts id into the set setId: a start or stop of the set is sent to id as well. */
        void join(String id, String setId);
        /** The routing a client request gets. Only inside handlers; any status but success is thrown. */
        void start(String id) throws Status.Failure;
        void stop(String id) throws Status.Failure;
        String getvar(String key) throws Status.Failure;
        void setvar(String key, String value) throws Status.Failure;
        /** Descriptor owned by the caller. */
        int getFd(String key) throws Status.Failure;
    }
    interface SettingsPage { View create(Activity activity, SharedPreferences preferences); }
    interface ServiceFactory { Service create(Session session) throws Exception; }
    interface Service {
        void start() throws Exception;
        void stop() throws Exception;
    }
    interface Handle extends AutoCloseable { @Override void close(); }
    /** Activity-style dispatch in registration order: true consumes before the View tree and the host, false passes on. Events are borrowed. */
    interface InputHook {
        default boolean dispatchKeyEvent(KeyEvent event) { return false; }
        default boolean dispatchTouchEvent(MotionEvent event) { return false; }
        default boolean onGenericMotionEvent(MotionEvent event) { return false; }
    }
    interface Session {
        Activity activity();
        SharedPreferences preferences();
        int width();
        int height();
        /** Ordinary Android child: native bounds, Z order, hit testing and touch dispatch. */
        Handle view(View view, FrameLayout.LayoutParams layout);
        Handle input(InputHook hook);
        /** Reserves blank strips (pixels) around the Wayland content; returns the totals of every service per side {left, top, right, bottom}, this one last. */
        int[] insets(int left, int top, int right, int bottom);
        /** Display zoom in percent (100 = 1:1): Wayland logical size = pixels * 100 / zoom; 100 when the daemon is unreachable. */
        int zoom();
        void pointerMotion(float x, float y, float dx, float dy);
        void pointerButton(int evdevButton, boolean pressed);
        void scroll(float vertical, float horizontal); // zero/zero ends finger scroll
        void touchContact(int action, int id, float x, float y); // 0 down, 1 up, 2 move, 3 cancel
        void key(int evdevCode, boolean pressed, int androidMetaState);
    }
}
