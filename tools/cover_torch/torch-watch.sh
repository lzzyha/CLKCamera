#!/system/bin/sh
# superxflip_cover: drive the torch LED directly.
# The vivo HAL refuses to hold FLASH_MODE_TORCH inside a CameraX session (it lights
# for one frame then the next repeating request resets flashMode to 0), and
# CameraManager.setTorchMode fails with "camera in use" / "insufficient resources".
# The app writes its own external files dir flag; this root watcher mirrors that onto
# the sysfs LED nodes used by the system flashlight itself.
#
# Verified on V2256A (2027-01-02 evening): the ROM flashlight (QS tile / VivoFlashlightService)
# lights led:torch_1/2/3 = 20 (max 65) + led:switch_2 = 1, which is the bright left LED.
# led:torch_0 + led:switch_0 (tried first) does NOT drive the visible main flash; adding
# torch_0=500 + flash_0=400 + switch_0/1=1 only makes the right LED faintly glow, so those
# nodes are used solely as auxiliary fill during a still capture pulse.
#
# Flag values:
#   0 = off
#   1 = TORCH steady fill light (system flashlight values: torch_1/2/3 = 20, switch_2 = 1)
#   F = capture flash pulse (torch_1/2/3 = 65 full scale + aux nodes; auto-clears after 3 s
#       so a killed app can never leave the LED stuck on)
# Four flash modes share this one flag: TORCH holds 1, ON/AUTO pulse F across a still.
MODDIR=/data/adb/modules/superxflip_cover
FLAG=/sdcard/Android/data/com.vivo.camera2pd/files/torch_on
T1=/sys/class/leds/led:torch_1/brightness
T2=/sys/class/leds/led:torch_2/brightness
T3=/sys/class/leds/led:torch_3/brightness
S2=/sys/class/leds/led:switch_2/brightness
T0=/sys/class/leds/led:torch_0/brightness
F0=/sys/class/leds/led:flash_0/brightness
S0=/sys/class/leds/led:switch_0/brightness
S1=/sys/class/leds/led:switch_1/brightness

all_off() {
    echo 0 > "$T1" 2>/dev/null
    echo 0 > "$T2" 2>/dev/null
    echo 0 > "$T3" 2>/dev/null
    echo 0 > "$S2" 2>/dev/null
    echo 0 > "$T0" 2>/dev/null
    echo 0 > "$F0" 2>/dev/null
    echo 0 > "$S0" 2>/dev/null
    echo 0 > "$S1" 2>/dev/null
}

echo $$ > "$MODDIR/torch-watch.pid"
last=init
flash_start=0
while true; do
    v=0
    if [ -f "$FLAG" ]; then v=$(cat "$FLAG" 2>/dev/null); fi
    if [ "$v" = "F" ]; then
        # 3 s wall-clock cutoff, independent of loop cost (8 LED writes per tick).
        now=$(date +%s 2>/dev/null)
        if [ -z "$now" ]; then now=0; fi
        if [ "$flash_start" = "0" ]; then
            flash_start=$now
        elif [ "$now" -ge "$((flash_start + 3))" ]; then
            v=0
            echo 0 > "$FLAG" 2>/dev/null
            flash_start=0
        fi
    else
        flash_start=0
    fi
    if [ "$v" = "F" ]; then
        echo 65 > "$T1" 2>/dev/null
        echo 65 > "$T2" 2>/dev/null
        echo 65 > "$T3" 2>/dev/null
        echo 1 > "$S2" 2>/dev/null
        echo 500 > "$T0" 2>/dev/null
        echo 400 > "$F0" 2>/dev/null
        echo 1 > "$S0" 2>/dev/null
        echo 1 > "$S1" 2>/dev/null
    elif [ "$v" = "1" ]; then
        echo 20 > "$T1" 2>/dev/null
        echo 20 > "$T2" 2>/dev/null
        echo 20 > "$T3" 2>/dev/null
        echo 1 > "$S2" 2>/dev/null
        echo 0 > "$T0" 2>/dev/null
        echo 0 > "$F0" 2>/dev/null
        echo 0 > "$S0" 2>/dev/null
        echo 0 > "$S1" 2>/dev/null
    elif [ "$last" != 0 ]; then
        all_off
    fi
    last=$v
    sleep 0.05
done
