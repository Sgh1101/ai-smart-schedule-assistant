package com.aischedule.assistant.backup

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.ContextCompat
import com.aischedule.assistant.Constants
import com.aischedule.assistant.data.LocalBackupPreferences
import com.aischedule.assistant.network.LocalBackupClient
import com.aischedule.assistant.network.LocalBackupUploadResponse
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.MessageDigest
import java.util.UUID

data class MediaBackupResult(
    val scanned: Int,
    val uploaded: Int,
    val skipped: Int,
    val failed: Int
)

/** MediaStore 항목을 LAN의 PC 백업 서버로 전송합니다. */
class MediaUploadHandler(private val context: Context) {
    private val appContext = context.applicationContext
    private val state = LocalBackupPreferences(appContext)

    suspend fun uploadPendingMedia(
        baseUrl: String,
        token: String,
        onProgress: suspend (completed: Int, total: Int) -> Unit = { _, _ -> }
    ): MediaBackupResult {
        val items = scanMedia()
        val pendingItems = items.filterNot { state.isUploaded(it.mediaId) }
        var uploaded = 0
        var failed = 0

        pendingItems.forEachIndexed { index, item ->
            currentCoroutineContext().ensureActive()
            val ok = try {
                uploadSingleItem(baseUrl, token, item)
            } catch (e: Exception) {
                Log.w(TAG, "Media upload failed: ${item.displayName}", e)
                false
            }

            if (ok) {
                state.markUploaded(item.mediaId)
                uploaded++
            } else {
                failed++
            }
            onProgress(index + 1, pendingItems.size)
        }

        return MediaBackupResult(
            scanned = items.size,
            uploaded = uploaded,
            skipped = items.size - pendingItems.size,
            failed = failed
        )
    }

    private suspend fun uploadSingleItem(
        baseUrl: String,
        token: String,
        item: MediaItem
    ): Boolean {
        val fileSize = resolveFileSize(item)
        val chunkSize = Constants.CHUNK_SIZE_BYTES
        val totalChunks = ((fileSize + chunkSize - 1) / chunkSize).toInt().coerceAtLeast(1)
        val uploadId = UUID.randomUUID().toString()
        val service = LocalBackupClient.service(baseUrl)
        val buffer = ByteArray(chunkSize)

        appContext.contentResolver.openInputStream(item.uri)?.use { input ->
            for (chunkIndex in 0 until totalChunks) {
                currentCoroutineContext().ensureActive()
                var read = 0
                while (read < chunkSize) {
                    val count = input.read(buffer, read, chunkSize - read)
                    if (count <= 0) break
                    read += count
                }
                if (read == 0 && chunkIndex > 0) return false

                val chunkBytes = if (read == buffer.size) buffer else buffer.copyOf(read)
                val part = MultipartBody.Part.createFormData(
                    "file",
                    item.displayName,
                    chunkBytes.toRequestBody(item.mimeType.toMediaTypeOrNull())
                )
                val response = service.uploadChunk(
                    token = token,
                    file = part,
                    uploadId = uploadId.asRequestBody(),
                    chunkIndex = chunkIndex.toString().asRequestBody(),
                    totalChunks = totalChunks.toString().asRequestBody(),
                    filename = item.displayName.asRequestBody(),
                    mediaId = item.mediaId.asRequestBody(),
                    mimeType = item.mimeType.asRequestBody(),
                    size = fileSize.toString().asRequestBody(),
                    dateModified = item.dateModified.toString().asRequestBody()
                )
                val body: LocalBackupUploadResponse? = response.body()
                if (!response.isSuccessful || body?.success != true) {
                    Log.w(TAG, "Chunk $chunkIndex failed for ${item.displayName}: HTTP ${response.code()}")
                    return false
                }
            }
            return true
        } ?: run {
            Log.w(TAG, "Cannot open media stream: ${item.uri}")
            return false
        }
    }

    private fun scanMedia(): List<MediaItem> {
        val result = linkedMapOf<String, MediaItem>()
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.SIZE
        )

        if (canQueryImages()) {
            imageCollections().forEach { collection ->
                queryCollection(collection, projection, "image/jpeg", result)
            }
        }
        if (canQueryVideos()) {
            videoCollections().forEach { collection ->
                queryCollection(collection, projection, "video/mp4", result)
            }
        }
        return result.values.toList()
    }

    private fun queryCollection(
        collection: Uri,
        projection: Array<String>,
        defaultMime: String,
        result: MutableMap<String, MediaItem>
    ) {
        try {
            appContext.contentResolver.query(
                collection,
                projection,
                null,
                null,
                "${MediaStore.MediaColumns.DATE_ADDED} DESC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                val addedCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
                val modifiedCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val uri = ContentUris.withAppendedId(collection, id)
                    val name = cursor.getString(nameCol)?.takeIf { it.isNotBlank() } ?: "media_$id"
                    val mime = cursor.getString(mimeCol)?.takeIf { it.isNotBlank() } ?: defaultMime
                    val addedAt = cursor.getLong(addedCol)
                    val modifiedAt = if (modifiedCol >= 0) cursor.getLong(modifiedCol) else addedAt
                    val size = cursor.getLong(sizeCol).coerceAtLeast(0L)
                    val mediaId = stableMediaId(uri, name, mime, modifiedAt, size)
                    result.putIfAbsent(
                        mediaId,
                        MediaItem(uri, name, mime, modifiedAt, size, mediaId)
                    )
                }
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "Media permission does not include $collection")
        } catch (e: Exception) {
            Log.w(TAG, "Media scan failed for $collection", e)
        }
    }

    private fun canQueryImages(): Boolean = hasImagePermission() || hasSelectedMediaPermission()

    private fun canQueryVideos(): Boolean = hasVideoPermission() || hasSelectedMediaPermission()

    private fun hasSelectedMediaPermission(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            ) == PackageManager.PERMISSION_GRANTED

    private fun hasImagePermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.READ_MEDIA_IMAGES
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            @Suppress("DEPRECATION")
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }

    private fun hasVideoPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.READ_MEDIA_VIDEO
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            @Suppress("DEPRECATION")
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }

    private fun imageCollections(): List<Uri> {
        val collections = mutableListOf(MediaStore.Images.Media.INTERNAL_CONTENT_URI)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val volumes = linkedSetOf(MediaStore.VOLUME_EXTERNAL, MediaStore.VOLUME_EXTERNAL_PRIMARY)
            volumes.addAll(MediaStore.getExternalVolumeNames(appContext))
            volumes.forEach { collections += MediaStore.Images.Media.getContentUri(it) }
        } else {
            @Suppress("DEPRECATION")
            collections += MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        return collections.distinct()
    }

    private fun videoCollections(): List<Uri> {
        val collections = mutableListOf(MediaStore.Video.Media.INTERNAL_CONTENT_URI)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val volumes = linkedSetOf(MediaStore.VOLUME_EXTERNAL, MediaStore.VOLUME_EXTERNAL_PRIMARY)
            volumes.addAll(MediaStore.getExternalVolumeNames(appContext))
            volumes.forEach { collections += MediaStore.Video.Media.getContentUri(it) }
        } else {
            @Suppress("DEPRECATION")
            collections += MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        return collections.distinct()
    }

    private fun resolveFileSize(item: MediaItem): Long {
        if (item.size > 0) return item.size
        try {
            appContext.contentResolver.openFileDescriptor(item.uri, "r")?.use { descriptor ->
                if (descriptor.statSize > 0) return descriptor.statSize
            }
        } catch (_: Exception) {
        }

        var count = 0L
        try {
            appContext.contentResolver.openInputStream(item.uri)?.use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    count += read
                }
            }
        } catch (_: Exception) {
        }
        return count
    }

    private fun stableMediaId(
        uri: Uri,
        name: String,
        mime: String,
        dateModified: Long,
        size: Long
    ): String {
        val source = "$uri|$name|$mime|$dateModified|$size"
        return MessageDigest.getInstance("SHA-256")
            .digest(source.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte) }
    }

    private fun String.asRequestBody() = toRequestBody("text/plain".toMediaTypeOrNull())

    private data class MediaItem(
        val uri: Uri,
        val displayName: String,
        val mimeType: String,
        val dateModified: Long,
        val size: Long,
        val mediaId: String
    )

    companion object {
        private const val TAG = "MediaUploadHandler"
    }
}
