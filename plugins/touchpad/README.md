# Touchpad plugin package

This is an independent Gradle project with its own Wrapper. It builds without
checking out or building the AWL host. Supply the **plugin SDK AAR**:

```sh
ANDROID_HOME=/path/to/android-sdk JAVA_HOME=/path/to/jdk \
  ./gradlew -PawlPluginSdk=/path/to/awl-plugin-sdk-release.aar awlplug
```

Install `build/outputs/awl-touchpad.awlplug` in App settings → Activity plugins →
Import .awlplug. The package contains `classes.dex`,
`AnlandPluginManifest.xml` and optional `lib/<abi>/*.so`. The SDK is compile-only
and is not packaged into the plugin. The host APK also compiles these sources under a separate
package name. An installed plugin with ID `touchpad` takes precedence. The libawl
AAR has no dependency on this implementation. To start automatically in all
windows, turn on the switch in Activity plugins. The nested compositor option
remains independent.

English/Chinese resources live in `src/main/res/values*/strings.xml`. Gradle
checks translation completeness and generates a string table inside
`classes.dex`; selection follows the Activity configuration locale. There are no
host resource IDs or binary Android resources to resolve from the package.

Enable touchpad mode in its settings. After the root Activity resumes, bind
`awl-activity-protocol-v1`, wait for ready, get the root's
`awl_activity_features_v1`, and start `awl:nested-compsitor-services`.
`getvar("awl:touchpad:version")` on the root feature object returns the version.
Each Activity has independent running services, controls and input hooks.

`Touchpad.java` is adapted from the repository's legacy
`anland/consumers/anland_v5/android_consumer/app/src/main/java/com/anland/consumer/Touchpad.java`
(read-only reference, copied 2026-12-06); only its package changed. Gesture semantics,
thresholds and settings follow that implementation. Native controls, plugin entry and
host input adapter are implemented here in the separate plugin package.

## Cursor ownership

The plugin is only the position authority: it accumulates the relative deltas
from `Touchpad` and injects motion, buttons and scroll into the host. It never
draws a pointer of its own. The AWL client owns the cursor pixels — a normal
client sets its cursor through `wl_pointer.set_cursor` (composited by the
daemon), and a nested compositor renders its cursor into its own Android
Surface. Drawing a host-side arrow duplicated the nested compositor's cursor
and is intentionally gone.
