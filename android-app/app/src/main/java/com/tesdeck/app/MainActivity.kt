package com.tesdeck.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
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
import kotlinx.coroutines.launch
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
        Preset("Balanced (1280×800 · 30fps · 4Mbps)", 1280, 800, 240, 30, 4_000_000),
        Preset("MCU2 Eco (1024×640 · 15fps · 1.5Mbps)", 1024, 640, 200, 15, 1_500_000),
        Preset("MCU3 Crisp (1600×1000 · 60fps · 8Mbps)", 1600, 1000, 280, 60, 8_000_000)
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

    private var primaryCopyUrl: String = "http://localhost:8080"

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

        val adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            presets.map { it.label }
        )
        spinnerPreset.adapter = adapter

        btnGrantShizuku.setOnClickListener { requestShizukuPermission() }
        btnCopyUrl.setOnClickListener { copyPrimaryUrl() }
        btnToggleServer.setOnClickListener { onToggleClicked() }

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
                TesdeckForegroundService.state.collect { state ->
                    renderServiceState(state)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateShizukuUi()
        renderUrls(TesdeckForegroundService.state.value.port)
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

    private fun onToggleClicked() {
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
        val cfg = TesdeckForegroundService.ServerConfig(
            port = port,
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
        renderUrls(state.port)
    }

    private fun renderUrls(port: Int) {
        val endpoints = NetworkUtils.discoverIpv4Endpoints()
        val lines = mutableListOf<String>()
        for (ep in endpoints) {
            lines.add("${ep.label}: http://${ep.ip}:$port")
        }
        lines.add("ADB Local: http://localhost:$port")
        txtUrls.text = lines.joinToString("\n")
        primaryCopyUrl = endpoints.firstOrNull()?.let { "http://${it.ip}:$port" } ?: "http://localhost:$port"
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
