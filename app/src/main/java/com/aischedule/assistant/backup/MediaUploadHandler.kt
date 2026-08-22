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
import com.aischedule.assistant.data.DriveConnectionChangedException
import com.aischedule.assistant.data.DriveConnectionSnapshot
import com.aischedule.assistant.data.LocalBackupPreferences
import com.aischedule.assistant.network.DriveBackupFolders
import com.aischedule.assistant.network.DriveUnauthorizedException
import com.aischedule.assistant.network.DriveUploadOutcome
import com.aischedule.assistant.network.DriveWifiRequiredException
import com.aischedule.assistant.network.GoogleDriveApiClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.security.MessageDigest

data class MediaBackupResult(
    val scanned: Int,
    val uploaded: Int,
    val skipped: Int,
    val failed: Int
)

class MediaPermissionRequiredException : SecurityException(
    "사진·동영상 권한이 필요합니다. 앱 설정에서 백업 기능을 다시 켜 주세요."
)

/** MediaStore 항목을 사용자가 연결한 Google Drive로 직접 전송합니다. */
class MediaUploadHandler(private val context: Context) {
    private val appContext = context.applicationContext
    private val state = LocalBackupPreferences(appContext)

    suspend fun uploadPendingMedia(
        accessToken: String,
        connection: DriveConnectionSnapshot,
        onProgress: suspend (completed: Int, total: Int) -> Unit = { _, _ -> }
    ): MediaBackupResult {
        if (!hasReadableMediaPermission()) throw MediaPermissionRequiredException()

        state.requireCurrent(connection)
        val drive = GoogleDriveApiClient(appContext) { state.requireCurrent(connection) }
        val folders = drive.ensureBackupFolders(accessToken, connection.rootFolderId)
        state.updateDriveRootFolder(connection, folders.rootId)
        val items = scanMedia()
        val pendingItems = items.filterNot { state.isUploaded(connection, it.mediaId) }
        state.pendingCount = pendingItems.size
        var uploaded = 0
        var driveDuplicates = 0
        var failed = 0

        pendingItems.forEachIndexed { index, item ->
            currentCoroutineContext().ensureActive()
            val outcome = try {
                uploadSingleItem(drive, accessToken, folders, item)
            } catch (e: DriveUnauthorizedException) {
                throw e
            } catch (e: DriveWifiRequiredException) {
                throw e
            } catch (e: DriveConnectionChangedException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Media upload failed: ${item.displayName}", e)
                null
            }

            when (outcome) {
                DriveUploadOutcome.UPLOADED -> {
                    state.markUploaded(connection, item.mediaId)
                    uploaded++
                }
                DriveUploadOutcome.ALREADY_EXISTS -> {
                    state.markUploaded(connection, item.mediaId)
                    driveDuplicates++
                }
                null -> failed++
            }
            state.pendingCount = pendingItems.size - (index + 1) + failed
            onProgress(index + 1, pendingItems.size)
        }

        return MediaBackupResult(
            scanned = items.size,
            uploaded = uploaded,
            skipped = items.size - pendingItems.size + driveDuplicates,
            failed = failed
        )
    }

    private fun uploadSingleItem(
        drive: GoogleDriveApiClient,
        accessToken: String,
        folders: DriveBackupFolders,
        item: MediaItem
    ): DriveUploadOutcome {
        val fileSize = resolveFileSize(item)
        val parentId = if (item.mimeType.startsWith("video/", ignoreCase = true)) {
            folders.videosId
        } else {
            folders.photosId
        }
        return drive.uploadMedia(
            accessToken = accessToken,
            uri = item.uri,
            displayName = item.displayName,
            mimeType = item.mimeType,
            size = fileSize,
            dateModified = item.dateModified,
            mediaId = item.mediaId,
            parentFolderId = parentId
        )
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

    private fun hasReadableMediaPermission(): Boolean = canQueryImages() || canQueryVideos()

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
            // Query concrete volumes only. VOLUME_EXTERNAL is a synthetic all-volume
            // view and combining it with concrete volumes would upload items twice.
            val volumes = linkedSetOf(MediaStore.VOLUME_EXTERNAL_PRIMARY)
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
            val volumes = linkedSetOf(MediaStore.VOLUME_EXTERNAL_PRIMARY)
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
