#!/system/bin/sh
MODDIR="${0%/*}"
exec sh "$MODDIR/ctl.sh" boot
