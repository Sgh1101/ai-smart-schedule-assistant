package com.aischedule.assistant.ui

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.aischedule.assistant.Constants
import com.aischedule.assistant.SmartScheduleApp
import com.aischedule.assistant.backup.MediaBackupScheduler
import com.aischedule.assistant.data.ServerUrlManager
import com.aischedule.assistant.data.LocalBackupPreferences
import com.aischedule.assistant.databinding.ActivitySettingsBinding
import com.aischedule.assistant.network.DriveAuthorizationState
import com.aischedule.assistant.network.GoogleDriveApiClient
import com.aischedule.assistant.network.GoogleDriveAuthorization
import com.aischedule.assistant.network.RetrofitClient
import com.aischedule.assistant.network.SchoolSearchItem
import com.aischedule.assistant.network.SchoolSettingsRequest
import com.aischedule.assistant.sync.ScheduleSyncManager
import com.aischedule.assistant.sync.SyncBootstrap
import com.aischedule.assistant.util.AuthHelper
import com.aischedule.assistant.util.TunnelRequestHelper
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.TimeUnit

class SettingsActivity : AppCompatActivity() {
    private lateinit var binding: ActivitySettingsBinding
    private val sessionManager by lazy { (application as SmartScheduleApp).sessionManager }
    private val localBackupPreferences by lazy { LocalBackupPreferences(this) }
    private val driveAuthorizationClient by lazy { Identity.getAuthorizationClient(this) }
    private var selectedSchool: SchoolSearchItem? = null
    private var loadingBackupSettings = false
    private var pendingMediaPermissionAction: MediaPermissionAction? = null

    private val driveAuthorizationLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { activityResult ->
        binding.btnConnectGoogleDrive.isEnabled = true
        if (activityResult.resultCode != Activity.RESULT_OK || activityResult.data == null) {
            binding.tvBackupStatus.text = "상태: Google Drive 연결이 취소되었습니다."
            return@registerForActivityResult
        }
        try {
            finishDriveConnection(
                driveAuthorizationClient.getAuthorizationResultFromIntent(activityResult.data!!)
            )
        } catch (e: Exception) {
            showDriveConnectionError(e.message)
        }
    }

    private val mediaPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        val action = pendingMediaPermissionAction ?: return@registerForActivityResult
        pendingMediaPermissionAction = null
        if (!hasMediaPermission()) {
            binding.tvBackupStatus.text = "상태: 사진·동영상 권한 필요"
            Toast.makeText(
                this,
                "선택한 사진·동영상을 백업하려면 미디어 권한을 허용해 주세요.",
                Toast.LENGTH_LONG
            ).show()
            return@registerForActivityResult
        }

        when (action) {
            MediaPermissionAction.ENABLE_AUTO_BACKUP -> {
                loadingBackupSettings = true
                binding.switchMediaAutoBackup.isChecked = true
                loadingBackupSettings = false
                setAutoBackupEnabled(true)
            }
            MediaPermissionAction.BACKUP_NOW -> enqueueBackupNowWithPermission()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupSchoolSelect()
        loadServerUrl()
        loadLocalBackupSettings()

        binding.btnBack.setOnClickListener { finish() }
        binding.btnTestServer.setOnClickListener { testServerConnection() }
        binding.btnSaveServerUrl.setOnClickListener { saveServerUrl() }
        binding.btnResetServerUrl.setOnClickListener { resetServerUrlToDefault() }
        binding.switchMediaAutoBackup.setOnCheckedChangeListener { _, enabled ->
            if (loadingBackupSettings) return@setOnCheckedChangeListener
            if (enabled && !localBackupPreferences.isDriveConnected) {
                loadingBackupSettings = true
                binding.switchMediaAutoBackup.isChecked = false
                loadingBackupSettings = false
                Toast.makeText(this, "먼저 Google Drive 계정을 연결해 주세요.", Toast.LENGTH_SHORT).show()
                return@setOnCheckedChangeListener
            }
            if (enabled && !hasMediaPermission()) {
                loadingBackupSettings = true
                binding.switchMediaAutoBackup.isChecked = false
                loadingBackupSettings = false
                requestMediaPermission(MediaPermissionAction.ENABLE_AUTO_BACKUP)
                return@setOnCheckedChangeListener
            }
            setAutoBackupEnabled(enabled)
        }
        binding.btnConnectGoogleDrive.setOnClickListener { connectGoogleDrive() }
        binding.btnTestGoogleDrive.setOnClickListener { testGoogleDrive() }
        binding.btnDisconnectGoogleDrive.setOnClickListener { disconnectGoogleDrive() }
        binding.btnBackupNow.setOnClickListener { enqueueBackupNow() }
        binding.btnSave.setOnClickListener { saveSchoolSettings() }

        loadCurrentSchool()
    }

    private fun loadLocalBackupSettings() {
        loadingBackupSettings = true
        binding.switchMediaAutoBackup.isChecked = localBackupPreferences.autoBackupEnabled
        loadingBackupSettings = false
        updateLocalBackupStatus()
    }

    private fun updateLocalBackupStatus() {
        val email = localBackupPreferences.driveAccountEmail
        val displayName = localBackupPreferences.driveAccountName
        binding.tvBackupDriveAccount.text = if (email.isNullOrBlank()) {
            "연결된 Google 계정: 없음"
        } else {
            "연결된 Google 계정: ${displayName?.takeIf { it.isNotBlank() } ?: email}\n$email"
        }
        binding.btnConnectGoogleDrive.text = if (email.isNullOrBlank()) {
            "Google Drive 연결"
        } else {
            "Google Drive 다시 연결"
        }
        binding.btnTestGoogleDrive.isEnabled = !email.isNullOrBlank()
        binding.btnDisconnectGoogleDrive.isEnabled = !email.isNullOrBlank()

        val lastBackup = localBackupPreferences.lastBackupAt
        binding.tvBackupLastBackup.text = if (lastBackup > 0L) {
            "마지막 백업: ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(lastBackup))}"
        } else {
            "마지막 백업: 아직 실행되지 않음"
        }
        binding.tvBackupPending.text = when {
            localBackupPreferences.pendingCount >= 0 ->
                "대기 중인 파일: ${localBackupPreferences.pendingCount}개"
            else -> "대기 중인 파일: Drive 연결 후 확인"
        }
        localBackupPreferences.lastError?.takeIf { it.isNotBlank() }?.let {
            binding.tvBackupStatus.text = "상태: $it"
        } ?: run {
            binding.tvBackupStatus.text = "상태: ${if (localBackupPreferences.autoBackupEnabled) "자동 백업 켜짐" else "자동 백업 꺼짐"}"
        }
    }

    private fun connectGoogleDrive() {
        binding.btnConnectGoogleDrive.isEnabled = false
        binding.tvBackupStatus.text = "상태: Google 계정 권한을 확인하는 중…"
        driveAuthorizationClient.authorize(
            GoogleDriveAuthorization.request(selectAccount = true)
        ).addOnSuccessListener { result ->
            if (result.hasResolution()) {
                val pendingIntent = result.pendingIntent
                if (pendingIntent == null) {
                    binding.btnConnectGoogleDrive.isEnabled = true
                    showDriveConnectionError("Google 계정 선택 화면을 열 수 없습니다.")
                    return@addOnSuccessListener
                }
                driveAuthorizationLauncher.launch(
                    IntentSenderRequest.Builder(pendingIntent.intentSender).build()
                )
            } else {
                finishDriveConnection(result)
            }
        }.addOnFailureListener { error ->
            binding.btnConnectGoogleDrive.isEnabled = true
            showDriveConnectionError(error.message)
        }
    }

    private fun finishDriveConnection(authorization: AuthorizationResult) {
        val token = authorization.accessToken?.takeIf { it.isNotBlank() }
        val account = authorization.toGoogleSignInAccount()
        val email = account?.email?.takeIf { it.isNotBlank() }
        if (token == null || email == null) {
            binding.btnConnectGoogleDrive.isEnabled = true
            showDriveConnectionError("Google 계정 또는 Drive 권한을 확인하지 못했습니다.")
            return
        }

        binding.btnConnectGoogleDrive.isEnabled = false
        binding.tvBackupStatus.text = "상태: Drive 백업 폴더를 준비하는 중…"
        MediaBackupScheduler.cancel(this)
        lifecycleScope.launch {
            try {
                MediaBackupScheduler.runExclusive {
                    val current = localBackupPreferences.driveConnectionSnapshot()
                    val preferredRootId = current?.rootFolderId?.takeIf {
                        email.equals(current.email, ignoreCase = true)
                    }
                    val folders = withContext(Dispatchers.IO) {
                        GoogleDriveApiClient(this@SettingsActivity).ensureBackupFolders(
                            accessToken = token,
                            preferredRootId = preferredRootId
                        )
                    }
                    localBackupPreferences.saveDriveConnection(
                        email = email,
                        displayName = account.displayName,
                        rootFolderId = folders.rootId
                    )
                }
                if (localBackupPreferences.autoBackupEnabled) {
                    MediaBackupScheduler.ensurePeriodic(this@SettingsActivity)
                    MediaBackupScheduler.enqueueNow(this@SettingsActivity, force = false)
                }
                updateLocalBackupStatus()
                Toast.makeText(
                    this@SettingsActivity,
                    "Google Drive의 'AI Smart Schedule Backups' 폴더에 연결했습니다.",
                    Toast.LENGTH_LONG
                ).show()
            } catch (e: Exception) {
                showDriveConnectionError(e.message)
                if (localBackupPreferences.autoBackupEnabled && localBackupPreferences.isDriveConnected) {
                    MediaBackupScheduler.ensurePeriodic(this@SettingsActivity)
                }
            } finally {
                binding.btnConnectGoogleDrive.isEnabled = true
            }
        }
    }

    private fun testGoogleDrive() {
        val email = localBackupPreferences.driveAccountEmail
        if (email.isNullOrBlank()) {
            Toast.makeText(this, "먼저 Google Drive를 연결해 주세요.", Toast.LENGTH_SHORT).show()
            return
        }

        binding.btnTestGoogleDrive.isEnabled = false
        binding.tvBackupStatus.text = "상태: Google Drive 연결 확인 중…"
        lifecycleScope.launch {
            when (
                val authorization = GoogleDriveAuthorization.authorizeSilently(
                    this@SettingsActivity,
                    email
                )
            ) {
                is DriveAuthorizationState.Authorized -> {
                    try {
                        if (!authorization.accountEmail.equals(email, ignoreCase = true)) {
                            throw IllegalStateException("연결한 Google 계정과 승인된 계정이 다릅니다.")
                        }
                        MediaBackupScheduler.runExclusive {
                            val connection = localBackupPreferences.driveConnectionSnapshot()
                                ?: throw IllegalStateException("Google Drive 연결 정보가 없습니다.")
                            if (!connection.email.equals(email, ignoreCase = true)) {
                                throw IllegalStateException("Google Drive 계정 연결이 변경되었습니다.")
                            }
                            localBackupPreferences.requireCurrent(connection)
                            val folders = withContext(Dispatchers.IO) {
                                GoogleDriveApiClient(this@SettingsActivity) {
                                    localBackupPreferences.requireCurrent(connection)
                                }.ensureBackupFolders(
                                    authorization.accessToken,
                                    connection.rootFolderId
                                )
                            }
                            localBackupPreferences.saveDriveConnection(
                                authorization.accountEmail,
                                authorization.displayName ?: localBackupPreferences.driveAccountName,
                                folders.rootId
                            )
                        }
                        binding.tvBackupStatus.text = "상태: Google Drive 연결 정상"
                        Toast.makeText(this@SettingsActivity, "Google Drive 연결이 정상입니다.", Toast.LENGTH_SHORT).show()
                    } catch (e: Exception) {
                        showDriveConnectionError(e.message)
                    }
                }
                DriveAuthorizationState.RequiresUserAction -> {
                    binding.tvBackupStatus.text = "상태: Google Drive 재연결 필요"
                    Toast.makeText(this@SettingsActivity, "'Google Drive 다시 연결'을 눌러 주세요.", Toast.LENGTH_LONG).show()
                }
                is DriveAuthorizationState.Failed -> showDriveConnectionError(authorization.message)
            }
            binding.btnTestGoogleDrive.isEnabled = true
        }
    }

    private fun disconnectGoogleDrive() {
        val email = localBackupPreferences.driveAccountEmail
        if (email.isNullOrBlank()) return

        binding.btnDisconnectGoogleDrive.isEnabled = false
        MediaBackupScheduler.cancel(this)
        driveAuthorizationClient.revokeAccess(
            GoogleDriveAuthorization.revokeRequest(email)
        ).addOnSuccessListener {
            lifecycleScope.launch {
                MediaBackupScheduler.runExclusive {
                    localBackupPreferences.clearDriveConnection()
                }
                loadLocalBackupSettings()
                Toast.makeText(
                    this@SettingsActivity,
                    "Google Drive 연결을 해제했습니다.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }.addOnFailureListener { error ->
            binding.btnDisconnectGoogleDrive.isEnabled = true
            if (localBackupPreferences.autoBackupEnabled) {
                MediaBackupScheduler.ensurePeriodic(this)
            }
            showDriveConnectionError(error.message)
        }
    }

    private fun enqueueBackupNow() {
        if (!localBackupPreferences.isDriveConnected) {
            Toast.makeText(this, "먼저 Google Drive를 연결해 주세요.", Toast.LENGTH_SHORT).show()
            return
        }
        if (!hasMediaPermission()) {
            requestMediaPermission(MediaPermissionAction.BACKUP_NOW)
            return
        }

        enqueueBackupNowWithPermission()
    }

    private fun enqueueBackupNowWithPermission() {
        MediaBackupScheduler.enqueueNow(this, force = true)
        Toast.makeText(this, "Wi-Fi 연결 시 Google Drive 백업을 시작합니다.", Toast.LENGTH_SHORT).show()
    }

    private fun setAutoBackupEnabled(enabled: Boolean) {
        localBackupPreferences.autoBackupEnabled = enabled
        if (enabled) {
            MediaBackupScheduler.ensurePeriodic(this)
            MediaBackupScheduler.enqueueNow(this, force = false)
        } else {
            MediaBackupScheduler.cancel(this)
        }
        updateLocalBackupStatus()
    }

    private fun requestMediaPermission(action: MediaPermissionAction) {
        pendingMediaPermissionAction = action
        val permissions = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.READ_MEDIA_IMAGES)
                add(Manifest.permission.READ_MEDIA_VIDEO)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                }
            } else {
                add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (permissions.isEmpty()) {
            pendingMediaPermissionAction = null
            when (action) {
                MediaPermissionAction.ENABLE_AUTO_BACKUP -> setAutoBackupEnabled(true)
                MediaPermissionAction.BACKUP_NOW -> enqueueBackupNowWithPermission()
            }
        } else {
            mediaPermissionLauncher.launch(permissions.toTypedArray())
        }
    }

    private fun hasMediaPermission(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            return true
        }

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES) ==
                PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VIDEO) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    private fun showDriveConnectionError(message: String?) {
        val detail = message?.takeIf { it.isNotBlank() } ?: "Google Cloud 설정과 네트워크를 확인해 주세요."
        binding.tvBackupStatus.text = "상태: Google Drive 연결 실패"
        Toast.makeText(this, "Google Drive 연결 실패: $detail", Toast.LENGTH_LONG).show()
    }

    private fun loadServerUrl() {
        val url = ServerUrlManager.getBaseUrl()
        binding.etServerUrl.setText(url)
        when {
            ServerUrlManager.isStaleTunnelUrl(url) -> {
                binding.tvServerStatus.text =
                    "서버 상태: 예전 터널 주소입니다. '기본 주소로 재설정'을 눌러 주세요."
            }
            TunnelRequestHelper.isPrivateLanUrl(url) -> {
                binding.tvServerStatus.text =
                    "서버 상태: PC 내부 IP — LTE/다른 Wi-Fi에서는 Render 주소가 필요합니다."
            }
        }
    }

    private fun resetServerUrlToDefault() {
        ServerUrlManager.resetToDefault()
        RetrofitClient.invalidate()
        binding.etServerUrl.setText(Constants.DEFAULT_CLOUD_SYNC_BASE_URL)
        binding.tvServerStatus.text = "서버 상태: Render 기본 주소로 재설정됨"
        SyncBootstrap.startImmediateCollection(this)
        Toast.makeText(
            this,
            "기본 서버 주소로 재설정했습니다. '연결 테스트'로 확인하세요.",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun saveServerUrl() {
        val raw = binding.etServerUrl.text?.toString().orEmpty()
        if (raw.isBlank()) {
            Toast.makeText(this, "서버 주소를 입력해 주세요.", Toast.LENGTH_SHORT).show()
            return
        }
        if (ServerUrlManager.isStaleTunnelUrl(raw)) {
            Toast.makeText(
                this,
                "예전 loca.lt/ngrok 주소는 쓸 수 없습니다. '기본 주소로 재설정'을 사용하세요.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        ServerUrlManager.setBaseUrl(raw)
        RetrofitClient.invalidate()
        binding.etServerUrl.setText(ServerUrlManager.getBaseUrl())
        SyncBootstrap.startImmediateCollection(this)
        Toast.makeText(this, "서버 주소가 저장되었습니다.", Toast.LENGTH_SHORT).show()
        binding.tvServerStatus.text = "서버 상태: 저장됨 (${ServerUrlManager.getBaseUrl()})"
    }

    private fun testServerConnection() {
        val raw = binding.etServerUrl.text?.toString().orEmpty()
        if (raw.isBlank()) {
            Toast.makeText(this, "서버 주소를 입력해 주세요.", Toast.LENGTH_SHORT).show()
            return
        }

        val testUrl = ServerUrlManager.normalize(raw) + "api/health"
        binding.btnTestServer.isEnabled = false
        binding.tvServerStatus.text = "서버 상태: 연결 확인 중…"

        if (ServerUrlManager.isStaleTunnelUrl(raw)) {
            binding.btnTestServer.isEnabled = true
            binding.tvServerStatus.text = "서버 상태: 예전 터널 주소"
            Toast.makeText(
                this,
                "예전 터널 주소는 만료되었을 수 있습니다. '기본 주소로 재설정' 후 다시 테스트하세요.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val client = OkHttpClient.Builder()
                        .connectTimeout(15, TimeUnit.SECONDS)
                        .readTimeout(15, TimeUnit.SECONDS)
                        .build()
                    val requestBuilder = Request.Builder().url(testUrl).get()
                    TunnelRequestHelper.applyTunnelHeaders(requestBuilder, testUrl)
                    val response = client.newCall(requestBuilder.build()).execute()
                    val body = response.body?.string().orEmpty()
                    when {
                        response.isSuccessful && TunnelRequestHelper.isHealthOk(body) -> "ok"
                        response.code == 502 || response.code == 503 ->
                            "tunnel_down"
                        else -> "http_${response.code}"
                    }
                } catch (e: Exception) {
                    if (e.message?.contains("Unable to resolve host", ignoreCase = true) == true) {
                        "dns"
                    } else {
                        "network"
                    }
                }
            }

            binding.btnTestServer.isEnabled = true
            when (result) {
                "ok" -> {
                    binding.tvServerStatus.text = "서버 상태: 연결 성공"
                    Toast.makeText(this@SettingsActivity, "Render 서버에 연결되었습니다.", Toast.LENGTH_SHORT).show()
                }
                "tunnel_down" -> {
                    binding.tvServerStatus.text = "서버 상태: 서버 슬립/꺼짐"
                    Toast.makeText(
                        this@SettingsActivity,
                        "Render 서버가 슬립 중이거나 배포 중입니다. 1분 후 다시 테스트하세요.",
                        Toast.LENGTH_LONG
                    ).show()
                }
                "dns" -> {
                    binding.tvServerStatus.text = "서버 상태: 주소 확인 필요"
                    Toast.makeText(
                        this@SettingsActivity,
                        "서버 주소를 확인하세요. 기본: ${Constants.DEFAULT_CLOUD_SYNC_BASE_URL}",
                        Toast.LENGTH_LONG
                    ).show()
                }
                else -> {
                    binding.tvServerStatus.text = "서버 상태: 연결 실패"
                    Toast.makeText(
                        this@SettingsActivity,
                        "연결 실패. Render 배포가 끝났는지 확인하고 '기본 주소로 재설정'을 시도하세요.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun setupSchoolSelect() {
        SchoolDropdownHelper.setup(
            dropdownLayout = binding.tilSchoolSelect,
            autoComplete = binding.actvSchoolSelect
        ) { entry ->
            selectedSchool = entry.toSchoolItem()
            binding.actvSchoolSelect.setText(entry.shortName, false)
            binding.tvSelectedSchool.text = "선택된 학교: ${entry.name} (${entry.region})"
        }
    }

    private fun loadCurrentSchool() {
        lifecycleScope.launch {
            try {
                val data = withContext(Dispatchers.IO) {
                    ScheduleSyncManager.fetchScheduleData(sessionManager)
                }
                val school = data?.school
                if (school != null) {
                    binding.tvCurrentSchool.text =
                        "현재 연동: ${school.name} · ${school.grade}학년 ${school.classNum}반"
                    binding.etGrade.setText(school.grade.toString())
                    binding.etClassNum.setText(school.classNum.toString())
                    selectedSchool = SchoolSearchItem(school.code, school.name, school.region)
                    binding.tvSelectedSchool.text = "선택된 학교: ${school.name} (${school.region})"
                    FixedSchoolCatalog.findByCode(school.code)?.let { entry ->
                        binding.actvSchoolSelect.setText(entry.shortName, false)
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun saveSchoolSettings() {
        val school = selectedSchool
        val grade = binding.etGrade.text?.toString()?.trim()?.toIntOrNull()
        val classNum = binding.etClassNum.text?.toString()?.trim()?.toIntOrNull()

        if (school == null) {
            Toast.makeText(this, "학교를 목록에서 선택해 주세요.", Toast.LENGTH_SHORT).show()
            return
        }
        if (grade == null || classNum == null) {
            Toast.makeText(this, "학년과 반을 입력해 주세요.", Toast.LENGTH_SHORT).show()
            return
        }

        binding.progressBar.visibility = View.VISIBLE
        binding.btnSave.isEnabled = false

        lifecycleScope.launch {
            try {
                when (val session = AuthHelper.ensureServerSessionDetailed(sessionManager)) {
                    is AuthHelper.SessionResult.Ready -> { /* continue */ }
                    is AuthHelper.SessionResult.Failed -> {
                        Toast.makeText(this@SettingsActivity, session.reason, Toast.LENGTH_LONG).show()
                        return@launch
                    }
                }

                val token = AuthHelper.bearerToken(sessionManager)
                val response = withContext(Dispatchers.IO) {
                    RetrofitClient.apiService.saveSchoolSettings(
                        token,
                        SchoolSettingsRequest(
                            userKey = sessionManager.userKey,
                            schoolCode = school.code,
                            schoolName = school.name,
                            schoolRegion = school.region,
                            grade = grade,
                            classNum = classNum
                        )
                    )
                }

                if (response.isSuccessful && response.body()?.success == true) {
                    Toast.makeText(this@SettingsActivity, "학교 설정이 저장되었습니다.", Toast.LENGTH_SHORT).show()
                    finish()
                } else {
                    val message = response.body()?.message ?: "저장에 실패했습니다."
                    Toast.makeText(this@SettingsActivity, message, Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Toast.makeText(this@SettingsActivity, "서버 연결 실패: ${e.message}", Toast.LENGTH_SHORT).show()
            } finally {
                binding.progressBar.visibility = View.GONE
                binding.btnSave.isEnabled = true
            }
        }
    }

    private enum class MediaPermissionAction {
        ENABLE_AUTO_BACKUP,
        BACKUP_NOW
    }
}
