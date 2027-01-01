package com.lzzyha.rcam.node

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/**
 * Lossless concatenation of same-encoder MP4 clips (pre-record buffer + main clip).
 * All inputs come from the same CameraX Recorder settings, so track formats match
 * and samples can be copied verbatim — no re-encode, no ffmpeg dependency.
 *
 * Timestamps are rebased per input: each clip's samples start at the running offset,
 * which is advanced by that clip's max sample time. A/V sync inside each clip is
 * preserved because both tracks share the clip's zero point.
 */
object Mp4Concat {

    /** Concatenates [inputs] into [output]; returns false (and cleans up) on any failure. */
    fun concat(inputs: List<File>, output: File): Boolean {
        if (inputs.isEmpty()) return false
        if (inputs.size == 1) return inputs[0].renameTo(output)
        val extractors = ArrayList<MediaExtractor>()
        var muxer: MediaMuxer? = null
        var stage = "init"
        try {
            // Track layout is taken from the first clip; later clips must match.
            val first = MediaExtractor().apply { setDataSource(inputs[0].path) }
            extractors.add(first)
            val trackCount = first.trackCount
            muxer = MediaMuxer(output.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outTracks = IntArray(trackCount)
            var rotation = 0
            for (t in 0 until trackCount) {
                val fmt = first.getTrackFormat(t)
                outTracks[t] = muxer.addTrack(fmt)
                if (fmt.containsKey(MediaFormat.KEY_ROTATION)) {
                    rotation = fmt.getInteger(MediaFormat.KEY_ROTATION)
                }
            }
            if (rotation != 0) muxer.setOrientationHint(rotation)
            muxer.start()

            var offsetUs = 0L
            // 4K keyframes can exceed 1MB; grow the buffer to the largest sample seen.
            var buffer = ByteBuffer.allocate(4 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            for ((index, file) in inputs.withIndex()) {
                stage = "open#$index:${file.name}"
                val ex = if (index == 0) first else MediaExtractor().apply { setDataSource(file.path) }
                if (index > 0) extractors.add(ex)
                if (ex.trackCount != trackCount) return false
                var clipMaxUs = 0L
                for (t in 0 until trackCount) {
                    ex.selectTrack(t)
                    var maxUs = 0L
                    var lastUs = -1L
                    while (true) {
                        stage = "read#$index/t$t"
                        val need = ex.sampleSize.toInt()
                        if (need > buffer.capacity()) buffer = ByteBuffer.allocate(need)
                        val size = ex.readSampleData(buffer, 0)
                        if (size < 0) break
                        info.offset = 0
                        info.size = size
                        // Muxer demands strictly increasing timestamps per track; clamp
                        // any reordered (B-frame) sample onto the monotonic timeline.
                        val pts = maxOf(ex.sampleTime, lastUs + 1)
                        lastUs = pts
                        info.presentationTimeUs = offsetUs + pts
                        info.flags = ex.sampleFlags
                        stage = "write#$index/t$t@${info.presentationTimeUs}"
                        muxer.writeSampleData(outTracks[t], buffer, info)
                        if (pts > maxUs) maxUs = pts
                        ex.advance()
                    }
                    ex.unselectTrack(t)
                    if (maxUs > clipMaxUs) clipMaxUs = maxUs
                }
                // Next clip starts right after this one's last sample (~one frame later).
                offsetUs += clipMaxUs + 33_000L
            }
            stage = "stop"
            muxer.stop()
            return output.exists() && output.length() > 0
        } catch (t: Throwable) {
            android.util.Log.w("RCam-Concat", "concat failed at $stage: ${t.javaClass.simpleName}: ${t.message}")
            runCatching { output.delete() }
            return false
        } finally {
            extractors.forEach { runCatching { it.release() } }
            runCatching { muxer?.release() }
        }
    }
}