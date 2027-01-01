package com.lzzyha.rcam.node

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import com.lzzyha.rcam.core.MediaEntry
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Photos and videos live in app-specific external storage, so the node needs no
 * media permissions at all and the gallery survives reboots.
 */
class MediaRepository(rootDir: File) {

    private val root: File = rootDir
    private val thumbDir = File(rootDir, ".thumbs")
    private val metaCache = LinkedHashMap<String, Meta>()

    private data class Meta(val width: Int, val height: Int, val durationMs: Long)

    init {
        root.mkdirs()
        thumbDir.mkdirs()
    }

    fun newPhotoFile(): File = File(root, "IMG_${stamp()}.jpg")

    fun thumbDir(): File = thumbDir

    fun newVideoFile(): File = File(root, "VID_${stamp()}.mp4")

    /** Loop (dashcam) segments get their own prefix so quota cleanup never touches normal clips. */
    fun newLoopFile(): File = File(root, "LOOP_${stamp()}.mp4")

    /** Loop segments, oldest first — the eviction order for the storage budget. */
    fun loopFilesOldestFirst(): List<File> =
        root.listFiles { f -> f.isFile && f.name.startsWith("LOOP_") && f.name.endsWith(".mp4") }
            ?.sortedBy { it.lastModified() }
            ?: emptyList()

    /** Pre-record buffer segments: tiny rolling clips, kept out of the user album. */
    fun newPrerecFile(): File = File(root, "PREC_${stamp()}.mp4")

    fun prerecFilesOldestFirst(): List<File> =
        root.listFiles { f -> f.isFile && f.name.startsWith("PREC_") && f.name.endsWith(".mp4") }
            ?.sortedBy { it.lastModified() }
            ?: emptyList()

    fun totalCount(): Int = listFiles().size

    fun list(offset: Int, limit: Int): Pair<Int, List<MediaEntry>> {
        val files = listFiles()
        val page = files.drop(offset).take(limit).mapNotNull { toEntry(it) }
        return files.size to page
    }

    fun entry(id: String): MediaEntry? {
        val file = resolve(id) ?: return null
        return toEntry(file)
    }

    fun file(id: String): File? = resolve(id)

    fun thumb(id: String): File? {
        val file = resolve(id) ?: return null
        val target = File(thumbDir, "${file.name}.jpg")
        if (target.exists() && target.lastModified() >= file.lastModified()) return target
        return runCatching { buildThumb(file, target) }.getOrNull()
    }

    fun delete(id: String): Boolean {
        val file = resolve(id) ?: return false
        val removed = file.delete()
        File(thumbDir, "${file.name}.jpg").delete()
        synchronized(metaCache) { metaCache.remove(file.name) }
        return removed
    }

    fun refresh(): Unit = synchronized(metaCache) { metaCache.clear() }

    private fun listFiles(): List<File> =
        root.listFiles { f ->
            f.isFile && f.name.substringAfterLast('.', "").lowercase(Locale.US) in EXTENSIONS &&
                // Pre-record buffer clips are scratch files, never album entries.
                !f.name.startsWith("PREC_")
        }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()

    private fun resolve(id: String): File? {
        if (!SAFE_ID.matches(id) || id.startsWith(".") || id.contains("..")) return null
        val file = File(root, id)
        if (!file.exists() || !file.isFile) return null
        return if (file.canonicalPath.startsWith(root.canonicalPath + File.separator)) file else null
    }

    private fun toEntry(file: File): MediaEntry? {
        val meta = metaOf(file)
        val isVideo = file.extension.equals("mp4", ignoreCase = true)
        return MediaEntry(
            id = file.name,
            name = file.name,
            type = if (isVideo) "video" else "photo",
            mime = if (isVideo) "video/mp4" else "image/jpeg",
            size = file.length(),
            createdAt = file.lastModified(),
            width = meta.width,
            height = meta.height,
            durationMs = meta.durationMs,
        )
    }

    private fun metaOf(file: File): Meta {
        val key = "${file.name}:${file.length()}:${file.lastModified()}"
        synchronized(metaCache) {
            metaCache[key]?.let { return it }
        }
        val meta = runCatching {
            if (file.extension.equals("mp4", ignoreCase = true)) {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(file.absolutePath)
                    Meta(
                        width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0,
                        height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0,
                        durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0,
                    )
                } finally {
                    retriever.release()
                }
            } else {
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, options)
                Meta(options.outWidth, options.outHeight, 0)
            }
        }.getOrDefault(Meta(0, 0, 0))
        synchronized(metaCache) {
            if (metaCache.size > 400) metaCache.clear()
            metaCache[key] = meta
        }
        return meta
    }

    private fun buildThumb(source: File, target: File): File? {
        val bitmap: Bitmap = if (source.extension.equals("mp4", ignoreCase = true)) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(source.absolutePath)
                retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } finally {
                retriever.release()
            } ?: return null
        } else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(source.absolutePath, bounds)
            val sample = sampleSize(bounds.outWidth, bounds.outHeight, THUMB_MAX)
            BitmapFactory.decodeFile(source.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: return null
        }
        val scaled = scaleDown(bitmap, THUMB_MAX)
        target.outputStream().use { out -> scaled.compress(Bitmap.CompressFormat.JPEG, 80, out) }
        if (scaled !== bitmap) bitmap.recycle()
        scaled.recycle()
        return if (target.exists() && target.length() > 0) target else null
    }

    private fun sampleSize(width: Int, height: Int, target: Int): Int {
        if (width <= 0 || height <= 0) return 1
        var sample = 1
        while (width / sample > target * 2 || height / sample > target * 2) sample *= 2
        return sample
    }

    private fun scaleDown(bitmap: Bitmap, maxSide: Int): Bitmap {
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest <= maxSide) return bitmap
        val ratio = maxSide.toFloat() / longest
        return Bitmap.createScaledBitmap(bitmap, (bitmap.width * ratio).toInt().coerceAtLeast(1), (bitmap.height * ratio).toInt().coerceAtLeast(1), true)
    }

    private fun stamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())

    companion object {
        private val EXTENSIONS = setOf("jpg", "jpeg", "mp4")
        private val SAFE_ID = Regex("[A-Za-z0-9._-]{1,120}")
        private const val THUMB_MAX = 420
    }
}