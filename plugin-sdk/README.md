# AWL Activity plugin SDK

This independent Android library provides API 3 for trusted `.awlplug` plugin
packages. It has its own Gradle Wrapper and no dependency on the host application.

```sh
ANDROID_HOME=/path/to/android-sdk JAVA_HOME=/path/to/jdk ./gradlew assembleRelease
```

Distribute `build/outputs/aar/awl-plugin-sdk-release.aar` to plugin authors. The
host supplies API classes at runtime; plugins compile against this AAR and must
not package those classes in their package. The host app consumes the same SDK as an
Android library module. Apps using `anland-awllib.aar` directly also need this SDK
AAR on their application classpath.

Entry: a public class with a no-argument constructor that implements `AwlPlugin`; its
binary name is the `entry` attribute of `<anland-plugin>` in the manifest and is
required. All enabled plugins of a host Activity share one class loader, so their
classes see each other; only this SDK is guaranteed, anything plugins agree on
between themselves is their own contract. Class names must be unique across
installed plugins: an archive that duplicates a class of an installed plugin is
rejected. See
`../docs/activity_plugins.md` and the independently buildable `../plugins/touchpad`.
An `.awlplug` is a ZIP containing `classes.dex`, `AnlandPluginManifest.xml` and
optional `lib/<abi>/*.so`. JNI libraries are loaded by plugin code with
`System.loadLibrary()`; the host adds the extracted ABI directory to the plugin
class loader. The manifest's `<jni><library name="libxxx.so"/></jni>` entries must
match the `.so` files for the selected ABI.
A plugin registers ids (`awl:touchpad`, ...) with `PluginApi`: `getvar`, `setvar`
and `getFd` handlers answer the keys that start with `id:`, and `service(id,
factory)` gives an id a `start()`/`stop()` lifecycle. `join(id, setId)` puts a
service into a set: a start or stop of the set is sent to every member. Inside
handlers the same `PluginApi` routes the plugin's own `start`, `stop`, `getvar`,
`setvar` and `getFd` calls; the host handles no dependencies. The longest
matching id is asked first; a handler that returns null, false or -1 leaves the
key to a shorter id. Throw `Status.Failure(status)` for a definitive status.
Handlers run on the UI thread and must return quickly. Inside a running service,
`session.input(hook)` registers Activity-style `dispatchKeyEvent`, `dispatchTouchEvent`
and `onGenericMotionEvent` callbacks; they run in registration order before the View
tree and the host, `true` consumes the event and `false` passes it on.
`session.insets(l, t, r, b)` reserves blank strips around the Wayland content and
returns the totals of all services per side; `session.zoom()` is the display zoom in
percent. See `../docs/activity_plugins.md`.
