#!/system/bin/sh
# CLKCamera kiosk watchdog (KernelSU module, runs as root at boot).
#
# The camera app usually has NO KernelSU su grant, so it cannot run privileged
# commands itself. Instead it drops a world-readable request file:
#   /data/local/tmp/rcam_kiosk_req  = "on" | "off"
# This watchdog polls that file and applies the HOME role / launcher changes.
# While kiosk is on it also re-asserts the state every few seconds, because
# vivo's launchers re-grab the cover screen and re-qualify the HOME role on
# every HOME key press.
#
# Reversible: write "off" (or use the app's exit button) to hand HOME back to
# the stock launcher and re-enable both vivo launchers.

MODDIR=${0%/*}
BB=/data/adb/ksu/bin/busybox
PKG=com.vivo.camera2pd
ACT=com.vivo.camera2pd/com.lzzyha.rcam.ui.MainActivity
REQ=/data/local/tmp/rcam_kiosk_req
LOG="$MODDIR/watchdog.log"

# Single instance guard.
if [ "${1:-}" != --locked ]; then
    exec "$BB" flock -n "$MODDIR/watchdog.lock" "$BB" sh "$0" --locked "$@"
fi
shift
exec </dev/null >>"$LOG" 2>&1

echo "$(date) watchdog starting"
until [ "$(getprop sys.boot_completed)" = 1 ]; do sleep 2; done
[ -f "$MODDIR/disable" ] && exit 0

apply_on() {
    pm disable-user --user 0 com.bbk.launcher2 >/dev/null 2>&1
    pm disable-user --user 0 com.vivo.fliplauncher >/dev/null 2>&1
    cmd role set-bypassing-role-qualification true >/dev/null 2>&1
    cmd role clear-role-holders android.app.role.HOME >/dev/null 2>&1
    cmd role add-role-holder android.app.role.HOME "$PKG" >/dev/null 2>&1
    cmd package set-home-activity --user 0 "$ACT" >/dev/null 2>&1
}

apply_off() {
    pm enable com.bbk.launcher2 >/dev/null 2>&1
    pm enable com.vivo.fliplauncher >/dev/null 2>&1
    cmd role set-bypassing-role-qualification true >/dev/null 2>&1
    cmd role clear-role-holders android.app.role.HOME >/dev/null 2>&1
    cmd role add-role-holder android.app.role.HOME com.bbk.launcher2 >/dev/null 2>&1
    cmd package set-home-activity --user 0 com.bbk.launcher2/.Launcher >/dev/null 2>&1
}

last=""
while true; do
    req=""
    [ -f "$REQ" ] && req=$(cat "$REQ" 2>/dev/null | tr -d '[:space:]')
    if [ "$req" = "on" ]; then
        # Re-assert every loop: vivo may flip the role back on a HOME key.
        apply_on
        if [ "$last" != "on" ]; then echo "$(date) kiosk ON"; last="on"; fi
    elif [ "$req" = "off" ]; then
        if [ "$last" != "off" ]; then
            apply_off
            echo "$(date) kiosk OFF"
            last="off"
        fi
    fi
    sleep 3
done
