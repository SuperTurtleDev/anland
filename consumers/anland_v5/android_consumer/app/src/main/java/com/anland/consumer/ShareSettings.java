package com.anland.consumer;

import android.app.Activity;
import android.content.SharedPreferences;
import android.text.InputType;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Map;
import java.util.List;

final class ShareSettings extends LinearLayout {
    private final Runnable observer = this::update;
    private final SharedPreferences prefs;
    private final LinearLayout setup;
    private final Spinner addresses, addresses6;
    private final CheckBox enable6;
    private final TextView hint6;
    private static final class Choice {
        final String ip, label;
        Choice(String ip, String label) { this.ip = ip; this.label = label; }
        @Override public String toString() { return label; }
    }
    private final EditText port, width, height, mbps, fps, password;
    private final CheckBox match, sound, remember;
    private final SharePassword savedPassword;
    private final TextView status, discovery;
    private final Button start, stop, reload;
    private boolean loading;

    ShareSettings(Activity activity, SharedPreferences prefs) {
        super(activity);
        this.prefs = prefs;
        savedPassword = new SharePassword(activity);
        setOrientation(VERTICAL);
        TextView note = new TextView(activity);
        note.setText(R.string.share_note);
        addView(note);
        status = new TextView(activity);
        status.setTextSize(19);
        status.setTextIsSelectable(true);
        addView(status);
        stop = new Button(activity);
        stop.setText(R.string.share_stop);
        stop.setOnClickListener(v -> ShareService.stopSharing());
        addView(stop);
        setup = new LinearLayout(activity);
        setup.setOrientation(VERTICAL);
        addView(setup);
        reload = new Button(activity);
        reload.setText(R.string.share_refresh_addresses);
        reload.setOnClickListener(v -> discover());
        setup.addView(reload);
        discovery = new TextView(activity);
        setup.addView(discovery);
        addresses = new Spinner(activity);
        setup.addView(addresses);
        enable6 = new CheckBox(activity);
        enable6.setText(R.string.share_ipv6);
        enable6.setChecked(prefs.getBoolean("share_ipv6", false));
        setup.addView(enable6);
        hint6 = new TextView(activity);
        setup.addView(hint6);
        addresses6 = new Spinner(activity);
        setup.addView(addresses6);
        enable6.setOnCheckedChangeListener((button, checked) -> updateStart());
        port = number("share_port", 8080, R.string.share_port);
        password = new EditText(activity);
        password.setHint(R.string.share_password);
        password.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setSingleLine(true);
        password.setSaveEnabled(false);
        password.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        setup.addView(password);
        remember = new CheckBox(activity);
        remember.setText(R.string.share_remember);
        remember.setOnCheckedChangeListener((v, checked) -> {
            if (!checked) savedPassword.forget();
        });
        setup.addView(remember);
        match = check("share_match", R.string.share_match);
        width = number("share_width", 1920, R.string.share_width);
        height = number("share_height", 1080, R.string.share_height);
        width.setEnabled(!match.isChecked());
        height.setEnabled(!match.isChecked());
        match.setOnCheckedChangeListener((v, checked) -> {
            width.setEnabled(!checked);
            height.setEnabled(!checked);
        });
        mbps = number("share_mbps", 12, R.string.share_mbps);
        fps = number("share_fps", 60, R.string.share_fps);
        sound = check("share_sound", R.string.share_sound);
        start = new Button(activity);
        start.setText(R.string.share_start);
        start.setOnClickListener(v -> launch());
        setup.addView(start);
    }

    private EditText number(String key, int value, int label) {
        TextView title = new TextView(getContext());
        title.setText(label);
        setup.addView(title);
        EditText field = new EditText(getContext());
        field.setInputType(InputType.TYPE_CLASS_NUMBER);
        field.setText(Integer.toString(prefs.getInt(key, value)));
        field.setId(View.generateViewId());
        title.setLabelFor(field.getId());
        setup.addView(field);
        return field;
    }

    private CheckBox check(String key, int label) {
        CheckBox box = new CheckBox(getContext());
        box.setText(label);
        box.setChecked(prefs.getBoolean(key, true));
        setup.addView(box);
        return box;
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        ShareService.observe(observer);
        setup.setVisibility(GONE);
        update();
    }

    @Override protected void onDetachedFromWindow() {
        ShareService.unobserve(observer);
        super.onDetachedFromWindow();
    }

    private void update() {
        boolean active = ShareService.active();
        status.setText(ShareService.status(getContext()));
        stop.setVisibility(active ? VISIBLE : GONE);
        if (!active && setup.getVisibility() == GONE) discover();
        if (active) password.setText("");
        setup.setVisibility(active ? GONE : VISIBLE);
    }

    private void populate(Spinner spinner, List<Choice> values, String preference) {
        Choice old = (Choice) spinner.getSelectedItem();
        String saved = old != null ? old.ip : prefs.getString(preference, "");
        spinner.setAdapter(new ArrayAdapter<>(getContext(),
                android.R.layout.simple_spinner_dropdown_item, values));
        for (int i = 0; i < values.size(); i++) {
            if (values.get(i).ip.equals(saved)) spinner.setSelection(i);
        }
    }

    private void updateStart() {
        boolean enabled = enable6.isChecked();
        boolean available = addresses6.getSelectedItem() != null;
        hint6.setVisibility(enabled ? VISIBLE : GONE);
        hint6.setText(loading ? R.string.share_ipv6_loading :
                (available ? R.string.share_ipv6_hint : R.string.share_ipv6_empty));
        addresses6.setVisibility(enabled && available && !loading ? VISIBLE : GONE);
        start.setEnabled(!loading && addresses.getSelectedItem() != null && (!enabled || available));
    }

    private void discover() {
        if (loading) return;
        loading = true;
        reload.setEnabled(false);
        discovery.setText(R.string.share_choose);
        updateStart();
        new Thread(() -> {
            String saved = savedPassword.load();
            List<Choice> ips = new ArrayList<>(), choices = new ArrayList<>();
            try {
                for (Map.Entry<InetAddress,String> entry : ShareAddress.interfaces().entrySet()) {
                    InetAddress address = entry.getKey();
                    String ip = ShareAddress.literal(address);
                    Choice item = new Choice(ip, entry.getValue() + " · " + ip);
                    if (address instanceof Inet4Address) ips.add(item);
                    else choices.add(item);
                }
                ips.add(new Choice("0.0.0.0", getContext().getString(R.string.share_all_ipv4)));
            } catch (SocketException | SecurityException ignored) {}
            post(() -> {
                loading = false;
                reload.setEnabled(true);
                if (!ShareService.active() && saved != null && password.length() == 0) {
                    password.setText(saved);
                    remember.setChecked(true);
                }
                populate(addresses, ips, "share_ipv4_address");
                populate(addresses6, choices, "share_ipv6_address");
                discovery.setText(ips.isEmpty() ? R.string.share_no_network : R.string.share_choose);
                updateStart();
            });
        }, "Anland share sources").start();
    }

    private int value(EditText field) {
        return Integer.parseInt(field.getText().toString());
    }

    private void launch() {
        if (loading || addresses.getSelectedItem() == null) return;
        String ip = ((Choice) addresses.getSelectedItem()).ip;
        if (enable6.isChecked() && addresses6.getSelectedItem() == null) return;
        String ip6 = enable6.isChecked() ? ((Choice) addresses6.getSelectedItem()).ip : null;
        String secret = password.getText().toString();
        if (!ShareServer.validPassword(secret)) {
            password.setError(getContext().getString(R.string.share_invalid_password));
            password.requestFocus();
            return;
        }
        try {
            int tcp = value(port);
            if (tcp < 1024 || tcp > 65535) throw new IllegalArgumentException();
            ShareConfig config = new ShareConfig(match.isChecked() ? 1920 : value(width),
                    match.isChecked() ? 1080 : value(height), value(fps), value(mbps), sound.isChecked());
            prefs.edit().remove("share_socket").putInt("share_port", tcp)
                    .putString("share_ipv4_address", ip)
                    .putBoolean("share_ipv6", enable6.isChecked()).putString("share_ipv6_address", ip6)
                    .putInt("share_width", config.width).putInt("share_height", config.height)
                    .putInt("share_mbps", config.mbps).putInt("share_fps", config.fps)
                    .putBoolean("share_match", match.isChecked()).putBoolean("share_sound", config.sound).apply();
            ShareService.launch(getContext(), secret, remember.isChecked(),
                    ip, ip6, tcp, config, match.isChecked());
            password.setText("");
        } catch (IllegalArgumentException invalid) {
            Toast.makeText(getContext(), R.string.share_invalid, Toast.LENGTH_LONG).show();
        } catch (IllegalStateException | SecurityException denied) {
            Toast.makeText(getContext(), R.string.share_failed, Toast.LENGTH_LONG).show();
        }
    }
}
