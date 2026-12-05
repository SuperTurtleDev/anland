package com.anland.consumer;

import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.content.Intent;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;

interface SecondaryDisplayHost {
    void close();
    void setPreferredMode(int mode);
    default void resetInput() {}

    interface Listener {
        void surfaceChanged(Surface surface, int width, int height);
        void surfaceDestroyed();
        void hostLost();
    }

    static SecondaryDisplayHost launchActivity(MainActivity owner, Display display,
                                               ExtendedDisplayController.Output output) {
        int id = display.getDisplayId();
        long token = ExtendedDisplayActivity.register(output);
        Intent intent = new Intent(owner, ExtendedDisplayActivity.class)
                .putExtra(ExtendedDisplayActivity.EXTRA_TOKEN, token)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
        try {
            ActivityManager manager = owner.getSystemService(ActivityManager.class);
            if (manager != null && manager.isActivityStartAllowedOnDisplay(owner, id, intent)) {
                owner.startActivity(intent, ActivityOptions.makeBasic().setLaunchDisplayId(id).toBundle());
                return new SecondaryDisplayHost() {
                    @Override public void close() { ExtendedDisplayActivity.close(token); }
                    @Override public void setPreferredMode(int mode) {
                        ExtendedDisplayActivity.setPreferredMode(token, mode);
                    }
                    @Override public void resetInput() { ExtendedDisplayActivity.resetInput(token); }
                };
            }
        } catch (RuntimeException error) {
            android.util.Log.i("AnlandExternal", "External activity unavailable on display " + id, error);
        }
        ExtendedDisplayActivity.close(token);
        return null;
    }

    static SecondaryDisplayHost showPresentation(MainActivity owner, Display display, Listener listener,
                                                 int preferredMode) {
        ExternalDisplayPresentation presentation = new ExternalDisplayPresentation(owner, display,
                new ExternalDisplayPresentation.Listener() {
                    @Override public void onOutputChanged(ExternalDisplayPresentation source, Surface surface,
                                                          int width, int height) {
                        listener.surfaceChanged(surface, width, height);
                    }

                    @Override public void onSurfaceDestroyed(ExternalDisplayPresentation source) {
                        listener.surfaceDestroyed();
                    }

                    @Override public void onOutputLost(ExternalDisplayPresentation source) {
                        listener.hostLost();
                    }
                });
        try {
            presentation.setPreferredMode(preferredMode);
            presentation.show();
            return new SecondaryDisplayHost() {
                @Override public void close() { presentation.dismiss(); }
                @Override public void setPreferredMode(int mode) { presentation.setPreferredMode(mode); }
            };
        } catch (WindowManager.InvalidDisplayException | WindowManager.BadTokenException
                | SecurityException error) {
            presentation.dismiss();
            return null;
        }
    }
}
