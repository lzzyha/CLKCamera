package com.lzzyha.rcam.node

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import com.lzzyha.rcam.core.MediaEntry
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * One item sitting in the in-app recycle bin.
 *
 * [id] doubles as the file name inside the trash folder (for videos it keeps a .mp4
 * suffix so players and MediaMetadataRetriever are happy). [privateName] is set when
 * the item was one of our own captures: restoring then writes the private copy back
 * and republishes it to the system gallery. When it is null the item came from another
 * app's MediaStore row and is re-inserted at [relativePath] with [name].
 */
data class TrashItem(
    val id: String,
    val name: String,
    val type: String,
    val mime: String,
    val size: Long,
    val createdAt: Long,
    val deletedAt: Long,
    val width: Int,
    val height: Int,
    val durationMs: Long,
    val relativePath: String,
    val privateName: String?,
)

/**
 * The gallery's recycle bin: deleted media is copied here before the original is
 * removed, so a mistaken delete can always be undone from the cover panel.
 *
 * Layout of [rootDir]:
 *   index.json      metadata of everything currently in the bin
 *   t<ms>_<n>.<ext> the media payloads
 *   .thumbs/        cached 400px JPEG thumbnails for the bin grid
 *
 * Deletion is two-phase: [prepare] copies the bytes to "<id>.part"; [commit] renames
 * the file to "<id>" and writes the index entry only after the original is really gone;
 * [abort] throws the pending copy away. Anything not referenced by the index (a .part
 * from an interrupted delete, or a payload whose index write failed) is swept on load.
 */
class TrashRepository(private val rootDir: File) {

    private val root: File = rootDir
    private val indexFile = File(root, "index.json")
    private val thumbs = File(root, ".thumbs")
    private val lock = Any()
    private val seq = AtomicInteger(0)

    @Volatile
    private var loaded: MutableList<TrashItem>? = null

    private fun items(): MutableList<TrashItem> = synchronized(lock) {
        loaded ?: loadLocked().also { loaded = it }
    }

    /** Copies [entry] into the bin from [source]; null when the bytes cannot be read. */
    fun prepare(
        entry: MediaEntry,
        source: InputStream?,
        relativePath: String,
        privateName: String?,
    ): TrashItem? {
        if (source == null) return null
        // Make sure the first-load sweep runs before we drop a new .part file in.
        items()
        if (!root.exists() && !root.mkdirs()) {
            runCatching { source.close() }
            return null
        }
        val ext = entry.name.substringAfterLast('.', "")
            .lowercase(Locale.US)
            .takeIf { it.matches(Regex("[a-z0-9]{1,5}")) }
            ?: if (entry.type == "video") "mp4" else "jpg"
        val now = System.currentTimeMillis()
        val id = "t${now}_${seq.incrementAndGet()}.$ext"
        val part = File(root, "$id.part")
        val copied = runCatching {
            source.use { input -> part.outputStream().use { out -> input.copyTo(out, 1 shl 16) } }
        }.isSuccess && part.length() > 0
        if (!copied) {
            part.delete()
            return null
        }
        return TrashItem(
            id = id,
            name = entry.name,
            type = entry.type,
            mime = entry.mime,
            size = part.length(),
            createdAt = entry.createdAt,
            deletedAt = now,
            width = entry.width,
            height = entry.height,
            durationMs = entry.durationMs,
            relativePath = relativePath,
            privateName = privateName,
        )
    }

    /** Promotes a [prepare]d copy into the bin (the original has been removed). */
    fun commit(item: TrashItem): Boolean {
        val part = File(root, item.id + ".part")
        val target = File(root, item.id)
        if (!part.exists()) return false
        if (!part.renameTo(target)) {
            val moved = runCatching {
                part.inputStream().use { i -> target.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
            }.isSuccess && target.length() > 0
            part.delete()
            if (!moved) {
                target.delete()
                return false
            }
        }
        synchronized(lock) {
            val list = items()
            list.removeAll { it.id == item.id }
            list.add(item)
            list.sortByDescending { it.deletedAt }
            saveLocked(list)
        }
        return true
    }

    /** Drops a pending copy (delete refused or cancelled). */
    fun abort(item: TrashItem) {
        File(root, item.id + ".part").delete()
        File(root, item.id).delete()
    }

    fun list(): List<TrashItem> = synchronized(lock) { items().toList() }

    fun fileOf(item: TrashItem): File? {
        if (!SAFE_ID.matches(item.id)) return null
        val file = File(root, item.id)
        return if (file.exists() && file.isFile) file else null
    }

    /** Forgets a bin item and deletes its payload (after a successful restore). */
    fun remove(item: TrashItem): Boolean {
        fileOf(item)?.delete()
        File(thumbs, item.id + ".jpg").delete()
        synchronized(lock) {
            val list = items()
            val had = list.removeAll { it.id == item.id }
            if (had) saveLocked(list)
            return had
        }
    }

    /** Empties the bin for good; returns how many items were discarded. */
    fun clear(): Int {
        val count = synchronized(lock) { items().size }
        synchronized(lock) {
            val list = items()
            list.clear()
            saveLocked(list)
        }
        runCatching {
            root.listFiles()?.forEach { f ->
                if (f.isDirectory) f.deleteRecursively() else if (f.name != "index.json") f.delete()
            }
        }
        return count
    }

    /** 400px JPEG preview of a bin item (photo decoded, video first frame). */
    fun thumb(item: TrashItem): File? {
        val source = fileOf(item) ?: return null
        thumbs.mkdirs()
        val target = File(thumbs, item.id + ".jpg")
        if (target.exists() && target.length() > 0) return target
        val bitmap = runCatching {
            if (item.type == "video") {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(source.absolutePath)
                    retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                } finally {
                    retriever.release()
                }
            } else {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(source.absolutePath, bounds)
                var sample = 1
                while (bounds.outWidth / sample > 420 || bounds.outHeight / sample > 420) sample *= 2
                BitmapFactory.decodeFile(
                    source.absolutePath,
                    BitmapFactory.Options().apply { inSampleSize = sample },
                )
            }
        }.getOrNull() ?: return null
        val scaled = if (maxOf(bitmap.width, bitmap.height) > THUMB_MAX) {
            val ratio = THUMB_MAX.toFloat() / maxOf(bitmap.width, bitmap.height)
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * ratio).toInt().coerceAtLeast(1),
                (bitmap.height * ratio).toInt().coerceAtLeast(1),
                true,
            )
        } else {
            bitmap
        }
        val saved = runCatching {
            target.outputStream().use { out -> scaled.compress(Bitmap.CompressFormat.JPEG, 82, out) }
        }.isSuccess
        if (scaled !== bitmap) bitmap.recycle()
        scaled.recycle()
        return if (saved && target.exists() && target.length() > 0) target else null
    }

    // ---------------------------------------------------------------- internals

    private fun loadLocked(): MutableList<TrashItem> {
        root.mkdirs()
        thumbs.mkdirs()
        val out = ArrayList<TrashItem>()
        val kept = HashSet<String>()
        runCatching {
            if (!indexFile.exists()) return@runCatching
            val arr = JSONArray(indexFile.readText())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (!SAFE_ID.matches(id)) continue
                val file = File(root, id)
                if (!file.exists() || file.length() <= 0) continue
                out.add(
                    TrashItem(
                        id = id,
                        name = o.optString("name", id),
                        type = o.optString("type", "photo"),
                        mime = o.optString("mime", "image/jpeg"),
                        size = o.optLong("size", file.length()),
                        createdAt = o.optLong("createdAt", file.lastModified()),
                        deletedAt = o.optLong("deletedAt", file.lastModified()),
                        width = o.optInt("width"),
                        height = o.optInt("height"),
                        durationMs = o.optLong("durationMs"),
                        relativePath = o.optString("relativePath", ""),
                        privateName = if (o.isNull("privateName")) {
                            null
                        } else {
                            o.optString("privateName", "").takeIf { it.isNotEmpty() }
                        },
                    ),
                )
                kept.add(id)
            }
        }
        // Sweep interrupted copies (*.part) and payloads orphaned by a crash.
        runCatching {
            root.listFiles()?.forEach { f ->
                if (f.isDirectory || f.name == "index.json") return@forEach
                if (f.name !in kept) f.delete()
            }
        }
        if (out.size > 1) out.sortByDescending { it.deletedAt }
        return out
    }

    private fun saveLocked(list: List<TrashItem>) {
        root.mkdirs()
        val arr = JSONArray()
        for (item in list) {
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("name", item.name)
                    put("type", item.type)
                    put("mime", item.mime)
                    put("size", item.size)
                    put("createdAt", item.createdAt)
                    put("deletedAt", item.deletedAt)
                    put("width", item.width)
                    put("height", item.height)
                    put("durationMs", item.durationMs)
                    put("relativePath", item.relativePath)
                    put("privateName", item.privateName ?: JSONObject.NULL)
                },
            )
        }
        val json = arr.toString()
        val tmp = File(root, "index.json.tmp")
        runCatching {
            tmp.writeText(json)
            if (!tmp.renameTo(indexFile)) {
                indexFile.writeText(json)
                tmp.delete()
            }
        }
    }

    companion object {
        private val SAFE_ID = Regex("[A-Za-z0-9._-]{1,80}")
        private const val THUMB_MAX = 400
    }
}
