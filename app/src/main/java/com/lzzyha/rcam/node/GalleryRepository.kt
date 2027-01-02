package com.lzzyha.rcam.node

import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Size
import com.lzzyha.rcam.core.MediaEntry
import java.io.File
import java.io.InputStream

/**
 * The phone's own gallery, read through MediaStore.
 *
 * The camera used to show only what it shot itself. That is not what people expect from an
 * album: they want every photo and video on the device, including screenshots and things
 * copied over from a computer. MediaStore gives us all of it without copying files around.
 *
 * Ids are prefixed with [PREFIX] so the rest of the app can tell a system item from one of
 * our private captures, whose ids are plain file names.
 */
class GalleryRepository(private val context: Context, private val thumbDir: File) {

    companion object {
        const val PREFIX = "ms_"
        private const val IMAGE = MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toLong()
        private const val VIDEO = MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.toLong()

        /** MediaStore uri for an id produced by this repository (null for anything else). */
        fun contentUri(id: String): Uri? {
            if (!id.startsWith(PREFIX)) return null
            val raw = id.removePrefix(PREFIX).toLongOrNull() ?: return null
            return ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), raw)
        }

        /**
         * Collection-scoped uri (images/ or video/) — MediaStore.createDeleteRequest
         * rejects the generic Files uri, so the delete-consent dialog needs this one.
         */
        fun deleteRequestUri(entry: MediaEntry): Uri? {
            if (!entry.id.startsWith(PREFIX)) return null
            val raw = entry.id.removePrefix(PREFIX).toLongOrNull() ?: return null
            val collection = if (entry.type == "video") {
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            } else {
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            }
            return ContentUris.withAppendedId(collection, raw)
        }
    }

    private val collection: Uri = MediaStore.Files.getContentUri("external")

    /** Both image and video read access, according to the running Android version. */
    fun available(): Boolean {
        val perms = requiredPermissions()
        return perms.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }

    fun requiredPermissions(): List<String> = if (Build.VERSION.SDK_INT >= 33) {
        listOf(
            android.Manifest.permission.READ_MEDIA_IMAGES,
            android.Manifest.permission.READ_MEDIA_VIDEO,
        )
    } else {
        listOf(android.Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    fun list(offset: Int, limit: Int): Pair<Int, List<MediaEntry>> {
        if (!available()) return 0 to emptyList()
        val items = ArrayList<MediaEntry>(limit)
        var total = 0
        runCatching {
            // Android 11+ rejects SQL LIMIT/OFFSET in the sort order, so page by skipping.
            context.contentResolver.query(
                collection,
                projection(),
                selection(),
                null,
                "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC",
            )?.use { c ->
                total = c.count
                var seen = 0
                while (c.moveToNext() && items.size < limit) {
                    if (seen++ < offset) continue
                    entryOf(c)?.let { items.add(it) }
                }
            }
        }.onFailure { android.util.Log.w("rcam-gallery", "list failed", it) }
        return total to items
    }

    fun entry(id: String): MediaEntry? {
        val raw = rawId(id) ?: return null
        if (!available()) return null
        return runCatching {
            context.contentResolver.query(
                ContentUris.withAppendedId(collection, raw),
                projection(),
                null,
                null,
                null,
            )?.use { c -> if (c.moveToFirst()) entryOf(c) else null }
        }.getOrNull()
    }

    fun length(id: String): Long? = entry(id)?.size?.takeIf { it > 0 }

    fun etag(id: String): String? = entry(id)?.let { "${it.size}-${it.createdAt}" }

    fun openStream(id: String): InputStream? {
        val raw = rawId(id) ?: return null
        return runCatching {
            context.contentResolver.openInputStream(ContentUris.withAppendedId(collection, raw))
        }.getOrNull()
    }

    /** True when this app created the MediaStore row, so it may delete it without a prompt. */
    fun ownedByUs(id: String): Boolean {
        if (Build.VERSION.SDK_INT < 29) return false
        val raw = rawId(id) ?: return false
        return runCatching {
            context.contentResolver.query(
                ContentUris.withAppendedId(collection, raw),
                arrayOf(MediaStore.Files.FileColumns.OWNER_PACKAGE_NAME),
                null, null, null,
            )?.use { c -> c.moveToFirst() && c.getString(0) == context.packageName } ?: false
        }.getOrDefault(false)
    }

    /** Original folder of the MediaStore row (e.g. "DCIM/Camera/"), needed to restore from trash. */
    fun relativePath(id: String): String? {
        if (Build.VERSION.SDK_INT < 29) return null
        val raw = rawId(id) ?: return null
        return runCatching {
            context.contentResolver.query(
                ContentUris.withAppendedId(collection, raw),
                arrayOf(MediaStore.MediaColumns.RELATIVE_PATH),
                null, null, null,
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
    }

    fun delete(id: String): Boolean {
        val raw = rawId(id) ?: return false
        return runCatching {
            context.contentResolver.delete(ContentUris.withAppendedId(collection, raw), null, null) > 0
        }.getOrDefault(false)
    }

    fun thumb(id: String): File? {
        val entry = entry(id) ?: return null
        val target = File(thumbDir, "g_${rawId(id)}_${entry.createdAt}.jpg")
        if (target.exists() && target.length() > 0) return target
        val bitmap = loadThumbBitmap(id) ?: return null
        return runCatching { saveThumb(bitmap, target) }.getOrNull()
    }

    // ---------------------------------------------------------------- internals

    private fun rawId(id: String): Long? =
        if (!id.startsWith(PREFIX)) null else id.removePrefix(PREFIX).toLongOrNull()

    private fun selection(): String =
        "${MediaStore.Files.FileColumns.MEDIA_TYPE} IN ($IMAGE,$VIDEO)"

    private fun projection(): Array<String> {
        val base = mutableListOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.MIME_TYPE,
            MediaStore.Files.FileColumns.SIZE,
            MediaStore.Files.FileColumns.DATE_MODIFIED,
            MediaStore.Files.FileColumns.MEDIA_TYPE,
            MediaStore.Files.FileColumns.WIDTH,
            MediaStore.Files.FileColumns.HEIGHT,
            MediaStore.Files.FileColumns.DURATION,
        )
        if (Build.VERSION.SDK_INT >= 29) base.add(MediaStore.Files.FileColumns.OWNER_PACKAGE_NAME)
        return base.toTypedArray()
    }

    private fun entryOf(c: android.database.Cursor): MediaEntry? {
        val raw = c.getLong(0)
        val name = c.getString(1) ?: return null
        val mime = c.getString(2) ?: ""
        val size = c.getLong(3)
        val modified = c.getLong(4) * 1000
        val mediaType = c.getInt(5)
        val isVideo = mediaType == VIDEO.toInt()
        return MediaEntry(
            id = PREFIX + raw,
            name = name,
            type = if (isVideo) "video" else "photo",
            mime = mime.ifBlank { if (isVideo) "video/mp4" else "image/jpeg" },
            size = size,
            createdAt = modified,
            width = c.getInt(6),
            height = c.getInt(7),
            durationMs = if (isVideo) c.getLong(8) else 0L,
        )
    }

    private fun loadThumbBitmap(id: String): Bitmap? {
        val raw = rawId(id) ?: return null
        val uri = ContentUris.withAppendedId(collection, raw)
        if (Build.VERSION.SDK_INT >= 29) {
            runCatching {
                return context.contentResolver.loadThumbnail(uri, Size(400, 400), null)
            }
        }
        // API 26–28: decode the original and scale it down.
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeStream(input, null, bounds)
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight)
                }
                context.contentResolver.openInputStream(uri)?.use { again ->
                    BitmapFactory.decodeStream(again, null, opts)
                }
            }
        }.getOrNull()
    }

    private fun sampleSize(width: Int, height: Int): Int {
        var sample = 1
        while (width / sample > 800 || height / sample > 800) sample *= 2
        return sample
    }

    private fun saveThumb(bitmap: Bitmap, target: File): File? {
        thumbDir.mkdirs()
        val scaled = if (bitmap.width > 400 || bitmap.height > 400) {
            val ratio = 400f / maxOf(bitmap.width, bitmap.height)
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * ratio).toInt().coerceAtLeast(1),
                (bitmap.height * ratio).toInt().coerceAtLeast(1),
                true,
            )
        } else {
            bitmap
        }
        return runCatching {
            java.io.FileOutputStream(target).use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 82, out)
            }
            target
        }.getOrNull()
    }
}
