package com.anland.consumer;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.SystemClock;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.View;
import android.view.WindowInsets;

import java.text.NumberFormat;

/** Shared canvas for the live touchpad and the projection layer editor. */
final class ProjectionBackdropView extends View {
    private static final int FRAME_COLOR = 0xFF2B3240;
    private static final int TABLET_COLOR = 0xFFA39CB8;
    private static final long RIPPLE_MS = 280;

    private final boolean preview;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final RectF frame = new RectF();
    private final RectF safe = new RectF();
    private Insets insets = Insets.NONE;
    private float[] dots = new float[0];
    private String status = "";
    private CharSequence fittedStatus = "";
    private String sourceName = "";
    private String displayName = "";
    private int outputWidth;
    private int outputHeight;
    private int displayWidth;
    private int displayHeight;
    private float refresh;
    private boolean hdr;
    private boolean dimLocked;
    private boolean penVisible;
    private boolean penDown;
    private float penX;
    private float penY;
    private float cursorX;
    private float cursorY;
    private long rippleStart;

    ProjectionBackdropView(Context context, boolean preview) {
        super(context);
        this.preview = preview;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        text.setColor(0xFF7F8B9E);
        text.setTextAlign(Paint.Align.CENTER);
        text.setTextSize(11 * getResources().getDisplayMetrics().scaledDensity);
        if (preview) {
            displayWidth = 16;
            displayHeight = 9;
            status = context.getString(R.string.projection_preview_status);
        }
    }

    void applySystemInsets(WindowInsets windowInsets) {
        Insets next = Insets.max(windowInsets.getInsetsIgnoringVisibility(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()),
                windowInsets.getInsets(WindowInsets.Type.mandatorySystemGestures()));
        if (!next.equals(insets)) {
            insets = next;
            updateGeometry();
        }
    }

    void setOutput(String source, String display, int width, int height,
                   int physicalWidth, int physicalHeight, float hz, boolean hdrEnabled) {
        boolean sizeChanged = displayWidth != physicalWidth || displayHeight != physicalHeight;
        sourceName = source;
        displayName = display;
        outputWidth = width;
        outputHeight = height;
        displayWidth = physicalWidth;
        displayHeight = physicalHeight;
        refresh = hz;
        hdr = hdrEnabled;
        updateStatus();
        if (sizeChanged) updateGeometry();
    }

    void setDimLocked(boolean locked) {
        dimLocked = locked;
        if (locked) {
            rippleStart = 0;
            if (penVisible) {
                penVisible = false;
                updateStatus();
                return;
            }
        }
        invalidate();
    }

    void setPointer(float x, float y) {
        cursorX = x;
        cursorY = y;
        postInvalidateOnAnimation();
    }

    void setPen(float x, float y, boolean proximity, boolean down) {
        boolean badgeChanged = penVisible != proximity;
        penX = x;
        penY = y;
        penVisible = proximity;
        penDown = down;
        if (badgeChanged) updateStatus();
        else postInvalidateOnAnimation();
    }

    void locatePointer() {
        rippleStart = SystemClock.uptimeMillis();
        postInvalidateOnAnimation();
    }

    boolean containsFrame(float x, float y) {
        return !frame.isEmpty() && frame.contains(x, y);
    }

    float[] mapToOutput(float x, float y) {
        return mapPoint(x, y, frame.left, frame.top, frame.right, frame.bottom, outputWidth, outputHeight);
    }

    /** Fits the external aspect ratio into the supplied bounds, in canvas pixels. */
    static float[] fitViewport(float left, float top, float right, float bottom, int width, int height) {
        float availableWidth = right - left;
        float availableHeight = bottom - top;
        if (width <= 0 || height <= 0 || availableWidth <= 0 || availableHeight <= 0)
            return new float[4];
        float scale = Math.min(availableWidth / width, availableHeight / height);
        float x = (availableWidth - width * scale) / 2f;
        float y = (availableHeight - height * scale) / 2f;
        return new float[]{left + x, top + y, right - x, bottom - y};
    }

    static float[] mapPoint(float x, float y, float left, float top, float right, float bottom,
                            int width, int height) {
        if (right <= left || bottom <= top || width <= 0 || height <= 0)
            return null;
        // A NaN view coordinate would otherwise survive the clamp below (Math.min/max
        // propagate NaN) and poison the remote pointer.
        if (!Float.isFinite(x) || !Float.isFinite(y))
            return null;
        return new float[]{
                Math.max(0, Math.min(width - 1, (x - left) / (right - left) * (width - 1))),
                Math.max(0, Math.min(height - 1, (y - top) / (bottom - top) * (height - 1)))
        };
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        float step = dp(24);
        int columns = (int) (w / step);
        int rows = (int) (h / step);
        dots = new float[columns * rows * 2];
        int index = 0;
        for (int row = 0; row < rows; row++) {
            for (int column = 0; column < columns; column++) {
                dots[index++] = (column + 0.5f) * step;
                dots[index++] = (row + 0.5f) * step;
            }
        }
        updateGeometry();
    }

    private void updateGeometry() {
        safe.set(insets.left, insets.top, getWidth() - insets.right, getHeight() - insets.bottom);
        boolean landscape = getWidth() > getHeight();
        float side = safe.width() * (landscape ? 0.21f : 0.18f);
        float[] viewport = fitViewport(safe.left + side, safe.top + Math.max(dp(44), safe.height() * 0.19f),
                safe.right - side, safe.bottom - safe.height() * 0.09f, displayWidth, displayHeight);
        frame.set(viewport[0], viewport[1], viewport[2], viewport[3]);
        fitStatusText();
        invalidate();
    }

    private void updateStatus() {
        NumberFormat rate = NumberFormat.getNumberInstance(getResources().getConfiguration().getLocales().get(0));
        rate.setGroupingUsed(false);
        rate.setMaximumFractionDigits(3);
        status = getContext().getString(R.string.projection_backdrop_status, sourceName, displayName,
                displayWidth, displayHeight, rate.format(refresh));
        if (hdr) status += "  ·  HDR";
        if (penVisible) status += "  ·  " + getContext().getString(R.string.projection_tablet_badge);
        fitStatusText();
        invalidate();
    }

    private void fitStatusText() {
        boolean landscape = getWidth() > getHeight();
        float width = !preview && landscape
                ? Math.min(safe.width() - dp(24), safe.width() * 0.44f)
                : safe.width() - dp(24);
        fittedStatus = width > 0 ? TextUtils.ellipsize(status, text, width, TextUtils.TruncateAt.END) : "";
    }

    @Override protected void onDraw(Canvas canvas) {
        canvas.drawColor(dimLocked ? Color.BLACK : 0xFF0E1015);
        if (dimLocked) return;
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeWidth(dp(1.4f));
        paint.setColor(0xFF1C2029);
        canvas.drawPoints(dots, paint);

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(dp(1));
        if (preview && !safe.isEmpty()) {
            paint.setColor(0xFF202631);
            canvas.drawRoundRect(safe.left + dp(5), safe.top + dp(5),
                    safe.right - dp(5), safe.bottom - dp(5), dp(6), dp(6), paint);
        }
        if (!frame.isEmpty()) {
            paint.setColor(penVisible ? TABLET_COLOR : preview ? 0xFF465369 : FRAME_COLOR);
            canvas.drawRoundRect(frame, dp(7), dp(7), paint);
            paint.setColor(penVisible ? TABLET_COLOR : 0xFF465369);
            float corner = dp(12);
            drawCorner(canvas, frame.left, frame.top, corner, corner);
            drawCorner(canvas, frame.right, frame.top, -corner, corner);
            drawCorner(canvas, frame.left, frame.bottom, corner, -corner);
            drawCorner(canvas, frame.right, frame.bottom, -corner, -corner);
            if (penVisible) {
                paint.setColor(0x55A39CB8);
                canvas.drawLine(frame.centerX(), frame.top, frame.centerX(), frame.bottom, paint);
                canvas.drawLine(frame.left, frame.centerY(), frame.right, frame.centerY(), paint);
            }
            if (!preview) drawPointer(canvas);
        }
        float baseline = preview ? Math.max(safe.top + dp(72), frame.top - dp(12))
                : safe.top + dp(19);
        canvas.drawText(fittedStatus, 0, fittedStatus.length(), safe.centerX(), baseline, text);
    }

    private void drawCorner(Canvas canvas, float x, float y, float dx, float dy) {
        float radius = dp(7);
        float offsetX = Math.copySign(radius, dx);
        float offsetY = Math.copySign(radius, dy);
        canvas.drawLine(x + offsetX, y, x + dx, y, paint);
        canvas.drawLine(x, y + offsetY, x, y + dy, paint);
    }

    private void drawPointer(Canvas canvas) {
        boolean showPen = penVisible;
        float x = frame.left + frame.width() * (showPen ? penX : cursorX) / Math.max(1, outputWidth - 1);
        float y = frame.top + frame.height() * (showPen ? penY : cursorY) / Math.max(1, outputHeight - 1);
        if (showPen) {
            paint.setStyle(penDown ? Paint.Style.FILL : Paint.Style.STROKE);
            paint.setColor(TABLET_COLOR);
            canvas.drawCircle(x, y, dp(penDown ? 3 : 5), paint);
        } else {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0x245FE9EE);
            canvas.drawCircle(x, y, dp(7), paint);
            paint.setColor(0xFFA4F2F3);
            canvas.drawCircle(x, y, dp(2.2f), paint);
        }
        if (rippleStart != 0) {
            float progress = (SystemClock.uptimeMillis() - rippleStart) / (float) RIPPLE_MS;
            if (progress < 1f) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setColor(0xFFA4F2F3);
                paint.setAlpha(Math.round(190 * (1f - progress)));
                canvas.drawCircle(frame.centerX(), frame.centerY(), dp(5 + progress * 24), paint);
                postInvalidateOnAnimation();
            } else {
                rippleStart = 0;
            }
        }
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }
}
