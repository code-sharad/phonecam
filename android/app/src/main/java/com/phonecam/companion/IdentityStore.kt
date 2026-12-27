package com.phonecam.companion

import android.content.Context
import android.system.Os
import android.util.Log
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Instant
import java.util.Arrays
import java.util.Base64
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Manages the phone's ECDSA P-256 self-signed X.509 identity and paired laptop pins.
 *
 * Stored in app-private `filesDir/tls/` with mode 0700/0600 and excluded from backups.
 */
class IdentityStore(context: Context) {
    data class PairedDevice(
        val deviceId: String,
        val name: String,
        val certPem: String,
        val sha256: String,
        val pairedAt: String,
    )

    private val lock = Any()
    private val tlsDir = File(context.filesDir, "tls")
    private val keyFile = File(tlsDir, "device.key")
    private val certFile = File(tlsDir, "device.crt")
    private val pairedFile = File(tlsDir, "paired.json")

    private val privateKey: PrivateKey
    val certificate: X509Certificate
    val deviceSha256: String
    val deviceIdPrefix: String

    private val pairedById = LinkedHashMap<String, PairedDevice>()

    init {
        ensurePrivateDir(tlsDir)
        val loaded = loadIdentityOrNull() ?: generateAndSaveIdentity()
        privateKey = loaded.first
        certificate = loaded.second
        deviceSha256 = Protocol.sha256Hex(certificate.encoded)
        deviceIdPrefix = deviceSha256.take(16)
        loadPairedDevices()
    }

    fun buildServerSslContext(): SSLContext {
        val random = SecureRandom()
        val tempPassBytes = ByteArray(16).also(random::nextBytes)
        val tempPassword = Protocol.toLowerHex(tempPassBytes).toCharArray()
        return try {
            val keyStore = KeyStore.getInstance("PKCS12")
            keyStore.load(null, null)
            keyStore.setKeyEntry("phonecam", privateKey, tempPassword, arrayOf(certificate))

            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(keyStore, tempPassword)

            // Defer peer certificate authorization to app layer so pairing mode can inspect
            // the client cert SHA-256 while unpaired clients outside a pairing window are rejected.
            val pinningTrustManager = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    if (chain.isNullOrEmpty()) {
                        throw CertificateException("Client certificate required")
                    }
                }

                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    throw CertificateException("Server trust validation not used")
                }

                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }

            SSLContext.getInstance("TLS").apply {
                init(kmf.keyManagers, arrayOf<TrustManager>(pinningTrustManager), random)
            }
        } finally {
            Arrays.fill(tempPassword, '\u0000')
            tempPassBytes.fill(0)
        }
    }

    fun isPaired(sha256: String): Boolean = synchronized(lock) {
        val target = sha256.lowercase()
        pairedById.values.any { Protocol.constantTimeEquals(it.sha256, target) }
    }

    fun getBySha256(sha256: String): PairedDevice? = synchronized(lock) {
        val target = sha256.lowercase()
        pairedById.values.firstOrNull { Protocol.constantTimeEquals(it.sha256, target) }
    }

    fun list(): List<PairedDevice> = synchronized(lock) {
        pairedById.values.toList()
    }

    fun upsert(deviceId: String, name: String, certPem: String, sha256: String): PairedDevice =
        synchronized(lock) {
            val normalizedFp = sha256.lowercase()
            require(SHA256_REGEX.matches(normalizedFp)) { "Invalid peer certificate SHA-256" }
            val safeId = sanitizeDeviceId(deviceId, normalizedFp)
            val safeName = PairingManager.sanitizeName(name)
            val record = PairedDevice(
                deviceId = safeId,
                name = safeName,
                certPem = certPem,
                sha256 = normalizedFp,
                pairedAt = Instant.now().toString(),
            )
            // Replace any prior entry with the same fingerprint under an older ID.
            pairedById.entries.removeAll { it.value.sha256 == normalizedFp && it.key != safeId }
            pairedById[safeId] = record
            savePairedDevicesLocked()
            record
        }

    fun remove(deviceId: String): PairedDevice? = synchronized(lock) {
        val removed = pairedById.remove(deviceId)
        if (removed != null) {
            savePairedDevicesLocked()
        }
        removed
    }

    private fun loadIdentityOrNull(): Pair<PrivateKey, X509Certificate>? {
        if (!keyFile.isFile || !certFile.isFile) return null
        return try {
            val keyDer = decodePem(keyFile.readText(Charsets.UTF_8), "PRIVATE KEY")
            val certDer = decodePem(certFile.readText(Charsets.UTF_8), "CERTIFICATE")
            val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(keyDer))
            val cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
            key to cert
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load existing TLS identity; regenerating", e)
            null
        }
    }

    private fun generateAndSaveIdentity(): Pair<PrivateKey, X509Certificate> {
        val random = SecureRandom()
        val keyPair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"), random)
        }.generateKeyPair()

        val nowMs = System.currentTimeMillis()
        val notBefore = Date(nowMs - 3_600_000L) // allow slight clock skew
        val notAfter = Date(nowMs + CERT_VALIDITY_MS)
        val serial = BigInteger(127, random).add(BigInteger.ONE)
        val subject = X500Name("CN=phonecam-android")

        val builder = JcaX509v3CertificateBuilder(
            subject,
            serial,
            notBefore,
            notAfter,
            subject,
            keyPair.public,
        )
        builder.addExtension(Extension.basicConstraints, true, BasicConstraints(false))
        builder.addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.digitalSignature))
        builder.addExtension(
            Extension.extendedKeyUsage,
            false,
            ExtendedKeyUsage(arrayOf(KeyPurposeId.id_kp_serverAuth, KeyPurposeId.id_kp_clientAuth)),
        )

        val signer = JcaContentSignerBuilder("SHA256withECDSA").build(keyPair.private)
        val holder = builder.build(signer)
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(holder.encoded)) as X509Certificate

        writeFileAtomic(keyFile, encodePem(keyPair.private.encoded, "PRIVATE KEY"))
        writeFileAtomic(certFile, certToPem(cert))
        return keyPair.private to cert
    }

    private fun loadPairedDevices() = synchronized(lock) {
        pairedById.clear()
        if (!pairedFile.isFile) return@synchronized
        try {
            val root = JSONObject(pairedFile.readText(Charsets.UTF_8))
            val keys = root.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val obj = root.optJSONObject(key) ?: continue
                val sha = obj.optString("sha256", "").lowercase()
                val certPem = obj.optString("cert_pem", "")
                if (!SHA256_REGEX.matches(sha) || certPem.isBlank()) continue
                val id = sanitizeDeviceId(obj.optString("device_id", key), sha)
                val name = PairingManager.sanitizeName(obj.optString("name", "Laptop"))
                val pairedAt = obj.optString("paired_at", "")
                pairedById[id] = PairedDevice(
                    deviceId = id,
                    name = name,
                    certPem = certPem,
                    sha256 = sha,
                    pairedAt = pairedAt,
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read paired.json", e)
        }
    }

    private fun savePairedDevicesLocked() {
        val root = JSONObject()
        for ((id, dev) in pairedById) {
            val obj = JSONObject()
                .put("device_id", dev.deviceId)
                .put("name", dev.name)
                .put("cert_pem", dev.certPem)
                .put("sha256", dev.sha256)
                .put("paired_at", dev.pairedAt)
            root.put(id, obj)
        }
        writeFileAtomic(pairedFile, root.toString(2) + "\n")
    }

    private fun ensurePrivateDir(dir: File) {
        if (!dir.exists() && !dir.mkdirs()) {
            throw IllegalStateException("Unable to create TLS directory: ${dir.absolutePath}")
        }
        try {
            Os.chmod(dir.absolutePath, MODE_DIR_PRIVATE)
        } catch (e: Exception) {
            Log.w(TAG, "chmod 0700 failed on ${dir.absolutePath}", e)
        }
    }

    private fun writeFileAtomic(target: File, content: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        val bytes = content.toByteArray(Charsets.UTF_8)
        FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.flush()
            out.fd.sync()
        }
        try {
            Os.chmod(tmp.absolutePath, MODE_FILE_PRIVATE)
        } catch (e: Exception) {
            Log.w(TAG, "chmod 0600 failed on ${tmp.absolutePath}", e)
        }
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) {
                tmp.delete()
                throw IllegalStateException("Failed to move ${tmp.name} -> ${target.name}")
            }
        }
    }

    companion object {
        private const val TAG = "IdentityStore"
        private const val CERT_VALIDITY_MS = 3652L * 24L * 60L * 60L * 1000L // ~10 years
        private const val MODE_DIR_PRIVATE = 0x1C0 // 0700
        private const val MODE_FILE_PRIVATE = 0x180 // 0600
        private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")
        private val DEVICE_ID_REGEX = Regex("^[A-Za-z0-9_-]{8,64}$")
        private val LF_BYTES = "\n".toByteArray(Charsets.US_ASCII)

        fun certToPem(cert: X509Certificate): String = encodePem(cert.encoded, "CERTIFICATE")

        fun pemToSha256(certPem: String): String {
            val der = decodePem(certPem, "CERTIFICATE")
            return Protocol.sha256Hex(der)
        }

        private fun encodePem(der: ByteArray, label: String): String {
            val body = Base64.getMimeEncoder(64, LF_BYTES).encodeToString(der)
            return "-----BEGIN $label-----\n$body\n-----END $label-----\n"
        }

        private fun decodePem(pem: String, label: String): ByteArray {
            val begin = "-----BEGIN $label-----"
            val end = "-----END $label-----"
            val startIdx = pem.indexOf(begin)
            val endIdx = pem.indexOf(end)
            if (startIdx < 0 || endIdx <= startIdx) {
                throw IllegalArgumentException("Missing PEM markers for $label")
            }
            val body = pem.substring(startIdx + begin.length, endIdx)
            return Base64.getMimeDecoder().decode(body)
        }

        private fun sanitizeDeviceId(raw: String, sha256: String): String {
            val trimmed = raw.trim()
            return if (DEVICE_ID_REGEX.matches(trimmed)) trimmed else sha256.take(16)
        }
    }
}
