#!/system/bin/sh
# Kontrol daemon cdp_direct (WS CDP langsung ke WebView Mi 17 tanpa ADB).
# Dipakai oleh service.sh, action.sh, uninstall.sh dan WebUI (ksu.exec).
MODDIR="${0%/*}"
BIN="$MODDIR/bin/cdp_direct"
ST="$MODDIR/state"
PIDFILE="$ST/daemon.pid"
AUTOSTART="$ST/autostart"
LOGFILE="$ST/daemon.log"
BB=/data/adb/ksu/bin/busybox
PKG=com.fajar.catur
PORT=9239

mkdir -p "$ST" 2>/dev/null
[ -f "$AUTOSTART" ] || echo 1 > "$AUTOSTART"

esc() { printf '%s' "$1" | sed 's/\\/\\\\/g; s/"/\\"/g'; }

alive_pid() {
  p="$1"
  [ -n "$p" ] || return 1
  [ -r "/proc/$p/cmdline" ] || return 1
  cmd=$(tr '\0' ' ' < "/proc/$p/cmdline" 2>/dev/null)
  case "$cmd" in *"$BIN"*) return 0 ;; esac
  return 1
}

find_pid() {
  p=$(cat "$PIDFILE" 2>/dev/null)
  if alive_pid "$p"; then echo "$p"; return 0; fi
  $BB pgrep -f "^$BIN\$" 2>/dev/null | head -1
}

devtools_name() {
  best=""
  bestpid=0
  while IFS= read -r line; do
    name=${line#*@webview_devtools_remote_}
    [ "$name" = "$line" ] && continue
    name=$(printf '%s' "$name" | cut -d' ' -f1)
    pid=${name##*_}
    case "$pid" in ''|*[!0-9]*) continue ;; esac
    if [ -r "/proc/$pid/cmdline" ] && tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null | grep -q "$PKG"; then
      echo "webview_devtools_remote_$pid"
      return 0
    fi
    if [ "$pid" -gt "$bestpid" ]; then bestpid=$pid; best="webview_devtools_remote_$pid"; fi
  done < /proc/net/unix
  [ -n "$best" ] && echo "$best"
}

foreground_pkg() {
  line=$(dumpsys window 2>/dev/null | grep mCurrentFocus | tail -1)
  pkg=$(printf '%s' "$line" | sed -n 's/.*u0 \([A-Za-z0-9_.$]*\)\/.*/\1/p')
  [ -n "$pkg" ] && echo "$pkg" || echo unknown
}

do_start() {
  p=$(find_pid)
  if [ -n "$p" ]; then echo "$p" > "$PIDFILE"; echo "sudah jalan: $p"; return 0; fi
  CDP_DIRECT_LOG="$LOGFILE" nohup "$BIN" </dev/null >>"$LOGFILE" 2>&1 &
  p=$!
  echo "$p" > "$PIDFILE"
  sleep 0.4
  if alive_pid "$p"; then echo "start: $p"; return 0; fi
  rm -f "$PIDFILE"
  echo "GAGAL start; cek $LOGFILE"
  return 1
}

do_stop() {
  p=$(find_pid)
  if [ -n "$p" ]; then
    kill "$p" 2>/dev/null
    i=0
    while [ "$i" -lt 10 ]; do
      alive_pid "$p" || break
      sleep 0.2
      i=$((i + 1))
    done
    alive_pid "$p" && kill -9 "$p" 2>/dev/null
  fi
  rm -f "$PIDFILE"
  echo "stop"
}

do_status() {
  p=$(find_pid)
  run=0; [ -n "$p" ] && run=1
  auto=$(cat "$AUTOSTART" 2>/dev/null); [ "$auto" = "0" ] || auto=1
  dt=$(devtools_name); fg=$(foreground_pkg)
  clients=$($BB awk -v port=$(printf '%04X' "$PORT") '$4=="01" && $2 ~ (":" port "$") {n++} END{print n+0}' /proc/net/tcp 2>/dev/null)
  [ -n "$clients" ] || clients=0
  log=$(tail -n 12 "$LOGFILE" 2>/dev/null | sed 's/\\/\\\\/g; s/"/\\"/g' | $BB awk '{printf "%s\\n", $0}')
  printf '{"running":%s,"pid":%s,"autostart":%s,"port":%s,"clients":%s,"devtools":"%s","fg":"%s","log":"%s"}\n' \
    "$run" "${p:-0}" "$auto" "$PORT" "$clients" "$(esc "$dt")" "$(esc "$fg")" "$log"
}

case "$1" in
  start) do_start ;;
  stop) do_stop ;;
  restart) do_stop; do_start ;;
  status) do_status ;;
  boot) [ "$(cat "$AUTOSTART" 2>/dev/null)" = "0" ] && exit 0; do_start >/dev/null 2>&1 ;;
  autostart-on) echo 1 > "$AUTOSTART"; echo "autostart=1" ;;
  autostart-off) echo 0 > "$AUTOSTART"; echo "autostart=0" ;;
  toggle) if [ -n "$(find_pid)" ]; then do_stop; else do_start; fi ;;
  *) echo "usage: $0 {start|stop|restart|status|boot|autostart-on|autostart-off|toggle}"; exit 1 ;;
esac
