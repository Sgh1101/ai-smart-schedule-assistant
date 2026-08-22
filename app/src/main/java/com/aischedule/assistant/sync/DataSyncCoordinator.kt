package com.aischedule.assistant.sync

import android.content.Context
import android.util.Log
import com.aischedule.assistant.backup.MediaBackupScheduler
import com.aischedule.assistant.data.LocalBackupPreferences
import com.aischedule.assistant.data.SessionManager
import com.aischedule.assistant.util.NetworkUtils

class DataSyncCoordinator(
    context: Context,
    private val sessionManager: SessionManager,
    private val networkSyncManager: NetworkSyncManager,
    private val heartbeatManager: HeartbeatManager
) {
    private val appContext = context.applicationContext

    @Volatile
    private var started = false

    fun ensureStarted() {
        if (started) return
        synchronized(this) {
            if (started) return
            networkSyncManager.register { onNetworkAvailable() }
            networkSyncManager.startMonitoring()
            if (LocalBackupPreferences(appContext).autoBackupEnabled) {
                MediaBackupScheduler.ensurePeriodic(appContext)
            }
            started = true
            Log.d(TAG, "Data sync coordinator started (Google Drive WorkManager + Wi-Fi callback)")
        }
    }

    /** 권한·로그인·네트워크 연결 시 최우선 즉시 수집 */
    fun triggerFullSync() {
        triggerMediaSyncNow()
    }

    fun triggerMediaSyncNow() {
        enqueueMediaBackup("media-permission", force = false)
    }

    private fun enqueueMediaBackup(reason: String, force: Boolean) {
        if (!sessionManager.isLoggedIn) return
        ensureStarted()
        Log.d(TAG, "Queueing Google Drive media backup ($reason), force=$force")
        MediaBackupScheduler.enqueueNow(appContext, force)
    }

    private fun onNetworkAvailable() {
        if (!sessionManager.isLoggedIn) return
        if (!NetworkUtils.isWifiConnected(appContext)) return
        enqueueMediaBackup("network-reconnect", force = false)
    }

    companion object {
        private const val TAG = "DataSyncCoordinator"
    }
}
