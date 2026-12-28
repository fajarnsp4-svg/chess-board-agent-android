#!/system/bin/sh
# Jalankan cdp_direct (TCP 9239 -> WebView abstract DevTools socket) saat boot.
# Tanpa ADB; socket di-resolve ulang per koneksi dari /proc/net/unix.
BIN=/data/adb/cdp_direct
[ -x "$BIN" ] || exit 0
if /data/adb/ksu/bin/busybox pgrep -f '^/data/adb/cdp_direct$' >/dev/null 2>&1; then
  exit 0
fi
nohup "$BIN" </dev/null >/dev/null 2>&1 &
