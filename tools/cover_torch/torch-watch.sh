#!/system/bin/sh
# superxflip_cover: drive the torch LED directly.
# The vivo HAL refuses to hold FLASH_MODE_TORCH inside a CameraX session (it lights
# for one frame then the next repeating request resets flashMode to 0), and
# CameraManager.setTorchMode fails with "camera in use" / "insufficient resources".
# The app writes its own external files dir flag; this root watcher mirrors that onto
# the sysfs LED nodes, re-asserting while lit so HAL resets cannot steal it.
#
# Flag values:
#   0 = off
#   1 = TORCH steady fill light (200/500, 40% current — safe for continuous use)
#   F = capture flash pulse (500/500, full current; auto-clears after 3 s so a
#       killed app can never leave the LED stuck on)
# Four flash modes share this one flag: TORCH holds 1, ON/AUTO pulse F across a still.
MODDIR=/data/adb/modules/superxflip_cover
FLAG=/sdcard/Android/data/com.vivo.camera2pd/files/torch_on
T=/sys/class/leds/led:torch_0/brightness
S=/sys/class/leds/led:switch_0/brightness
echo $$ > "$MODDIR/torch-watch.pid"
last=init
flash_ticks=0
while true; do
    v=0
    if [ -f "$FLAG" ]; then v=$(cat "$FLAG" 2>/dev/null); fi
    if [ "$v" = "F" ]; then
        flash_ticks=$((flash_ticks + 1))
        if [ "$flash_ticks" -gt 60 ]; then
            v=0
            echo 0 > "$FLAG" 2>/dev/null
        fi
    else
        flash_ticks=0
    fi
    if [ "$v" = "F" ]; then
        echo 500 > "$T" 2>/dev/null
        echo 1 > "$S" 2>/dev/null
    elif [ "$v" = "1" ]; then
        echo 200 > "$T" 2>/dev/null
        echo 1 > "$S" 2>/dev/null
    elif [ "$last" != 0 ]; then
        echo 0 > "$T" 2>/dev/null
        echo 0 > "$S" 2>/dev/null
    fi
    last=$v
    sleep 0.05
done
