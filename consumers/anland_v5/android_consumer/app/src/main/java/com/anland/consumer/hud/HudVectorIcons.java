package com.anland.consumer.hud;

import android.graphics.Canvas;
import com.anland.consumer.R;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;

/**
 * Official Lucide Icons (https://lucide.dev) rendered via native Canvas and Path.
 * Uses exact 24x24 Lucide SVG geometry, 2.0dp stroke, round stroke cap & join.
 * 100% vector, zero bloat, and perfectly consistent across the whole application.
 */
public final class HudVectorIcons {

    private static final Path sPath = new Path();
    private static final RectF sRect = new RectF();

    // Toolbar and System Icons
    public static final String ICON_NONE = "none";
    public static final String ICON_SAVE = "save";
    public static final String ICON_ADD = "add";
    public static final String ICON_SNAP = "snap";
    public static final String ICON_LAYOUT = "layout";
    public static final String ICON_EXIT = "exit";
    public static final String ICON_COPY = "copy";
    public static final String ICON_PASTE = "paste";
    public static final String ICON_DELETE = "delete";
    public static final String ICON_CUSTOM = "custom";
    public static final String ICON_SETTINGS = "settings";

    // HUD Key Label Icons
    public static final String ICON_UP = "up";
    public static final String ICON_DOWN = "down";
    public static final String ICON_LEFT = "left";
    public static final String ICON_RIGHT = "right";
    public static final String ICON_FULLSCREEN = "fullscreen";
    public static final String ICON_MENU = "menu";
    public static final String ICON_MOUSE_L = "mouse_l";
    public static final String ICON_MOUSE_R = "mouse_r";
    public static final String ICON_TOUCHPAD = "touchpad";
    public static final String ICON_KEYBOARD = "keyboard";
    public static final String ICON_KEYBOARD_OFF = "keyboard_off";
    public static final String ICON_SLIDER = "slider";
    public static final String ICON_EYE = "eye";

    public static final String ICON_MONITOR = "monitor";
    public static final String ICON_REFRESH = "refresh_cw";
    public static final String ICON_ROTATE = "rotate_cw";
    public static final String ICON_MOON_LOCK = "moon_lock";
    public static final String ICON_SUN = "sun";
    public static final String ICON_PEN = "pen_tool";
    public static final String ICON_CROSSHAIR = "crosshair";
    public static final String ICON_POWER = "power";

    public static final String[] ALL_ICONS = new String[]{
            ICON_UP, ICON_DOWN, ICON_LEFT, ICON_RIGHT,
            ICON_MOUSE_L, ICON_MOUSE_R, ICON_COPY, ICON_PASTE,
            ICON_KEYBOARD, ICON_FULLSCREEN, ICON_MENU, ICON_SETTINGS,
            ICON_MONITOR, ICON_ROTATE, ICON_MOON_LOCK, ICON_SUN, ICON_PEN, ICON_CROSSHAIR, ICON_POWER
    };

    public static final int[] ICON_LABELS = new int[]{
            R.string.hud_direction_up, R.string.hud_direction_down, R.string.hud_direction_left, R.string.hud_direction_right,
            R.string.hud_editor_icon_mouse_l, R.string.hud_editor_icon_mouse_r, R.string.hud_editor_copy, R.string.hud_editor_icon_paste,
            R.string.hud_editor_icon_keyboard, R.string.hud_editor_icon_fullscreen, R.string.hud_editor_icon_menu, R.string.hud_editor_icon_settings,
            R.string.projection_title, R.string.projection_rotate, R.string.projection_dim_lock,
            R.string.projection_hdr_panel, R.string.projection_tablet_badge, R.string.projection_center_cursor,
            R.string.projection_stop
    };

    /**
     * Draws a Lucide icon centered at (cx, cy) scaled to the given size.
     */
    public static void drawIcon(Canvas canvas, String iconId, float cx, float cy, float size, Paint paint) {
        if (iconId == null || ICON_NONE.equals(iconId) || iconId.isEmpty()) return;

        // Lucide SVG is defined on a 24x24 grid.
        // Transform local (0..24) coordinate to canvas:
        // x_canvas = cx + (x - 12) * scale
        // y_canvas = cy + (y - 12) * scale
        float scale = size / 24f;
        int originalColor = paint.getColor();
        Paint.Style origStyle = paint.getStyle();
        float origStroke = paint.getStrokeWidth();

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(2f * scale);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);

        switch (iconId) {
            case ICON_MONITOR:
                drawLucideRect(canvas, cx, cy, 2, 3, 20, 14, 2, scale, paint);
                line(canvas, cx, cy, scale, paint, 12, 17, 12, 21);
                line(canvas, cx, cy, scale, paint, 8, 21, 16, 21);
                break;
            case ICON_ROTATE:
                arc(canvas, cx, cy, scale, paint, 3, 3, 21, 21, 15, 320);
                line(canvas, cx, cy, scale, paint, 21, 3, 21, 9);
                line(canvas, cx, cy, scale, paint, 15, 9, 21, 9);
                break;
            case ICON_REFRESH:
                arc(canvas, cx, cy, scale, paint, 3, 3, 21, 21, 180, 150);
                arc(canvas, cx, cy, scale, paint, 3, 3, 21, 21, 0, 150);
                line(canvas, cx, cy, scale, paint, 21, 3, 21, 9);
                line(canvas, cx, cy, scale, paint, 15, 9, 21, 9);
                line(canvas, cx, cy, scale, paint, 3, 15, 3, 21);
                line(canvas, cx, cy, scale, paint, 3, 15, 9, 15);
                break;
            case ICON_MOON_LOCK:
                sPath.reset();
                sPath.moveTo(p(cx, 12, scale), p(cy, 3, scale));
                sPath.cubicTo(p(cx, 3, scale), p(cy, 3, scale), p(cx, 0, scale), p(cy, 15, scale),
                        p(cx, 8, scale), p(cy, 20, scale));
                sPath.cubicTo(p(cx, 10, scale), p(cy, 21, scale), p(cx, 11, scale), p(cy, 21, scale),
                        p(cx, 12, scale), p(cy, 21, scale));
                sPath.moveTo(p(cx, 12, scale), p(cy, 3, scale));
                sPath.cubicTo(p(cx, 10, scale), p(cy, 7, scale), p(cx, 11, scale), p(cy, 10, scale),
                        p(cx, 13, scale), p(cy, 12, scale));
                canvas.drawPath(sPath, paint);
                drawLucideRect(canvas, cx, cy, 15, 15, 7, 6, 1, scale, paint);
                arc(canvas, cx, cy, scale, paint, 16, 10, 21, 16, 180, 180);
                line(canvas, cx, cy, scale, paint, 16, 13, 16, 15);
                line(canvas, cx, cy, scale, paint, 21, 13, 21, 15);
                break;
            case ICON_SUN:
                canvas.drawCircle(cx, cy, 4 * scale, paint);
                for (int i = 0; i < 8; i++) {
                    canvas.save();
                    canvas.rotate(i * 45f, cx, cy);
                    line(canvas, cx, cy, scale, paint, 12, 2, 12, 4);
                    canvas.restore();
                }
                break;
            case ICON_PEN:
                sPath.reset();
                sPath.moveTo(p(cx, 3, scale), p(cy, 21, scale));
                float[] points = {7, 7, 15, 4, 20, 9, 17, 17, 3, 21};
                for (int i = 0; i < points.length; i += 2)
                    sPath.lineTo(p(cx, points[i], scale), p(cy, points[i + 1], scale));
                canvas.drawPath(sPath, paint);
                line(canvas, cx, cy, scale, paint, 3, 21, 10.5f, 13.5f);
                canvas.drawCircle(p(cx, 12, scale), p(cy, 12, scale), 2 * scale, paint);
                break;
            case ICON_CROSSHAIR:
                canvas.drawCircle(cx, cy, 8 * scale, paint);
                line(canvas, cx, cy, scale, paint, 12, 2, 12, 8);
                line(canvas, cx, cy, scale, paint, 12, 16, 12, 22);
                line(canvas, cx, cy, scale, paint, 2, 12, 8, 12);
                line(canvas, cx, cy, scale, paint, 16, 12, 22, 12);
                break;
            case ICON_POWER:
                line(canvas, cx, cy, scale, paint, 12, 2, 12, 11);
                arc(canvas, cx, cy, scale, paint, 3, 3, 21, 21, -49, 278);
                break;
            case ICON_SAVE: { // Lucide: save
                // <path d="M15.2 3a2 2 0 0 1 1.4.6l3.8 3.8a2 2 0 0 1 .6 1.4V19a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z" />
                // <path d="M17 21v-7a1 1 0 0 0-1-1H8a1 1 0 0 0-1 1v7" />
                // <path d="M7 3v4a1 1 0 0 0 1 1h7" />
                sPath.reset();
                sPath.moveTo(p(cx, 15.2f, scale), p(cy, 3f, scale));
                sPath.lineTo(p(cx, 19f, scale), p(cy, 6.8f, scale));
                sPath.lineTo(p(cx, 21f, scale), p(cy, 8.8f, scale));
                sPath.lineTo(p(cx, 21f, scale), p(cy, 19f, scale));
                sPath.lineTo(p(cx, 19f, scale), p(cy, 21f, scale));
                sPath.lineTo(p(cx, 5f, scale), p(cy, 21f, scale));
                sPath.lineTo(p(cx, 3f, scale), p(cy, 19f, scale));
                sPath.lineTo(p(cx, 3f, scale), p(cy, 5f, scale));
                sPath.lineTo(p(cx, 5f, scale), p(cy, 3f, scale));
                sPath.close();
                canvas.drawPath(sPath, paint);

                sPath.reset();
                sPath.moveTo(p(cx, 17f, scale), p(cy, 21f, scale));
                sPath.lineTo(p(cx, 17f, scale), p(cy, 14f, scale));
                sPath.lineTo(p(cx, 7f, scale), p(cy, 14f, scale));
                sPath.lineTo(p(cx, 7f, scale), p(cy, 21f, scale));
                canvas.drawPath(sPath, paint);

                sPath.reset();
                sPath.moveTo(p(cx, 7f, scale), p(cy, 3f, scale));
                sPath.lineTo(p(cx, 7f, scale), p(cy, 8f, scale));
                sPath.lineTo(p(cx, 15f, scale), p(cy, 8f, scale));
                canvas.drawPath(sPath, paint);
                break;
            }

            case ICON_ADD: { // Lucide: plus
                // <path d="M5 12h14" />
                // <path d="M12 5v14" />
                canvas.drawLine(p(cx, 5f, scale), p(cy, 12f, scale), p(cx, 19f, scale), p(cy, 12f, scale), paint);
                canvas.drawLine(p(cx, 12f, scale), p(cy, 5f, scale), p(cx, 12f, scale), p(cy, 19f, scale), paint);
                break;
            }

            case ICON_SNAP: { // Classic U-shaped Magnet (Horseshoe) upright & centered
                // 2 pole tips at top: left (4..8, 4..8) and right (16..20, 4..8)
                // Left leg: line down from y=4 to y=14
                // Right leg: line down from y=4 to y=14
                // Bottom arc outer: from (4, 14) to (20, 14)
                // Bottom arc inner: from (8, 14) to (16, 14)
                sPath.reset();
                // Outer U
                sPath.moveTo(p(cx, 4f, scale), p(cy, 5f, scale));
                sPath.lineTo(p(cx, 4f, scale), p(cy, 13f, scale));
                sRect.set(p(cx, 4f, scale), p(cy, 5f, scale), p(cx, 20f, scale), p(cy, 21f, scale));
                sPath.arcTo(sRect, 180, -180, false);
                sPath.lineTo(p(cx, 20f, scale), p(cy, 5f, scale));
                canvas.drawPath(sPath, paint);

                // Inner U
                sPath.reset();
                sPath.moveTo(p(cx, 8.5f, scale), p(cy, 5f, scale));
                sPath.lineTo(p(cx, 8.5f, scale), p(cy, 13f, scale));
                sRect.set(p(cx, 8.5f, scale), p(cy, 8.5f, scale), p(cx, 15.5f, scale), p(cy, 15.5f, scale));
                sPath.arcTo(sRect, 180, -180, false);
                sPath.lineTo(p(cx, 15.5f, scale), p(cy, 5f, scale));
                canvas.drawPath(sPath, paint);

                // Top end caps
                canvas.drawLine(p(cx, 4f, scale), p(cy, 5f, scale), p(cx, 8.5f, scale), p(cy, 5f, scale), paint);
                canvas.drawLine(p(cx, 15.5f, scale), p(cy, 5f, scale), p(cx, 20f, scale), p(cy, 5f, scale), paint);

                // Magnetic pole bands (lines across tips)
                canvas.drawLine(p(cx, 4f, scale), p(cy, 9f, scale), p(cx, 8.5f, scale), p(cy, 9f, scale), paint);
                canvas.drawLine(p(cx, 15.5f, scale), p(cy, 9f, scale), p(cx, 20f, scale), p(cy, 9f, scale), paint);
                break;
            }

            case ICON_LAYOUT: { // Lucide: layout-grid
                drawLucideRect(canvas, cx, cy, 3f, 3f, 7f, 7f, 1.5f, scale, paint);
                drawLucideRect(canvas, cx, cy, 14f, 3f, 7f, 7f, 1.5f, scale, paint);
                drawLucideRect(canvas, cx, cy, 14f, 14f, 7f, 7f, 1.5f, scale, paint);
                drawLucideRect(canvas, cx, cy, 3f, 14f, 7f, 7f, 1.5f, scale, paint);
                break;
            }

            case ICON_EXIT: { // Lucide: log-out
                // <path d="m16 17 5-5-5-5" />
                // <path d="M21 12H9" />
                // <path d="M9 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h4" />
                sPath.reset();
                sPath.moveTo(p(cx, 16f, scale), p(cy, 17f, scale));
                sPath.lineTo(p(cx, 21f, scale), p(cy, 12f, scale));
                sPath.lineTo(p(cx, 16f, scale), p(cy, 7f, scale));
                canvas.drawPath(sPath, paint);

                canvas.drawLine(p(cx, 21f, scale), p(cy, 12f, scale), p(cx, 9f, scale), p(cy, 12f, scale), paint);

                sPath.reset();
                sPath.moveTo(p(cx, 9f, scale), p(cy, 21f, scale));
                sPath.lineTo(p(cx, 5f, scale), p(cy, 21f, scale));
                sPath.lineTo(p(cx, 3f, scale), p(cy, 19f, scale));
                sPath.lineTo(p(cx, 3f, scale), p(cy, 5f, scale));
                sPath.lineTo(p(cx, 5f, scale), p(cy, 3f, scale));
                sPath.lineTo(p(cx, 9f, scale), p(cy, 3f, scale));
                canvas.drawPath(sPath, paint);
                break;
            }

            case ICON_COPY: { // Lucide: copy
                // <rect width="14" height="14" x="8" y="8" rx="2" ry="2" />
                // <path d="M4 16c-1.1 0-2-.9-2-2V4c0-1.1.9-2 2-2h10c1.1 0 2 .9 2 2" />
                drawLucideRect(canvas, cx, cy, 8f, 8f, 13f, 13f, 2f, scale, paint);
                sPath.reset();
                sPath.moveTo(p(cx, 4f, scale), p(cy, 16f, scale));
                sPath.lineTo(p(cx, 2f, scale), p(cy, 14f, scale));
                sPath.lineTo(p(cx, 2f, scale), p(cy, 4f, scale));
                sPath.lineTo(p(cx, 4f, scale), p(cy, 2f, scale));
                sPath.lineTo(p(cx, 14f, scale), p(cy, 2f, scale));
                sPath.lineTo(p(cx, 16f, scale), p(cy, 4f, scale));
                canvas.drawPath(sPath, paint);
                break;
            }

            case ICON_PASTE: { // Lucide: clipboard
                drawLucideRect(canvas, cx, cy, 5f, 4f, 14f, 17f, 2f, scale, paint);
                drawLucideRect(canvas, cx, cy, 9f, 2f, 6f, 4f, 1f, scale, paint);
                canvas.drawLine(p(cx, 8f, scale), p(cy, 11f, scale), p(cx, 16f, scale), p(cy, 11f, scale), paint);
                canvas.drawLine(p(cx, 8f, scale), p(cy, 15f, scale), p(cx, 16f, scale), p(cy, 15f, scale), paint);
                break;
            }

            case ICON_DELETE: { // Lucide: trash
                // <path d="M10 11v6" /><path d="M14 11v6" />
                // <path d="M19 6v14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V6" />
                // <path d="M3 6h18" /><path d="M8 6V4a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2v2" />
                canvas.drawLine(p(cx, 3f, scale), p(cy, 6f, scale), p(cx, 21f, scale), p(cy, 6f, scale), paint);
                canvas.drawLine(p(cx, 10f, scale), p(cy, 11f, scale), p(cx, 10f, scale), p(cy, 17f, scale), paint);
                canvas.drawLine(p(cx, 14f, scale), p(cy, 11f, scale), p(cx, 14f, scale), p(cy, 17f, scale), paint);

                sPath.reset();
                sPath.moveTo(p(cx, 19f, scale), p(cy, 6f, scale));
                sPath.lineTo(p(cx, 19f, scale), p(cy, 19f, scale));
                sPath.lineTo(p(cx, 17f, scale), p(cy, 21f, scale));
                sPath.lineTo(p(cx, 7f, scale), p(cy, 21f, scale));
                sPath.lineTo(p(cx, 5f, scale), p(cy, 19f, scale));
                sPath.lineTo(p(cx, 5f, scale), p(cy, 6f, scale));
                canvas.drawPath(sPath, paint);

                sPath.reset();
                sPath.moveTo(p(cx, 9f, scale), p(cy, 6f, scale));
                sPath.lineTo(p(cx, 9f, scale), p(cy, 3f, scale));
                sPath.lineTo(p(cx, 15f, scale), p(cy, 3f, scale));
                sPath.lineTo(p(cx, 15f, scale), p(cy, 6f, scale));
                canvas.drawPath(sPath, paint);
                break;
            }

            case ICON_CUSTOM: { // Lucide: pencil
                sPath.reset();
                sPath.moveTo(p(cx, 17.19f, scale), p(cy, 2.82f, scale));
                sPath.lineTo(p(cx, 21.17f, scale), p(cy, 6.81f, scale));
                sPath.lineTo(p(cx, 7.34f, scale), p(cy, 20.65f, scale));
                sPath.lineTo(p(cx, 2.52f, scale), p(cy, 21.98f, scale));
                sPath.lineTo(p(cx, 3.84f, scale), p(cy, 17.17f, scale));
                sPath.close();
                canvas.drawPath(sPath, paint);
                canvas.drawLine(p(cx, 15f, scale), p(cy, 5f, scale), p(cx, 19f, scale), p(cy, 9f, scale), paint);
                break;
            }

            case ICON_SETTINGS: { // Lucide: settings
                canvas.drawCircle(cx, cy, 3f * scale, paint);
                canvas.drawCircle(cx, cy, 7.5f * scale, paint);
                for (int a = 0; a < 360; a += 60) {
                    float rad = (float) Math.toRadians(a);
                    canvas.drawLine(
                            cx + (float) Math.cos(rad) * 7.5f * scale,
                            cy + (float) Math.sin(rad) * 7.5f * scale,
                            cx + (float) Math.cos(rad) * 10.5f * scale,
                            cy + (float) Math.sin(rad) * 10.5f * scale,
                            paint);
                }
                break;
            }

            case ICON_UP: { // Lucide: arrow-up
                sPath.reset();
                sPath.moveTo(p(cx, 5f, scale), p(cy, 12f, scale));
                sPath.lineTo(p(cx, 12f, scale), p(cy, 5f, scale));
                sPath.lineTo(p(cx, 19f, scale), p(cy, 12f, scale));
                canvas.drawPath(sPath, paint);
                canvas.drawLine(p(cx, 12f, scale), p(cy, 19f, scale), p(cx, 12f, scale), p(cy, 5f, scale), paint);
                break;
            }

            case ICON_DOWN: { // Lucide: arrow-down
                sPath.reset();
                sPath.moveTo(p(cx, 5f, scale), p(cy, 12f, scale));
                sPath.lineTo(p(cx, 12f, scale), p(cy, 19f, scale));
                sPath.lineTo(p(cx, 19f, scale), p(cy, 12f, scale));
                canvas.drawPath(sPath, paint);
                canvas.drawLine(p(cx, 12f, scale), p(cy, 5f, scale), p(cx, 12f, scale), p(cy, 19f, scale), paint);
                break;
            }

            case ICON_LEFT: { // Lucide: arrow-left
                sPath.reset();
                sPath.moveTo(p(cx, 12f, scale), p(cy, 19f, scale));
                sPath.lineTo(p(cx, 5f, scale), p(cy, 12f, scale));
                sPath.lineTo(p(cx, 12f, scale), p(cy, 5f, scale));
                canvas.drawPath(sPath, paint);
                canvas.drawLine(p(cx, 19f, scale), p(cy, 12f, scale), p(cx, 5f, scale), p(cy, 12f, scale), paint);
                break;
            }

            case ICON_RIGHT: { // Lucide: arrow-right
                sPath.reset();
                sPath.moveTo(p(cx, 12f, scale), p(cy, 5f, scale));
                sPath.lineTo(p(cx, 19f, scale), p(cy, 12f, scale));
                sPath.lineTo(p(cx, 12f, scale), p(cy, 19f, scale));
                canvas.drawPath(sPath, paint);
                canvas.drawLine(p(cx, 5f, scale), p(cy, 12f, scale), p(cx, 19f, scale), p(cy, 12f, scale), paint);
                break;
            }

            case ICON_MOUSE_L: { // Lucide: mouse with Left click indicator
                // <rect x="5" y="2" width="14" height="20" rx="7" />
                drawLucideRect(canvas, cx, cy, 5f, 2f, 14f, 20f, 7f, scale, paint);
                // Center divider down to middle
                canvas.drawLine(p(cx, 12f, scale), p(cy, 2f, scale), p(cx, 12f, scale), p(cy, 9f, scale), paint);
                // Horizontal divider
                canvas.drawLine(p(cx, 5f, scale), p(cy, 9f, scale), p(cx, 19f, scale), p(cy, 9f, scale), paint);
                // Left button highlight filled
                paint.setStyle(Paint.Style.FILL);
                sRect.set(p(cx, 6f, scale), p(cy, 3f, scale), p(cx, 11f, scale), p(cy, 8f, scale));
                canvas.drawRoundRect(sRect, 2f * scale, 2f * scale, paint);
                break;
            }

            case ICON_MOUSE_R: { // Lucide: mouse with Right click indicator
                drawLucideRect(canvas, cx, cy, 5f, 2f, 14f, 20f, 7f, scale, paint);
                canvas.drawLine(p(cx, 12f, scale), p(cy, 2f, scale), p(cx, 12f, scale), p(cy, 9f, scale), paint);
                canvas.drawLine(p(cx, 5f, scale), p(cy, 9f, scale), p(cx, 19f, scale), p(cy, 9f, scale), paint);
                // Right button highlight filled
                paint.setStyle(Paint.Style.FILL);
                sRect.set(p(cx, 13f, scale), p(cy, 3f, scale), p(cx, 18f, scale), p(cy, 8f, scale));
                canvas.drawRoundRect(sRect, 2f * scale, 2f * scale, paint);
                break;
            }

            case ICON_FULLSCREEN: { // Lucide: expand
                // <path d="m15 15 6 6" /><path d="m15 9 6-6" />
                // <path d="M21 16v5h-5" /><path d="M21 8V3h-5" />
                // <path d="M3 16v5h5" /><path d="m3 21 6-6" />
                // <path d="M3 8V3h5" /><path d="M9 9 3 3" />
                // Top-right
                canvas.drawLine(p(cx, 15f, scale), p(cy, 9f, scale), p(cx, 21f, scale), p(cy, 3f, scale), paint);
                sPath.reset();
                sPath.moveTo(p(cx, 16f, scale), p(cy, 3f, scale));
                sPath.lineTo(p(cx, 21f, scale), p(cy, 3f, scale));
                sPath.lineTo(p(cx, 21f, scale), p(cy, 8f, scale));
                canvas.drawPath(sPath, paint);

                // Bottom-right
                canvas.drawLine(p(cx, 15f, scale), p(cy, 15f, scale), p(cx, 21f, scale), p(cy, 21f, scale), paint);
                sPath.reset();
                sPath.moveTo(p(cx, 21f, scale), p(cy, 16f, scale));
                sPath.lineTo(p(cx, 21f, scale), p(cy, 21f, scale));
                sPath.lineTo(p(cx, 16f, scale), p(cy, 21f, scale));
                canvas.drawPath(sPath, paint);

                // Bottom-left
                canvas.drawLine(p(cx, 9f, scale), p(cy, 15f, scale), p(cx, 3f, scale), p(cy, 21f, scale), paint);
                sPath.reset();
                sPath.moveTo(p(cx, 3f, scale), p(cy, 16f, scale));
                sPath.lineTo(p(cx, 3f, scale), p(cy, 21f, scale));
                sPath.lineTo(p(cx, 8f, scale), p(cy, 21f, scale));
                canvas.drawPath(sPath, paint);

                // Top-left
                canvas.drawLine(p(cx, 9f, scale), p(cy, 9f, scale), p(cx, 3f, scale), p(cy, 3f, scale), paint);
                sPath.reset();
                sPath.moveTo(p(cx, 8f, scale), p(cy, 3f, scale));
                sPath.lineTo(p(cx, 3f, scale), p(cy, 3f, scale));
                sPath.lineTo(p(cx, 3f, scale), p(cy, 8f, scale));
                canvas.drawPath(sPath, paint);
                break;
            }

            case ICON_MENU: { // Lucide: menu
                canvas.drawLine(p(cx, 4f, scale), p(cy, 6f, scale), p(cx, 20f, scale), p(cy, 6f, scale), paint);
                canvas.drawLine(p(cx, 4f, scale), p(cy, 12f, scale), p(cx, 20f, scale), p(cy, 12f, scale), paint);
                canvas.drawLine(p(cx, 4f, scale), p(cy, 18f, scale), p(cx, 20f, scale), p(cy, 18f, scale), paint);
                break;
            }

            case ICON_TOUCHPAD: { // Lucide-style touchpad
                drawLucideRect(canvas, cx, cy, 3f, 4f, 18f, 16f, 3f, scale, paint);
                canvas.drawCircle(cx, cy, 2.5f * scale, paint);
                break;
            }

            case ICON_KEYBOARD: { // Lucide: keyboard
                drawLucideRect(canvas, cx, cy, 2f, 4f, 20f, 16f, 2.5f, scale, paint);
                canvas.drawLine(p(cx, 7f, scale), p(cy, 16f, scale), p(cx, 17f, scale), p(cy, 16f, scale), paint);
                canvas.drawCircle(p(cx, 6f, scale), p(cy, 8f, scale), 0.8f * scale, paint);
                canvas.drawCircle(p(cx, 10f, scale), p(cy, 8f, scale), 0.8f * scale, paint);
                canvas.drawCircle(p(cx, 14f, scale), p(cy, 8f, scale), 0.8f * scale, paint);
                canvas.drawCircle(p(cx, 18f, scale), p(cy, 8f, scale), 0.8f * scale, paint);
                canvas.drawCircle(p(cx, 8f, scale), p(cy, 12f, scale), 0.8f * scale, paint);
                canvas.drawCircle(p(cx, 12f, scale), p(cy, 12f, scale), 0.8f * scale, paint);
                canvas.drawCircle(p(cx, 16f, scale), p(cy, 12f, scale), 0.8f * scale, paint);
                break;
            }

            case ICON_KEYBOARD_OFF: { // Lucide: keyboard-off
                // slash line across
                canvas.drawLine(p(cx, 2f, scale), p(cy, 2f, scale), p(cx, 22f, scale), p(cy, 22f, scale), paint);
                // top-right corner
                sPath.reset();
                sPath.moveTo(p(cx, 9.69f, scale), p(cy, 4f, scale));
                sPath.lineTo(p(cx, 20f, scale), p(cy, 4f, scale));
                sPath.lineTo(p(cx, 22f, scale), p(cy, 6f, scale));
                sPath.lineTo(p(cx, 22f, scale), p(cy, 16.41f, scale));
                canvas.drawPath(sPath, paint);
                // bottom-left corner
                sPath.reset();
                sPath.moveTo(p(cx, 20f, scale), p(cy, 20f, scale));
                sPath.lineTo(p(cx, 4f, scale), p(cy, 20f, scale));
                sPath.lineTo(p(cx, 2f, scale), p(cy, 18f, scale));
                sPath.lineTo(p(cx, 2f, scale), p(cy, 6f, scale));
                sPath.lineTo(p(cx, 4f, scale), p(cy, 4f, scale));
                canvas.drawPath(sPath, paint);
                // partial spacebar
                canvas.drawLine(p(cx, 7f, scale), p(cy, 16f, scale), p(cx, 16f, scale), p(cy, 16f, scale), paint);
                break;
            }

            case ICON_SLIDER: { // Lucide: sliders-horizontal
                canvas.drawLine(p(cx, 3f, scale), p(cy, 6f, scale), p(cx, 10f, scale), p(cy, 6f, scale), paint);
                canvas.drawLine(p(cx, 14f, scale), p(cy, 6f, scale), p(cx, 21f, scale), p(cy, 6f, scale), paint);
                canvas.drawLine(p(cx, 12f, scale), p(cy, 3f, scale), p(cx, 12f, scale), p(cy, 9f, scale), paint);

                canvas.drawLine(p(cx, 3f, scale), p(cy, 18f, scale), p(cx, 12f, scale), p(cy, 18f, scale), paint);
                canvas.drawLine(p(cx, 16f, scale), p(cy, 18f, scale), p(cx, 21f, scale), p(cy, 18f, scale), paint);
                canvas.drawLine(p(cx, 14f, scale), p(cy, 15f, scale), p(cx, 14f, scale), p(cy, 21f, scale), paint);
                break;
            }

            case ICON_EYE: { // Lucide: eye
                canvas.drawCircle(cx, cy, 3f * scale, paint);
                sRect.set(p(cx, 2f, scale), p(cy, 4f, scale), p(cx, 22f, scale), p(cy, 20f, scale));
                canvas.drawArc(sRect, 30, 120, false, paint);
                canvas.drawArc(sRect, 210, 120, false, paint);
                break;
            }
        }

        paint.setColor(originalColor);
        paint.setStyle(origStyle);
        paint.setStrokeWidth(origStroke);
    }

    private static void line(Canvas canvas, float cx, float cy, float scale, Paint paint,
                             float x0, float y0, float x1, float y1) {
        canvas.drawLine(p(cx, x0, scale), p(cy, y0, scale), p(cx, x1, scale), p(cy, y1, scale), paint);
    }

    private static void arc(Canvas canvas, float cx, float cy, float scale, Paint paint,
                            float left, float top, float right, float bottom, float start, float sweep) {
        canvas.drawArc(p(cx, left, scale), p(cy, top, scale), p(cx, right, scale), p(cy, bottom, scale),
                start, sweep, false, paint);
    }

    private static float p(float center, float svgCoord, float scale) {
        return center + (svgCoord - 12f) * scale;
    }

    private static void drawLucideRect(Canvas canvas, float cx, float cy, float x, float y, float w, float h, float r, float scale, Paint paint) {
        float l = p(cx, x, scale);
        float t = p(cy, y, scale);
        float right = l + w * scale;
        float bottom = t + h * scale;
        sRect.set(l, t, right, bottom);
        canvas.drawRoundRect(sRect, r * scale, r * scale, paint);
    }
}
