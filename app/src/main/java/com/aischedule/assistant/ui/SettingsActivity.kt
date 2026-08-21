package com.aischedule.assistant.ui

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.aischedule.assistant.Constants
import com.aischedule.assistant.SmartScheduleApp
import com.aischedule.assistant.backup.MediaBackupScheduler
import com.aischedule.assistant.data.ServerUrlManager
import com.aischedule.assistant.data.LocalBackupPreferences
import com.aischedule.assistant.databinding.ActivitySettingsBinding
import com.aischedule.assistant.network.LocalBackupClient
import com.aischedule.assistant.network.LocalBackupDiscovery
import com.aischedule.assistant.network.LocalBackupPairRequest
import com.aischedule.assistant.network.RetrofitClient
import com.aischedule.assistant.network.SchoolSearchItem
import com.aischedule.assistant.network.SchoolSettingsRequest
import com.aischedule.assistant.sync.ScheduleSyncManager
import com.aischedule.assistant.sync.SyncBootstrap
import com.aischedule.assistant.util.AuthHelper
import com.aischedule.assistant.util.TunnelRequestHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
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
    private var selectedSchool: SchoolSearchItem? = null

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
            localBackupPreferences.autoBackupEnabled = enabled
            if (enabled) {
                MediaBackupScheduler.ensurePeriodic(this)
                MediaBackupScheduler.enqueueNow(this, force = false)
            }
            updateLocalBackupStatus()
        }
        binding.btnDiscoverBackupPc.setOnClickListener { discoverBackupPc() }
        binding.btnPairBackupPc.setOnClickListener { pairBackupPc() }
        binding.btnTestBackupPc.setOnClickListener { testBackupPc() }
        binding.btnBackupNow.setOnClickListener { enqueueBackupNow() }
        binding.btnSave.setOnClickListener { saveSchoolSettings() }

        loadCurrentSchool()
    }

    private fun loadLocalBackupSettings() {
        binding.switchMediaAutoBackup.isChecked = localBackupPreferences.autoBackupEnabled
        binding.etBackupPcUrl.setText(localBackupPreferences.pcBaseUrl.orEmpty())
        binding.etBackupPairingToken.setText(localBackupPreferences.pairingToken.orEmpty())
        updateLocalBackupStatus()
    }

    private fun updateLocalBackupStatus() {
        val pcName = localBackupPreferences.pcName
        val pcUrl = localBackupPreferences.pcBaseUrl
        binding.tvBackupPcStatus.text = if (pcUrl.isNullOrBlank()) {
            "연결된 백업 PC: 없음"
        } else {
            "연결된 백업 PC: ${pcName ?: "이름 없음"}\n$pcUrl"
        }

        val lastBackup = localBackupPreferences.lastBackupAt
        binding.tvBackupLastBackup.text = if (lastBackup > 0L) {
            "마지막 백업: ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(lastBackup))}"
        } else {
            "마지막 백업: 아직 실행되지 않음"
        }
        binding.tvBackupPending.text = when {
            localBackupPreferences.pendingCount >= 0 ->
                "대기 중인 파일: ${localBackupPreferences.pendingCount}개"
            else -> "대기 중인 파일: 연결 후 확인"
        }
        localBackupPreferences.lastError?.takeIf { it.isNotBlank() }?.let {
            binding.tvBackupStatus.text = "상태: $it"
        } ?: run {
            binding.tvBackupStatus.text = "상태: ${if (localBackupPreferences.autoBackupEnabled) "자동 백업 켜짐" else "자동 백업 꺼짐"}"
        }
    }

    private fun discoverBackupPc() {
        binding.btnDiscoverBackupPc.isEnabled = false
        binding.tvBackupStatus.text = "상태: 같은 Wi-Fi의 백업 PC를 찾는 중…"
        lifecycleScope.launch {
            val discovered = withContext(Dispatchers.IO) {
                withTimeoutOrNull(8_000L) {
                    LocalBackupDiscovery.discover(this@SettingsActivity)
                }
            }
            binding.btnDiscoverBackupPc.isEnabled = true
            if (discovered == null) {
                binding.tvBackupStatus.text = "상태: PC를 찾지 못했습니다. 주소를 직접 입력할 수 있습니다."
                Toast.makeText(this@SettingsActivity, "백업 PC를 찾지 못했습니다. PC 서버가 실행 중인지 확인하세요.", Toast.LENGTH_LONG).show()
                return@launch
            }

            binding.etBackupPcUrl.setText(discovered.baseUrl)
            localBackupPreferences.pcBaseUrl = discovered.baseUrl
            localBackupPreferences.pcName = discovered.name
            updateLocalBackupStatus()
            Toast.makeText(this@SettingsActivity, "백업 PC를 찾았습니다. 인증 키를 입력해 연결하세요.", Toast.LENGTH_LONG).show()
        }
    }

    private fun pairBackupPc() {
        val url = binding.etBackupPcUrl.text?.toString()?.trim().orEmpty()
        val token = binding.etBackupPairingToken.text?.toString()?.trim().orEmpty()
        if (url.isBlank() || token.isBlank()) {
            Toast.makeText(this, "PC 주소와 인증 키를 입력해 주세요.", Toast.LENGTH_SHORT).show()
            return
        }

        binding.btnPairBackupPc.isEnabled = false
        lifecycleScope.launch {
            try {
                val response = withContext(Dispatchers.IO) {
                    LocalBackupClient.service(url).pair(LocalBackupPairRequest(token))
                }
                val body = response.body()
                if (response.isSuccessful && body?.success == true) {
                    localBackupPreferences.pcBaseUrl = LocalBackupClient.normalize(url)
                    localBackupPreferences.pcName = body.pcName ?: body.deviceName
                    localBackupPreferences.pairingToken = token
                    localBackupPreferences.lastError = null
                    if (localBackupPreferences.autoBackupEnabled) {
                        MediaBackupScheduler.ensurePeriodic(this@SettingsActivity)
                        MediaBackupScheduler.enqueueNow(this@SettingsActivity, force = false)
                    }
                    updateLocalBackupStatus()
                    Toast.makeText(this@SettingsActivity, "백업 PC에 연결되었습니다.", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this@SettingsActivity, body?.message ?: "인증 키가 올바르지 않습니다.", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                Toast.makeText(this@SettingsActivity, "PC 연결 실패: ${e.message ?: "주소를 확인하세요."}", Toast.LENGTH_LONG).show()
            } finally {
                binding.btnPairBackupPc.isEnabled = true
            }
        }
    }

    private fun testBackupPc() {
        val url = binding.etBackupPcUrl.text?.toString()?.trim().orEmpty()
        val token = binding.etBackupPairingToken.text?.toString()?.trim().orEmpty()
        if (url.isBlank() || token.isBlank()) {
            Toast.makeText(this, "PC 주소와 인증 키를 먼저 입력해 주세요.", Toast.LENGTH_SHORT).show()
            return
        }

        binding.btnTestBackupPc.isEnabled = false
        binding.tvBackupStatus.text = "상태: PC 연결 확인 중…"
        lifecycleScope.launch {
            try {
                val response = withContext(Dispatchers.IO) {
                    LocalBackupClient.service(url).health(token)
                }
                if (response.isSuccessful && response.body()?.success == true) {
                    binding.tvBackupStatus.text = "상태: PC 연결 성공"
                } else {
                    binding.tvBackupStatus.text = "상태: 인증 실패 또는 PC 서버 오류"
                }
            } catch (e: Exception) {
                binding.tvBackupStatus.text = "상태: PC 연결 실패"
            } finally {
                binding.btnTestBackupPc.isEnabled = true
            }
        }
    }

    private fun enqueueBackupNow() {
        val url = binding.etBackupPcUrl.text?.toString()?.trim().orEmpty()
        val token = binding.etBackupPairingToken.text?.toString()?.trim().orEmpty()
        if (url.isBlank() || token.isBlank()) {
            Toast.makeText(this, "먼저 백업 PC를 인증해 주세요.", Toast.LENGTH_SHORT).show()
            return
        }

        try {
            localBackupPreferences.pcBaseUrl = LocalBackupClient.normalize(url)
            localBackupPreferences.pairingToken = token
            MediaBackupScheduler.enqueueNow(this, force = true)
            Toast.makeText(this, "Wi-Fi 연결 시 사진·동영상 백업을 시작합니다.", Toast.LENGTH_SHORT).show()
        } catch (_: IllegalArgumentException) {
            Toast.makeText(this, "PC 주소 형식을 확인해 주세요.", Toast.LENGTH_SHORT).show()
        }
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
}
