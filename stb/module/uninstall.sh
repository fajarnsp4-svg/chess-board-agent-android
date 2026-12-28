#!/system/bin/sh
MODDIR="${0%/*}"
sh "$MODDIR/ctl.sh" stop >/dev/null 2>&1
# Bersihkan deployment lama (service.d + biner duplikat) bila masih ada.
rm -f /data/adb/service.d/99-cdp-direct.sh /data/adb/cdp_direct /data/local/tmp/cdp_direct
exit 0
