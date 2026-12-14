package com.anlandnext;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.app.AlertDialog;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.RelativeSizeSpan;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.View;
import android.view.ViewGroup.LayoutParams;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.SearchView;
import android.widget.TextView;
import android.widget.Toast;

import com.anlandnext.awl.Awl;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Keep a stable pair of buttons per window so refreshes preserve accessibility focus. */
public class MainActivity extends Activity {
    private static final int MENU_CLOSE = 1, MENU_INFO = 2, MENU_DISPLAY = 3;
    private final Map<Long, Row> rows = new LinkedHashMap<>();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refresher = this::refresh;
    private LinearLayout list;
    private TextView status, empty;
    private SearchView search;
    private boolean connected;
    private PopupMenu popup;
    private AlertDialog dialog;
    private Row menuOwner;

    private final Awl.Callback events = new Awl.Callback() {
        @Override public void onConnectionChanged(boolean up) {
            if (!up) update(null);
            scheduleRefresh();
        }
        @Override public void onWindowCreated(long id, String title) { scheduleRefresh(); }
        @Override public void onWindowDestroyed(long id) { scheduleRefresh(); }
        @Override public void onWindowAttached(long id) { scheduleRefresh(); }
        @Override public void onWindowDetached(long id) { scheduleRefresh(); }
    };

    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(12), dp(8), dp(12), dp(8));
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        status = new TextView(this);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        header.addView(status, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
        Button settings = new Button(this);
        settings.setText(R.string.settings_title);
        settings.setAllCaps(false);
        settings.setMinHeight(dp(48));
        settings.setOnClickListener(v -> startActivity(new Intent(this, WlSettingsActivity.class)));
        header.addView(settings, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
        root.addView(header);

        search = new SearchView(this);
        search.setIconifiedByDefault(false);
        search.setQueryHint(getString(R.string.window_search_hint));
        search.setMinimumHeight(dp(48));
        if (saved != null) search.setQuery(saved.getString("query", ""), false);
        root.addView(search);
        ScrollView scroll = new ScrollView(this);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        empty = new TextView(this);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(0, dp(32), 0, dp(32));
        list.addView(empty);
        scroll.addView(list);
        root.addView(scroll, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);
        search.setOnQueryTextListener(new SearchView.OnQueryTextListener() {
            public boolean onQueryTextChange(String query) { filter(); return true; }
            public boolean onQueryTextSubmit(String query) {
                for (Row row : rows.values()) if (row.line.getVisibility() == View.VISIBLE) {
                    getSystemService(InputMethodManager.class).hideSoftInputFromWindow(search.getWindowToken(), 0);
                    row.open.requestFocusFromTouch();
                    break;
                }
                return true;
            }
        });
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        out.putString("query", search.getQuery().toString());
        super.onSaveInstanceState(out);
    }

    @Override protected void onResume() {
        super.onResume();
        Awl.registerCallback(events);
        handler.removeCallbacks(refresher);
        refresh();
    }

    @Override protected void onPause() {
        handler.removeCallbacks(refresher);
        Awl.unregisterCallback(events);
        dismissMenus();
        super.onPause();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int key = event.getKeyCode();
        if (key == KeyEvent.KEYCODE_F && event.hasModifiers(KeyEvent.META_CTRL_ON)) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) search.requestFocus();
            return true;
        }
        if (key == KeyEvent.KEYCODE_MENU ||
                (key == KeyEvent.KEYCODE_F10 && event.hasModifiers(KeyEvent.META_SHIFT_ON))) {
            for (Row row : rows.values()) if (row.line.hasFocus()) {
                if (event.getAction() == KeyEvent.ACTION_UP) row.actions.performClick();
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private void scheduleRefresh() {
        handler.removeCallbacks(refresher);
        handler.postDelayed(refresher, 60);
    }

    private void refresh() {
        List<Awl.WlWindow> wins = Awl.getWindows();
        update(wins);
        if (connected) Awl.ensureSubscribed();
        else {
            handler.removeCallbacks(refresher);
            handler.postDelayed(refresher, 8000);
        }
    }

    private void update(List<Awl.WlWindow> wins) {
        connected = wins != null;
        Set<Long> present = new HashSet<>();
        if (connected) for (Awl.WlWindow w : wins) {
            present.add(w.id);
            Row row = rows.get(w.id);
            if (row == null) {
                row = new Row(); rows.put(w.id, row); list.addView(row.line);
            }
            row.bind(w);
        }
        String query = WindowQuery.normalize(search.getQuery());
        List<Row> retained = new ArrayList<>();
        int restore = -1;
        boolean actions = false;
        for (Row row : rows.values()) {
            if (present.contains(row.window.id) && WindowQuery.matches(row.window.id, row.title, query)) {
                retained.add(row);
            } else if (row.line.hasFocus()) {
                restore = retained.size(); actions = row.actions.hasFocus();
            }
        }
        rows.values().removeIf(row -> {
            if (present.contains(row.window.id)) return false;
            if (menuOwner == row) dismissMenus();
            list.removeView(row.line);
            return true;
        });
        filter();
        if (restore >= 0) {
            Row row = WindowQuery.neighbor(retained, restore);
            if (row == null) search.requestFocus();
            else (actions ? row.actions : row.open).requestFocus();
        }
    }

    private void filter() {
        String query = WindowQuery.normalize(search.getQuery());
        int count = 0;
        for (Row row : rows.values()) {
            boolean visible = WindowQuery.matches(row.window.id, row.title, query);
            row.line.setVisibility(visible ? View.VISIBLE : View.GONE);
            if (visible) count++;
            else if (menuOwner == row) dismissMenus();
        }
        String summary = !connected ? getString(R.string.status_daemon_unreachable)
                : query.isEmpty() ? getString(R.string.status_window_count, count)
                : getString(R.string.window_list_matches, count, rows.size());
        if (!summary.contentEquals(status.getText())) status.setText(summary);
        empty.setVisibility(connected && count == 0 ? View.VISIBLE : View.GONE);
        if (connected && count == 0)
            empty.setText(rows.isEmpty() ? R.string.status_empty : R.string.window_list_no_matches);
    }

    private final class Row {
        final LinearLayout line = new LinearLayout(MainActivity.this);
        final Button open = new Button(MainActivity.this), actions = new Button(MainActivity.this);
        Awl.WlWindow window;
        String title;
        Row() {
            open.setAllCaps(false);
            open.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            open.setMinHeight(dp(48));
            open.setOnClickListener(v -> Awl.attachWindow(MainActivity.this, window, null));
            open.setOnLongClickListener(v -> { showMenu(v, this); return true; });
            actions.setText("⋮");
            actions.setPadding(0, 0, 0, 0);
            actions.setTextSize(24);
            actions.setOnClickListener(v -> showMenu(v, this));
            line.setGravity(Gravity.CENTER_VERTICAL);
            line.addView(open, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
            line.addView(actions, new LinearLayout.LayoutParams(dp(52), dp(52)));
        }
        void bind(Awl.WlWindow w) {
            String name = w.title == null || w.title.isEmpty()
                    ? getString(R.string.window_fallback_title, w.id) : w.title;
            if (window != null && window.attached == w.attached && name.equals(title)) {
                window = w; return;
            }
            window = w; title = name;
            String state = getString(w.attached ? R.string.state_attached_foreground : R.string.state_detached_kept);
            SpannableString label = new SpannableString(title + "\n" + getString(R.string.window_list_summary, w.id, state));
            label.setSpan(new RelativeSizeSpan(0.88f), title.length() + 1, label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            open.setText(label);
            open.setContentDescription(getString(R.string.window_list_open, title, w.id, state));
            String description = getString(R.string.window_list_actions, title, w.id);
            actions.setContentDescription(description);
            actions.setTooltipText(description);
        }
    }

    private void dismissMenus() {
        if (popup != null) popup.dismiss();
        if (dialog != null) dialog.dismiss();
        popup = null; dialog = null; menuOwner = null;
    }

    private void showMenu(View anchor, Row row) {
        dismissMenus();
        menuOwner = row;
        popup = new PopupMenu(this, anchor);
        List<Display> displays = new ArrayList<>();
        DisplayManager dm = getSystemService(DisplayManager.class);
        if (dm != null && getPackageManager().hasSystemFeature(PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS))
            for (Display display : dm.getDisplays()) if (usable(display)) displays.add(display);
        if (displays.size() > 1) popup.getMenu().add(Menu.NONE, MENU_DISPLAY, Menu.NONE, R.string.window_list_display);
        popup.getMenu().add(Menu.NONE, MENU_INFO, Menu.NONE, R.string.menu_window_info);
        popup.getMenu().add(Menu.NONE, MENU_CLOSE, Menu.NONE, R.string.menu_close);
        popup.setOnMenuItemClickListener(item -> {
            Awl.WlWindow w = row.window;
            if (item.getItemId() == MENU_CLOSE) {
                if (Awl.closeWindow(w.id) != 0)
                    Toast.makeText(this, R.string.window_list_close_error, Toast.LENGTH_LONG).show();
                scheduleRefresh();
            } else if (item.getItemId() == MENU_INFO) {
                dialog = new AlertDialog.Builder(this).setTitle(R.string.menu_window_info)
                        .setMessage(getString(R.string.window_info_format, w.id,
                                w.title == null || w.title.isEmpty() ? getString(R.string.title_none) : w.title,
                                getString(w.attached ? R.string.state_attached_foreground : R.string.state_detached_kept)))
                        .setPositiveButton(R.string.dialog_ok, null).show();
            } else if (item.getItemId() == MENU_DISPLAY) {
                String[] labels = new String[displays.size()];
                for (int i = 0; i < displays.size(); i++) {
                    Display d = displays.get(i);
                    labels[i] = getString(R.string.window_list_display_name, d.getName(), d.getDisplayId());
                }
                dialog = new AlertDialog.Builder(this).setTitle(R.string.window_list_display)
                        .setItems(labels, (d, i) -> openOn(row.window, displays.get(i)))
                        .setNegativeButton(android.R.string.cancel, null).show();
            }
            if (dialog != null) dialog.setOnDismissListener(closed -> {
                if (dialog == closed) { dialog = null; menuOwner = null; }
            });
            return true;
        });
        popup.setOnDismissListener(closed -> {
            if (popup == closed) {
                popup = null;
                if (dialog == null) menuOwner = null;
            }
        });
        popup.show();
    }

    private static boolean usable(Display d) {
        return d != null && d.isValid() && (d.getFlags() & Display.FLAG_PRIVATE) == 0
                && d.getState() != Display.STATE_OFF;
    }

    private void openOn(Awl.WlWindow window, Display selected) {
        // Keep libawl's task identity, duplicate suppression and launch-failure cleanup.
        // Both overloads enforce the choice, including libawl's default-display fallback.
        Awl.attachWindow(new ContextWrapper(this) {
            @Override public void startActivity(Intent intent, Bundle options) {
                int id = selected.getDisplayId();
                ActivityManager manager = getSystemService(ActivityManager.class);
                if (!usable(selected) || manager == null || !manager.isActivityStartAllowedOnDisplay(this, id, intent))
                    throw new IllegalStateException("Display unavailable");
                super.startActivity(intent, ActivityOptions.makeBasic().setLaunchDisplayId(id).toBundle());
            }
            @Override public void startActivity(Intent intent) {
                Toast.makeText(MainActivity.this, R.string.window_list_unavailable, Toast.LENGTH_LONG).show();
                throw new IllegalStateException("Explicit display launch rejected");
            }
        }, window, null);
    }
}

final class WindowQuery {
    static String normalize(CharSequence input) { return input.toString().trim().toLowerCase(Locale.ROOT); }
    static <T> T neighbor(List<T> retained, int preceding) {
        return retained.isEmpty() ? null : retained.get(Math.min(preceding, retained.size() - 1));
    }
    static boolean matches(long id, String title, String query) {
        if (query.isEmpty()) return true;
        String number = Long.toString(id);
        if (query.startsWith("#")) return number.equals(query.substring(1).trim());
        return number.contains(query) || title.toLowerCase(Locale.ROOT).contains(query);
    }
}
