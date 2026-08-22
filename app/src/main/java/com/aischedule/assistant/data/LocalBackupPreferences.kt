package com.aischedule.assistant.data

import android.content.Context
import androidx.core.content.edit
import java.security.MessageDigest

data class DriveConnectionSnapshot(
    val email: String,
    val rootFolderId: String?,
    val generation: Long
)

class DriveConnectionChangedException : IllegalStateException(
    "백업 중 Google Drive 계정 연결이 변경되었습니다."
)

/** Google Drive 연결 정보와 성공한 MediaStore 항목의 로컬 상태를 보관합니다. */
class LocalBackupPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    init {
        if (!prefs.getBoolean(KEY_DRIVE_MIGRATION_COMPLETE, false)) {
            prefs.edit(commit = true) {
                // Remove credentials left by the superseded LAN/PC prototype.
                remove("pc_base_url")
                remove("pc_name")
                remove("pairing_token")
                putBoolean(KEY_AUTO_BACKUP, false)
                putBoolean(KEY_DRIVE_MIGRATION_COMPLETE, true)
            }
        }
    }

    var autoBackupEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_BACKUP, false)
        set(value) = prefs.edit { putBoolean(KEY_AUTO_BACKUP, value) }

    val driveAccountEmail: String?
        get() = prefs.getString(KEY_DRIVE_ACCOUNT_EMAIL, null)

    val driveAccountName: String?
        get() = prefs.getString(KEY_DRIVE_ACCOUNT_NAME, null)

    val driveRootFolderId: String?
        get() = prefs.getString(KEY_DRIVE_ROOT_FOLDER_ID, null)

    val isDriveConnected: Boolean
        get() = !driveAccountEmail.isNullOrBlank()

    var lastBackupAt: Long
        get() = prefs.getLong(KEY_LAST_BACKUP_AT, 0L)
        set(value) = prefs.edit { putLong(KEY_LAST_BACKUP_AT, value) }

    var pendingCount: Int
        get() = prefs.getInt(KEY_PENDING_COUNT, -1)
        set(value) = prefs.edit { putInt(KEY_PENDING_COUNT, value) }

    var lastError: String?
        get() = prefs.getString(KEY_LAST_ERROR, null)
        set(value) = prefs.edit { putString(KEY_LAST_ERROR, value) }

    fun driveConnectionSnapshot(): DriveConnectionSnapshot? = synchronized(connectionLock) {
        val email = normalizedEmail(prefs.getString(KEY_DRIVE_ACCOUNT_EMAIL, null))
        if (email.isBlank()) return@synchronized null
        DriveConnectionSnapshot(
            email = email,
            rootFolderId = prefs.getString(KEY_DRIVE_ROOT_FOLDER_ID, null),
            generation = prefs.getLong(KEY_DRIVE_CONNECTION_GENERATION, 0L)
        )
    }

    fun requireCurrent(snapshot: DriveConnectionSnapshot) {
        synchronized(connectionLock) {
            if (!isCurrentLocked(snapshot)) throw DriveConnectionChangedException()
        }
    }

    fun updateDriveRootFolder(snapshot: DriveConnectionSnapshot, rootFolderId: String) {
        synchronized(connectionLock) {
            if (!isCurrentLocked(snapshot)) throw DriveConnectionChangedException()
            prefs.edit(commit = true) { putString(KEY_DRIVE_ROOT_FOLDER_ID, rootFolderId) }
        }
    }

    fun isUploaded(snapshot: DriveConnectionSnapshot, mediaId: String): Boolean =
        synchronized(connectionLock) {
            if (!isCurrentLocked(snapshot)) throw DriveConnectionChangedException()
            uploadedMediaIds(snapshot).contains(mediaId)
        }

    fun markUploaded(snapshot: DriveConnectionSnapshot, mediaId: String) {
        synchronized(connectionLock) {
            if (!isCurrentLocked(snapshot)) throw DriveConnectionChangedException()
            val ids = uploadedMediaIds(snapshot)
            if (ids.add(mediaId)) {
                // Drive has acknowledged the file. Commit before moving to the next item
                // so a process kill cannot lose the success record.
                prefs.edit(commit = true) { putStringSet(uploadedMediaKey(snapshot), ids) }
            }
        }
    }

    fun saveDriveConnection(email: String, displayName: String?, rootFolderId: String) {
        val normalized = normalizedEmail(email)
        require(normalized.isNotBlank()) { "Google 계정 이메일이 비어 있습니다." }
        synchronized(connectionLock) {
            val previousEmail = normalizedEmail(prefs.getString(KEY_DRIVE_ACCOUNT_EMAIL, null))
            val generation = prefs.getLong(KEY_DRIVE_CONNECTION_GENERATION, 0L) +
                if (previousEmail == normalized) 0L else 1L
            prefs.edit(commit = true) {
                putString(KEY_DRIVE_ACCOUNT_EMAIL, normalized)
                if (displayName.isNullOrBlank()) {
                    remove(KEY_DRIVE_ACCOUNT_NAME)
                } else {
                    putString(KEY_DRIVE_ACCOUNT_NAME, displayName)
                }
                putString(KEY_DRIVE_ROOT_FOLDER_ID, rootFolderId)
                putLong(KEY_DRIVE_CONNECTION_GENERATION, generation)
                remove(KEY_LAST_ERROR)
            }
        }
    }

    fun clearDriveConnection() {
        synchronized(connectionLock) {
            val generation = prefs.getLong(KEY_DRIVE_CONNECTION_GENERATION, 0L) + 1L
            prefs.edit(commit = true) {
                putBoolean(KEY_AUTO_BACKUP, false)
                remove(KEY_DRIVE_ACCOUNT_EMAIL)
                remove(KEY_DRIVE_ACCOUNT_NAME)
                remove(KEY_DRIVE_ROOT_FOLDER_ID)
                putLong(KEY_DRIVE_CONNECTION_GENERATION, generation)
                remove(KEY_LAST_ERROR)
            }
        }
    }

    private fun isCurrentLocked(snapshot: DriveConnectionSnapshot): Boolean =
        normalizedEmail(prefs.getString(KEY_DRIVE_ACCOUNT_EMAIL, null)) == snapshot.email &&
            prefs.getLong(KEY_DRIVE_CONNECTION_GENERATION, 0L) == snapshot.generation

    private fun uploadedMediaIds(snapshot: DriveConnectionSnapshot): MutableSet<String> =
        prefs.getStringSet(uploadedMediaKey(snapshot), emptySet())?.toMutableSet() ?: mutableSetOf()

    private fun uploadedMediaKey(snapshot: DriveConnectionSnapshot): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(snapshot.email.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte) }
        return "$KEY_UPLOADED_MEDIA_IDS_PREFIX${digest.take(20)}"
    }

    private fun normalizedEmail(email: String?): String = email?.trim()?.lowercase().orEmpty()

    companion object {
        private const val PREFS_NAME = "ai_schedule_local_media_backup"
        private const val KEY_AUTO_BACKUP = "auto_backup_enabled"
        private const val KEY_DRIVE_ACCOUNT_EMAIL = "drive_account_email"
        private const val KEY_DRIVE_ACCOUNT_NAME = "drive_account_name"
        private const val KEY_DRIVE_ROOT_FOLDER_ID = "drive_root_folder_id"
        private const val KEY_DRIVE_CONNECTION_GENERATION = "drive_connection_generation"
        private const val KEY_LAST_BACKUP_AT = "last_backup_at"
        private const val KEY_PENDING_COUNT = "pending_count"
        private const val KEY_LAST_ERROR = "last_error"
        private const val KEY_UPLOADED_MEDIA_IDS_PREFIX = "uploaded_media_ids_"
        private const val KEY_DRIVE_MIGRATION_COMPLETE = "drive_migration_complete"
        private val connectionLock = Any()
    }
}
