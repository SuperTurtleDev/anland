package com.anland.consumer;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/** Keeps the external output alive while its controller window is backgrounded. */
public final class ProjectionService extends Service {
    private static final String CHANNEL = "external_projection";
    private static final String STOP = "com.anland.consumer.STOP_PROJECTION";
    private static final String EXTRA_SESSION = "projection_session";
    private static final int NOTIFICATION_ID = 2;
    private static ProjectionService running;
    private long session;
    // Each session gets its own identifier, so a new notification has to cancel
    // the previous pair explicitly; otherwise the old PendingIntents (and the
    // activity/service tokens they hold) outlive the session that made them.
    private PendingIntent contentIntent;
    private PendingIntent stopAction;

    static void launch(Context context, long session) {
        context.startForegroundService(new Intent(context, ProjectionService.class)
                .putExtra(EXTRA_SESSION, session));
    }

    static void sessionEnded(long session) {
        if (running != null && running.session == session) {
            running.session = 0;
            running.cancelNotificationIntents();
            running.stopForeground(STOP_FOREGROUND_REMOVE);
            running.stopSelf();
        }
    }

    private void cancelNotificationIntents() {
        if (contentIntent != null) {
            contentIntent.cancel();
            contentIntent = null;
        }
        if (stopAction != null) {
            stopAction.cancel();
            stopAction = null;
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        running = this;
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, getString(R.string.projection_title),
                        NotificationManager.IMPORTANCE_LOW));
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        ProjectionController controller = ProjectionController.current();
        ExtendedDisplayController extended = ExtendedDisplayController.current();
        long requested = intent == null ? 0 : intent.getLongExtra(EXTRA_SESSION, 0);
        if (intent != null && STOP.equals(intent.getAction())) {
            if (controller != null && controller.session() == requested)
                controller.stop();
            else if (extended != null && extended.session() == requested)
                extended.stop();
            else if (controller == null && extended == null)
                stopSelf(startId);
            return START_NOT_STICKY;
        }

        try {
            // Promote even if the display was removed before the start was delivered.
            Notification notification = notification(controller, extended);
            if (Build.VERSION.SDK_INT >= 34)
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            else
                startForeground(NOTIFICATION_ID, notification);
        } catch (IllegalStateException | SecurityException error) {
            Log.w("AnlandProjection", "Could not enter foreground", error);
            if (controller != null)
                controller.fail(R.string.projection_failed);
            if (extended != null)
                extended.fail(R.string.projection_extend_failed);
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (controller != null) {
            session = controller.session();
            controller.showOutput(requested);
        } else if (extended != null) {
            session = extended.session();
            extended.showOutput(requested);
        } else {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    private Notification notification(ProjectionController controller, ExtendedDisplayController extended) {
        cancelNotificationIntents();
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(getString(R.string.projection_title))
                .setOnlyAlertOnce(true)
                .setOngoing(true);
        if (controller != null) {
            long token = controller.session();
            Intent stop = new Intent(this, ProjectionService.class).setAction(STOP)
                    .putExtra(EXTRA_SESSION, token).setIdentifier(Long.toString(token));
            contentIntent = PendingIntent.getActivity(this, 0, controller.projectionSettingsIntent(),
                    PendingIntent.FLAG_IMMUTABLE);
            stopAction = PendingIntent.getService(this, 0, stop, PendingIntent.FLAG_IMMUTABLE);
            builder.setContentText(getString(R.string.projection_notification, controller.displayName()))
                    .setContentIntent(contentIntent)
                    .addAction(new Notification.Action.Builder(null, getString(R.string.projection_stop),
                            stopAction).build());
        } else if (extended != null) {
            long token = extended.session();
            Intent stop = new Intent(this, ProjectionService.class).setAction(STOP)
                    .putExtra(EXTRA_SESSION, token).setIdentifier(Long.toString(token));
            Intent desktop = new Intent(this, MainActivity.class)
                    .setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            contentIntent = PendingIntent.getActivity(this, 0, desktop, PendingIntent.FLAG_IMMUTABLE);
            stopAction = PendingIntent.getService(this, 0, stop, PendingIntent.FLAG_IMMUTABLE);
            builder.setContentText(getString(R.string.projection_extend_active, extended.display().getName()))
                    .setContentIntent(contentIntent)
                    .addAction(new Notification.Action.Builder(null, getString(R.string.projection_extend_stop),
                            stopAction).build());
        }
        return builder.build();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        if (running == this)
            running = null;
        cancelNotificationIntents();
        ProjectionController controller = ProjectionController.current();
        if (controller != null && controller.session() == session)
            controller.fail(R.string.projection_failed);
        ExtendedDisplayController extended = ExtendedDisplayController.current();
        if (extended != null && extended.session() == session)
            extended.fail(R.string.projection_extend_failed);
        super.onDestroy();
    }
}
