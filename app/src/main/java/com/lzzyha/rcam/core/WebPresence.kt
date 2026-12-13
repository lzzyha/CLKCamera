package com.lzzyha.rcam.core

import android.os.SystemClock

/**
 * 网页控制台的“在场”判定：网页会周期性拉 /api/v1/status，这里记录最近一次访问时间。
 * 超过 [WINDOW_MS] 没有请求就认为网页已经关掉（或手机锁屏断网）。
 */
object WebPresence {
    private const val WINDOW_MS = 12_000L

    @Volatile
    private var lastHit = 0L

    fun mark() {
        lastHit = SystemClock.elapsedRealtime()
    }

    fun active(): Boolean {
        val at = lastHit
        return at > 0 && SystemClock.elapsedRealtime() - at < WINDOW_MS
    }
}
