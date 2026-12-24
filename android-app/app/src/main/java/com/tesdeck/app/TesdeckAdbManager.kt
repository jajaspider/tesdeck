package com.tesdeck.app

import android.content.Context
import android.provider.Settings
import android.util.Base64
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import org.json.JSONObject
import android.sun.security.x509.AlgorithmId
import android.sun.security.x509.CertificateAlgorithmId
import android.sun.security.x509.CertificateExtensions
import android.sun.security.x509.CertificateIssuerName
import android.sun.security.x509.CertificateSerialNumber
import android.sun.security.x509.CertificateSubjectName
import android.sun.security.x509.CertificateValidity
import android.sun.security.x509.CertificateVersion
import android.sun.security.x509.CertificateX509Key
import android.sun.security.x509.KeyIdentifier
import android.sun.security.x509.PrivateKeyUsageExtension
import android.sun.security.x509.SubjectKeyIdentifierExtension
import android.sun.security.x509.X500Name
import android.sun.security.x509.X509CertImpl
import android.sun.security.x509.X509CertInfo
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.Random
import java.util.concurrent.TimeUnit

/**
 * Built-in Android 11+ Wireless ADB pairing & client manager.
 * Allows tesdeck to launch its own UID 2000 (shell) VirtualDisplay daemon directly via
 * Wireless Debugging as a self-contained single app.
 */
class TesdeckAdbManager private constructor(appContext: Context) : AbsAdbConnectionManager() {

    private val privateKey: PrivateKey
    private val certificate: Certificate

    init {
        api = android.os.Build.VERSION.SDK_INT
        setTimeout(10, TimeUnit.SECONDS)

        val keyFile = File(appContext.filesDir, PRIVATE_KEY_FILE)
        val certFile = File(appContext.filesDir, CERT_FILE)
        val loaded = loadOrCreateKeyPair(keyFile, certFile)
        privateKey = loaded.first
        certificate = loaded.second
    }

    override fun getPrivateKey(): PrivateKey = privateKey

    override fun getCertificate(): Certificate = certificate

    override fun getDeviceName(): String = "tesdeck"

    companion object {
        private const val PRIVATE_KEY_FILE = "adb_client.pk8"
        private const val CERT_FILE = "adb_client.der"

        private const val PREFS_NAME = "tesdeck_prefs"
        private const val KEY_ADB_PAIRED = "adb_paired_ok"
        private const val KEY_CONTROL_TOKEN = "adb_control_token"
        private const val KEY_ACTIVE_PORT = "adb_active_port"
        const val CONTROL_PORT = 18080

        @Volatile
        private var instance: TesdeckAdbManager? = null

        fun getInstance(context: Context): TesdeckAdbManager {
            val existing = instance
            if (existing != null) return existing
            return synchronized(this) {
                instance ?: TesdeckAdbManager(context.applicationContext).also { instance = it }
            }
        }

        private fun prefs(context: Context) =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        fun isDeveloperOptionsEnabled(context: Context): Boolean =
            try {
                Settings.Global.getInt(
                    context.contentResolver,
                    Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
                    0
                ) == 1
            } catch (_: Throwable) {
                false
            }

        fun isWirelessDebuggingEnabled(context: Context): Boolean =
            try {
                Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0) == 1
            } catch (_: Throwable) {
                false
            }

        fun isPairedBefore(context: Context): Boolean =
            prefs(context).getBoolean(KEY_ADB_PAIRED, false)

        fun markPaired(context: Context, paired: Boolean) {
            prefs(context).edit().putBoolean(KEY_ADB_PAIRED, paired).apply()
        }

        fun saveControlSession(context: Context, port: Int, token: String) {
            prefs(context).edit()
                .putInt(KEY_ACTIVE_PORT, port)
                .putString(KEY_CONTROL_TOKEN, token)
                .apply()
        }

        fun getControlToken(context: Context): String =
            prefs(context).getString(KEY_CONTROL_TOKEN, "") ?: ""

        fun getActivePort(context: Context): Int =
            prefs(context).getInt(KEY_ACTIVE_PORT, 8080)

        fun generateControlToken(): String {
            val bytes = ByteArray(24)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        /**
         * Pairs with the local Android 11+ Wireless Debugging daemon using host, pairing port, and 6-digit code.
         * Must be called on a background thread.
         */
        fun pairDevice(context: Context, host: String, port: Int, pairingCode: String): Boolean {
            val mgr = getInstance(context)
            val ok = mgr.pair(host, port, pairingCode.trim())
            if (ok) {
                markPaired(context, true)
            }
            return ok
        }

        /**
         * Connects to the local ADB daemon via mDNS TLS discovery, mDNS TCP discovery, or 127.0.0.1:5555 fallback.
         * Must be called on a background thread.
         */
        fun ensureConnected(context: Context, timeoutMs: Long = 4500L): Boolean {
            val mgr = getInstance(context)
            if (mgr.isConnected) return true
            try {
                if (mgr.autoConnect(context, timeoutMs)) {
                    markPaired(context, true)
                    return true
                }
            } catch (_: Throwable) {
                // Fall through to localhost:5555 TCP check
            }
            return try {
                if (mgr.connect("127.0.0.1", 5555)) {
                    markPaired(context, true)
                    true
                } else {
                    false
                }
            } catch (_: Throwable) {
                false
            }
        }

        /**
         * Executes a short shell command via the connected ADB daemon (UID 2000).
         */
        fun execShell(context: Context, command: String): String {
            val mgr = getInstance(context)
            if (!mgr.isConnected && !ensureConnected(context)) {
                throw IllegalStateException("무선 디버깅이 연결되어 있지 않습니다.")
            }
            mgr.openStream("shell:$command").use { stream ->
                val baos = ByteArrayOutputStream(1024)
                stream.openInputStream().use { input ->
                    val buf = ByteArray(4096)
                    try {
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            baos.write(buf, 0, n)
                        }
                    } catch (e: java.io.IOException) {
                        // libadb-android's AdbInputStream throws IOException("Stream closed.") on remote EOF
                        if (!stream.isClosed && e.message?.contains("closed", ignoreCase = true) != true) {
                            throw e
                        }
                    }
                }
                return baos.toString(StandardCharsets.UTF_8.name())
            }
        }

        /**
         * Queries the running tesdeck engine over loopback (works even when Wi-Fi / ADB is turned off!).
         */
        fun queryLoopbackInfo(port: Int): String? {
            return try {
                val conn = (URL("http://127.0.0.1:$port/api/info").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 1200
                    readTimeout = 1200
                }
                try {
                    if (conn.responseCode !in 200..299) return null
                    conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                } finally {
                    conn.disconnect()
                }
            } catch (_: Throwable) {
                null
            }
        }

        /**
         * Checks whether the UID 2000 Standby helper process is already alive on 127.0.0.1:18080.
         * When true, tesdeck can resume streaming and toggle Wi-Fi/Data/Hotspot completely offline
         * (no Wi-Fi or Wireless ADB required).
         */
        fun isStandbyDaemonAlive(context: Context): Boolean {
            val token = getControlToken(context)
            if (token.isEmpty()) return false
            return try {
                val conn = (URL("http://127.0.0.1:$CONTROL_PORT/api/status").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 900
                    readTimeout = 900
                    setRequestProperty("X-Tesdeck-Control", token)
                }
                try {
                    if (conn.responseCode !in 200..299) return false
                    val body = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                    if (!body.contains("\"standbyAlive\":true")) return false
                    val obj = JSONObject(body)
                    val daemonApk = obj.optString("apkPath", "")
                    daemonApk.isEmpty() || daemonApk == context.applicationInfo.sourceDir
                } finally {
                    conn.disconnect()
                }
            } catch (_: Throwable) {
                false
            }
        }

        /**
         * Starts/restarts the VirtualDisplay engine inside the already-running UID 2000 Standby daemon
         * via loopback HTTP (works with Wi-Fi OFF / cellular LTE/5G in parking lots).
         */
        fun resumeStandbyEngine(
            context: Context,
            cfg: TesdeckForegroundService.ServerConfig,
            certBytes: ByteArray?,
            certPass: String
        ): String? {
            if (!isStandbyDaemonAlive(context)) return null
            val token = getControlToken(context)
            if (token.isEmpty()) return null
            val payload = JSONObject().apply {
                put("port", cfg.port)
                put("tlsPort", if (certBytes != null && certBytes.isNotEmpty()) cfg.tlsPort else 0)
                if (certBytes != null && certBytes.isNotEmpty()) {
                    put("tlsCertBase64", Base64.encodeToString(certBytes, Base64.NO_WRAP))
                    put("tlsPassword", certPass)
                }
                put("width", cfg.width)
                put("height", cfg.height)
                put("dpi", cfg.dpi)
                put("fps", cfg.fps)
                put("bitrate", cfg.bitrate)
                put("mirror", cfg.mirror)
                put("decor", cfg.decor)
                put("apkPath", context.applicationInfo.sourceDir)
                put("controlToken", token)
            }
            val bodyBytes = payload.toString().toByteArray(StandardCharsets.UTF_8)
            return try {
                val conn = (URL("http://127.0.0.1:$CONTROL_PORT/api/engine/start").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 2000
                    readTimeout = 8000
                    setRequestProperty("X-Tesdeck-Control", token)
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setFixedLengthStreamingMode(bodyBytes.size)
                }
                try {
                    conn.outputStream.use { it.write(bodyBytes) }
                    if (conn.responseCode !in 200..299) return null
                    val resp = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                    if (resp.contains("\"running\":true")) {
                        saveControlSession(context, cfg.port, token)
                        resp
                    } else {
                        null
                    }
                } finally {
                    conn.disconnect()
                }
            } catch (_: Throwable) {
                null
            }
        }

        /**
         * Invokes the running UID 2000 daemon's authenticated loopback /api/device endpoint to toggle
         * Galaxy Wi-Fi / Mobile Data / Mobile Hotspot (works even in Standby and when Wi-Fi / ADB is off!).
         */
        fun applyDeviceNetwork(
            context: Context,
            wifi: String? = null,
            data: String? = null,
            hotspot: String? = null,
            port: Int = getActivePort(context)
        ): String? {
            val token = getControlToken(context)
            if (token.isEmpty()) return null
            val params = mutableListOf<String>()
            if (!wifi.isNullOrBlank()) params.add("wifi=$wifi")
            if (!data.isNullOrBlank()) params.add("data=$data")
            if (!hotspot.isNullOrBlank()) params.add("hotspot=$hotspot")
            if (params.isEmpty()) return null
            val query = params.joinToString("&")

            // Prefer the persistent Standby Control Port (18080), fall back to main engine port
            val urls = listOf(
                "http://127.0.0.1:$CONTROL_PORT/api/device?$query",
                "http://127.0.0.1:$port/api/device?$query"
            )
            for (urlStr in urls) {
                try {
                    val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 2000
                        readTimeout = 9000
                        setRequestProperty("X-Tesdeck-Control", token)
                    }
                    try {
                        if (conn.responseCode in 200..299) {
                            return conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                        }
                    } finally {
                        conn.disconnect()
                    }
                } catch (_: Throwable) {
                }
            }
            return null
        }

        /**
         * Stops VirtualDisplay, MediaCodec, and external HTTP/HTTPS listeners while keeping the
         * lightweight UID 2000 Standby helper alive on 127.0.0.1:18080 (0% CPU) so future offline
         * Bluetooth car connects can start hotspot & streaming without Wi-Fi / Wireless ADB.
         */
        fun standbyDaemon(context: Context, port: Int = getActivePort(context)) {
            val token = getControlToken(context)
            if (token.isNotEmpty()) {
                try {
                    val conn = (URL("http://127.0.0.1:$CONTROL_PORT/api/engine/stop").openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 1500
                        readTimeout = 2000
                        setRequestProperty("X-Tesdeck-Control", token)
                    }
                    try {
                        if (conn.responseCode in 200..299) {
                            return
                        }
                    } finally {
                        conn.disconnect()
                    }
                } catch (_: Throwable) {
                }
            }
            // Fallback for older daemon without Standby control port
            stopDaemon(context, port)
        }

        /**
         * Cleanly kills a running ADB-launched tesdeck daemon completely.
         */
        fun stopDaemon(context: Context, port: Int = getActivePort(context)) {
            val token = getControlToken(context)
            var stoppedViaLoopback = false
            if (token.isNotEmpty()) {
                for (urlStr in listOf(
                    "http://127.0.0.1:$CONTROL_PORT/api/kill",
                    "http://127.0.0.1:$port/api/shutdown"
                )) {
                    try {
                        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                            requestMethod = "POST"
                            connectTimeout = 1200
                            readTimeout = 1200
                            setRequestProperty("X-Tesdeck-Control", token)
                        }
                        try {
                            if (conn.responseCode in 200..299) {
                                stoppedViaLoopback = true
                                break
                            }
                        } finally {
                            conn.disconnect()
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
            if (!stoppedViaLoopback) {
                try {
                    if (ensureConnected(context, 1500L)) {
                        execShell(context, "pkill -f '[c]om.tesdeck.server.ServerMain' || true")
                    }
                } catch (_: Throwable) {
                }
            }
        }

        /**
         * Launches com.tesdeck.server.ServerMain directly from this APK as a detached UID 2000 daemon.
         * Fast-path: if the UID 2000 Standby helper is already alive on 127.0.0.1:18080, resumes
         * immediately via loopback HTTP (works with Wi-Fi OFF / no Wireless ADB!).
         */
        fun launchTesdeckDaemon(
            context: Context,
            cfg: TesdeckForegroundService.ServerConfig,
            certBytes: ByteArray?,
            certPass: String
        ): String {
            // Fast-path: resume already-alive UID 2000 Standby daemon (works offline on cellular!)
            resumeStandbyEngine(context, cfg, certBytes, certPass)?.let { return it }

            if (!ensureConnected(context, 5000L)) {
                throw IllegalStateException(
                    "무선 디버깅에 연결할 수 없습니다. Wi-Fi 연결 상태에서 'tesdeck 시작'을 1회 실행하면 이후 오프라인에서도 자동 시작됩니다."
                )
            }

            // Stop any previous tesdeck engine cleanly
            stopDaemon(context, cfg.port)
            execShell(
                context,
                "pkill -f '[c]om.tesdeck.server.ServerMain' || true; pkill -f '[c]om.tesdeck.app:tesdeck_engine' || true"
            )
            Thread.sleep(200)

            val controlToken = generateControlToken()
            saveControlSession(context, cfg.port, controlToken)

            val apkPath = context.applicationInfo.sourceDir
            val payload = JSONObject().apply {
                put("port", cfg.port)
                put("controlPort", CONTROL_PORT)
                put("tlsPort", if (certBytes != null) cfg.tlsPort else 0)
                if (certBytes != null && certBytes.isNotEmpty()) {
                    put("tlsCertBase64", Base64.encodeToString(certBytes, Base64.NO_WRAP))
                    put("tlsPassword", certPass)
                }
                put("width", cfg.width)
                put("height", cfg.height)
                put("dpi", cfg.dpi)
                put("fps", cfg.fps)
                put("bitrate", cfg.bitrate)
                put("mirror", cfg.mirror)
                put("decor", cfg.decor)
                put("apkPath", apkPath)
                put("controlToken", controlToken)
            }

            val b64Json = Base64.encodeToString(
                payload.toString().toByteArray(StandardCharsets.UTF_8),
                Base64.NO_WRAP
            )
            val b64Path = "/data/local/tmp/.tesdeck_launch.b64"
            val cfgPath = "/data/local/tmp/.tesdeck_launch.json"
            val logPath = "/data/local/tmp/tesdeck-server.log"

            // Write base64 config in small chunks via execShell (avoids ADB OPEN 4KB & PTY canonical buffer limits)
            val chunkSize = 700
            execShell(context, "umask 077; rm -f '$b64Path' '$cfgPath'; : > '$b64Path' && chmod 600 '$b64Path'")
            var offset = 0
            while (offset < b64Json.length) {
                val end = minOf(offset + chunkSize, b64Json.length)
                val chunk = b64Json.substring(offset, end)
                execShell(context, "printf '%s' '$chunk' >> '$b64Path'")
                offset = end
            }

            // Step 1: Decode base64 synchronously and remove temp b64 file
            execShell(
                context,
                "umask 077; base64 -d '$b64Path' > '$cfgPath' && rm -f '$b64Path' && chmod 600 '$cfgPath'"
            )

            // Step 2: Launch detached UID 2000 daemon in its own session (immune to SIGHUP when ADB stream closes)
            val launchCmd = "CLASSPATH='$apkPath' setsid /system/bin/app_process /system/bin " +
                "com.tesdeck.server.ServerMain --config-file '$cfgPath' </dev/null >'$logPath' 2>&1 & sleep 0.2"
            execShell(context, launchCmd)

            // Wait up to 6 seconds for loopback /api/info to respond
            val deadline = System.currentTimeMillis() + 6_000L
            while (System.currentTimeMillis() < deadline) {
                val info = queryLoopbackInfo(cfg.port)
                if (info != null && info.contains("\"running\":true")) {
                    return info
                }
                Thread.sleep(250)
            }

            val tailLog = try {
                execShell(context, "tail -n 12 '$logPath' 2>/dev/null || true").trim()
            } catch (_: Throwable) {
                ""
            }
            throw IllegalStateException(
                if (tailLog.isNotEmpty()) "엔진 기동 실패: $tailLog" else "엔진 기동 시간 초과 (포트 ${cfg.port})"
            )
        }

        private fun loadOrCreateKeyPair(keyFile: File, certFile: File): Pair<PrivateKey, Certificate> {
            if (keyFile.isFile && keyFile.length() > 0 && certFile.isFile && certFile.length() > 0) {
                try {
                    val keySpec = PKCS8EncodedKeySpec(keyFile.readBytes())
                    val priv = KeyFactory.getInstance("RSA").generatePrivate(keySpec)
                    val cert = CertificateFactory.getInstance("X.509")
                        .generateCertificate(ByteArrayInputStream(certFile.readBytes()))
                    return priv to cert
                } catch (_: Throwable) {
                    keyFile.delete()
                    certFile.delete()
                }
            }

            val kpg = KeyPairGenerator.getInstance("RSA")
            kpg.initialize(2048, SecureRandom())
            val kp = kpg.generateKeyPair()

            val subject = "CN=tesdeck"
            val sigAlg = "SHA512withRSA"
            val notBefore = Date(System.currentTimeMillis() - 60_000L)
            val notAfter = Date(System.currentTimeMillis() + TimeUnit.DAYS.toMillis(365L * 25L))

            val extensions = CertificateExtensions().apply {
                set(
                    "SubjectKeyIdentifier",
                    SubjectKeyIdentifierExtension(KeyIdentifier(kp.public).identifier)
                )
                set("PrivateKeyUsage", PrivateKeyUsageExtension(notBefore, notAfter))
            }
            val x500 = X500Name(subject)
            val info = X509CertInfo().apply {
                set("version", CertificateVersion(CertificateVersion.V3))
                set("serialNumber", CertificateSerialNumber(Random().nextInt() and Int.MAX_VALUE))
                set("algorithmID", CertificateAlgorithmId(AlgorithmId.get(sigAlg)))
                set("subject", CertificateSubjectName(x500))
                set("key", CertificateX509Key(kp.public))
                set("validity", CertificateValidity(notBefore, notAfter))
                set("issuer", CertificateIssuerName(x500))
                set("extensions", extensions)
            }
            val certImpl = X509CertImpl(info)
            certImpl.sign(kp.private, sigAlg)
            val certDer = certImpl.encoded

            // Re-parse with standard platform CertificateFactory for full Conscrypt/TLS compatibility
            val stdCert = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(certDer))

            keyFile.writeBytes(kp.private.encoded)
            certFile.writeBytes(certDer)

            return kp.private to stdCert
        }
    }
}
