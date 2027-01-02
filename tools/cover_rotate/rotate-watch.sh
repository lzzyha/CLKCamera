#!/system/bin/sh
MODDIR=${0%/*}
BLOCK_FILE="$MODDIR/rotate-blocklist.txt"
LOG="$MODDIR/rotate.log"
ENABLE="$MODDIR/rotate-watch.enabled"
PIDFILE="$MODDIR/rotate-watch.pid"
DENSITY=160
DEFAULT_BLOCK="com.android.camera com.vivo.alphacamera com.superxflip.camera com.android.cameraextensions com.vivo.fliplauncher com.bbk.launcher2 com.android.systemui"

echo $$ > "$PIDFILE"
chmod 644 "$PIDFILE" 2>/dev/null

block=""
if [ -f "$BLOCK_FILE" ]; then
    block=$(grep -v '^#' "$BLOCK_FILE" | grep -v '^$' | tr '\n' ' ')
fi
[ -z "$block" ] && block="$DEFAULT_BLOCK"

cur=""
curpkg=""
bad=0
i=0
while [ -f "$ENABLE" ] && [ ! -f "$MODDIR/disable" ]; do
    i=$((i + 1))
    if [ $((i % 30)) -eq 1 ]; then
        dens=$(dumpsys display 2>/dev/null | grep -m1 'mOverrideDisplayInfo=.*displayId 1,' | sed 's/.*, density \([0-9]*\) .*/\1/')
        if [ -n "$dens" ] && [ "$dens" != "$DENSITY" ]; then
            wm density "$DENSITY" -d 1
            echo "$(date '+%H:%M:%S') density $dens -> $DENSITY" >> "$LOG"
        fi
    fi
    sig=$(dumpsys activity activities 2>/dev/null | awk '
        function t(s){gsub(/^[ \t]+|[ \t]+$/,"",s); return s}
        /^Display #1 / {d=1; next}
        /^Display #[0-9]+ / {d=0; next}
        d==1 && !hit && /Hist  #/ {
            i=index($0,"ActivityRecord{");
            if (i>0) { rest=substr($0,i+15); split(rest,f," "); p=f[3]; sub(/\/.*/,"",p); hit=1 }
        }
        d==1 && hit && !got && /requestedOrientation=/ {
            v=substr($0,index($0,"requestedOrientation=")+21);
            print t(p), t(v); got=1
        }
        got { exit }')
    pkg=${sig%% *}
    ori=${sig#* }
    [ "$sig" = "$pkg" ] && ori=""
    if [ -z "$pkg" ]; then
        sleep 2
        continue
    fi

    want="lock 3"
    case "$ori" in
        *LANDSCAPE*)
            allow=1
            for x in $block; do
                if [ "$pkg" = "$x" ]; then allow=0; break; fi
            done
            if [ "$allow" = 1 ]; then want="lock 0"; else want="lock 3"; fi
            ;;
        *PORTRAIT*)
            want="lock 3"
            ;;
        *)
            if [ -n "$pkg" ] && [ "$pkg" = "$curpkg" ] && [ -n "$cur" ]; then
                want="$cur"
            else
                want="lock 3"
            fi
            ;;
    esac

    if [ "$want" != "$cur" ]; then
        wm user-rotation -d 1 $want
        cur="$want"
        echo "$(date '+%H:%M:%S') ${pkg:-none} ${ori:-none} -> $want" >> "$LOG"
        bad=0
    fi
    curpkg="$pkg"

    # Self-heal: WM can swallow a rotation transition while the previous
    # full-screen portrait app's window is being torn down (seen with the
    # system Settings zombie window after returning to the cover camera).
    # The lock value is already correct, so the code above never re-issues
    # it and display 1 stays stuck at the old rotation. Detect a persistent
    # mismatch between the intended lock and the actual rotation, then force
    # the transition by issuing the opposite lock first and re-applying.
    exp="ROTATION_0"
    [ "$cur" = "lock 3" ] && exp="ROTATION_270"
    rot=$(dumpsys window displays 2>/dev/null | awk '
        /^[[:space:]]*displayId=1$/ {d=1; next}
        /^[[:space:]]*displayId=[0-9]+$/ {d=0; next}
        d==1 && /mCurrentRotation=/ {v=$1; sub(/.*=/,"",v); print v; exit}')
    # Heal only on a positive mismatch; if rot is empty the parser failed and
    # we must not toggle blindly.
    if [ -n "$rot" ] && [ "$rot" = "$exp" ]; then
        bad=0
    elif [ -n "$rot" ]; then
        bad=$((bad + 1))
        if [ "$bad" -ge 2 ]; then
            other="lock 0"
            [ "$cur" = "lock 0" ] && other="lock 3"
            wm user-rotation -d 1 $other
            sleep 1
            wm user-rotation -d 1 $cur
            echo "$(date '+%H:%M:%S') heal $rot != $exp ($other -> $cur)" >> "$LOG"
            bad=0
        fi
    else
        bad=0
    fi
    sleep 2
done
wm user-rotation -d 1 lock 3
echo "$(date '+%H:%M:%S') stopped" >> "$LOG"
rm -f "$PIDFILE"