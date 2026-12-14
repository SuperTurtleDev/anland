package com.anlandnext;

import android.content.Context;
import android.graphics.Color;
import android.view.Gravity;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import com.anlandnext.awl.plugin.AwlPlugin;
import com.anlandnext.awl.plugin.Status;

/** A top strip that leaves both the Wayland surface and the IME usable. */
final class ShortcutKeys implements AwlPlugin {
    private Bar active;

    @Override public String id() { return "shortcut-keys"; }
    @Override public String title(Context context) { return context.getString(R.string.shortcut_title); }
    @Override public void register(PluginApi api) {
        api.service("awl:shortcut-keys", session -> {
            if (active != null) throw new Status.Failure(Status.BUSY);
            active = new Bar(session);
            return active;
        });
    }

    private final class Bar implements Service {
        private final Session host;
        private Handle mounted;
        Bar(Session session) { host = session; }

        @Override public void start() {
            Context context = host.activity();
            float density = context.getResources().getDisplayMetrics().density;
            int size = Math.round(48 * density);
            int padding = Math.round(10 * density);
            HorizontalScrollView strip = new HorizontalScrollView(context);
            strip.setBackgroundColor(Color.rgb(28, 32, 38));
            strip.setTranslationZ(density); // stay above the touchpad even when it starts later
            strip.setHorizontalScrollBarEnabled(false);
            strip.setFocusable(false);
            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (Shortcut shortcut : Shortcut.values()) {
                Button button = new Button(context);
                button.setAllCaps(false);
                button.setText(shortcut.label);
                button.setTextSize(14);
                button.setSingleLine();
                button.setMinWidth(size);
                button.setMinimumWidth(size);
                button.setPadding(padding, 0, padding, 0);
                button.setContentDescription(switch (shortcut) {
                    case LEFT -> context.getString(R.string.shortcut_left);
                    case UP -> context.getString(R.string.shortcut_up);
                    case DOWN -> context.getString(R.string.shortcut_down);
                    case RIGHT -> context.getString(R.string.shortcut_right);
                    default -> shortcut.label;
                });
                button.setOnClickListener(v -> {
                    if (active == this && v.isAttachedToWindow() && v.hasWindowFocus())
                        shortcut.tap(host::key);
                });
                row.addView(button, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, size));
            }
            strip.addView(row);
            FrameLayout.LayoutParams layout = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, size, Gravity.TOP);
            layout.topMargin = host.insets(0, size, 0, 0)[1] - size;
            mounted = host.view(strip, layout);
        }

        @Override public void stop() {
            if (active == this) active = null;
            if (mounted != null) mounted.close(); // the session releases its insets on close
        }
    }
}
