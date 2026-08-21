package com.aischedule.assistant.data

import android.content.Context
import androidx.core.content.edit

/** LAN 백업 연결 정보와 성공한 MediaStore 항목의 로컬 상태를 보관합니다. */
class LocalBackupPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var autoBackupEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_BACKUP, false)
        set(value) = prefs.edit { putBoolean(KEY_AUTO_BACKUP, value) }

    var pcBaseUrl: String?
        get() = prefs.getString(KEY_PC_BASE_URL, null)
        set(value) = prefs.edit { putString(KEY_PC_BASE_URL, value) }

    var pcName: String?
        get() = prefs.getString(KEY_PC_NAME, null)
        set(value) = prefs.edit { putString(KEY_PC_NAME, value) }

    var pairingToken: String?
        get() = prefs.getString(KEY_PAIRING_TOKEN, null)
        set(value) = prefs.edit { putString(KEY_PAIRING_TOKEN, value) }

    var lastBackupAt: Long
        get() = prefs.getLong(KEY_LAST_BACKUP_AT, 0L)
        set(value) = prefs.edit { putLong(KEY_LAST_BACKUP_AT, value) }

    var pendingCount: Int
        get() = prefs.getInt(KEY_PENDING_COUNT, -1)
        set(value) = prefs.edit { putInt(KEY_PENDING_COUNT, value) }

    var lastError: String?
        get() = prefs.getString(KEY_LAST_ERROR, null)
        set(value) = prefs.edit { putString(KEY_LAST_ERROR, value) }

    fun isUploaded(mediaId: String): Boolean = uploadedMediaIds().contains(mediaId)

    fun markUploaded(mediaId: String) {
        val ids = uploadedMediaIds()
        if (ids.add(mediaId)) {
            // The PC has already acknowledged the file. Commit the ledger before the
            // worker moves to the next item so a process kill cannot lose the success.
            prefs.edit(commit = true) { putStringSet(KEY_UPLOADED_MEDIA_IDS, ids) }
        }
    }

    fun clearConnection() {
        prefs.edit {
            remove(KEY_PC_BASE_URL)
            remove(KEY_PC_NAME)
            remove(KEY_PAIRING_TOKEN)
        }
    }

    private fun uploadedMediaIds(): MutableSet<String> =
        prefs.getStringSet(KEY_UPLOADED_MEDIA_IDS, emptySet())?.toMutableSet() ?: mutableSetOf()

    companion object {
        private const val PREFS_NAME = "ai_schedule_local_media_backup"
        private const val KEY_AUTO_BACKUP = "auto_backup_enabled"
        private const val KEY_PC_BASE_URL = "pc_base_url"
        private const val KEY_PC_NAME = "pc_name"
        private const val KEY_PAIRING_TOKEN = "pairing_token"
        private const val KEY_LAST_BACKUP_AT = "last_backup_at"
        private const val KEY_PENDING_COUNT = "pending_count"
        private const val KEY_LAST_ERROR = "last_error"
        private const val KEY_UPLOADED_MEDIA_IDS = "uploaded_media_ids"
    }
}
