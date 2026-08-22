package com.aischedule.assistant.network

import android.content.ContentResolver
import android.content.Context
import android.net.Network
import android.net.Uri
import com.aischedule.assistant.Constants
import com.aischedule.assistant.util.NetworkUtils
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.min

data class DriveBackupFolders(
    val rootId: String,
    val photosId: String,
    val videosId: String
)

enum class DriveUploadOutcome {
    UPLOADED,
    ALREADY_EXISTS
}

open class DriveApiException(message: String) : IOException(message)
class DriveUnauthorizedException(message: String) : DriveApiException(message)
class DriveWifiRequiredException : DriveApiException("Wi-Fi 연결이 끊겨 백업을 중단했습니다.")

/** Google Drive v3 REST API를 이용해 앱 전용 폴더와 resumable upload를 관리합니다. */
class GoogleDriveApiClient(
    context: Context,
    private val requestGuard: () -> Unit = {}
) {
    private val appContext = context.applicationContext
    private val resolver: ContentResolver = appContext.contentResolver
    private val clientLock = Any()
    @Volatile private var boundNetwork: Network? = null
    @Volatile private var boundClient: OkHttpClient? = null

    fun ensureBackupFolders(
        accessToken: String,
        preferredRootId: String? = null
    ): DriveBackupFolders {
        val rootId = preferredRootId
            ?.takeIf { validateFolder(accessToken, it) }
            ?: findFolder(accessToken, ROLE_ROOT, null)
            ?: createFolder(accessToken, ROOT_FOLDER_NAME, ROLE_ROOT, null)
        val photosId = findFolder(accessToken, ROLE_PHOTOS, rootId)
            ?: createFolder(accessToken, PHOTOS_FOLDER_NAME, ROLE_PHOTOS, rootId)
        val videosId = findFolder(accessToken, ROLE_VIDEOS, rootId)
            ?: createFolder(accessToken, VIDEOS_FOLDER_NAME, ROLE_VIDEOS, rootId)
        return DriveBackupFolders(rootId, photosId, videosId)
    }

    fun uploadMedia(
        accessToken: String,
        uri: Uri,
        displayName: String,
        mimeType: String,
        size: Long,
        dateModified: Long,
        mediaId: String,
        parentFolderId: String
    ): DriveUploadOutcome {
        require(size > 0L) { "크기가 0인 미디어는 백업할 수 없습니다." }
        if (mediaExists(accessToken, mediaId)) return DriveUploadOutcome.ALREADY_EXISTS

        val sessionUrl = createResumableSession(
            accessToken = accessToken,
            displayName = safeDriveName(displayName),
            mimeType = mimeType,
            size = size,
            dateModified = dateModified,
            mediaId = mediaId,
            parentFolderId = parentFolderId
        )
        uploadToSession(accessToken, sessionUrl, uri, mimeType, size)
        return DriveUploadOutcome.UPLOADED
    }

    private fun validateFolder(accessToken: String, folderId: String): Boolean {
        val url = "$DRIVE_FILES_URL/$folderId".toHttpUrl().newBuilder()
            .addQueryParameter("fields", "id,mimeType,trashed")
            .build()
        val request = authorizedRequest(url.toString(), accessToken).get().build()
        execute(request).use { response ->
            if (response.code == 401) throw DriveUnauthorizedException("Google Drive 연결이 만료되었습니다.")
            if (response.code == 404) return false
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw apiFailure(response.code, body)
            val json = JSONObject(body)
            return json.optString("mimeType") == FOLDER_MIME && !json.optBoolean("trashed", false)
        }
    }

    private fun findFolder(accessToken: String, role: String, parentId: String?): String? {
        val clauses = mutableListOf(
            "mimeType='$FOLDER_MIME'",
            "trashed=false",
            "appProperties has { key='$ROLE_PROPERTY' and value='${escapeQuery(role)}' }"
        )
        parentId?.let { clauses += "'${escapeQuery(it)}' in parents" }
        return findSingleFileId(accessToken, clauses.joinToString(" and "))
    }

    private fun createFolder(
        accessToken: String,
        name: String,
        role: String,
        parentId: String?
    ): String {
        val metadata = JSONObject()
            .put("name", name)
            .put("mimeType", FOLDER_MIME)
            .put("appProperties", JSONObject().put(ROLE_PROPERTY, role))
        parentId?.let { metadata.put("parents", JSONArray().put(it)) }

        val url = DRIVE_FILES_URL.toHttpUrl().newBuilder()
            .addQueryParameter("fields", "id")
            .build()
        val request = authorizedRequest(url.toString(), accessToken)
            .post(metadata.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        execute(request).use { response ->
            val body = response.body?.string().orEmpty()
            if (response.code == 401) throw DriveUnauthorizedException("Google Drive 연결이 만료되었습니다.")
            if (!response.isSuccessful) throw apiFailure(response.code, body)
            return JSONObject(body).optString("id").takeIf { it.isNotBlank() }
                ?: throw DriveApiException("Google Drive 폴더 ID를 받지 못했습니다.")
        }
    }

    private fun mediaExists(accessToken: String, mediaId: String): Boolean {
        val query = "trashed=false and appProperties has { key='$MEDIA_ID_PROPERTY' and value='${escapeQuery(mediaId)}' }"
        return findSingleFileId(accessToken, query) != null
    }

    private fun findSingleFileId(accessToken: String, query: String): String? {
        val url = DRIVE_FILES_URL.toHttpUrl().newBuilder()
            .addQueryParameter("q", query)
            .addQueryParameter("spaces", "drive")
            .addQueryParameter("pageSize", "1")
            .addQueryParameter("fields", "files(id)")
            .build()
        val request = authorizedRequest(url.toString(), accessToken).get().build()
        execute(request).use { response ->
            val body = response.body?.string().orEmpty()
            if (response.code == 401) throw DriveUnauthorizedException("Google Drive 연결이 만료되었습니다.")
            if (!response.isSuccessful) throw apiFailure(response.code, body)
            val files = JSONObject(body).optJSONArray("files") ?: return null
            if (files.length() == 0) return null
            return files.optJSONObject(0)?.optString("id")?.takeIf { it.isNotBlank() }
        }
    }

    private fun createResumableSession(
        accessToken: String,
        displayName: String,
        mimeType: String,
        size: Long,
        dateModified: Long,
        mediaId: String,
        parentFolderId: String
    ): String {
        val metadata = JSONObject()
            .put("name", displayName)
            .put("parents", JSONArray().put(parentFolderId))
            .put(
                "appProperties",
                JSONObject()
                    .put(MEDIA_ID_PROPERTY, mediaId)
                    .put("source", "android-mediastore")
                    .put("dateModified", dateModified.toString())
                    .put("sourceSize", size.toString())
            )
        val url = DRIVE_UPLOAD_URL.toHttpUrl().newBuilder()
            .addQueryParameter("uploadType", "resumable")
            .addQueryParameter("fields", "id,name")
            .build()
        val request = authorizedRequest(url.toString(), accessToken)
            .header("X-Upload-Content-Type", mimeType)
            .header("X-Upload-Content-Length", size.toString())
            .post(metadata.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        execute(request).use { response ->
            val body = response.body?.string().orEmpty()
            if (response.code == 401) throw DriveUnauthorizedException("Google Drive 연결이 만료되었습니다.")
            if (!response.isSuccessful) throw apiFailure(response.code, body)
            return response.header("Location")?.takeIf { it.isNotBlank() }
                ?: throw DriveApiException("Google Drive resumable upload 주소를 받지 못했습니다.")
        }
    }

    private fun uploadToSession(
        accessToken: String,
        sessionUrl: String,
        uri: Uri,
        mimeType: String,
        totalSize: Long
    ) {
        resolver.openInputStream(uri)?.use { input ->
            val buffer = ByteArray(Constants.CHUNK_SIZE_BYTES)
            var offset = 0L
            while (offset < totalSize) {
                val requested = min(buffer.size.toLong(), totalSize - offset).toInt()
                var read = 0
                while (read < requested) {
                    val count = input.read(buffer, read, requested - read)
                    if (count <= 0) break
                    read += count
                }
                if (read <= 0) throw DriveApiException("미디어 파일을 끝까지 읽지 못했습니다.")

                val bytes = if (read == buffer.size) buffer else buffer.copyOf(read)
                val end = offset + read - 1
                val request = authorizedRequest(sessionUrl, accessToken)
                    .header("Content-Range", "bytes $offset-$end/$totalSize")
                    .put(bytes.toRequestBody(mimeType.toMediaType()))
                    .build()
                execute(request).use { response ->
                    val body = response.body?.string().orEmpty()
                    when {
                        response.code == 401 -> throw DriveUnauthorizedException("Google Drive 연결이 만료되었습니다.")
                        response.code == 308 -> {
                            val accepted = parseAcceptedOffset(response.header("Range")) ?: (end + 1)
                            if (accepted != end + 1) {
                                throw DriveApiException("Google Drive 업로드 재개 위치가 일치하지 않습니다.")
                            }
                            offset = accepted
                        }
                        response.isSuccessful -> {
                            if (end + 1 != totalSize) {
                                throw DriveApiException("Google Drive가 파일 일부만 완료 처리했습니다.")
                            }
                            return
                        }
                        else -> throw apiFailure(response.code, body)
                    }
                }
            }
        } ?: throw DriveApiException("미디어 파일을 열 수 없습니다.")
        throw DriveApiException("Google Drive 업로드 완료 응답을 받지 못했습니다.")
    }

    private fun authorizedRequest(url: String, accessToken: String): Request.Builder =
        Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .header("Accept", "application/json")

    private fun execute(request: Request): okhttp3.Response {
        requestGuard()
        val wifiNetwork = NetworkUtils.activeWifiNetwork(appContext)
            ?: throw DriveWifiRequiredException()
        requestGuard()
        return clientFor(wifiNetwork).newCall(request).execute()
    }

    private fun clientFor(network: Network): OkHttpClient = synchronized(clientLock) {
        if (boundNetwork == network) {
            boundClient?.let { return@synchronized it }
        }

        OkHttpClient.Builder()
            // Binding both DNS and sockets to the verified Network makes a Wi-Fi
            // disconnect fail the call instead of opening a new cellular socket.
            .socketFactory(network.socketFactory)
            .dns(object : Dns {
                override fun lookup(hostname: String) = network.getAllByName(hostname).toList()
            })
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.MINUTES)
            .writeTimeout(5, TimeUnit.MINUTES)
            .retryOnConnectionFailure(false)
            .build()
            .also {
                boundNetwork = network
                boundClient = it
            }
    }

    private fun apiFailure(code: Int, body: String): DriveApiException {
        val message = try {
            JSONObject(body).optJSONObject("error")?.optString("message")
        } catch (_: Exception) {
            null
        }
        return DriveApiException(message?.takeIf { it.isNotBlank() } ?: "Google Drive API 오류(HTTP $code)")
    }

    private fun parseAcceptedOffset(range: String?): Long? {
        val end = range?.substringAfterLast('-')?.toLongOrNull() ?: return null
        return end + 1
    }

    private fun safeDriveName(name: String): String = name
        .replace(Regex("[\\\\/\\u0000-\\u001f]"), "_")
        .trim()
        .take(180)
        .ifBlank { "media" }

    private fun escapeQuery(value: String): String = value
        .replace("\\", "\\\\")
        .replace("'", "\\'")

    companion object {
        private const val DRIVE_FILES_URL = "https://www.googleapis.com/drive/v3/files"
        private const val DRIVE_UPLOAD_URL = "https://www.googleapis.com/upload/drive/v3/files"
        private const val FOLDER_MIME = "application/vnd.google-apps.folder"
        private const val ROOT_FOLDER_NAME = "AI Smart Schedule Backups"
        private const val PHOTOS_FOLDER_NAME = "Photos"
        private const val VIDEOS_FOLDER_NAME = "Videos"
        private const val ROLE_PROPERTY = "aiScheduleBackupRole"
        private const val MEDIA_ID_PROPERTY = "aiScheduleMediaId"
        private const val ROLE_ROOT = "root"
        private const val ROLE_PHOTOS = "photos"
        private const val ROLE_VIDEOS = "videos"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
