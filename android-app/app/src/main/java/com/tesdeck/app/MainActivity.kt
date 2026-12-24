package com.tesdeck.app

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

    // Built-in Wireless ADB & Developer Options Wizard controls
    private lateinit var txtPrivilegeStatus: TextView
    private lateinit var btnToggleWizard: Button
    private lateinit var layoutAdbWizard: LinearLayout
    private lateinit var txtStepDev: TextView
    private lateinit var txtStepDevHint: TextView
    private lateinit var txtStepWireless: TextView
    private lateinit var txtStepPair: TextView
    private lateinit var txtPairingLive: TextView
    private lateinit var btnOpenSettingsStep: Button
    private lateinit var btnStartPairing: Button
    private lateinit var btnManualPair: Button
    private lateinit var btnTestAdb: Button

    // Server status & controls
    private lateinit var txtServerStatus: TextView
    private lateinit var txtUrls: TextView
    private lateinit var btnCopyUrl: Button
    private lateinit var txtError: TextView
    private lateinit var btnToggleServer: Button
    private lateinit var spinnerPreset: Spinner
    private lateinit var editPort: EditText
    private lateinit var switchMirror: MaterialSwitch
    private lateinit var switchDecor: MaterialSwitch

    // Phase 3: Local VPN controls & Advanced section
    private lateinit var btnToggleAdvanced: Button
    private lateinit var layoutAdvancedSettings: LinearLayout
    private lateinit var txtVpnStatus: TextView
    private lateinit var txtVpnError: TextView
    private lateinit var editVirtualIp: EditText
    private lateinit var btnToggleVpn: Button

    // Phase 4: Car Bluetooth Automation controls
    private lateinit var switchCarAuto: MaterialSwitch
    private lateinit var txtCarBtDevice: TextView
    private lateinit var btnPickCarBt: Button
    private lateinit var switchCarWifiOff: MaterialSwitch
    private lateinit var switchCarDataOn: MaterialSwitch
    private lateinit var switchCarHotspotOn: MaterialSwitch
    private lateinit var switchCarVpnOn: MaterialSwitch
    private lateinit var txtCarBgStatus: TextView
    private lateinit var btnBatteryExempt: Button
    private lateinit var txtCarStandbyStatus: TextView
    private lateinit var txtCarLastStatus: TextView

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
    private var pendingStartConfig: TesdeckForegroundService.ServerConfig? = null
    private var selectedCarBtAddress: String = ""
    private var selectedCarBtName: String = ""
    private var bindingCarUi: Boolean = false
    private var advancedExpanded: Boolean = false

    @Volatile
    private var builtinAdbConnected: Boolean = false
    private var wizardManuallyExpanded: Boolean = false

    private val settingsObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            refreshPrivilegeUi(probeAdb = true)
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional notification permission */ }

    private val btPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            showCarBluetoothPicker()
        } else {
            Toast.makeText(this, "차량 블루투스 기기를 선택하려면 '근처 기기' 권한이 필요합니다.", Toast.LENGTH_LONG).show()
        }
    }

    private val vpnConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val pendingCfg = pendingStartConfig
        pendingStartConfig = null
        if (pendingCfg != null) {
            if (result.resultCode == Activity.RESULT_OK) {
                TesdeckForegroundService.start(this, pendingCfg.copy(enableLocalVpn = true))
            } else {
                Toast.makeText(this, "로컬 VPN 권한이 거부되어 서버만 시작합니다.", Toast.LENGTH_LONG).show()
                TesdeckForegroundService.start(this, pendingCfg.copy(enableLocalVpn = false))
            }
            return@registerForActivityResult
        }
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
            Toast.makeText(
                this,
                "인증서 등록 완료 (만료: ${summary.expiresAt}, ${summary.daysRemaining}일 남음)",
                Toast.LENGTH_LONG
            ).show()
        } catch (t: Throwable) {
            Toast.makeText(this, "인증서 로드 실패: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        txtPrivilegeStatus = findViewById(R.id.txt_privilege_status)
        btnToggleWizard = findViewById(R.id.btn_toggle_wizard)
        layoutAdbWizard = findViewById(R.id.layout_adb_wizard)
        txtStepDev = findViewById(R.id.txt_step_dev)
        txtStepDevHint = findViewById(R.id.txt_step_dev_hint)
        txtStepWireless = findViewById(R.id.txt_step_wireless)
        txtStepPair = findViewById(R.id.txt_step_pair)
        txtPairingLive = findViewById(R.id.txt_pairing_live)
        btnOpenSettingsStep = findViewById(R.id.btn_open_settings_step)
        btnStartPairing = findViewById(R.id.btn_start_pairing)
        btnManualPair = findViewById(R.id.btn_manual_pair)
        btnTestAdb = findViewById(R.id.btn_test_adb)

        txtServerStatus = findViewById(R.id.txt_server_status)
        txtUrls = findViewById(R.id.txt_urls)
        btnCopyUrl = findViewById(R.id.btn_copy_url)
        txtError = findViewById(R.id.txt_error)
        btnToggleServer = findViewById(R.id.btn_toggle_server)
        spinnerPreset = findViewById(R.id.spinner_preset)
        editPort = findViewById(R.id.edit_port)
        switchMirror = findViewById(R.id.switch_mirror)
        switchDecor = findViewById(R.id.switch_decor)

        btnToggleAdvanced = findViewById(R.id.btn_toggle_advanced)
        layoutAdvancedSettings = findViewById(R.id.layout_advanced_settings)
        txtVpnStatus = findViewById(R.id.txt_vpn_status)
        txtVpnError = findViewById(R.id.txt_vpn_error)
        editVirtualIp = findViewById(R.id.edit_virtual_ip)
        btnToggleVpn = findViewById(R.id.btn_toggle_vpn)

        switchCarAuto = findViewById(R.id.switch_car_auto)
        txtCarBtDevice = findViewById(R.id.txt_car_bt_device)
        btnPickCarBt = findViewById(R.id.btn_pick_car_bt)
        switchCarWifiOff = findViewById(R.id.switch_car_wifi_off)
        switchCarDataOn = findViewById(R.id.switch_car_data_on)
        switchCarHotspotOn = findViewById(R.id.switch_car_hotspot_on)
        switchCarVpnOn = findViewById(R.id.switch_car_vpn_on)
        txtCarBgStatus = findViewById(R.id.txt_car_bg_status)
        btnBatteryExempt = findViewById(R.id.btn_battery_exempt)
        txtCarStandbyStatus = findViewById(R.id.txt_car_standby_status)
        txtCarLastStatus = findViewById(R.id.txt_car_last_status)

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
        val savedPresetIdx = CarAutoConfig.loadLastPresetIndex(this).coerceIn(0, presets.lastIndex)
        spinnerPreset.setSelection(savedPresetIdx)

        // Restore persisted Phase 3 & Phase 4 settings
        editVirtualIp.setText(TlsCertManager.getVirtualIp(this))
        editTlsDomain.setText(TlsCertManager.getTlsDomain(this))
        editTlsCertUrl.setText(TlsCertManager.getTlsCertUrl(this))
        editTlsCertToken.setText(TlsCertManager.getTlsCertToken(this))
        editTlsPort.setText(TlsCertManager.getTlsPort(this).toString())
        editTlsPassword.setText(TlsCertManager.getTlsPassword(this))
        restoreCarAutoUi()

        btnToggleWizard.setOnClickListener {
            wizardManuallyExpanded = !wizardManuallyExpanded
            refreshPrivilegeUi(probeAdb = false)
        }
        btnOpenSettingsStep.setOnClickListener { openAppropriateSettingsScreen() }
        btnStartPairing.setOnClickListener { onStartPairingClicked() }
        btnManualPair.setOnClickListener { showManualPairDialog() }
        btnTestAdb.setOnClickListener { probeBuiltinAdb(showToast = true) }

        btnCopyUrl.setOnClickListener { copyPrimaryUrl() }
        btnToggleServer.setOnClickListener { onToggleServerClicked() }
        btnToggleVpn.setOnClickListener { onToggleVpnClicked() }
        btnToggleAdvanced.setOnClickListener {
            advancedExpanded = !advancedExpanded
            layoutAdvancedSettings.visibility = if (advancedExpanded) View.VISIBLE else View.GONE
            btnToggleAdvanced.text = if (advancedExpanded) {
                "고급 설정 접기 ▴"
            } else {
                "고급 설정 펼치기 (해상도 · 로컬 VPN · HTTPS) ▾"
            }
        }

        btnPickCarBt.setOnClickListener { onPickCarBluetoothClicked() }
        btnBatteryExempt.setOnClickListener { requestBatteryOptimizationExemption() }
        val carSwitchListener = { _: View, _: Boolean ->
            if (!bindingCarUi) saveCarAutoFromUi()
        }
        switchCarAuto.setOnCheckedChangeListener { _, checked ->
            if (bindingCarUi) return@setOnCheckedChangeListener
            if (checked && selectedCarBtAddress.isBlank()) {
                Toast.makeText(this, "먼저 연동할 차량 블루투스 기기를 선택해 주세요.", Toast.LENGTH_SHORT).show()
                bindingCarUi = true
                switchCarAuto.isChecked = false
                bindingCarUi = false
                onPickCarBluetoothClicked()
                return@setOnCheckedChangeListener
            }
            if (checked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED
            ) {
                btPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (checked && !isIgnoringBatteryOptimizations()) {
                requestBatteryOptimizationExemption()
            }
            saveCarAutoFromUi()
        }
        switchCarWifiOff.setOnCheckedChangeListener(carSwitchListener)
        switchCarDataOn.setOnCheckedChangeListener(carSwitchListener)
        switchCarHotspotOn.setOnCheckedChangeListener(carSwitchListener)
        switchCarVpnOn.setOnCheckedChangeListener(carSwitchListener)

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

        try {
            contentResolver.registerContentObserver(
                Settings.Global.getUriFor(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED),
                false,
                settingsObserver
            )
            contentResolver.registerContentObserver(
                Settings.Global.getUriFor("adb_wifi_enabled"),
                false,
                settingsObserver
            )
        } catch (_: Throwable) {
        }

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
                launch {
                    AdbPairingService.state.collect { pairing ->
                        renderPairingState(pairing)
                    }
                }
            }
        }

        // Reconcile if detached daemon is already running on loopback
        lifecycleScope.launch(Dispatchers.IO) {
            TesdeckForegroundService.syncRunningDaemonState(applicationContext)
        }

        // Check remote TLS certificate expiry on startup and auto-renew if needed
        if (TlsCertManager.getTlsCertUrl(this).isNotBlank()) {
            triggerRemoteCertSync(force = false)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPrivilegeUi(probeAdb = true)
        refreshCarAutoStatusUi()
        updateTlsUi()
        renderUrls()
    }

    override fun onDestroy() {
        try {
            contentResolver.unregisterContentObserver(settingsObserver)
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    private fun restoreCarAutoUi() {
        bindingCarUi = true
        val cfg = CarAutoConfig.load(this)
        selectedCarBtAddress = cfg.btAddress
        selectedCarBtName = cfg.btName
        switchCarAuto.isChecked = cfg.enabled
        switchCarWifiOff.isChecked = cfg.disableWifiOnConnect
        switchCarDataOn.isChecked = cfg.enableDataOnConnect
        switchCarHotspotOn.isChecked = cfg.enableHotspotOnConnect
        switchCarVpnOn.isChecked = cfg.enableVpnOnConnect
        updateCarBtLabel()
        bindingCarUi = false
    }

    private fun updateCarBtLabel() {
        txtCarBtDevice.text = if (selectedCarBtAddress.isNotBlank()) {
            val label = selectedCarBtName.ifBlank { selectedCarBtAddress }
            "선택된 차량: $label"
        } else {
            "선택된 차량: 없음"
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(PowerManager::class.java) ?: return false
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun requestBatteryOptimizationExemption() {
        if (isIgnoringBatteryOptimizations()) {
            Toast.makeText(this, "이미 배터리 최적화 제외(제한 없음)가 허용되어 있습니다.", Toast.LENGTH_SHORT).show()
            refreshCarAutoStatusUi()
            return
        }
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Throwable) {
                Toast.makeText(this, "설정 › 애플리케이션 › tesdeck › 배터리에서 '제한 없음'으로 설정해 주세요.", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun refreshCarAutoStatusUi() {
        val bgExempt = isIgnoringBatteryOptimizations()
        if (bgExempt) {
            txtCarBgStatus.text = "✅ 백그라운드 실행: 허용됨 (절전 제외)"
            txtCarBgStatus.setTextColor(0xFF22C55E.toInt())
            btnBatteryExempt.visibility = View.GONE
        } else {
            txtCarBgStatus.text = "⚠️ 백그라운드 절전 제외 필요 (미허용 시 자동 시작 차단)"
            txtCarBgStatus.setTextColor(0xFFF59E0B.toInt())
            btnBatteryExempt.visibility = View.VISIBLE
        }

        val last = CarAutoConfig.getLastAutoStatus(this)
        if (last.isNotBlank()) {
            txtCarLastStatus.visibility = View.VISIBLE
            txtCarLastStatus.text = "최근 자동화: $last"
        } else {
            txtCarLastStatus.visibility = View.GONE
        }

        lifecycleScope.launch {
            val standbyAlive = withContext(Dispatchers.IO) {
                TesdeckAdbManager.isStandbyDaemonAlive(applicationContext)
            }
            if (standbyAlive) {
                txtCarStandbyStatus.text = "✅ 오프라인 자동 시작 대기 중 (Wi-Fi 없이도 승차 자동화 가능)"
                txtCarStandbyStatus.setTextColor(0xFF22C55E.toInt())
            } else {
                txtCarStandbyStatus.text = "ℹ️ Wi-Fi 연결 상태에서 'tesdeck 시작'을 1회 실행하면 이후 오프라인 자동 시작이 활성화됩니다"
                txtCarStandbyStatus.setTextColor(0xFF98A2B3.toInt())
            }
        }
    }

    private fun saveCarAutoFromUi() {
        CarAutoConfig.save(
            this,
            CarAutoConfig.Config(
                enabled = switchCarAuto.isChecked,
                btAddress = selectedCarBtAddress,
                btName = selectedCarBtName,
                disableWifiOnConnect = switchCarWifiOff.isChecked,
                enableDataOnConnect = switchCarDataOn.isChecked,
                enableHotspotOnConnect = switchCarHotspotOn.isChecked,
                enableVpnOnConnect = switchCarVpnOn.isChecked,
                restoreWifiOnDisconnect = switchCarWifiOff.isChecked,
                disconnectDelaySec = 10
            )
        )
    }

    private fun onPickCarBluetoothClicked() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED
        ) {
            btPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            return
        }
        showCarBluetoothPicker()
    }

    private fun showCarBluetoothPicker() {
        val btManager = getSystemService(BluetoothManager::class.java)
        val adapter = btManager?.adapter
        if (adapter == null) {
            Toast.makeText(this, "이 기기에서 블루투스를 사용할 수 없습니다.", Toast.LENGTH_SHORT).show()
            return
        }
        val bonded = try {
            adapter.bondedDevices?.toList().orEmpty()
        } catch (_: SecurityException) {
            Toast.makeText(this, "블루투스 권한이 필요합니다.", Toast.LENGTH_SHORT).show()
            return
        }
        if (bonded.isEmpty()) {
            Toast.makeText(this, "페어링된 블루투스 기기가 없습니다. 먼저 차량과 블루투스를 페어링해 주세요.", Toast.LENGTH_LONG).show()
            return
        }
        val sorted = bonded.sortedBy {
            val name = try { it.name } catch (_: SecurityException) { null } ?: it.address
            val isTesla = name.contains("tesla", ignoreCase = true) || name.contains("model", ignoreCase = true)
            (if (isTesla) "0_" else "1_") + name.lowercase()
        }
        val labels = sorted.map { dev ->
            val name = try { dev.name } catch (_: SecurityException) { null } ?: "이름 없음"
            "$name (${dev.address})"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("연동할 차량 블루투스 선택")
            .setItems(labels) { _, which ->
                val chosen = sorted[which]
                selectedCarBtAddress = chosen.address
                selectedCarBtName = try { chosen.name } catch (_: SecurityException) { null } ?: chosen.address
                updateCarBtLabel()
                bindingCarUi = true
                switchCarAuto.isChecked = true
                bindingCarUi = false
                saveCarAutoFromUi()
                if (!isIgnoringBatteryOptimizations()) {
                    requestBatteryOptimizationExemption()
                }
                Toast.makeText(this, "차량 연동 설정됨: $selectedCarBtName", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun refreshPrivilegeUi(probeAdb: Boolean) {
        val devEnabled = TesdeckAdbManager.isDeveloperOptionsEnabled(this)
        val wirelessEnabled = TesdeckAdbManager.isWirelessDebuggingEnabled(this)
        val pairedBefore = TesdeckAdbManager.isPairedBefore(this)

        txtStepDev.text = if (devEnabled) "1. 개발자 옵션: ✅ 켜짐" else "1. 개발자 옵션: ⬜ 미활성"
        txtStepDev.setTextColor(if (devEnabled) 0xFF22C55E.toInt() else 0xFFF59E0B.toInt())
        txtStepDevHint.visibility = if (devEnabled) View.GONE else View.VISIBLE

        txtStepWireless.text = if (wirelessEnabled) {
            "2. 무선 디버깅: ✅ 켜짐"
        } else {
            "2. 무선 디버깅: ⬜ 꺼짐 (Wi-Fi 연결 후 켜기)"
        }
        txtStepWireless.setTextColor(if (wirelessEnabled) 0xFF22C55E.toInt() else 0xFFCBD5E1.toInt())

        txtStepPair.text = when {
            builtinAdbConnected -> "3. 기기 페어링: ✅ 연결됨"
            pairedBefore -> "3. 기기 페어링: ✅ 페어링 기록 있음 (자동 연결 대기)"
            else -> "3. 기기 페어링: ⬜ 최초 1회 6자리 코드 입력 필요"
        }
        txtStepPair.setTextColor(if (builtinAdbConnected || pairedBefore) 0xFF22C55E.toInt() else 0xFFCBD5E1.toInt())

        btnOpenSettingsStep.text = if (devEnabled) "개발자 옵션 열기" else "휴대전화 정보 열기"

        val ready = builtinAdbConnected || (devEnabled && wirelessEnabled && pairedBefore)

        // Collapse wizard automatically once pairing/connection is ready; allow manual expand via '재설정'
        if (ready && !wizardManuallyExpanded) {
            layoutAdbWizard.visibility = View.GONE
            btnToggleWizard.visibility = View.VISIBLE
            btnToggleWizard.text = "재설정"
        } else {
            layoutAdbWizard.visibility = View.VISIBLE
            btnToggleWizard.visibility = if (ready) View.VISIBLE else View.GONE
            btnToggleWizard.text = "접기"
        }

        // Progressive step disclosure: show only the actionable button for the current step
        when {
            !devEnabled || !wirelessEnabled -> {
                btnOpenSettingsStep.visibility = View.VISIBLE
                btnStartPairing.visibility = View.GONE
                btnManualPair.visibility = View.GONE
            }
            builtinAdbConnected -> {
                btnOpenSettingsStep.visibility = View.VISIBLE
                btnStartPairing.visibility = View.GONE
                btnManualPair.visibility = View.VISIBLE
                btnManualPair.text = "다시 페어링"
            }
            pairedBefore -> {
                btnOpenSettingsStep.visibility = View.VISIBLE
                btnStartPairing.visibility = View.VISIBLE
                btnStartPairing.text = "다시 페어링"
                btnManualPair.visibility = View.VISIBLE
                btnManualPair.text = "포트/코드 직접 입력"
            }
            else -> {
                btnOpenSettingsStep.visibility = View.VISIBLE
                btnStartPairing.visibility = View.VISIBLE
                btnStartPairing.text = "무선 페어링 시작"
                btnManualPair.visibility = View.VISIBLE
                btnManualPair.text = "포트/코드 직접 입력"
            }
        }

        when {
            builtinAdbConnected -> {
                txtPrivilegeStatus.text = "✅ 준비 완료 — 기기 연결됨"
                txtPrivilegeStatus.setTextColor(0xFF22C55E.toInt())
            }
            devEnabled && wirelessEnabled && pairedBefore -> {
                txtPrivilegeStatus.text = "✅ 준비 완료 — 바로 'tesdeck 시작'을 누르세요"
                txtPrivilegeStatus.setTextColor(0xFF22C55E.toInt())
            }
            !devEnabled -> {
                txtPrivilegeStatus.text = "1단계: 개발자 옵션을 먼저 켜주세요"
                txtPrivilegeStatus.setTextColor(0xFFF59E0B.toInt())
            }
            !wirelessEnabled -> {
                txtPrivilegeStatus.text = "2단계: 개발자 옵션에서 '무선 디버깅'을 켜주세요"
                txtPrivilegeStatus.setTextColor(0xFFF59E0B.toInt())
            }
            else -> {
                txtPrivilegeStatus.text = "3단계: '무선 페어링 시작'으로 최초 1회 페어링해 주세요"
                txtPrivilegeStatus.setTextColor(0xFF60A5FA.toInt())
            }
        }

        if (probeAdb && (wirelessEnabled || pairedBefore)) {
            probeBuiltinAdb(showToast = false)
        }
    }

    private fun probeBuiltinAdb(showToast: Boolean) {
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                try {
                    TesdeckAdbManager.ensureConnected(applicationContext, 2500L)
                } catch (t: Throwable) {
                    android.util.Log.w("tesdeck", "probeBuiltinAdb failed", t)
                    false
                }
            }
            builtinAdbConnected = ok
            refreshPrivilegeUi(probeAdb = false)
            if (showToast) {
                Toast.makeText(
                    this@MainActivity,
                    if (ok) "무선 디버깅 연결 확인됨!" else "미연결 — 무선 디버깅 ON 및 페어링을 확인해 주세요.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun openAppropriateSettingsScreen() {
        val devEnabled = TesdeckAdbManager.isDeveloperOptionsEnabled(this)
        val intent = if (devEnabled) {
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
        } else {
            Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)
        }
        try {
            startActivity(intent)
        } catch (_: Throwable) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun onStartPairingClicked() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Toast.makeText(this, "페어링 코드 입력 알림을 위해 알림 권한을 허용해 주세요.", Toast.LENGTH_LONG).show()
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        AdbPairingService.start(this)
        Toast.makeText(
            this,
            "개발자 옵션 → 무선 디버깅 → '페어링 코드로 기기 페어링'을 누르면 상단 알림에 입력창이 뜹니다.",
            Toast.LENGTH_LONG
        ).show()
        openAppropriateSettingsScreen()
    }

    private fun renderPairingState(pairing: AdbPairingService.PairingState) {
        when {
            pairing.pairedSuccess -> {
                wizardManuallyExpanded = false
                txtPairingLive.visibility = View.VISIBLE
                txtPairingLive.text = "✅ ${pairing.statusMessage}"
                txtPairingLive.setTextColor(0xFF22C55E.toInt())
                probeBuiltinAdb(showToast = false)
            }
            pairing.lastError != null -> {
                txtPairingLive.visibility = View.VISIBLE
                txtPairingLive.text = "⚠️ ${pairing.lastError}"
                txtPairingLive.setTextColor(0xFFEF4444.toInt())
            }
            pairing.active -> {
                txtPairingLive.visibility = View.VISIBLE
                txtPairingLive.text = "🔎 ${pairing.statusMessage}"
                txtPairingLive.setTextColor(0xFF60A5FA.toInt())
            }
            else -> {
                txtPairingLive.visibility = View.GONE
            }
        }
    }

    private fun showManualPairDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val editPairPort = EditText(this).apply {
            hint = "페어링 포트 (예: 37123)"
            inputType = InputType.TYPE_CLASS_NUMBER
            val discovered = AdbPairingService.state.value.discoveredPort
            if (discovered > 0) setText(discovered.toString())
        }
        val editPairCode = EditText(this).apply {
            hint = "6자리 페어링 코드"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        container.addView(editPairPort)
        container.addView(editPairCode)

        AlertDialog.Builder(this)
            .setTitle("무선 디버깅 수동 페어링")
            .setMessage("설정 › 개발자 옵션 › 무선 디버깅 › '페어링 코드로 기기 페어링'에 표시된 포트와 6자리 코드를 입력하세요.")
            .setView(container)
            .setPositiveButton("페어링") { _, _ ->
                val port = editPairPort.text.toString().trim().toIntOrNull()
                val code = editPairCode.text.toString().trim()
                if (port == null || port !in 1..65535 || code.length < 6) {
                    Toast.makeText(this, "포트 번호와 6자리 코드를 정확히 입력해 주세요.", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val host = AdbPairingService.state.value.discoveredHost.ifBlank { "127.0.0.1" }
                lifecycleScope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            val ok = TesdeckAdbManager.pairDevice(applicationContext, host, port, code)
                            if (ok) TesdeckAdbManager.ensureConnected(applicationContext, 3000L)
                            ok
                        }
                    }
                    result.onSuccess { ok ->
                        if (ok) {
                            AdbPairingService.stop(this@MainActivity)
                            wizardManuallyExpanded = false
                            probeBuiltinAdb(showToast = false)
                            Toast.makeText(this@MainActivity, "페어링 성공! 이제 tesdeck을 시작할 수 있습니다.", Toast.LENGTH_LONG).show()
                        } else {
                            Toast.makeText(this@MainActivity, "페어링 실패 — 코드와 포트를 다시 확인해 주세요.", Toast.LENGTH_LONG).show()
                        }
                    }.onFailure { err ->
                        Toast.makeText(this@MainActivity, "페어링 오류: ${err.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton("취소", null)
            .show()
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

        val presetIdx = spinnerPreset.selectedItemPosition.coerceIn(0, presets.lastIndex)
        val preset = presets[presetIdx]
        val port = editPort.text.toString().trim().toIntOrNull()?.coerceIn(1024, 65535) ?: 8080
        val tlsPort = editTlsPort.text.toString().trim().toIntOrNull()?.coerceIn(1024, 65535) ?: 8443
        val ip = editVirtualIp.text.toString().trim().ifEmpty { TesdeckVpnService.DEFAULT_VIRTUAL_IP }
        if (TesdeckVpnService.isValidPublicStyleIpv4(ip)) {
            TlsCertManager.saveVirtualIp(this, ip)
            pendingVpnIp = ip
        }
        saveTlsInputsFromUi()

        val wantVpn = switchCarVpnOn.isChecked
        val cfg = TesdeckForegroundService.ServerConfig(
            port = port,
            tlsPort = tlsPort,
            width = preset.width,
            height = preset.height,
            dpi = preset.dpi,
            fps = preset.fps,
            bitrate = preset.bitrate,
            mirror = switchMirror.isChecked,
            decor = switchDecor.isChecked,
            enableLocalVpn = wantVpn
        )
        CarAutoConfig.saveLastServerConfig(this, presetIdx, cfg)

        if (wantVpn && !TesdeckVpnService.state.value.active) {
            val prepareIntent = VpnService.prepare(this)
            if (prepareIntent != null) {
                pendingStartConfig = cfg
                vpnConsentLauncher.launch(prepareIntent)
                return
            }
        }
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
        refreshCarAutoStatusUi()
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
        lines.add("Local: http://localhost:$port")

        txtUrls.text = lines.joinToString("\n")
        primaryCopyUrl = preferred ?: "http://localhost:$port"
    }

    private fun copyPrimaryUrl() {
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("tesdeck_url", primaryCopyUrl))
        Toast.makeText(this, "주소 복사됨: $primaryCopyUrl", Toast.LENGTH_SHORT).show()
    }
}
