package com.lzzyha.rcam.debug

import android.content.Context
import com.lzzyha.rcam.core.DebugProbe
import com.lzzyha.rcam.core.NoDebugProbe
import com.lzzyha.rcam.node.CameraNodeBackend

/** Release builds ship no probe code at all. */
object DebugProbeFactory {
    fun create(context: Context, backend: CameraNodeBackend): DebugProbe = NoDebugProbe()
}
