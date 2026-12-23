package com.tesdeck.app

import android.content.Context
import android.net.Uri
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Manages PKCS#12 (.p12 / .pfx) TLS certificates stored in app-private storage (0600)
 * for enabling HTTPS/WSS + WebCodecs hardware decoding in the Tesla browser.
 *
 * Supports:
 * 1. Remote HTTPS auto-renewal: checks certificate expiry on app/server start and downloads
 *    a fresh .p12 from a user-configured HTTPS endpoint (with optional Bearer token) when
 *    missing or within RENEWAL_THRESHOLD_DAYS of expiration.
 * 2. Optional gitignored local-build defaults via BuildConfig.DEFAULT_TLS_*.
 * 3. Manual .p12 file import via Android SAF picker.
 */
object TlsCertManager {
    private const val PREFS_NAME = "tesdeck_prefs"
    private const val KEY_TLS_PASSWORD = "tls_password"
    private const val KEY_TLS_PORT = "tls_port"
    private const val KEY_TLS_DOMAIN = "tls_domain"
    private const val KEY_TLS_CERT_URL = "tls_cert_url"
    private const val KEY_TLS_CERT_TOKEN = "tls_cert_token"
    private const val KEY_VIRTUAL_IP = "virtual_ip"
    private const val CERT_FILE_NAME = "tls_cert.p12"
    private const val MAX_CERT_BYTES = 512 * 1024
    const val RENEWAL_THRESHOLD_DAYS = 15L

    data class CertSummary(
        val installed: Boolean,
        val valid: Boolean = false,
        val subject: String = "",
        val expiresAt: String = "",
        val expiresAtMillis: Long = 0L,
        val daysRemaining: Long = -1L,
        val error: String? = null
    ) {
        val isExpired: Boolean
            get() = installed && valid && daysRemaining <= 0L

        val needsRenewal: Boolean
            get() = !installed || !valid || daysRemaining <= RENEWAL_THRESHOLD_DAYS
    }

    enum class SyncStatus {
        SKIPPED_NO_URL,
        UP_TO_DATE,
        UPDATED,
        FAILED_KEEP_EXISTING,
        FAILED
    }

    data class SyncResult(
        val status: SyncStatus,
        val summary: CertSummary,
        val message: String = ""
    )

    private fun certFile(context: Context): File = File(context.filesDir, CERT_FILE_NAME)

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun saveVirtualIp(context: Context, ip: String) {
        prefs(context).edit().putString(KEY_VIRTUAL_IP, ip.trim()).apply()
    }

    fun getVirtualIp(context: Context): String =
        prefs(context).getString(KEY_VIRTUAL_IP, TesdeckVpnService.DEFAULT_VIRTUAL_IP)
            ?.ifBlank { TesdeckVpnService.DEFAULT_VIRTUAL_IP }
            ?: TesdeckVpnService.DEFAULT_VIRTUAL_IP

    fun saveTlsSettings(
        context: Context,
        domain: String,
        tlsPort: Int,
        password: String,
        certUrl: String = getTlsCertUrl(context),
        certToken: String = getTlsCertToken(context)
    ) {
        prefs(context).edit()
            .putString(KEY_TLS_DOMAIN, domain.trim())
            .putInt(KEY_TLS_PORT, tlsPort.coerceIn(1024, 65535))
            .putString(KEY_TLS_PASSWORD, password)
            .putString(KEY_TLS_CERT_URL, certUrl.trim())
            .putString(KEY_TLS_CERT_TOKEN, certToken.trim())
            .apply()
    }

    fun getTlsDomain(context: Context): String {
        val saved = prefs(context).getString(KEY_TLS_DOMAIN, null)
        return if (!saved.isNullOrBlank()) saved else BuildConfig.DEFAULT_TLS_DOMAIN
    }

    fun getTlsPort(context: Context): Int =
        prefs(context).getInt(KEY_TLS_PORT, BuildConfig.DEFAULT_TLS_PORT)

    fun getTlsPassword(context: Context): String {
        val saved = prefs(context).getString(KEY_TLS_PASSWORD, null)
        return if (!saved.isNullOrEmpty()) saved else BuildConfig.DEFAULT_TLS_PASSWORD
    }

    fun getTlsCertUrl(context: Context): String {
        val saved = prefs(context).getString(KEY_TLS_CERT_URL, null)
        return if (!saved.isNullOrBlank()) saved else BuildConfig.DEFAULT_TLS_CERT_URL
    }

    fun getTlsCertToken(context: Context): String {
        val saved = prefs(context).getString(KEY_TLS_CERT_TOKEN, null)
        return if (!saved.isNullOrBlank()) saved else BuildConfig.DEFAULT_TLS_CERT_TOKEN
    }

    fun readCertBytes(context: Context): ByteArray? {
        val file = certFile(context)
        if (file.isFile && file.length() > 0) {
            return file.readBytes()
        }
        // Optional fallback to gitignored locally bundled asset if present
        return try {
            context.assets.open("tls/bundled.p12").use { it.readBytes() }.takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        }
    }

    fun deleteCert(context: Context) {
        certFile(context).delete()
    }

    /**
     * Imports and validates a PKCS#12 (.p12 / .pfx) file from Android SAF URI.
     * Throws an Exception if the file is invalid or password does not match.
     */
    fun importCert(context: Context, uri: Uri, password: String): CertSummary {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalArgumentException("인증서 파일을 읽을 수 없습니다.")
        return saveValidatedCertBytes(context, bytes, password)
    }

    /**
     * Checks installed certificate expiry and downloads a fresh .p12 from the configured
     * remote HTTPS URL when missing, invalid, within RENEWAL_THRESHOLD_DAYS, or when force=true.
     * Must be called on a background thread.
     */
    fun syncRemoteCert(context: Context, force: Boolean = false): SyncResult {
        val existing = inspectInstalledCert(context)
        val urlStr = getTlsCertUrl(context).trim()
        if (urlStr.isEmpty()) {
            return SyncResult(SyncStatus.SKIPPED_NO_URL, existing, "원격 인증서 URL 미설정")
        }
        if (!force && existing.installed && existing.valid && !existing.needsRenewal) {
            return SyncResult(
                SyncStatus.UP_TO_DATE,
                existing,
                "인증서 최신 상태 (만료: ${existing.expiresAt}, ${existing.daysRemaining}일 남음)"
            )
        }
        if (!urlStr.startsWith("https://", ignoreCase = true)) {
            val msg = "보안을 위해 원격 인증서 URL은 https://만 지원합니다."
            return SyncResult(
                if (existing.installed && existing.valid) SyncStatus.FAILED_KEEP_EXISTING else SyncStatus.FAILED,
                existing,
                msg
            )
        }

        val token = getTlsCertToken(context).trim()
        val password = getTlsPassword(context)
        return try {
            val bytes = downloadCertBytes(urlStr, token)
            val updated = saveValidatedCertBytes(context, bytes, password)
            SyncResult(
                SyncStatus.UPDATED,
                updated,
                "원격 인증서 갱신 완료 (만료: ${updated.expiresAt}, ${updated.daysRemaining}일 남음)"
            )
        } catch (t: Throwable) {
            val status = if (existing.installed && existing.valid && !existing.isExpired) {
                SyncStatus.FAILED_KEEP_EXISTING
            } else {
                SyncStatus.FAILED
            }
            SyncResult(status, existing, "원격 갱신 실패: ${t.message}")
        }
    }

    private fun downloadCertBytes(urlStr: String, bearerToken: String): ByteArray {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8_000
            readTimeout = 8_000
            instanceFollowRedirects = true
            useCaches = false
            setRequestProperty("Accept", "application/x-pkcs12, application/octet-stream, */*")
            if (bearerToken.isNotEmpty()) {
                setRequestProperty("Authorization", "Bearer $bearerToken")
            }
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code")
            }
            conn.inputStream.use { input ->
                val baos = ByteArrayOutputStream(8192)
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_CERT_BYTES) {
                        throw IllegalArgumentException("인증서 파일이 너무 큽니다 (>512KB)")
                    }
                    baos.write(buf, 0, n)
                }
                val result = baos.toByteArray()
                if (result.isEmpty()) {
                    throw IllegalArgumentException("빈 인증서 응답입니다")
                }
                return result
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun saveValidatedCertBytes(context: Context, bytes: ByteArray, password: String): CertSummary {
        if (bytes.isEmpty() || bytes.size > MAX_CERT_BYTES) {
            throw IllegalArgumentException("유효하지 않은 PKCS#12 파일 크기입니다.")
        }
        val summary = validatePkcs12(bytes, password)
        val target = certFile(context)
        val tmp = File(context.filesDir, "$CERT_FILE_NAME.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            target.writeBytes(bytes)
            tmp.delete()
        }
        prefs(context).edit().putString(KEY_TLS_PASSWORD, password).apply()
        return summary
    }

    fun inspectInstalledCert(context: Context): CertSummary {
        val bytes = readCertBytes(context) ?: return CertSummary(installed = false)
        return try {
            validatePkcs12(bytes, getTlsPassword(context))
        } catch (t: Throwable) {
            CertSummary(
                installed = true,
                valid = false,
                subject = "비밀번호 확인 필요",
                expiresAt = "-",
                error = t.message
            )
        }
    }

    private fun validatePkcs12(bytes: ByteArray, password: String): CertSummary {
        val ks = KeyStore.getInstance("PKCS12")
        ByteArrayInputStream(bytes).use { bais ->
            ks.load(bais, password.toCharArray())
        }
        val aliases = ks.aliases()
        var subject = "PKCS#12 인증서"
        var expiresAt = "-"
        var expiresAtMillis = 0L
        var daysRemaining = -1L
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        while (aliases.hasMoreElements()) {
            val alias = aliases.nextElement()
            if (ks.isKeyEntry(alias)) {
                val cert = ks.getCertificate(alias) as? X509Certificate
                if (cert != null) {
                    subject = cert.subjectX500Principal?.name ?: alias
                    expiresAtMillis = cert.notAfter.time
                    expiresAt = sdf.format(cert.notAfter)
                    val diffMs = expiresAtMillis - System.currentTimeMillis()
                    daysRemaining = TimeUnit.MILLISECONDS.toDays(diffMs)
                    break
                }
            }
        }
        if (expiresAtMillis == 0L) {
            throw IllegalArgumentException("개인키 엔트리가 없는 PKCS#12 파일입니다.")
        }
        return CertSummary(
            installed = true,
            valid = true,
            subject = subject,
            expiresAt = expiresAt,
            expiresAtMillis = expiresAtMillis,
            daysRemaining = daysRemaining
        )
    }
}
