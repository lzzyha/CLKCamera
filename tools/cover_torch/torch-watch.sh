#!/system/bin/sh
# superxflip_cover: drive the torch LED directly.
# The vivo HAL refuses to hold FLASH_MODE_TORCH inside a CameraX session (it lights
# for one frame then the next repeating request resets flashMode to 0), and
# CameraManager.setTorchMode fails with "camera in use" / "insufficient resources".
# The app writes 1/0 to its own external files dir; this root watcher mirrors that
# onto the sysfs LED nodes, re-asserting while ON so HAL resets cannot steal it.
# Four flash modes share this one flag: TORCH holds it at 1, while ON/AUTO pulse it
# to 1 only across a still capture (hence the 50 ms poll, fast enough to catch a shot).
MODDIR=/data/adb/modules/superxflip_cover
FLAG=/sdcard/Android/data/com.vivo.camera2pd/files/torch_on
T=/sys/class/leds/led:torch_0/brightness
S=/sys/class/leds/led:switch_0/brightness
echo $$ > "$MODDIR/torch-watch.pid"
last=init
while true; do
    v=0
    if [ -f "$FLAG" ]; then v=$(cat "$FLAG" 2>/dev/null); fi
    [ "$v" = 1 ] || v=0
    if [ "$v" = 1 ]; then
        echo 200 > "$T" 2>/dev/null
        echo 1 > "$S" 2>/dev/null
    elif [ "$last" != 0 ]; then
        echo 0 > "$T" 2>/dev/null
        echo 0 > "$S" 2>/dev/null
    fi
    last=$v
    sleep 0.05
done
