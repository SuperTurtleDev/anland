package com.anlandnext;

import android.app.Application;
import com.anlandnext.awl.AwlPlugins;
import com.anlandnext.awl.plugin.AwlPlugin;
import com.anlandnext.builtin.touchpad.Entry;
import java.util.Arrays;
import java.util.List;

/** Only the first-party APK bundles these controls. Never share services between windows. */
public final class AnlandApplication extends Application implements AwlPlugins.Provider {
    @Override public List<AwlPlugin> bundledPlugins() {
        return Arrays.asList(new Entry(), new ShortcutKeys());
    }
}
