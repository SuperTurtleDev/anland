#!/system/bin/sh
# Called by service.sh in PID 1's mount namespace, before starting the daemon.
# Generate from the current system on each boot so an OTA's service labels
# survive. No system/ overlay or KernelSU metamodule is required.
set -eu
MODDIR=${0%/*}
TARGET=/system/etc/selinux/plat_service_contexts
CONTEXTS="$MODDIR/plat_service_contexts"
FRAGMENT="$MODDIR/plat_service_contexts.anland"

# A second call during this boot must not stack another bind mount or rewrite
# the file servicemanager is reading. After reboot TARGET is the system file
# again, so the generated copy is replaced even if it already exists on disk.
if [ ! "$CONTEXTS" -ef "$TARGET" ]; then
  TMP="$CONTEXTS.tmp.$$"
  trap 'rm -f "$TMP"' EXIT
  # Replace any old anland entry while preserving all other system labels.
  sed '/^[[:space:]]*anland[.]host[[:space:]]/d' "$TARGET" > "$TMP"
  printf '\n' >> "$TMP"
  cat "$FRAGMENT" >> "$TMP"
  chown 0:0 "$TMP"
  chmod 0644 "$TMP"
  chcon u:object_r:service_contexts_file:s0 "$TMP"
  mv -f "$TMP" "$CONTEXTS"
  mount --bind "$CONTEXTS" "$TARGET"
  echo "anland: generated and mounted current platform service contexts"
fi

# servicemanager caches its label handle. Reapplying this existing, scoped
# rule updates the SELinux status page, making it reopen the contexts file
# on its next lookup. This keeps SELinux enforcing and needs no service restart.
KSUD=$(command -v ksud || true)
if [ -z "$KSUD" ]; then
  for candidate in /data/adb/ksu/bin/ksud /data/adb/ksud; do
    if [ -x "$candidate" ]; then KSUD=$candidate; break; fi
  done
fi
if [ -z "$KSUD" ]; then
  echo "anland: ksud missing; cannot refresh service labels" >&2
  exit 1
fi
"$KSUD" sepolicy patch 'allow untrusted_app_29 anland_host_service service_manager find'
echo "anland: service labels ready"
