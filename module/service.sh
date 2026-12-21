#!/system/bin/sh
# service.sh — module late_start service: the waylandbridge daemon.
#
# NOTE on file modes: ksud's installer runs `set_perm_recursive $MODPATH 0 0
# 0755 0644` on the extracted zip BEFORE customize.sh — every file lands 0644,
# executables included. customize.sh restores them at flash time; the chmods
# below repeat that at boot so a module dir refreshed by other means (deploy
# script, manual copy) still starts.
MODDIR=${0%/*}
# The mount must be visible to servicemanager, not just this su process.
# Run in init's namespace before registering anland.host; also refresh the
# already-running servicemanager's label cache without restarting Android.
if ! nsenter -t 1 -m -- /system/bin/sh "$MODDIR/mount-contexts.sh" \
    > /data/local/tmp/awl_service.log 2>&1; then
  echo "anland: service-context mount failed; see /data/local/tmp/awl_service.log" >&2
  exit 1
fi

# wayland socket dir: manual-only config key runtime_dir (config.json);
# default /data/local/tmp/awl — keep in sync with waylandbridge.cpp cfg_load_sock_dir
RT=$(sed -n 's/.*"runtime_dir": *"\([^"]*\)".*/\1/p' "$MODDIR/config.json" 2>/dev/null | head -1)
case "$RT" in /*) ;; *) RT=/data/local/tmp/awl ;; esac

inherit_runtime_env() {
  # app_process (AwlScreenHost screen witness helper) needs the Android ART
  # environment. When the daemon is started from a minimal/container shell,
  # BOOTCLASSPATH and ANDROID_* roots are absent; borrow them from zygote.
  for z in $(pidof zygote64 2>/dev/null) $(pidof zygote 2>/dev/null); do
    src="/proc/$z/environ"
    [ -r "$src" ] || continue
    for k in ANDROID_ART_ROOT ANDROID_I18N_ROOT ANDROID_TZDATA_ROOT ANDROID_ASSETS ANDROID_STORAGE BOOTCLASSPATH DEX2OATBOOTCLASSPATH; do
      eval "cur=\${$k}"
      [ -n "$cur" ] && continue
      val=$(tr '\0' '\n' < "$src" 2>/dev/null | sed -n "s/^$k=//p" | head -n 1)
      [ -n "$val" ] && export "$k=$val"
    done
    [ -n "$BOOTCLASSPATH" ] && break
  done
}

start_daemon() {
  inherit_runtime_env
  chmod 755 "$MODDIR/waylandbridge" 2>/dev/null
  # custom SELinux domain: relabel → exec transitions into awl_daemon
  # (module sepolicy.rule is applied by ksud before service stage)
  chcon u:object_r:awl_daemon_exec:s0 "$MODDIR/waylandbridge" 2>/dev/null
  rm -f "$RT/wayland-0"
  nohup "$MODDIR/waylandbridge" > /data/local/tmp/awl_daemon.log 2>&1 &
}

start_daemon
