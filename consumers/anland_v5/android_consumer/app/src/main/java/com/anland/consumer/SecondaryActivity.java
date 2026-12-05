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
        private static final String EXTRA_EXTEND = "projection_extend_desktop";
        private static final String STATE_PROJECTION_STARTED = "projection_started";
        private static long pending;
        private final Runnable initialProjectionObserver = this::checkInitialProjection;
        /** Set once this instance started its projection, so a later onStart never finishes it. */
        private boolean projectionStarted;

        static boolean isOpening() { return pending != 0; }

        static void launch(Activity settings, String socket, String name, int displayId, boolean extend) {
            if (isOpening() || ProjectionController.current() != null || ExtendedDisplayController.current() != null)
                return;
            long launch = SystemClock.elapsedRealtimeNanos();
            pending = launch;
            ProjectionController.changed();
            Intent intent = new Intent(settings, Projection.class)
                    .putExtra(EXTRA_SOCKET_PATH, socket)
                    .putExtra(EXTRA_WINDOW_NAME, name)
                    .putExtra(EXTRA_LAUNCH, launch)
                    .putExtra(EXTRA_DISPLAY, displayId)
                    .putExtra(EXTRA_EXTEND, extend)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
            try {
                settings.startActivity(intent, ActivityOptions.makeTaskLaunchBehind().toBundle());
            } catch (ActivityNotFoundException | SecurityException error) {
                finishLaunch(launch);
                Toast.makeText(settings, extend ? R.string.projection_extend_failed
                        : R.string.projection_failed, Toast.LENGTH_SHORT).show();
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
            // The window outlives the projection as a local desktop, so a recreation must
            // not forget that this instance already consumed its launch token. Keep the
            // flag if super.onCreate() already started (or deduplicated) the projection.
            projectionStarted = projectionStarted
                    || (state != null && state.getBoolean(STATE_PROJECTION_STARTED, false));
            if (isFinishing())
                finishLaunch(getIntent().getLongExtra(EXTRA_LAUNCH, 0));
        }

        @Override protected void onSaveInstanceState(Bundle state) {
            super.onSaveInstanceState(state);
            state.putBoolean(STATE_PROJECTION_STARTED, projectionStarted);
        }

        @Override protected void onStart() {
            super.onStart();
            if (isFinishing())
                return;
            if (startIfPending(this)) {
                ProjectionController.observe(initialProjectionObserver);
                checkInitialProjection();
            } else if (!projectionStarted && getIntent().getLongExtra(EXTRA_LAUNCH, 0) != 0) {
                // The launch token expired (5s timeout) or a newer launch replaced it,
                // so this task will never start a projection: drop it instead of
                // leaving an invisible background task behind.
                finishAndRemoveTask();
            }
        }

        private void checkInitialProjection() {
            ProjectionController active = ProjectionController.current();
            ExtendedDisplayController extended = ExtendedDisplayController.current();
            boolean ownsProjection = active != null && active.owner() == this;
            boolean ownsExtension = extended != null && extended.owner() == this;
            if ((ownsProjection && !active.isProjecting()) || (ownsExtension && !extended.isExtending()))
                return;
            // Once the external surface is ready, this window can be reused as a local desktop.
            ProjectionController.unobserve(initialProjectionObserver);
            if (!ownsProjection && !ownsExtension && !isFinishing())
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
            int displayId = getIntent().getIntExtra(EXTRA_DISPLAY, -1);
            if (getIntent().getBooleanExtra(EXTRA_EXTEND, false))
                owner.startExtension(this, displayId);
            else
                owner.startProjection(this, displayId);
            projectionStarted = true;
            // The token is spent: drop it so a later recreation (or a second onStart)
            // cannot mistake this window for one that still has to start a projection.
            getIntent().removeExtra(EXTRA_LAUNCH);
            finishLaunch(launch);
            return true;
        }
    }
}
