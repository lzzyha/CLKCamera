package com.lzzyha.rcam.core

/**
 * Debug-only camera probe surface (0.6x ultra-wide / SAT investigation).
 *
 * The real implementation lives in `src/debug`; release builds get [NoDebugProbe],
 * so none of the probe code ships in the production APK. Every method returns a
 * JSON payload string; [available] is false in release and the HTTP layer answers 404.
 */
interface DebugProbe {
    val available: Boolean

    /** Camera ids + zoom-related characteristics + vivo vendor key availability. */
    fun info(): String

    /** Filtered vendor key inventory (request / session / result / characteristics). */
    fun keys(filter: String?): String

    /** Dump the current CameraX session: bound camera, zoom state, applied options. */
    fun attach(): String

    /** Inject zoom + vendor keys into the live CameraX session, sample frames/results. */
    fun attachSet(params: Map<String, String>): String

    /** Run one raw Camera2 experiment (own session, YUV-only preview stream). */
    fun rawRun(params: Map<String, String>): String

    /** Close the raw Camera2 session if one is open. */
    fun rawClose(): String

    /** Most recent raw-session sample (avgY + result metadata) without re-running. */
    fun rawSample(): String
}

/** Release stub: probe endpoints answer 404. */
class NoDebugProbe : DebugProbe {
    override val available: Boolean = false
    private fun gone(): String = Json.obj("error" to "debug probe not compiled into this build")
    override fun info(): String = gone()
    override fun keys(filter: String?): String = gone()
    override fun attach(): String = gone()
    override fun attachSet(params: Map<String, String>): String = gone()
    override fun rawRun(params: Map<String, String>): String = gone()
    override fun rawClose(): String = gone()
    override fun rawSample(): String = gone()
}
