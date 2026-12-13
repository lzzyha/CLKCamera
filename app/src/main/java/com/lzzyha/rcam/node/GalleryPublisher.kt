package com.lzzyha.rcam.node

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File

/**
 * Captures live in app-specific storage (no permissions needed), which the system
 * gallery cannot see. Publishing a copy into MediaStore makes the shots show up in
 * the phone's 相册/图库, and gives us a content:// uri we can hand to a viewer app.
 */
object GalleryPublisher {

    private const val ALBUM = "CLK相机"

    /** Copies [file] into MediaStore and returns its content uri (null on failure). */
    fun publish(context: Context, file: File): Uri? {
        if (!file.exists() || file.length() == 0L) return null
        val isVideo = file.extension.equals("mp4", ignoreCase = true)
        val collection = if (isVideo) {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val relativePath = (if (isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES) + "/" + ALBUM
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, if (isVideo) "video/mp4" else "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = runCatching { resolver.insert(collection, values) }.getOrNull() ?: return null
        try {
            val out = resolver.openOutputStream(uri) ?: throw IllegalStateException("no output stream")
            out.use { sink -> file.inputStream().use { it.copyTo(sink, 1 shl 16) } }
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            return null
        }
        runCatching {
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        }
        return uri
    }

    /**
     * Deletes the copy we published for [name] from MediaStore, so removing a capture in
     * the app does not leave an orphan behind in the system gallery. Returns true when an
     * item belonging to our album was actually removed.
     */
    fun remove(context: Context, name: String): Boolean {
        val uri = find(context, name) ?: return false
        return runCatching { context.contentResolver.delete(uri, null, null) > 0 }.getOrDefault(false)
    }

    /** Finds the MediaStore item we published for a capture name (only inside our album). */
    fun find(context: Context, name: String): Uri? {
        val resolver = context.contentResolver
        val album = "%/" + ALBUM + "%"
        for (collection in listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)) {
            runCatching {
                resolver.query(
                    collection,
                    arrayOf(MediaStore.MediaColumns._ID),
                    "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                    arrayOf(name, album),
                    "${MediaStore.MediaColumns.DATE_ADDED} DESC",
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val id = cursor.getLong(0)
                        return Uri.withAppendedPath(collection, id.toString())
                    }
                }
            }
        }
        return null
    }
}
