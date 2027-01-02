package com.lzzyha.rcam.node

/**
 * Four-state flash selector for the on-camera key. Tapping the key opens a menu
 * where the user picks one of these states directly (no cycling); [next] remains
 * available for programmatic callers.
 *
 * OFF   : LED stays dark, no flash on capture.
 * TORCH : LED stays on continuously (fill light / flashlight) via the root sysfs watcher.
 * ON    : LED is dark in the viewfinder and fires on every still capture.
 * AUTO  : LED is dark in the viewfinder and fires on a still only when the scene is dark.
 *
 * The vivo HAL resets FLASH_MODE_TORCH ~20-90 ms after every repeating request, so neither
 * continuous light nor capture flash can rely on CameraX's flash API alone; both drive the
 * `torch_on` flag consumed by /data/adb/modules/superxflip_cover/torch-watch.sh.
 */
enum class FlashMode(val key: String, val label: String) {
    OFF("OFF", "关闭闪光灯"),
    TORCH("TORCH", "常亮"),
    ON("ON", "强制亮（拍照闪光）"),
    AUTO("AUTO", "自动");

    fun next(): FlashMode = values()[(ordinal + 1) % values().size]

    companion object {
        /** Mean luma (0..255, stride-sampled from the NV21 Y plane) below this is "dark". */
        const val AUTO_FLASH_LUMA = 70.0

        /** ISO from the latest CaptureResult at or above this is "dark" even if AE lifted luma. */
        const val AUTO_FLASH_ISO = 800

        fun from(key: String?): FlashMode = values().firstOrNull { it.key.equals(key, true) } ?: OFF

        fun continuousTorch(mode: FlashMode): Boolean = mode == TORCH

        /**
         * Pure decision used right before a still capture. Unknown luma (< 0) counts as dark,
         * so AUTO fails safe toward lighting the subject rather than shipping a black shot.
         */
        fun shouldFlashOnCapture(mode: FlashMode, avgY: Double, iso: Int): Boolean = when (mode) {
            ON -> true
            AUTO -> avgY < 0.0 || avgY < AUTO_FLASH_LUMA || iso >= AUTO_FLASH_ISO
            OFF, TORCH -> false
        }
    }
}
