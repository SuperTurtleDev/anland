package com.anland.consumer;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Inet4Address;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** The service owns the listeners. Only a paired browser can take over the selected output. */
public final class ShareService extends Service {
    static final String SETTINGS = "show_desktop_share";
    private static final String CHANNEL = "desktop_share";
    private static final String STOP = "stop";
    private static final Set<Runnable> observers = new HashSet<>();
    private static ShareService current;
    private static String reserved;
    private final Handler main = new Handler(Looper.getMainLooper());
    private String socket, name;
    private ShareServer server;
    private SharePeer peer;
    private boolean stopping;

    static boolean reserved(String path) { return path != null && path.equals(reserved); }
    static boolean active() { return current != null; }
    static void observe(Runnable observer) { observers.add(observer); }
    static void unobserve(Runnable observer) { observers.remove(observer); }

    private static void changed() {
        for (Runnable observer : new ArrayList<>(observers)) observer.run();
    }

    static String status(Context context) {
        if (current == null) return "";
        if (current.stopping || current.server == null) return context.getString(R.string.share_pending);
        return context.getString(R.string.share_status, current.server.urls(), current.peer == null
                ? context.getString(R.string.share_waiting)
                : context.getString(R.string.share_paired) + " · " + current.name);
    }

    static void launch(Context context, String password, boolean remember, String address, String ipv6, int port,
                       ShareConfig config, boolean match) {
        context.startForegroundService(new Intent(context, ShareService.class)
                .putExtra("password", password).putExtra("remember", remember).putExtra("ip", address)
                .putExtra("ipv6", ipv6)
                .putExtra("port", port).putExtra("width", config.width).putExtra("height", config.height)
                .putExtra("fps", config.fps).putExtra("mbps", config.mbps)
                .putExtra("sound", config.sound).putExtra("match", match));
    }

    static void stopSharing() {
        if (current != null) current.shutdown();
    }

    private void shutdown() {
        stopping = true;
        if (server != null) server.close();
        if (peer != null) peer.stop();
        else stopSelf();
        changed();
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (intent == null || STOP.equals(intent.getAction())) {
            shutdown();
            return START_NOT_STICKY;
        }
        if (current != null) return START_NOT_STICKY;
        current = this;
        try {
            getSystemService(NotificationManager.class).createNotificationChannel(
                    new NotificationChannel(CHANNEL, getString(R.string.share_title),
                            NotificationManager.IMPORTANCE_LOW));
            PendingIntent settings = PendingIntent.getActivity(this, 0,
                    new Intent(this, SettingsActivity.class).setAction(SETTINGS).putExtra(SETTINGS, true),
                    PendingIntent.FLAG_IMMUTABLE);
            PendingIntent stop = PendingIntent.getService(this, 0,
                    new Intent(this, ShareService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
            startForeground(3, new Notification.Builder(this, CHANNEL)
                    .setSmallIcon(R.mipmap.ic_launcher).setContentTitle(getString(R.string.share_title))
                    .setContentText(getString(R.string.share_subtitle)).setContentIntent(settings).setOngoing(true)
                    .addAction(new Notification.Action.Builder(null, getString(R.string.share_stop), stop).build())
                    .build());
            changed();
            new Thread(() -> listen(intent), "Anland share").start();
        } catch (RuntimeException error) {
            failed(error);
        }
        return START_NOT_STICKY;
    }

    private void listen(Intent intent) {
        try (InputStream in = getAssets().open("share.html")) {
            ByteArrayOutputStream html = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) html.write(buffer, 0, n);
            String page = html.toString("UTF-8");
            ShareCodecs codecs = ShareCodecs.discover(getApplicationContext());
            page = page.replace("@hardware@", codecs.hints());
            page = page.replace("@encoders@", codecs.encoders());
            for (String field : new String[]{"width", "height", "fps", "mbps"})
                page = page.replace("@" + field + "@", Integer.toString(intent.getIntExtra(field, 0)));
            for (String field : new String[]{"match", "sound"})
                page = page.replace("@" + field + "@", intent.getBooleanExtra(field, true) ? "checked" : "");
            InetAddress ip = InetAddress.getByName(intent.getStringExtra("ip"));
            String extra = intent.getStringExtra("ipv6");
            InetAddress ip6 = extra == null ? null : InetAddress.getByName(extra);
            Map<InetAddress,String> local = ShareAddress.interfaces();
            if (!(ip instanceof Inet4Address) || (!ip.isAnyLocalAddress() && !local.containsKey(ip)))
                throw new IllegalArgumentException("IPv4 address no longer available");
            if (ip6 != null && (!ShareAddress.selectable(ip6) || !local.containsKey(ip6)))
                throw new IllegalArgumentException("IPv6 address no longer available");
            ShareServer created = new ShareServer(ip, ip6, intent.getIntExtra("port", 8080),
                    page.getBytes(StandardCharsets.UTF_8), intent.getStringExtra("password"), this::desktops,
                    (path, label, offer, config) -> answer(path, label, offer, config, codecs));
            try (ShareServer listener = created) {
                boolean remember = intent.getBooleanExtra("remember", false);
                SharedPreferences devices = new SharePassword(this)
                        .configure(intent.getStringExtra("password"), remember);
                intent.removeExtra("password");
                if (devices != null) listener.persistDevices(devices.getAll(), (key, expires) -> {
                    if (expires == null) devices.edit().remove(key).apply();
                    else devices.edit().putLong(key, expires).apply();
                });
                else if (remember) main.post(() -> Toast.makeText(this,
                        R.string.share_remember_failed, Toast.LENGTH_LONG).show());
                main.post(() -> {
                    if (stopping || current != this) listener.close();
                    else {
                        server = listener;
                        changed();
                    }
                });
                listener.serve(() -> main.post(ShareService::changed));
            }
        } catch (Exception error) {
            main.post(() -> { if (!stopping) failed(error); });
        }
    }

    private void failed(Exception error) {
        Log.w("AnlandShare", "Listener failed", error);
        Toast.makeText(this, R.string.share_failed, Toast.LENGTH_LONG).show();
        shutdown();
    }

    private synchronized Map<String,String> desktops() throws Exception {
        boolean root = getSharedPreferences("anland_settings", MODE_PRIVATE)
                .getBoolean(SettingsActivity.KEY_USE_ROOT, true);
        Map<String,String> available = new LinkedHashMap<>();
        if (root) {
            Map<String,String> running = DroidspacesAnland.runningSessions(DroidspacesAnland.show());
            if (running != null) available.putAll(running);
        }
        String path = MainActivity.configuredSocket(this);
        if (!available.containsKey(path) && MainActivity.isSocketFile(this, path, root))
            available.put(path, getString(R.string.projection_standalone_source));
        CompletableFuture<Map<String,String>> result = new CompletableFuture<>();
        main.post(() -> {
            MainActivity.addOpenProjectionSources(available);
            result.complete(available);
        });
        return result.get(5, TimeUnit.SECONDS);
    }

    private String answer(String path, String label, String offer, ShareConfig config, ShareCodecs codecs) throws Exception {
        CompletableFuture<String> result = new CompletableFuture<>();
        main.post(() -> {
            if (stopping || peer != null || reserved != null || result.isCancelled()
                    || (ProjectionController.current() != null
                        && path.equals(ProjectionController.current().owner().resolveSocketPath()))
                    || (ExtendedDisplayController.current() != null
                        && path.equals(ExtendedDisplayController.current().owner().resolveSocketPath()))) {
                result.complete(null);
                return;
            }
            socket = path;
            name = label;
            reserved = path;
            MainActivity window = MainActivity.windowForSocket(socket);
            if (window != null) window.sharingChanged();
            peer = new SharePeer(getApplicationContext(), socket, config, offer, codecs, result,
                    () -> main.post(this::release));
            changed();
        });
        try {
            String sdp = result.get(15, TimeUnit.SECONDS);
            if (sdp == null) throw new IllegalStateException("Output busy");
            return sdp;
        } finally {
            result.cancel(false);
        }
    }

    private void release() {
        peer = null;
        reserved = null;
        MainActivity window = MainActivity.windowForSocket(socket);
        if (window != null) window.sharingChanged();
        changed();
        if (stopping && current == this) stopSelf();
    }

    @Override public void onDestroy() {
        stopping = true;
        if (server != null) server.close();
        if (peer != null) peer.stop();
        if (current == this) current = null;
        changed();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
