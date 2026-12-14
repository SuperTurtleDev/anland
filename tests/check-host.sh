#!/usr/bin/env bash
# Run from the repo root. JAVA_HOME and API 36 android.jar are required.
set -euo pipefail
jar="${1:-$ANDROID_HOME/platforms/android-36/android.jar}"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
wl=services/waylandbridge
awl=app/libawl/src/main/java/com/anlandnext/awl
sdk=plugin-sdk/src/main/java/com/anlandnext/awl/plugin
python3 -m unittest discover -s tests -p 'test_*.py' -v
cc -std=c11 -Wall -Wextra -Werror -fsanitize="${AWL_SANITIZERS:-address,undefined}" \
    "$wl/awl_damage.c" "$wl/awl_damage_test.c" -lm -o "$work/damage"
"$work/damage"
javac -cp "$jar" -d "$work" "$awl"/{AndroidKeyCode,ClipboardSync,ClipFiles,ImeEditor}.java \
    "$awl"/plugin/{ServiceGraph,PluginPackage}.java "$sdk"/{KeyRoutes,Status}.java \
    tests/{KeyRoutesTest,ServiceGraphTest,PluginPackageTest,ClipboardSyncTest,ClipFilesTest,ImeEditorTest}.java \
    app/src/main/java/com/anlandnext/Shortcut.java tests/ShortcutTest.java tests/android/AndroidKeyCodeProbe.java
for test in com.anlandnext.ShortcutTest KeyRoutesTest ServiceGraphTest PluginPackageTest com.anlandnext.awl.{ClipboardSyncTest,ClipFilesTest,ImeEditorTest,AndroidKeyCodeProbe}; do
    java -ea -cp "$work" "$test"
done
