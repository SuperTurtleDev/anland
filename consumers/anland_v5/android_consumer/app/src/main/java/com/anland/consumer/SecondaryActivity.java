package com.anland.consumer;

import android.app.Activity;
import android.app.ActivityOptions;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.Toast;

/**
 * A secondary window. Behaviour is identical to {@link MainActivity} -- it inherits
 * everything -- but it is declared separately in the manifest with
 * {@code documentLaunchMode="always"} so each launch spins up a new task/window in
 * the same process. Launch it with the {@code EXTRA_SOCKET_PATH} / {@code
 * EXTRA_WINDOW_NAME} extras to point it at another daemon and title its window.
 *
 * The launcher icon keeps starting {@link MainActivity} (the default socket, window
 * name "anland"); this class is not exposed in the launcher.
 */
public class SecondaryActivity extends MainActivity {
    /** Starts projection with Settings still in the foreground. */
    public static final class Projection extends SecondaryActivity {
        private static final String EXTRA_LAUNCH = "projection_launch";
        private static final String EXTRA_DISPLAY = "projection_target_display";
        private static long pending;
        private final Runnable initialProjectionObserver = this::checkInitialProjection;

        static boolean isOpening() { return pending != 0; }

        static void launch(Activity settings, String socket, String name, int displayId) {
            if (isOpening() || ProjectionController.current() != null)
                return;
            long launch = SystemClock.elapsedRealtimeNanos();
            pending = launch;
            ProjectionController.changed();
            Intent intent = new Intent(settings, Projection.class)
                    .putExtra(EXTRA_SOCKET_PATH, socket)
                    .putExtra(EXTRA_WINDOW_NAME, name)
                    .putExtra(EXTRA_LAUNCH, launch)
                    .putExtra(EXTRA_DISPLAY, displayId)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
            try {
                settings.startActivity(intent, ActivityOptions.makeTaskLaunchBehind().toBundle());
            } catch (ActivityNotFoundException | SecurityException error) {
                finishLaunch(launch);
                Toast.makeText(settings, R.string.projection_failed, Toast.LENGTH_SHORT).show();
                return;
            }
            new Handler(Looper.getMainLooper()).postDelayed(() -> finishLaunch(launch), 5000);
        }

        private static void finishLaunch(long launch) {
            if (launch != 0 && pending == launch) {
                pending = 0;
                ProjectionController.changed();
            }
        }

        @Override protected void onCreate(Bundle state) {
            super.onCreate(state);
            if (isFinishing())
                finishLaunch(getIntent().getLongExtra(EXTRA_LAUNCH, 0));
        }

        @Override protected void onStart() {
            super.onStart();
            if (!isFinishing() && startIfPending(this)) {
                ProjectionController.observe(initialProjectionObserver);
                checkInitialProjection();
            }
        }

        private void checkInitialProjection() {
            ProjectionController active = ProjectionController.current();
            boolean ownsProjection = active != null && active.owner() == this;
            if (ownsProjection && !active.isProjecting())
                return;
            // Once the external surface is ready, this window can be reused as a local desktop.
            ProjectionController.unobserve(initialProjectionObserver);
            if (!ownsProjection && !isFinishing())
                finishAndRemoveTask();
        }

        @Override protected void onDestroy() {
            ProjectionController.unobserve(initialProjectionObserver);
            super.onDestroy();
        }

        boolean startIfPending(MainActivity owner) {
            long launch = getIntent().getLongExtra(EXTRA_LAUNCH, 0);
            if (launch == 0 || launch != pending)
                return false;
            owner.startProjection(this, getIntent().getIntExtra(EXTRA_DISPLAY, -1));
            finishLaunch(launch);
            return true;
        }
    }
}
