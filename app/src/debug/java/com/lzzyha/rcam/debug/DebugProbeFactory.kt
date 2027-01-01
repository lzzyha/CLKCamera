package com.lzzyha.rcam.debug

import android.content.Context
import com.lzzyha.rcam.core.DebugProbe
import com.lzzyha.rcam.node.CameraNodeBackend

/** Debug builds get the full SAT probe. */
object DebugProbeFactory {
    fun create(context: Context, backend: CameraNodeBackend): DebugProbe =
        SatProbe(context.applicationContext, backend)
}
