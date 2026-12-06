# AWL Activity plugin SDK

This independent Android library provides API 1 for trusted dex plugins. It has
its own Gradle Wrapper and no dependency on the host application.

```sh
ANDROID_HOME=/path/to/android-sdk JAVA_HOME=/path/to/jdk ./gradlew assembleRelease
```

Distribute `build/outputs/aar/awl-plugin-sdk-release.aar` to plugin authors. The
host supplies API classes at runtime; plugins compile against this AAR and must
not package those classes in their dex. The host app consumes the same SDK as an
Android library module. Apps using `anland-awllib.aar` directly also need this SDK
AAR on their application classpath.

Entry: `com.anlandnext.plugin.Entry implements AwlPlugin`. See
`../docs/activity_plugins.md` and the independently buildable `../plugins/touchpad`.
A `Service` may additionally implement `AwlPlugin.FdRequestHandler` to answer
`request_fd`; returning -1 means the key is unsupported.
