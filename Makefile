# Makefile — awl repo-root build (build only; deployment lives in the workspace deploy-awl.sh, kept out of the repo)
#
# Environment:
#   ANDROID_HOME  SDK root (where cmdline-tools/sdkmanager lives; missing
#                 ndk/build-tools/platforms components are auto-installed
#                 via sdkmanager)
#   JAVA_HOME     JDK root (javac/keytool; its bin is prepended to PATH)
#
# Usage:
#   make            # everything: native + apk + module zip
#   make native     # single waylandbridge binary (logic+adapt layers linked in statically)
#                    #   Release: LOGD hot-path tracing compiled out (awl_log.h)
#   make native-debug  # same binary with LOGD tracing compiled in → build/waylandbridge-debug
#   make apk        # com.anlandnext APK (gradle project in app/, via gradlew)
#   make module     # SukiSU module zip (build/module/anland-awl.zip)
#   make anlandx    # in-container anland session (D-Bus + Xwayland + mini-wm), SOURCE tarball (build/anlandx.tar.gz)
#   make libffi     # one-time bootstrap: cross-compile libffi (skipped if present)
#   make clean
SHELL := /bin/bash
.ONESHELL:
.SHELLFLAGS := -eu -o pipefail -c
.DELETE_ON_ERROR:

ANDROID_HOME ?=
JAVA_HOME    ?=
NDK_VERSION  ?= 29.0.13113456
BT_VERSION   ?= 36.0.0
PLATFORM_VER ?= android-36

ifneq ($(JAVA_HOME),)
PATH := $(JAVA_HOME)/bin:$(PATH)
export PATH
endif

SDKM     := $(ANDROID_HOME)/cmdline-tools/latest/bin/sdkmanager
NDK      := $(ANDROID_HOME)/ndk/$(NDK_VERSION)
BT       := $(ANDROID_HOME)/build-tools/$(BT_VERSION)
PLATFORM := $(ANDROID_HOME)/platforms/$(PLATFORM_VER)/android.jar
JAVA     := $(JAVA_HOME)/bin
BUILD    := build/arm64
BUILD_DBG:= build/arm64-debug
OUT      := $(abspath build)

.PHONY: all check-tools native native-debug apk module anlandx libffi clean

all: native apk module anlandx
	md5sum "$(OUT)/waylandbridge" "$(OUT)/anland-wayland.apk" \
	       "$(OUT)/module/anland-awl.zip" "$(OUT)/anlandx.tar.gz"

# ---------------- Toolchain self-check (missing components → sdkmanager install) ----------------
check-tools:
	[ -n "$(ANDROID_HOME)" ] || { echo "ERROR: ANDROID_HOME not set (SDK root directory)"; exit 1; }
	[ -n "$(JAVA_HOME)" ] || { echo "ERROR: JAVA_HOME not set (JDK root directory)"; exit 1; }
	[ -x "$(SDKM)" ] || { echo "ERROR: sdkmanager missing: $(SDKM) (need cmdline-tools;latest)"; exit 1; }
	MISS=()
	[ -d "$(NDK)" ] || MISS+=("ndk;$(NDK_VERSION)")
	[ -d "$(ANDROID_HOME)/build-tools/$(BT_VERSION)" ] || MISS+=("build-tools;$(BT_VERSION)")
	[ -f "$(PLATFORM)" ] || MISS+=("platforms;$(PLATFORM_VER)")
	if [ "$${#MISS[@]}" -gt 0 ]; then
	  echo "sdkmanager installing missing components: $${MISS[*]}"
	  yes | "$(SDKM)" --licenses >/dev/null 2>&1 || true
	  "$(SDKM)" "$${MISS[@]}" >/dev/null
	fi

# ---------------- native (cmake: services/waylandbridge) ----------------
# Read-only dex companion for the Android 13 entry point. No APK dependency.
.PHONY: compat-jar
compat-jar: check-tools
	mkdir -p "$(OUT)/compat"
	"$(JAVA)/javac" --release 8 -cp "$(PLATFORM)" -d "$(OUT)/compat" services/waylandbridge/compat/Bridge.java
	"$(BT)/d8" --min-api 33 --lib "$(PLATFORM)" --output "$(OUT)/awl-compat.jar" \
	  "$(OUT)/compat/com/anlandnext/bridge/Bridge.class"

native: check-tools compat-jar
	cmake -S services/waylandbridge -B "$(BUILD)" \
	  -DCMAKE_TOOLCHAIN_FILE="$(NDK)/build/cmake/android.toolchain.cmake" \
	  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-33 \
	  -DCMAKE_BUILD_TYPE=Release >/dev/null
	cmake --build "$(BUILD)" -j$$(nproc)
	mkdir -p "$(OUT)"
	cp -f "$(BUILD)/out/waylandbridge" "$(BUILD)/out/libawlbridge.so" "$(OUT)/"
	cp -f "$(BUILD)/out/libawlshm.so" "$(OUT)/"
	cp -f "$(BUILD)/out/libawlaudio.so" "$(OUT)/"
	cp -f "$(BUILD)/out/libawlcamtest.so" "$(OUT)/"
	cp -f "$(BUILD)/out/libawlanwtest.so" "$(OUT)/"
	cp -f "$(BUILD)/out/libawlfeaturetest.so" "$(OUT)/"
	cp -f "$(BUILD)/out/libawlactivitytest.so" "$(OUT)/"
	cp -f "$(BUILD)/out/libawlscreentest.so" "$(OUT)/"
	ls -la "$(OUT)/waylandbridge" "$(OUT)/libawlshm.so"

# ---------------- native with LOGD hot-path tracing (development) ----------------
# Separate build dir so switching does not thrash the release cache; output is
# build/waylandbridge-debug (never shipped in the module zip).
native-debug: check-tools compat-jar
	cmake -S services/waylandbridge -B "$(BUILD_DBG)" \
	  -DCMAKE_TOOLCHAIN_FILE="$(NDK)/build/cmake/android.toolchain.cmake" \
	  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-33 \
	  -DCMAKE_BUILD_TYPE=Debug -DAWL_LOG_DEBUG=ON >/dev/null
	cmake --build "$(BUILD_DBG)" -j$$(nproc)
	cp -f "$(BUILD_DBG)/out/libawlbridge.so" "$(OUT)/"
	cp -f "$(BUILD_DBG)/out/waylandbridge" "$(OUT)/waylandbridge-debug"
	ls -la "$(OUT)/waylandbridge-debug"

# ---------------- APK + third-party AAR (gradle: app/ → AGP, artifacts collected into build/) ----------------
# Pure-Java APK: rendering/protocol all live in the root daemon — no
# dependencies, no native libs. Signed with app/debug.keystore (gitignored;
# bootstrapped here with keytool when missing).
# :libawl = third-party client library (wayland fd / window list / events /
# window hosting) — published as build/anland-awllib.aar.
apk: check-tools
	KS=app/debug.keystore
	if [ ! -f "$$KS" ]; then
	  "$(JAVA)/keytool" -genkeypair -keystore "$$KS" -alias anland \
	    -storepass anland -keypass anland -keyalg RSA -keysize 2048 \
	    -validity 10000 -dname "CN=Anland Debug" >/dev/null 2>&1
	fi
	(cd app && ./gradlew --no-daemon -q assembleRelease :libawl:assembleRelease)
	cp -f app/build/outputs/apk/release/anland-wayland-release.apk "$(OUT)/anland-wayland.apk"
	cp -f app/libawl/build/outputs/aar/libawl-release.aar "$(OUT)/anland-awllib.aar"
	"$(BT)/apksigner" verify --print-certs "$(OUT)/anland-wayland.apk" | head -3
	ls -la "$(OUT)/anland-wayland.apk" "$(OUT)/anland-awllib.aar"
	echo "OK: $(OUT)/anland-wayland.apk + $(OUT)/anland-awllib.aar"

# ---------------- Test app APK (third-party-path harness, #36) ----------------
# Packages libawlshm.so (built by `make native`) into :testapp's jniLibs and
# builds com.anlandtest — a separate uid exercising the full third-party
# path: binder wayland fd (fork-inherited WAYLAND_SOCKET), own-uid window
# list/events, self-hosted windows via libawl.
testapk: native
	mkdir -p app/testapp/src/main/jniLibs/arm64-v8a
	cp -f "$(OUT)/libawlshm.so" app/testapp/src/main/jniLibs/arm64-v8a/libawlshm.so
	(cd app && ./gradlew --no-daemon -q :testapp:assembleRelease)
	cp -f app/testapp/build/outputs/apk/release/testapp-release.apk "$(OUT)/anland-testapp.apk"
	"$(BT)/apksigner" verify --print-certs "$(OUT)/anland-testapp.apk" | head -3
	ls -la "$(OUT)/anland-testapp.apk"
	echo "OK: $(OUT)/anland-testapp.apk"

# ---------------- SukiSU module zip ----------------
# Template lives in module/ (module.prop / sepolicy.rule / service.sh /
# customize.sh / mount-contexts.sh / the plat_service_contexts.anland fragment).
# The full contexts file is generated and bind-mounted in init's namespace
# at each boot from the current system file, including after an OTA.
module: native
	MOD="$(OUT)/module/anland-awl"
	rm -rf "$(OUT)/module"
	mkdir -p "$$MOD"
	cp module/module.prop module/sepolicy.rule module/service.sh \
	   module/customize.sh module/mount-contexts.sh module/plat_service_contexts.anland "$$MOD/"
	cp LICENSE "$$MOD/"
	cp "$(BUILD)/out/waylandbridge" "$(BUILD)/out/libawlbridge.so" "$(OUT)/awl-compat.jar" "$$MOD/"
	chmod 755 "$$MOD/waylandbridge" "$$MOD/service.sh" "$$MOD/customize.sh" "$$MOD/mount-contexts.sh"
	(cd "$$MOD" && zip -qr "$(OUT)/module/anland-awl.zip" \
	  module.prop sepolicy.rule service.sh customize.sh mount-contexts.sh \
	  plat_service_contexts.anland waylandbridge libawlbridge.so awl-compat.jar \
	  LICENSE)
	echo "OK: $(OUT)/module/anland-awl.zip"

# ---------------- anlandx: in-container anland session (source tarball) ----------------
# Runs INSIDE the Linux container (Ubuntu arm64) as a systemd --user service:
# anland-session sets up the session D-Bus ($XDG_RUNTIME_DIR/bus — system
# user bus, else dbus-launch'd), links the anland wayland socket into
# /run/user/<uid> as wayland-anland and publishes the app environment in
# ~/.anlandx-env; Xwayland -rootless picks a free display (-displayfd),
# publishes ":N" in ~/.anlandx, mini-wm surfaces the X windows and serves
# the daemon's resize/close channel on <runtime_dir>/anland-wm.sock
# (container view: /run/anland = ANLAND_RUNTIME_DIR convention). Shipped as
# SOURCE — the container has gcc + libx11-dev + libxcomposite-dev, so
# setupanlandx.sh compiles anland-session/miniwm.c on the device (no cross
# toolchain, no SDK needed here).
# Also ships two patched components: the
# submodules stay pristine, the anland delta lives in patches/<component>/
# and is applied to the staged copy here. deps.sh (run first by
# setupanlandx.sh) installs the build deps on Debian/Ubuntu, incl.
# `apt-get build-dep bubblewrap xwayland` — the distro's own dep lists, so
# the -dev versions match whatever the distro ships. No distro source code
# is ever fetched; the system bwrap/xwayland packages are never touched.
#   bubblewrap/  third_party/bubblewrap v0.11.1 + patches/bubblewrap: the
#                mountinfo index fix (16 GB id-indexed table on KernelSU+
#                SuSFS → sorted array + bsearch; see the README there).
#                setupanlandx.sh compiles it into ~/.local/bin/bwrap
#                unconditionally — glycin (GTK SVG loading) then survives
#                on SuSFS devices too (VS Code died on its file chooser).
#   xserver/     third_party/xserver pinned to xwayland-24.1 + patches/xwayland:
#                the kgsl/turnip glamor fixes. setupanlandx.sh builds
#                Xwayland with meson into ~/.local/bin/Xwayland; ANLAND-SOURCE
#                records commit + patch checksum so unchanged builds are
#                skipped on re-run.
anlandx:
	command -v patch >/dev/null || { echo "ERROR: need patch on the build host"; exit 1; }
	[ -f third_party/bubblewrap/bubblewrap.c ] || { echo "ERROR: third_party/bubblewrap not checked out — git submodule update --init third_party/bubblewrap"; exit 1; }
	[ -f third_party/xserver/hw/xwayland/meson.build ] || { echo "ERROR: third_party/xserver not checked out — git submodule update --init third_party/xserver"; exit 1; }
	rm -rf "$(OUT)/anlandx"
	mkdir -p "$(OUT)/anlandx/bubblewrap" "$(OUT)/anlandx/xserver"
	cp anland-session/miniwm.c anland-session/anland-session.sh \
	   anland-session/anland-session.service anland-session/deps_noble.sh \
	   LICENSE "$(OUT)/anlandx/"
	cp anland-session/setup.sh "$(OUT)/anlandx/setupanlandx.sh"
	cp -r patches "$(OUT)/anlandx/patches"
	# bubblewrap: pristine v0.11.1 sources + anland config.h, patch applied below
	cp third_party/bubblewrap/*.c third_party/bubblewrap/*.h \
	   third_party/bubblewrap/COPYING "$(OUT)/anlandx/bubblewrap/"
	cp patches/bubblewrap/config.h "$(OUT)/anlandx/bubblewrap/"
	for p in patches/bubblewrap/*.patch; do
	  patch -d "$(OUT)/anlandx/bubblewrap" -p1 -s --no-backup-if-mismatch < "$$p"
	done
	# xserver: tracked files of the pinned xwayland-24.1 submodule, patched the same way
	git -C third_party/xserver archive --format=tar HEAD | tar -xf - -C "$(OUT)/anlandx/xserver"
	for p in patches/xwayland/*.patch; do
	  patch -d "$(OUT)/anlandx/xserver" -p1 -s --no-backup-if-mismatch < "$$p"
	done
	# xorgproto (release tarball, sha256-pinned) as the
	# xserver meson subproject fallback: the proto deps (presentproto >= 1.4 …)
	# need it wherever the distro's xorgproto is older (Ubuntu 24.04 ships 1.3)
	DL="$(OUT)/dl"; mkdir -p "$$DL"
	if [ ! -f "$$DL/xorgproto-2024.1.tar.xz" ]; then
	  curl -fsSL --retry 3 -o "$$DL/xorgproto-2024.1.tar.xz" \
	    https://xorg.freedesktop.org/releases/individual/proto/xorgproto-2024.1.tar.xz
	fi
	echo "372225fd40815b8423547f5d890c5debc72e88b91088fbfb13158c20495ccb59  $$DL/xorgproto-2024.1.tar.xz" \
	  | sha256sum -c --quiet || { echo "ERROR: checksum xorgproto-2024.1.tar.xz"; exit 1; }
	rm -rf "$(OUT)/anlandx/xserver/subprojects"
	mkdir -p "$(OUT)/anlandx/xserver/subprojects"
	tar -C "$(OUT)/anlandx/xserver/subprojects" -xJf "$$DL/xorgproto-2024.1.tar.xz"
	mv "$(OUT)/anlandx/xserver/subprojects/xorgproto-2024.1" \
	   "$(OUT)/anlandx/xserver/subprojects/xorgproto"
	# the exact input the patched tree was built from — setupanlandx.sh skips
	# rebuilding ~/.local/bin/Xwayland when this matches its stamp
	{ git -C third_party/xserver rev-parse HEAD; cat patches/xwayland/*.patch | md5sum; } \
	  > "$(OUT)/anlandx/xserver/ANLAND-SOURCE"
	chmod 755 "$(OUT)/anlandx/setupanlandx.sh" "$(OUT)/anlandx/anland-session.sh" \
	   "$(OUT)/anlandx/deps_noble.sh"
	tar -C "$(OUT)" --owner=0 --group=0 -czf "$(OUT)/anlandx.tar.gz" anlandx
	ls -la "$(OUT)/anlandx.tar.gz"
	echo "OK: $(OUT)/anlandx.tar.gz  (device: tar xzf anlandx.tar.gz && bash anlandx/setupanlandx.sh)"

# ---------------- One-time bootstrap: cross-compile libffi ----------------
# Source = git submodule third_party/libffi (pinned at v3.4.6);
# output build/libffi-android-out (build artifacts stay out of third_party).
libffi: check-tools
	if [ -f build/libffi-android-out/lib/libffi.a ]; then
	  echo "libffi already built"; exit 0
	fi
	git submodule update --init third_party/libffi
	if [ ! -x third_party/libffi/configure ]; then
	  (cd third_party/libffi && ./autogen.sh)   # git checkouts ship no configure (release tarballs do)
	fi
	TC="$(NDK)/toolchains/llvm/prebuilt/linux-x86_64/bin"
	rm -rf build/libffi-android
	mkdir -p build/libffi-android
	cd build/libffi-android
	CC="$$TC/aarch64-linux-android33-clang" \
	CXX="$$TC/aarch64-linux-android33-clang++" \
	AR="$$TC/llvm-ar" RANLIB="$$TC/llvm-ranlib" STRIP="$$TC/llvm-strip" \
	  ../../third_party/libffi/configure --host=aarch64-linux-android \
	    --prefix="$$PWD/../libffi-android-out" \
	    --enable-static --disable-shared --with-pic --disable-docs \
	    --with-sysroot="$(NDK)/toolchains/llvm/prebuilt/linux-x86_64/sysroot"
	make -j$$(nproc)
	make install
	echo "libffi installed to build/libffi-android-out"

clean:
	rm -rf "$(BUILD)" "$(BUILD_DBG)" app/build "$(OUT)/module"
