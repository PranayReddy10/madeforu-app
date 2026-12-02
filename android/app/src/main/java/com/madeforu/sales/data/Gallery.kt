package com.madeforu.sales.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import com.madeforu.sales.core.ApiResult
import com.madeforu.sales.core.map
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.io.ByteArrayOutputStream

/*
 * The team photo library (sale/api/gallery.php): photos and videos in the
 * team's DigitalOcean Space, shown like a phone gallery.
 *
 * Files are shown from links that expire, and uploaded from the phone
 * straight into the Space — never through our server — so a large video
 * is limited only by the connection.
 */

@Serializable
data class GalleryStatus(
    val ready: Boolean = false,
    @SerialName("synced_at") val syncedAt: String? = null,
    val photos: Int = 0,
    val videos: Int = 0,
)

@Serializable
data class GallerySync(val done: Boolean = true, val total: Int = 0)

@Serializable
data class GalleryItem(
    val id: Int = 0,
    val name: String = "",
    val folder: String = "",
    val kind: String = "image",
    val size: Long = 0,
    @SerialName("taken_at") val takenAt: String = "",
    val width: Int? = null,
    val height: Int? = null,
    val thumb: String? = null,
    val url: String = "",
    val by: String? = null,
) {
    val isVideo: Boolean get() = kind == "video"
    /** "2026-11-30" — what the grid groups by. */
    val day: String get() = takenAt.take(10)
}

@Serializable
data class GalleryFolder(
    val path: String = "",
    val name: String = "",
    /** Null while the folder is locked and not opened on this phone. */
    val photos: Int? = null,
    val videos: Int? = null,
    val locked: Boolean = false,
    val open: Boolean = false,
    val cover: String? = null,
    @SerialName("cover_kind") val coverKind: String? = null,
) {
    /** Locked, and this phone has not entered the password. */
    val shut: Boolean get() = locked && !open

    val countText: String
        get() {
            if (photos == null) return "Locked"
            val parts = listOfNotNull(
                photos.takeIf { it > 0 }?.let { "$it photo" + if (it == 1) "" else "s" },
                videos?.takeIf { it > 0 }?.let { "$it video" + if (it == 1) "" else "s" },
            )
            return if (parts.isEmpty()) "Empty" else parts.joinToString(" · ")
        }
}

@Serializable
data class GalleryCrumb(val name: String = "", val path: String = "")

@Serializable
data class GalleryFolderPage(
    val path: String = "",
    val name: String = "",
    val crumbs: List<GalleryCrumb> = emptyList(),
    val locked: Boolean = false,
    val folders: List<GalleryFolder> = emptyList(),
    val items: List<GalleryItem> = emptyList(),
    val next: String? = null,
)

@Serializable
data class GalleryPage(val items: List<GalleryItem> = emptyList(), val next: String? = null)

@Serializable
data class GalleryTicket(
    val key: String = "",
    val name: String = "",
    @SerialName("put_url") val putUrl: String = "",
    @SerialName("thumb_put_url") val thumbPutUrl: String = "",
)

@Serializable
data class GalleryShare(val url: String = "", val download: String = "", val message: String = "")

/** The gallery's calls. Reached through Repository.gallery. */
class GalleryApi(private val api: ApiClient) {

    private fun msg(o: kotlinx.serialization.json.JsonObject, fallback: String) =
        (o["message"] as? JsonPrimitive)?.content ?: fallback

    suspend fun status(): ApiResult<GalleryStatus> =
        api.get("gallery.php", "status").map { api.decode<GalleryStatus>(it) }

    suspend fun sync(): ApiResult<GallerySync> =
        api.post("gallery.php", "sync").map { api.decode<GallerySync>(it) }

    suspend fun folder(path: String): ApiResult<GalleryFolderPage> =
        api.get("gallery.php", "folder", mapOf("path" to path)).map { api.decode<GalleryFolderPage>(it) }

    /** A page of files, newest first; path null means the whole library. */
    suspend fun items(path: String?, kind: String, after: String): ApiResult<GalleryPage> {
        val params = buildMap {
            if (path != null) put("path", path)
            put("kind", kind)
            put("after", after)
        }
        return api.get("gallery.php", "items", params).map { api.decode<GalleryPage>(it) }
    }

    suspend fun createFolder(parent: String, name: String): ApiResult<String> =
        api.post("gallery.php", "create_folder", ApiClient.body {
            put("parent", JsonPrimitive(parent)); put("name", JsonPrimitive(name))
        }).map { (it["path"] as? JsonPrimitive)?.content ?: "$parent$name/" }

    suspend fun deleteFolder(path: String): ApiResult<String> =
        api.post("gallery.php", "delete_folder", ApiClient.body { put("path", JsonPrimitive(path)) })
            .map { msg(it, "Folder deleted.") }

    suspend fun delete(id: Int): ApiResult<String> =
        api.post("gallery.php", "delete", ApiClient.body { put("id", JsonPrimitive(id)) })
            .map { msg(it, "Deleted.") }

    suspend fun share(id: Int): ApiResult<GalleryShare> =
        api.post("gallery.php", "share", ApiClient.body { put("id", JsonPrimitive(id)) })
            .map { api.decode<GalleryShare>(it) }

    suspend fun unlock(path: String, password: String): ApiResult<String> =
        api.post("gallery.php", "unlock", ApiClient.body {
            put("path", JsonPrimitive(path)); put("password", JsonPrimitive(password))
        }).map { msg(it, "Unlocked.") }

    suspend fun relock(path: String): ApiResult<String> =
        api.post("gallery.php", "relock", ApiClient.body { put("path", JsonPrimitive(path)) })
            .map { msg(it, "Locked again on this phone.") }

    /** Lock, then make the folder's older files private, as many rounds as that takes. */
    suspend fun lock(path: String, password: String): ApiResult<String> {
        val r = api.post("gallery.php", "lock", ApiClient.body {
            put("path", JsonPrimitive(path)); put("password", JsonPrimitive(password))
        }).map { msg(it, "Folder locked.") }
        if (r is ApiResult.Success) {
            repeat(100) {
                val s = api.post("gallery.php", "secure", ApiClient.body { put("path", JsonPrimitive(path)) })
                val left = (s.successOrNull?.get("remaining") as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
                if (s is ApiResult.Failure || left == 0) return r
            }
        }
        return r
    }

    suspend fun changePassword(path: String, current: String, new: String): ApiResult<String> =
        api.post("gallery.php", "change_password", ApiClient.body {
            put("path", JsonPrimitive(path)); put("password", JsonPrimitive(current)); put("new_password", JsonPrimitive(new))
        }).map { msg(it, "Password changed.") }

    suspend fun removeLock(path: String, current: String): ApiResult<String> =
        api.post("gallery.php", "remove_lock", ApiClient.body {
            put("path", JsonPrimitive(path)); put("password", JsonPrimitive(current))
        }).map { msg(it, "Lock removed.") }

    /**
     * Save a preview the phone made of a file that had none (a video's
     * frame), so no other phone has to make it again. Returns its link.
     */
    suspend fun saveThumb(id: Int, jpeg: ByteArray): String? {
        val put = api.post("gallery.php", "thumb_url", ApiClient.body { put("id", JsonPrimitive(id)) })
            .successOrNull?.get("put_url") as? JsonPrimitive ?: return null
        if (!put.isString) return null
        if (api.putFile(put.content, jpeg.toRequestBody("image/jpeg".toMediaTypeOrNull())) !is ApiResult.Success) return null
        val done = api.post("gallery.php", "thumb_done", ApiClient.body { put("id", JsonPrimitive(id)) })
        return (done.successOrNull?.get("thumb") as? JsonPrimitive)?.content
    }

    /**
     * Upload one file from the phone into a folder: ask where, send it
     * straight to the Space with progress, send its preview, then tell
     * the library. Null when it was added, else the reason it was not.
     */
    suspend fun upload(context: Context, folder: String, uri: Uri, onProgress: (Float) -> Unit): String? {
        val resolver = context.contentResolver
        val type = resolver.getType(uri).orEmpty()
        val (name, size) = withContext(Dispatchers.IO) { GalleryFiles.nameAndSize(context, uri) }
        val ticket = when (val r = api.post("gallery.php", "upload_url", ApiClient.body {
            put("folder", JsonPrimitive(folder)); put("name", JsonPrimitive(name))
            put("type", JsonPrimitive(type)); put("size", JsonPrimitive(size))
        }).map { api.decode<GalleryTicket>(it) }) {
            is ApiResult.Success -> r.value
            is ApiResult.Failure -> return r.message
        }
        val body = GalleryFiles.streamBody(context, uri, type.ifBlank { "application/octet-stream" }, size, onProgress)
        when (val put = api.putFile(ticket.putUrl, body)) {
            is ApiResult.Failure -> return put.message
            is ApiResult.Success -> Unit
        }
        val preview = withContext(Dispatchers.IO) { GalleryFiles.preview(context, uri, type) }
        var hasThumb = false
        if (preview != null) {
            hasThumb = api.putFile(ticket.thumbPutUrl, preview.jpeg.toRequestBody("image/jpeg".toMediaTypeOrNull())) is ApiResult.Success
        }
        val taken = withContext(Dispatchers.IO) { GalleryFiles.takenAt(context, uri) }
        val added = api.post("gallery.php", "added", ApiClient.body {
            put("key", JsonPrimitive(ticket.key)); put("thumb", JsonPrimitive(hasThumb))
            put("taken_at", JsonPrimitive(taken))
            put("width", JsonPrimitive(preview?.width ?: 0)); put("height", JsonPrimitive(preview?.height ?: 0))
        })
        return (added as? ApiResult.Failure)?.message
    }
}

/** Reading a picked photo or video: name, size, date, a small preview, and the bytes as a stream. */
object GalleryFiles {

    class Preview(val jpeg: ByteArray, val width: Int, val height: Int)

    private const val THUMB_SIDE = 480

    fun nameAndSize(context: Context, uri: Uri): Pair<String, Long> {
        var name = "photo.jpg"
        var size = -1L
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { c ->
                if (c.moveToFirst()) {
                    c.getString(0)?.let { name = it }
                    if (!c.isNull(1)) size = c.getLong(1)
                }
            }
        // The storage needs the exact length up front; ask the file itself
        // when the picker did not say.
        if (size < 0) {
            size = try {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
            } catch (e: Exception) { -1L }
        }
        return name to size
    }

    /** When it was taken, in ms, as the phone's media store knows it; 0 if unknown. */
    fun takenAt(context: Context, uri: Uri): Long = try {
        context.contentResolver.query(uri, arrayOf("datetaken", "date_modified"), null, null, null)?.use { c ->
            if (!c.moveToFirst()) 0L
            else {
                val taken = if (!c.isNull(0)) c.getLong(0) else 0L
                val modified = if (!c.isNull(1)) c.getLong(1) * 1000 else 0L
                if (taken > 0) taken else modified
            }
        } ?: 0L
    } catch (e: Exception) {
        0L   // the picker's own provider does not have these columns on every phone
    }

    /**
     * The file as an upload body that is read from the phone as it is sent,
     * so a 500 MB video never has to fit in memory, reporting how far it is.
     */
    fun streamBody(context: Context, uri: Uri, type: String, size: Long, onProgress: (Float) -> Unit): RequestBody =
        object : RequestBody() {
            override fun contentType(): MediaType? = type.toMediaTypeOrNull()
            override fun contentLength(): Long = size
            override fun writeTo(sink: BufferedSink) {
                val input = context.contentResolver.openInputStream(uri)
                    ?: throw java.io.IOException("Could not read that file.")
                input.use { stream ->
                    val buffer = ByteArray(64 * 1024)
                    var sent = 0L
                    while (true) {
                        val n = stream.read(buffer)
                        if (n < 0) break
                        sink.write(buffer, 0, n)
                        sent += n
                        if (size > 0) onProgress((sent.toFloat() / size).coerceIn(0f, 1f))
                    }
                }
            }
        }

    /**
     * A frame from a video in the library, read over the network (only the
     * first second or so is fetched). Null if the phone cannot read it.
     */
    fun remoteVideoPreview(url: String): Preview? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(url, HashMap())
            val frame = r.getFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
            Preview(jpeg(scaled(frame)), frame.width, frame.height)
        } catch (e: Exception) {
            null
        } finally {
            try { r.release() } catch (e: Exception) { /* nothing to release */ }
        }
    }

    /** A 480 px JPEG of a photo, or of a video's first second, and the full size. Null if it cannot be read. */
    fun preview(context: Context, uri: Uri, type: String): Preview? = try {
        if (type.startsWith("video/")) videoPreview(context, uri) else photoPreview(context, uri)
    } catch (e: Exception) {
        null
    } catch (e: java.lang.OutOfMemoryError) {
        null
    }

    private fun photoPreview(context: Context, uri: Uri): Preview? {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= THUMB_SIDE) sample *= 2
        val decoded = resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return null
        return Preview(jpeg(scaled(decoded)), bounds.outWidth, bounds.outHeight)
    }

    private fun videoPreview(context: Context, uri: Uri): Preview? {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(context, uri)
            val frame = r.getFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
            val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: frame.width
            val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: frame.height
            return Preview(jpeg(scaled(frame)), w, h)
        } finally {
            try { r.release() } catch (e: Exception) { /* nothing to release */ }
        }
    }

    private fun scaled(b: Bitmap): Bitmap {
        val scale = THUMB_SIDE.toFloat() / maxOf(b.width, b.height)
        return if (scale < 1f) Bitmap.createScaledBitmap(b, (b.width * scale).toInt(), (b.height * scale).toInt(), true) else b
    }

    private fun jpeg(b: Bitmap): ByteArray {
        val out = ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.JPEG, 80, out)
        return out.toByteArray()
    }
}
