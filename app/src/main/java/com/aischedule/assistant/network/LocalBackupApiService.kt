package com.aischedule.assistant.network

import okhttp3.MultipartBody
import okhttp3.RequestBody
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.Multipart
import retrofit2.http.POST
import retrofit2.http.Part

data class LocalBackupPairRequest(val token: String)

data class LocalBackupResponse(
    val success: Boolean,
    val pcName: String? = null,
    val deviceName: String? = null,
    val message: String? = null
)

data class LocalBackupUploadResponse(
    val success: Boolean,
    val complete: Boolean = false,
    val duplicate: Boolean = false,
    val message: String? = null
)

interface LocalBackupApiService {
    @POST("api/local-backup/pair")
    suspend fun pair(@Body request: LocalBackupPairRequest): Response<LocalBackupResponse>

    @GET("api/local-backup/health")
    suspend fun health(@Header("X-Backup-Token") token: String): Response<LocalBackupResponse>

    @Multipart
    @POST("api/local-backup/upload")
    suspend fun uploadChunk(
        @Header("X-Backup-Token") token: String,
        @Part file: MultipartBody.Part,
        @Part("uploadId") uploadId: RequestBody,
        @Part("chunkIndex") chunkIndex: RequestBody,
        @Part("totalChunks") totalChunks: RequestBody,
        @Part("filename") filename: RequestBody,
        @Part("mediaId") mediaId: RequestBody,
        @Part("mimeType") mimeType: RequestBody,
        @Part("size") size: RequestBody,
        @Part("dateModified") dateModified: RequestBody
    ): Response<LocalBackupUploadResponse>
}
