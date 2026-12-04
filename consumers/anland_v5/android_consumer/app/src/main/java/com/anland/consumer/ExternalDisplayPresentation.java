package com.anland.consumer;

import android.app.Presentation;
import android.content.Context;
import android.os.Bundle;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;

/** A full-screen, output-only window on the selected display. */
final class ExternalDisplayPresentation extends Presentation implements SurfaceHolder.Callback {
    interface Listener {
        void onOutputChanged(ExternalDisplayPresentation source, Surface surface, int width, int height);
        void onSurfaceDestroyed(ExternalDisplayPresentation source);
        void onOutputLost(ExternalDisplayPresentation source);
    }

    private final Listener listener;

    ExternalDisplayPresentation(Context context, Display display, Listener listener) {
        // Presentation creates its own window on the target display.
        super(context.getApplicationContext(), display, android.R.style.Theme_NoTitleBar_Fullscreen);
        this.listener = listener;
        setOnDismissListener(dialog -> listener.onOutputLost(this));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Window window = getWindow();
        window.setDecorFitsSystemWindows(false);
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WindowManager.LayoutParams attrs = window.getAttributes();
        attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        window.setAttributes(attrs);

        SurfaceView surface = new SurfaceView(getContext());
        surface.getHolder().addCallback(this);
        setContentView(surface);
        window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
    }

    @Override
    public void show() {
        super.show();
        WindowInsetsController insets = getWindow().getInsetsController();
        if (insets != null)
            insets.hide(WindowInsets.Type.systemBars());
    }

    void setPreferredMode(int modeId) {
        Window window = getWindow();
        WindowManager.LayoutParams attrs = window.getAttributes();
        if (attrs.preferredDisplayModeId != modeId) {
            attrs.preferredDisplayModeId = modeId;
            window.setAttributes(attrs);
        }
    }

    @Override public void surfaceCreated(SurfaceHolder holder) {}

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        listener.onOutputChanged(this, holder.getSurface(), width, height);
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        listener.onSurfaceDestroyed(this);
    }
}
