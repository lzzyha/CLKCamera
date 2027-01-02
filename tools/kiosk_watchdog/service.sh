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

ensure_power_whitelist() {
    # Doze + appops: df.root must stay alive until BOOT_COMPLETED so its BootReceiver
    # can run the exploit (otherwise KernelSU never loads after a reboot); the camera
    # needs background-run appops so vivo does not freeze it.
    cmd deviceidle whitelist +"$PKG" >/dev/null 2>&1
    cmd deviceidle whitelist +df.root >/dev/null 2>&1
    cmd appops set "$PKG" RUN_IN_BACKGROUND allow >/dev/null 2>&1
    cmd appops set "$PKG" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1
    # Gallery delete can also remove screenshots/photos taken by other apps: the stock
    # delete-consent dialog cannot be operated on the flipped cover display, so grant
    # MANAGE_MEDIA (needs the permission declared in the manifest; plain "appops set"
    # is silently ignored by this ROM).
    pm grant "$PKG" android.permission.MANAGE_MEDIA >/dev/null 2>&1
    # vivo pem kills a background app (AMS reason "WithOutCancelNoti") once the screen
    # has been off for a few minutes, unless its ABE "highpower" row is user-allowed.
    # Allowed rows look like: userKill=0, isUserChoice=1, buttonStatus=1 (same as df.root).
    # The row id differs per install, so look it up by package name first.
    uri=content://com.vivo.abe.highpower.provider/malicelist
    row=$(content query --uri "$uri" 2>/dev/null | "$BB" grep "package=$PKG," | head -1)
    [ -n "$row" ] || return 0
    case "$row" in
        *"userKill=0,"*"isUserChoice=1,"*"buttonStatus=1,"*) return 0 ;;
    esac
    id=$(printf '%s' "$row" | "$BB" sed -n 's/.* id=\([0-9][0-9]*\),.*/\1/p')
    [ -n "$id" ] || return 0
    content update --uri "$uri/$id" \
        --bind userKill:i:0 --bind isUserChoice:i:1 --bind buttonStatus:i:1 >/dev/null 2>&1
    echo "$(date) power whitelist applied (id=$id)"
}

SETTINGS_FLAG=/sdcard/Android/data/com.vivo.camera2pd/files/sys_settings_open
SETTINGS_GRACE=180

ensure_cover() {
    # Keep the camera on top of the cover display: if display 1's top task is not
    # MainActivity (vivo pem killed the app, KernelSU's manager popped up on d1 after
    # the boot exploit, a launcher grabbed the panel, ...), bring the camera back.
    # Only the Display #1 block is inspected so the parked inner copy (display 0)
    # cannot produce a false positive.
    d1=$(dumpsys activity activities 2>/dev/null \
        | "$BB" awk '/^Display #1 /{f=1;next} /^Display #0 /{f=0} f')
    top=$(printf '%s\n' "$d1" | "$BB" grep -m1 '^  \* Task{')
    case "$top" in
        *":$PKG "*|*":$PKG}"*) return 0 ;;
    esac
    # The app writes epoch seconds into SETTINGS_FLAG right before starting Android
    # Settings. Give Settings up to SETTINGS_GRACE seconds on the cover display;
    # otherwise this 3s watchdog bounces the user straight back to the camera.
    # Leaving Settings clears the flag on app resume; the timeout covers crashes.
    if [ -f "$SETTINGS_FLAG" ]; then
        ts=$("$BB" cat "$SETTINGS_FLAG" 2>/dev/null | "$BB" tr -d '[:space:]')
        now=$(date +%s)
        case "$ts" in
            ''|*[!0-9]*) ts=0 ;;
        esac
        case "$top" in
            *":com.android.settings"*)
                # Settings' task affinity is com.android.settings.root, so match
                # the prefix rather than an exact package-plus-space token.
                if [ "$ts" -gt 0 ] && [ $((now - ts)) -lt "$SETTINGS_GRACE" ]; then
                    return 0
                fi
                ;;
        esac
        # Launch window: Settings may still be starting; don't steal focus in 5s.
        if [ "$ts" -gt 0 ] && [ $((now - ts)) -lt 5 ]; then
            return 0
        fi
        printf '0' > "$SETTINGS_FLAG" 2>/dev/null
    fi
    am start --display 1 -n "$ACT" >/dev/null 2>&1
    echo "$(date) cover camera relaunched"
}

last=""
while true; do
    req=""
    [ -f "$REQ" ] && req=$(cat "$REQ" 2>/dev/null | tr -d '[:space:]')
    if [ "$req" = "on" ]; then
        # Re-assert every loop: vivo may flip the role back on a HOME key.
        apply_on
        ensure_cover
        if [ "$last" != "on" ]; then
            ensure_power_whitelist
            echo "$(date) kiosk ON"
            last="on"
        fi
    elif [ "$req" = "off" ]; then
        if [ "$last" != "off" ]; then
            apply_off
            echo "$(date) kiosk OFF"
            last="off"
        fi
    fi
    sleep 3
done
