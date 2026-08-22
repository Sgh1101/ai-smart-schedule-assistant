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
import com.aischedule.assistant.data.DriveConnectionChangedException
import com.aischedule.assistant.data.DriveConnectionSnapshot
import com.aischedule.assistant.data.LocalBackupPreferences
import com.aischedule.assistant.network.DriveAuthorizationState
import com.aischedule.assistant.network.DriveUnauthorizedException
import com.aischedule.assistant.network.DriveWifiRequiredException
import com.aischedule.assistant.network.GoogleDriveAuthorization
import com.aischedule.assistant.ui.MainActivity
import com.aischedule.assistant.util.NetworkUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MediaBackupWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {
    private val preferences = LocalBackupPreferences(applicationContext)
    private val notificationManager =
        applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    override suspend fun doWork(): Result = MediaBackupScheduler.runExclusive {
        doWorkExclusive()
    }

    private suspend fun doWorkExclusive(): Result {
        val force = inputData.getBoolean(KEY_FORCE, false)
        if (!force && !preferences.autoBackupEnabled) return Result.success()

        // UNMETERED alone can also match Ethernet or some VPNs. This final transport
        // check guarantees that automatic Drive uploads never start on mobile data.
        if (!NetworkUtils.isWifiConnected(applicationContext)) return Result.retry()

        val connection = preferences.driveConnectionSnapshot()
        if (connection == null) {
            preferences.pendingCount = -1
            preferences.lastError = "Google Drive 계정을 연결해 주세요."
            return Result.failure()
        }

        setForeground(getForegroundInfo())

        return try {
            val authorization = GoogleDriveAuthorization.authorizeSilently(
                applicationContext,
                connection.email
            )
            val result = when (authorization) {
                is DriveAuthorizationState.Authorized ->
                    uploadWithAuthorization(authorization, connection)
                DriveAuthorizationState.RequiresUserAction -> {
                    preferences.lastError = "Google Drive 재연결이 필요합니다. 앱 설정에서 Drive 연결을 눌러 주세요."
                    return Result.failure()
                }
                is DriveAuthorizationState.Failed -> {
                    preferences.lastError = authorization.message
                    return Result.retry()
                }
            }

            preferences.requireCurrent(connection)
            preferences.pendingCount = result.failed
            preferences.lastBackupAt = System.currentTimeMillis()
            if (result.failed == 0) {
                preferences.lastError = null
                Result.success()
            } else {
                preferences.lastError = "${result.failed}개 파일을 전송하지 못해 다음 Wi-Fi 연결에서 다시 시도합니다."
                Result.retry()
            }
        } catch (e: MediaPermissionRequiredException) {
            preferences.lastError = e.message
            Result.failure()
        } catch (e: DriveUnauthorizedException) {
            preferences.lastError = "Google Drive 연결이 만료되었습니다. 앱 설정에서 다시 연결해 주세요."
            Result.failure()
        } catch (_: DriveConnectionChangedException) {
            // The settings screen owns the new connection and will enqueue fresh work.
            Result.success()
        } catch (e: DriveWifiRequiredException) {
            preferences.lastError = e.message
            Result.retry()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            preferences.lastError = e.message ?: "백업 중 알 수 없는 오류가 발생했습니다."
            Result.retry()
        }
    }

    private suspend fun uploadWithAuthorization(
        authorization: DriveAuthorizationState.Authorized,
        connection: DriveConnectionSnapshot
    ): MediaBackupResult {
        preferences.requireCurrent(connection)
        if (!authorization.accountEmail.equals(connection.email, ignoreCase = true)) {
            throw DriveUnauthorizedException("연결한 Google 계정과 승인된 계정이 다릅니다.")
        }

        return try {
            performUpload(authorization.accessToken, connection)
        } catch (first: DriveUnauthorizedException) {
            try {
                GoogleDriveAuthorization.clearCachedToken(applicationContext, authorization.accessToken)
            } catch (_: Exception) {
            }
            when (
                val refreshed = GoogleDriveAuthorization.authorizeSilently(
                    applicationContext,
                    authorization.accountEmail
                )
            ) {
                is DriveAuthorizationState.Authorized -> {
                    if (!refreshed.accountEmail.equals(connection.email, ignoreCase = true)) {
                        throw first
                    }
                    performUpload(refreshed.accessToken, connection)
                }
                else -> throw first
            }
        }
    }

    private suspend fun performUpload(
        accessToken: String,
        connection: DriveConnectionSnapshot
    ): MediaBackupResult =
        withContext(Dispatchers.IO) {
            MediaUploadHandler(applicationContext).uploadPendingMedia(
                accessToken,
                connection
            ) { completed, total -> updateNotification(completed, total) }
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
        private const val CHANNEL_ID = "google_drive_media_backup"
        private const val NOTIFICATION_ID = 1002

        fun inputData(force: Boolean): Data =
            Data.Builder().putBoolean(KEY_FORCE, force).build()
    }
}
