package com.tesdeck.app

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity() {

    private data class Preset(
        val label: String,
        val width: Int,
        val height: Int,
        val dpi: Int,
        val fps: Int,
        val bitrate: Int
    )

    private val presets = listOf(
        Preset("Crisp Wide (1600×1000 · 200dpi · 30fps · 6Mbps)", 1600, 1000, 200, 30, 6_000_000),
        Preset("Tesla FHD+ (1920×1200 · 220dpi · 30fps · 8Mbps)", 1920, 1200, 220, 30, 8_000_000),
        Preset("Tesla Ultra (1920×1200 · 220dpi · 60fps · 10Mbps)", 1920, 1200, 220, 60, 10_000_000),
        Preset("Balanced (1280×800 · 200dpi · 30fps · 4Mbps)", 1280, 800, 200, 30, 4_000_000),
        Preset("MCU2 Eco (1024×640 · 180dpi · 15fps · 1.5Mbps)", 1024, 640, 180, 15, 1_500_000)
    )

    private lateinit var txtShizukuStatus: TextView
    private lateinit var btnGrantShizuku: Button
    private lateinit var txtServerStatus: TextView
    private lateinit var txtUrls: TextView
    private lateinit var btnCopyUrl: Button
    private lateinit var txtError: TextView
    private lateinit var btnToggleServer: Button
    private lateinit var spinnerPreset: Spinner
    private lateinit var editPort: EditText
    private lateinit var switchMirror: MaterialSwitch
    private lateinit var switchDecor: MaterialSwitch

    // Phase 3: Local VPN controls
    private lateinit var txtVpnStatus: TextView
    private lateinit var txtVpnError: TextView
    private lateinit var editVirtualIp: EditText
    private lateinit var btnToggleVpn: Button

    // Phase 3: Custom HTTPS/WSS TLS controls
    private lateinit var txtTlsStatus: TextView
    private lateinit var editTlsDomain: EditText
    private lateinit var editTlsCertUrl: EditText
    private lateinit var editTlsCertToken: EditText
    private lateinit var editTlsPort: EditText
    private lateinit var editTlsPassword: EditText
    private lateinit var btnSyncCert: Button
    private lateinit var btnImportCert: Button
    private lateinit var btnClearCert: Button

    private var primaryCopyUrl: String = "http://localhost:8080"
    private var pendingVpnIp: String = TesdeckVpnService.DEFAULT_VIRTUAL_IP

    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == SHIZUKU_REQ_CODE) {
            runOnUiThread {
                updateShizukuUi()
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    Toast.makeText(this, "Shizuku 권한이 허용되었습니다.", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread { updateShizukuUi() }
    }

    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        runOnUiThread { updateShizukuUi() }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional notification permission */ }

    private val vpnConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            TesdeckVpnService.start(this, pendingVpnIp)
        } else {
            Toast.makeText(this, "로컬 VPN 권한이 거부되었습니다.", Toast.LENGTH_SHORT).show()
        }
    }

    private val certPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val pass = editTlsPassword.text.toString()
        val domain = editTlsDomain.text.toString().trim()
        val certUrl = editTlsCertUrl.text.toString().trim()
        val certToken = editTlsCertToken.text.toString().trim()
        val tlsPort = editTlsPort.text.toString().trim().toIntOrNull() ?: 8443
        try {
            val summary = TlsCertManager.importCert(this, uri, pass)
            TlsCertManager.saveTlsSettings(this, domain, tlsPort, pass, certUrl, certToken)
            updateTlsUi()
            renderUrls()
            Toast.makeText(this, "인증서 등록 완료 (만료: ${summary.expiresAt}, ${summary.daysRemaining}일 남음)", Toast.LENGTH_LONG).show()
        } catch (t: Throwable) {
            Toast.makeText(this, "인증서 로드 실패: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        txtShizukuStatus = findViewById(R.id.txt_shizuku_status)
        btnGrantShizuku = findViewById(R.id.btn_grant_shizuku)
        txtServerStatus = findViewById(R.id.txt_server_status)
        txtUrls = findViewById(R.id.txt_urls)
        btnCopyUrl = findViewById(R.id.btn_copy_url)
        txtError = findViewById(R.id.txt_error)
        btnToggleServer = findViewById(R.id.btn_toggle_server)
        spinnerPreset = findViewById(R.id.spinner_preset)
        editPort = findViewById(R.id.edit_port)
        switchMirror = findViewById(R.id.switch_mirror)
        switchDecor = findViewById(R.id.switch_decor)

        txtVpnStatus = findViewById(R.id.txt_vpn_status)
        txtVpnError = findViewById(R.id.txt_vpn_error)
        editVirtualIp = findViewById(R.id.edit_virtual_ip)
        btnToggleVpn = findViewById(R.id.btn_toggle_vpn)

        txtTlsStatus = findViewById(R.id.txt_tls_status)
        editTlsDomain = findViewById(R.id.edit_tls_domain)
        editTlsCertUrl = findViewById(R.id.edit_tls_cert_url)
        editTlsCertToken = findViewById(R.id.edit_tls_cert_token)
        editTlsPort = findViewById(R.id.edit_tls_port)
        editTlsPassword = findViewById(R.id.edit_tls_password)
        btnSyncCert = findViewById(R.id.btn_sync_cert)
        btnImportCert = findViewById(R.id.btn_import_cert)
        btnClearCert = findViewById(R.id.btn_clear_cert)

        val adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            presets.map { it.label }
        )
        spinnerPreset.adapter = adapter

        // Restore persisted Phase 3 settings (with optional gitignored BuildConfig defaults)
        editVirtualIp.setText(TlsCertManager.getVirtualIp(this))
        editTlsDomain.setText(TlsCertManager.getTlsDomain(this))
        editTlsCertUrl.setText(TlsCertManager.getTlsCertUrl(this))
        editTlsCertToken.setText(TlsCertManager.getTlsCertToken(this))
        editTlsPort.setText(TlsCertManager.getTlsPort(this).toString())
        editTlsPassword.setText(TlsCertManager.getTlsPassword(this))

        btnGrantShizuku.setOnClickListener { requestShizukuPermission() }
        btnCopyUrl.setOnClickListener { copyPrimaryUrl() }
        btnToggleServer.setOnClickListener { onToggleServerClicked() }
        btnToggleVpn.setOnClickListener { onToggleVpnClicked() }
        btnSyncCert.setOnClickListener { triggerRemoteCertSync(force = true) }
        btnImportCert.setOnClickListener {
            certPickerLauncher.launch(arrayOf("application/x-pkcs12", "application/octet-stream", "*/*"))
        }
        btnClearCert.setOnClickListener {
            TlsCertManager.deleteCert(this)
            updateTlsUi()
            renderUrls()
            Toast.makeText(this, "HTTPS 인증서를 삭제했습니다.", Toast.LENGTH_SHORT).show()
        }

        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceivedListener)
        Shizuku.addBinderDeadListener(shizukuBinderDeadListener)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    TesdeckForegroundService.state.collect { state ->
                        renderServiceState(state)
                    }
                }
                launch {
                    TesdeckVpnService.state.collect { vpn ->
                        renderVpnState(vpn)
                    }
                }
            }
        }
        // Check remote TLS certificate expiry on startup and auto-renew if needed
        if (TlsCertManager.getTlsCertUrl(this).isNotBlank()) {
            triggerRemoteCertSync(force = false)
        }
    }

    override fun onResume() {
        super.onResume()
        updateShizukuUi()
        updateTlsUi()
        renderUrls()
    }

    private fun saveTlsInputsFromUi() {
        val tlsPort = editTlsPort.text.toString().trim().toIntOrNull()?.coerceIn(1024, 65535) ?: 8443
        TlsCertManager.saveTlsSettings(
            context = this,
            domain = editTlsDomain.text.toString().trim(),
            tlsPort = tlsPort,
            password = editTlsPassword.text.toString(),
            certUrl = editTlsCertUrl.text.toString().trim(),
            certToken = editTlsCertToken.text.toString().trim()
        )
    }

    private fun triggerRemoteCertSync(force: Boolean) {
        saveTlsInputsFromUi()
        val url = TlsCertManager.getTlsCertUrl(this)
        if (url.isBlank()) {
            if (force) {
                Toast.makeText(this, "원격 .p12 자동 갱신 URL을 먼저 입력해 주세요.", Toast.LENGTH_LONG).show()
            }
            return
        }
        btnSyncCert.isEnabled = false
        if (force) {
            txtTlsStatus.text = "원격 인증서 확인/다운로드 중..."
            txtTlsStatus.setTextColor(0xFF60A5FA.toInt())
        }
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                TlsCertManager.syncRemoteCert(applicationContext, force = force)
            }
            btnSyncCert.isEnabled = true
            updateTlsUi()
            renderUrls()
            when (result.status) {
                TlsCertManager.SyncStatus.UPDATED -> {
                    val extra = if (TesdeckForegroundService.state.value.running) " (서버 재시작 시 적용)" else ""
                    Toast.makeText(this@MainActivity, "${result.message}$extra", Toast.LENGTH_LONG).show()
                }
                TlsCertManager.SyncStatus.UP_TO_DATE -> {
                    if (force) {
                        Toast.makeText(this@MainActivity, result.message, Toast.LENGTH_SHORT).show()
                    }
                }
                TlsCertManager.SyncStatus.FAILED, TlsCertManager.SyncStatus.FAILED_KEEP_EXISTING -> {
                    if (force) {
                        Toast.makeText(this@MainActivity, result.message, Toast.LENGTH_LONG).show()
                    }
                }
                TlsCertManager.SyncStatus.SKIPPED_NO_URL -> Unit
            }
        }
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener)
        Shizuku.removeBinderDeadListener(shizukuBinderDeadListener)
        super.onDestroy()
    }

    private fun updateShizukuUi() {
        val alive = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
        if (!alive) {
            txtShizukuStatus.text = "미연결 — Shizuku 앱을 먼저 실행해 주세요"
            txtShizukuStatus.setTextColor(0xFFF59E0B.toInt())
            btnGrantShizuku.visibility = View.GONE
            return
        }
        val granted = try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
        if (granted) {
            txtShizukuStatus.text = "연결됨 (UID 2000 권한 허용)"
            txtShizukuStatus.setTextColor(0xFF22C55E.toInt())
            btnGrantShizuku.visibility = View.GONE
        } else {
            txtShizukuStatus.text = "Shizuku 실행 중 — 권한 승인 필요"
            txtShizukuStatus.setTextColor(0xFF60A5FA.toInt())
            btnGrantShizuku.visibility = View.VISIBLE
        }
    }

    private fun updateTlsUi() {
        val summary = TlsCertManager.inspectInstalledCert(this)
        if (summary.installed) {
            btnClearCert.visibility = View.VISIBLE
            when {
                !summary.valid -> {
                    txtTlsStatus.text = "인증서 오류 (${summary.error ?: "비밀번호 확인 필요"})"
                    txtTlsStatus.setTextColor(0xFFEF4444.toInt())
                }
                summary.isExpired -> {
                    txtTlsStatus.text = "인증서 만료됨 (${summary.expiresAt}) — 원격 갱신 또는 재등록 필요"
                    txtTlsStatus.setTextColor(0xFFEF4444.toInt())
                }
                summary.needsRenewal -> {
                    txtTlsStatus.text = "만료 임박: ${summary.subject} (${summary.expiresAt} · ${summary.daysRemaining}일 남음)"
                    txtTlsStatus.setTextColor(0xFFF59E0B.toInt())
                }
                else -> {
                    txtTlsStatus.text = "인증서 활성: ${summary.subject} (만료: ${summary.expiresAt} · ${summary.daysRemaining}일 남음)"
                    txtTlsStatus.setTextColor(0xFF22C55E.toInt())
                }
            }
        } else {
            txtTlsStatus.text = "미설정 — 무설정 HTTP (WASM) 모드로 동작"
            txtTlsStatus.setTextColor(0xFF98A2B3.toInt())
            btnClearCert.visibility = View.GONE
        }
    }

    private fun requestShizukuPermission() {
        try {
            if (!Shizuku.pingBinder()) {
                Toast.makeText(this, "Shizuku 앱에서 먼저 서비스를 시작해 주세요.", Toast.LENGTH_LONG).show()
                return
            }
            Shizuku.requestPermission(SHIZUKU_REQ_CODE)
        } catch (t: Throwable) {
            Toast.makeText(this, "Shizuku 권한 요청 오류: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun onToggleVpnClicked() {
        val current = TesdeckVpnService.state.value
        if (current.active) {
            TesdeckVpnService.stop(this)
            return
        }
        val ip = editVirtualIp.text.toString().trim().ifEmpty { TesdeckVpnService.DEFAULT_VIRTUAL_IP }
        if (!TesdeckVpnService.isValidPublicStyleIpv4(ip)) {
            Toast.makeText(
                this,
                "사설 IP(10/172.16/192.168)가 아닌 주소(예: 7.7.7.7)를 입력해 주세요.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        TlsCertManager.saveVirtualIp(this, ip)
        pendingVpnIp = ip

        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            vpnConsentLauncher.launch(prepareIntent)
        } else {
            TesdeckVpnService.start(this, ip)
        }
    }

    private fun onToggleServerClicked() {
        val current = TesdeckForegroundService.state.value
        if (current.running || current.starting) {
            TesdeckForegroundService.stop(this)
            return
        }

        if (!Shizuku.pingBinder()) {
            Toast.makeText(this, "Shizuku가 실행 중이 아닙니다.", Toast.LENGTH_LONG).show()
            updateShizukuUi()
            return
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            requestShizukuPermission()
            return
        }

        val preset = presets.getOrElse(spinnerPreset.selectedItemPosition) { presets[0] }
        val port = editPort.text.toString().trim().toIntOrNull()?.coerceIn(1024, 65535) ?: 8080
        val tlsPort = editTlsPort.text.toString().trim().toIntOrNull()?.coerceIn(1024, 65535) ?: 8443
        saveTlsInputsFromUi()

        val cfg = TesdeckForegroundService.ServerConfig(
            port = port,
            tlsPort = tlsPort,
            width = preset.width,
            height = preset.height,
            dpi = preset.dpi,
            fps = preset.fps,
            bitrate = preset.bitrate,
            mirror = switchMirror.isChecked,
            decor = switchDecor.isChecked
        )
        TesdeckForegroundService.start(this, cfg)
    }

    private fun renderServiceState(state: TesdeckForegroundService.ServiceState) {
        txtServerStatus.text = state.statusMessage
        txtServerStatus.setTextColor(
            when {
                state.running -> 0xFF22C55E.toInt()
                state.starting -> 0xFF60A5FA.toInt()
                state.lastError != null -> 0xFFEF4444.toInt()
                else -> 0xFF98A2B3.toInt()
            }
        )

        if (state.lastError != null) {
            txtError.visibility = View.VISIBLE
            txtError.text = state.lastError
        } else {
            txtError.visibility = View.GONE
        }

        btnToggleServer.text = when {
            state.starting -> "시작 중..."
            state.running -> "tesdeck 중지"
            else -> "tesdeck 시작"
        }
        btnToggleServer.isEnabled = !state.starting
        renderUrls()
    }

    private fun renderVpnState(vpn: TesdeckVpnService.VpnState) {
        if (vpn.active) {
            txtVpnStatus.text = "활성화됨 (${vpn.virtualIp}/32 → 로컬 서버)"
            txtVpnStatus.setTextColor(0xFF22C55E.toInt())
            btnToggleVpn.text = "로컬 VPN 끄기"
            editVirtualIp.isEnabled = false
        } else {
            txtVpnStatus.text = "꺼짐 (테슬라 핫스팟 실차 접속 시 켜세요)"
            txtVpnStatus.setTextColor(0xFF98A2B3.toInt())
            btnToggleVpn.text = "로컬 VPN 켜기"
            editVirtualIp.isEnabled = true
        }
        if (vpn.error != null) {
            txtVpnError.visibility = View.VISIBLE
            txtVpnError.text = vpn.error
        } else {
            txtVpnError.visibility = View.GONE
        }
        renderUrls()
    }

    private fun renderUrls() {
        val srv = TesdeckForegroundService.state.value
        val vpn = TesdeckVpnService.state.value
        val port = srv.port
        val tlsPort = if (srv.tlsActive) srv.tlsPort else TlsCertManager.getTlsPort(this)
        val domain = TlsCertManager.getTlsDomain(this)
        val hasCert = TlsCertManager.readCertBytes(this) != null

        val lines = mutableListOf<String>()
        var preferred: String? = null

        if (vpn.active) {
            if (hasCert && domain.isNotBlank()) {
                val u = "https://$domain:$tlsPort"
                lines.add("Tesla HTTPS (WebCodecs): $u")
                preferred = u
            }
            val httpTesla = "http://${vpn.virtualIp}:$port"
            lines.add("Tesla HTTP (WASM): $httpTesla")
            if (preferred == null) preferred = httpTesla
        }

        val endpoints = NetworkUtils.discoverIpv4Endpoints()
        for (ep in endpoints) {
            if (vpn.active && ep.ip == vpn.virtualIp) continue
            val u = "http://${ep.ip}:$port"
            lines.add("${ep.label}: $u")
            if (preferred == null) preferred = u
        }

        if (srv.tlsActive && domain.isNotBlank() && !vpn.active) {
            lines.add("HTTPS (TLS): https://$domain:$tlsPort")
        }
        lines.add("ADB Local: http://localhost:$port")

        txtUrls.text = lines.joinToString("\n")
        primaryCopyUrl = preferred ?: "http://localhost:$port"
    }

    private fun copyPrimaryUrl() {
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("tesdeck_url", primaryCopyUrl))
        Toast.makeText(this, "주소 복사됨: $primaryCopyUrl", Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val SHIZUKU_REQ_CODE = 2001
    }
}
