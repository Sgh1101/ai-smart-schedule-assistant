package com.aischedule.assistant.network

import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.TimeUnit

object LocalBackupClient {
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.MINUTES)
        .writeTimeout(5, TimeUnit.MINUTES)
        .build()

    @Volatile
    private var cachedUrl: String? = null

    @Volatile
    private var cachedService: LocalBackupApiService? = null

    fun service(rawUrl: String): LocalBackupApiService {
        val baseUrl = normalize(rawUrl)
        val current = cachedService
        if (current != null && cachedUrl == baseUrl) return current

        return synchronized(this) {
            val again = cachedService
            if (again != null && cachedUrl == baseUrl) {
                again
            } else {
                val created = Retrofit.Builder()
                    .baseUrl(baseUrl)
                    .client(client)
                    .addConverterFactory(GsonConverterFactory.create())
                    .build()
                    .create(LocalBackupApiService::class.java)
                cachedUrl = baseUrl
                cachedService = created
                created
            }
        }
    }

    fun normalize(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        require(trimmed.isNotEmpty()) { "PC 주소가 비어 있습니다." }
        val withScheme = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "http://$trimmed"
        }
        return if (withScheme.endsWith("/")) withScheme else "$withScheme/"
    }
}
