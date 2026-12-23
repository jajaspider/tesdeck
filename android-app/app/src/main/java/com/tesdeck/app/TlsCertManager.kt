package com.tesdeck.app

import android.content.Context
import android.net.Uri
import java.io.ByteArrayInputStream
import java.io.File
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Manages user-supplied PKCS#12 (.p12 / .pfx) TLS certificates stored in app-private storage (0600)
 * for enabling HTTPS/WSS + WebCodecs hardware decoding in the Tesla browser.
 */
object TlsCertManager {
    private const val PREFS_NAME = "tesdeck_prefs"
    private const val KEY_TLS_PASSWORD = "tls_password"
    private const val KEY_TLS_PORT = "tls_port"
    private const val KEY_TLS_DOMAIN = "tls_domain"
    private const val KEY_VIRTUAL_IP = "virtual_ip"
    private const val CERT_FILE_NAME = "tls_cert.p12"

    data class CertSummary(
        val installed: Boolean,
        val subject: String = "",
        val expiresAt: String = ""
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

    fun saveTlsSettings(context: Context, domain: String, tlsPort: Int, password: String) {
        prefs(context).edit()
            .putString(KEY_TLS_DOMAIN, domain.trim())
            .putInt(KEY_TLS_PORT, tlsPort.coerceIn(1024, 65535))
            .putString(KEY_TLS_PASSWORD, password)
            .apply()
    }

    fun getTlsDomain(context: Context): String =
        prefs(context).getString(KEY_TLS_DOMAIN, "") ?: ""

    fun getTlsPort(context: Context): Int =
        prefs(context).getInt(KEY_TLS_PORT, 8443)

    fun getTlsPassword(context: Context): String =
        prefs(context).getString(KEY_TLS_PASSWORD, "") ?: ""

    fun readCertBytes(context: Context): ByteArray? {
        val file = certFile(context)
        return if (file.isFile && file.length() > 0) file.readBytes() else null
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
        if (bytes.isEmpty() || bytes.size > 512 * 1024) {
            throw IllegalArgumentException("유효하지 않은 PKCS#12 파일 크기입니다.")
        }
        val summary = validatePkcs12(bytes, password)
        val target = certFile(context)
        target.writeBytes(bytes)
        prefs(context).edit().putString(KEY_TLS_PASSWORD, password).apply()
        return summary
    }

    fun inspectInstalledCert(context: Context): CertSummary {
        val bytes = readCertBytes(context) ?: return CertSummary(installed = false)
        return try {
            validatePkcs12(bytes, getTlsPassword(context))
        } catch (_: Throwable) {
            CertSummary(installed = true, subject = "비밀번호 확인 필요", expiresAt = "-")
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
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        while (aliases.hasMoreElements()) {
            val alias = aliases.nextElement()
            if (ks.isKeyEntry(alias)) {
                val cert = ks.getCertificate(alias) as? X509Certificate
                if (cert != null) {
                    subject = cert.subjectX500Principal?.name ?: alias
                    expiresAt = sdf.format(cert.notAfter)
                    break
                }
            }
        }
        return CertSummary(installed = true, subject = subject, expiresAt = expiresAt)
    }
}
