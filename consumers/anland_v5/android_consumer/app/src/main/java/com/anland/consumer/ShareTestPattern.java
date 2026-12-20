package com.anland.consumer;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.Surface;

/** Repeat the same two-second motion on the encoder input surface without touching Linux. */
final class ShareTestPattern {
    private static final String[] LINES = {
            "const frame = await screen.capture();     // 02  Ag8  1lI  0Oo",
            "  text.render('Anland desktop  •  0123456789');",
            "  drawLine(x + 0.5, y, width, height);     #74e5c7",
            "  for (let i = 0; i < pixels.length; ++i) {",
            "    output[i] = blend(foreground, background, alpha);",
            "  }",
            "  return frame.present(clock.now());",
            "-----------------------------------------------"
    };
    private static final int[] COLORS = {0xff81c4ff,0xff80e5c4,0xffffc88d,0xffdddff0};
    private final Surface surface;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final long start = SystemClock.uptimeMillis();
    private double next = start;

    ShareTestPattern(Surface surface) {
        this.surface = surface;
        paint.setTypeface(Typeface.MONOSPACE);
    }

    long draw(int fps) {
        Canvas c = surface.lockHardwareCanvas();
        try {
            float t = ((SystemClock.uptimeMillis() - start) % 2000) / 2000f;
            float unit = Math.max(10, Math.min(c.getWidth()/58f, c.getHeight()/32f));
            c.scale(unit, unit);
            float w = c.getWidth()/unit, h = c.getHeight()/unit;
            c.drawColor(0xff101823);
            paint.setTextSize(.84f);
            for (int i = 0; i < h/1.4f + LINES.length + 1; i++) {
                paint.setColor(COLORS[i % COLORS.length]);
                c.drawText(LINES[i % LINES.length], 1, (i - t*LINES.length)*1.4f, paint);
            }
            float x = w*(.31f + .23f*(float) Math.sin(2*Math.PI*t));
            float y = h*(.34f + .18f*(float) Math.cos(2*Math.PI*t));
            c.translate(x,y);
            paint.setColor(0xfff2f5fa);
            c.drawRoundRect(0,0,w*.41f,h*.32f,.45f,.45f,paint);
            paint.setColor(0xff182232);
            paint.setTextSize(.94f);
            c.drawText("Anland   /   Video",.8f,1.65f,paint);
            for (int i=0; i<40; i++) {
                paint.setColor(i % 2 == 0 ? 0xff213445 : 0xff1da285);
                float left = .85f+i*(w*.41f-1.7f)/40;
                c.drawRect(left,2.5f,left+.12f,h*.32f-.7f,paint);
            }
        } finally {
            surface.unlockCanvasAndPost(c);
        }
        long now = SystemClock.uptimeMillis();
        next = Math.max(next + 1000.0/fps, now);
        return Math.max(1, Math.round(next-now));
    }
}
