package com.aischedule.assistant.backup

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.aischedule.assistant.R
import com.aischedule.assistant.data.LocalBackupPreferences
import com.aischedule.assistant.data.SessionManager
import com.aischedule.assistant.ui.MainActivity
import com.aischedule.assistant.util.NetworkUtils

class MediaBackupWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {
    private val preferences = LocalBackupPreferences(applicationContext)
    private val notificationManager =
        applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    override suspend fun doWork(): Result {
        val force = inputData.getBoolean(KEY_FORCE, false)
        if (!force && !preferences.autoBackupEnabled) return Result.success()
        if (!SessionManager(applicationContext).isLoggedIn) return Result.success()

        // WorkManager's UNMETERED constraint blocks cellular in normal cases. Keep the
        // transport check here as the final guard because an unmetered VPN/Ethernet
        // network is not a valid phone-to-PC Wi-Fi path for this feature.
        if (!NetworkUtils.isWifiConnected(applicationContext)) return Result.retry()

        val baseUrl = preferences.pcBaseUrl?.trim().orEmpty()
        val token = preferences.pairingToken?.trim().orEmpty()
        if (baseUrl.isBlank() || token.isBlank()) {
            preferences.pendingCount = -1
            preferences.lastError = "백업 PC를 연결하고 인증 키를 입력해 주세요."
            return Result.failure()
        }

        setForeground(getForegroundInfo())

        return try {
            val result = MediaUploadHandler(applicationContext).uploadPendingMedia(
                baseUrl = baseUrl,
                token = token
            ) { completed, total ->
                updateNotification(completed, total)
            }

            preferences.pendingCount = result.failed
            preferences.lastBackupAt = System.currentTimeMillis()
            if (result.failed == 0) {
                preferences.lastError = null
                Result.success()
            } else {
                preferences.lastError = "${result.failed}개 파일을 전송하지 못해 다음 Wi-Fi 연결에서 다시 시도합니다."
                Result.retry()
            }
        } catch (e: Exception) {
            preferences.lastError = e.message ?: "백업 중 알 수 없는 오류가 발생했습니다."
            Result.retry()
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        createNotificationChannel()
        val notification = buildNotification("사진·동영상 백업을 준비하는 중…")
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(completed: Int, total: Int) {
        notificationManager.notify(
            NOTIFICATION_ID,
            buildNotification("사진·동영상 백업 중… $completed/$total")
        )
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        notificationManager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "사진·동영상 백업",
                NotificationManager.IMPORTANCE_LOW
            )
        )
    }

    private fun buildNotification(message: String): Notification {
        val intent = Intent(applicationContext, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            applicationContext,
            1002,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_upload)
            .setContentTitle("AI 스마트 시간표")
            .setContentText(message)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object {
        private const val KEY_FORCE = "force_backup"
        private const val CHANNEL_ID = "local_media_backup"
        private const val NOTIFICATION_ID = 1002

        fun inputData(force: Boolean): Data =
            Data.Builder().putBoolean(KEY_FORCE, force).build()
    }
}
