#!/system/bin/sh
# Tombol Action di KernelSU Manager: start/stop daemon cdp_direct.
MODDIR="${0%/*}"
exec sh "$MODDIR/ctl.sh" toggle
