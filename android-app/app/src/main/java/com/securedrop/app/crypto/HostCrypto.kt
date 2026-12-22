package com.securedrop.app.crypto

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMExtractor
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyGenerationParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyPairGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPrivateKeyParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPublicKeyParameters
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.Inet4Address
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

data class EphemeralTlsIdentity(
    val sslContext: SSLContext,
    val fingerprintHex: String
)

/**
 * Pure-Kotlin ephemeral self-signed X.509 v3 (ECDSA P-256 / SHA256withECDSA) generator
 * for the embedded Android TLS 1.3 Host server. Zero external cert libraries, R8-safe.
 */
object EphemeralTlsCert {
    private val rng = SecureRandom()

    // OID 1.2.840.10045.4.3.2 (ecdsa-with-SHA256)
    private val OID_ECDSA_SHA256 = byteArrayOf(
        0x06, 0x08, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02
    )

    // OID 2.5.4.3 (commonName)
    private val OID_CN = byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03)

    fun generate(): EphemeralTlsIdentity {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), rng)
        val kp = kpg.generateKeyPair()

        val serialBytes = ByteArray(8).also { rng.nextBytes(it) }
        serialBytes[0] = (serialBytes[0].toInt() and 0x7F).toByte()
        if (serialBytes.all { it == 0.toByte() }) serialBytes[7] = 1
        val serial = BigInteger(1, serialBytes)

        val now = System.currentTimeMillis()
        val notBefore = Date(now - 24L * 3600_000L)
        val notAfter = Date(now + 30L * 24L * 3600_000L)

        val algId = derSeq(OID_ECDSA_SHA256)
        val cnAttr = derSeq(OID_CN, derTlv(0x0C, "Secure Drop".toByteArray(Charsets.UTF_8)))
        val dn = derSeq(derTlv(0x31, cnAttr))
        val validity = derSeq(derUtcTime(notBefore), derUtcTime(notAfter))
        val version = derTlv(0xA0, derInt(BigInteger.valueOf(2)))

        val tbs = derSeq(
            version,
            derInt(serial),
            algId,
            dn,
            validity,
            dn,
            kp.public.encoded
        )

        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(kp.private, rng)
        sig.update(tbs)
        val sigBytes = sig.sign()

        val certDer = derSeq(tbs, algId, derBitString(sigBytes))
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
        val fpHex = HybridCrypto.sha256(cert.encoded).toHex()

        val pass = CharArray(16) { ('a' + rng.nextInt(26)) }
        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, pass)
        ks.setKeyEntry("sd", kp.private, pass, arrayOf(cert))

        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, pass)
        val sslCtx = SSLContext.getInstance("TLSv1.3")
        sslCtx.init(kmf.keyManagers, null, rng)
        pass.fill('\u0000')
        return EphemeralTlsIdentity(sslCtx, fpHex)
    }

    private fun derTlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(content.size + 6)
        out.write(tag)
        val len = content.size
        when {
            len < 128 -> out.write(len)
            len < 256 -> {
                out.write(0x81)
                out.write(len)
            }
            else -> {
                out.write(0x82)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
        }
        out.write(content)
        return out.toByteArray()
    }

    private fun derSeq(vararg parts: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        for (p in parts) body.write(p)
        return derTlv(0x30, body.toByteArray())
    }

    private fun derInt(v: BigInteger): ByteArray = derTlv(0x02, v.toByteArray())

    private fun derBitString(bytes: ByteArray): ByteArray {
        val body = ByteArray(bytes.size + 1)
        body[0] = 0
        System.arraycopy(bytes, 0, body, 1, bytes.size)
        return derTlv(0x03, body)
    }

    private fun derUtcTime(date: Date): ByteArray {
        val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return derTlv(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
    }
}

/**
 * Server-side authenticated Post-Quantum Forward-Secret session (exact counterpart of sd_crypto.py HybridSession).
 */
class HybridServerSession(
    val sessionId: ByteArray,
    masterSecret: ByteArray,
    val transcriptHash: ByteArray
) {
    val sessionHex: String = sessionId.toHex()

    private val kC2sCtrl: ByteArray = HybridCrypto.hkdfExpand(masterSecret, "sd-v2-c2s-ctrl".toByteArray(Charsets.US_ASCII), 32)
    private val kS2cCtrl: ByteArray = HybridCrypto.hkdfExpand(masterSecret, "sd-v2-s2c-ctrl".toByteArray(Charsets.US_ASCII), 32)
    private val kUploadRoot: ByteArray = HybridCrypto.hkdfExpand(masterSecret, "sd-v2-upload-root".toByteArray(Charsets.US_ASCII), 32)
    private val kDownloadRoot: ByteArray = HybridCrypto.hkdfExpand(masterSecret, "sd-v2-download-root".toByteArray(Charsets.US_ASCII), 32)
    private val kConfirm: ByteArray = HybridCrypto.hkdfExpand(masterSecret, "sd-v2-confirm".toByteArray(Charsets.US_ASCII), 32)

    private val s2cSeq = AtomicLong(0)
    private val c2sReplay = ReplayWindow(256)
    private val upFileKeys = ConcurrentHashMap<String, SecretKeySpec>()
    private val dnFileKeys = ConcurrentHashMap<String, SecretKeySpec>()

    fun clientConfirmMac(): ByteArray =
        HybridCrypto.hmacSha256(kConfirm, "client-confirm|".toByteArray(Charsets.US_ASCII) + transcriptHash)

    fun serverConfirmMac(): ByteArray =
        HybridCrypto.hmacSha256(kConfirm, "server-confirm|".toByteArray(Charsets.US_ASCII) + transcriptHash)

    private fun nextS2cSeq(): Long = s2cSeq.incrementAndGet()

    private fun uploadKeySpec(fid: String): SecretKeySpec = upFileKeys.computeIfAbsent(fid) {
        SecretKeySpec(
            HybridCrypto.hkdfExpand(kUploadRoot, ("file-up|$fid").toByteArray(Charsets.US_ASCII), 32),
            "AES"
        )
    }

    private fun downloadKeySpec(fid: String): SecretKeySpec = dnFileKeys.computeIfAbsent(fid) {
        SecretKeySpec(
            HybridCrypto.hkdfExpand(kDownloadRoot, ("file-dn|$fid").toByteArray(Charsets.US_ASCII), 32),
            "AES"
        )
    }

    fun openC2sCtrl(blob: ByteArray, path: String): ByteArray {
        if (blob.size < 28 || blob[0] != HybridCrypto.DIR_C2S || blob[1] != HybridCrypto.PURPOSE_CTRL) {
            throw SecurityException("Invalid control nonce header")
        }
        val aad = sessionId + path.toByteArray(Charsets.US_ASCII)
        val plain = HybridCrypto.aeadDecrypt(kC2sCtrl, blob, aad)
        val seq = ByteBuffer.wrap(blob, 4, 8).long
        if (!c2sReplay.checkAndMark(seq)) throw SecurityException("Replayed control nonce")
        return plain
    }

    fun sealS2cCtrl(reqBlob: ByteArray, plain: ByteArray): ByteArray {
        val nonce = HybridCrypto.makeNonce(HybridCrypto.DIR_S2C, HybridCrypto.PURPOSE_CTRL, nextS2cSeq())
        val aad = sessionId + HybridCrypto.sha256(reqBlob)
        return HybridCrypto.aeadEncrypt(kS2cCtrl, nonce, plain, aad)
    }

    fun openUploadMeta(blob: ByteArray): ByteArray {
        if (blob.size < 28 || blob[0] != HybridCrypto.DIR_C2S || blob[1] != HybridCrypto.PURPOSE_META) {
            throw SecurityException("Invalid metadata nonce header")
        }
        val aad = sessionId + "/u-meta".toByteArray(Charsets.US_ASCII)
        val plain = HybridCrypto.aeadDecrypt(kC2sCtrl, blob, aad)
        val seq = ByteBuffer.wrap(blob, 4, 8).long
        if (!c2sReplay.checkAndMark(seq)) throw SecurityException("Replayed metadata nonce")
        return plain
    }

    fun openUploadChunk(fid: String, sealedMeta: ByteArray, blob: ByteArray): ByteArray {
        if (blob.size < 28 || blob[0] != HybridCrypto.DIR_C2S || blob[1] != HybridCrypto.PURPOSE_CHUNK) {
            throw SecurityException("Invalid chunk nonce header")
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, uploadKeySpec(fid), GCMParameterSpec(128, blob, 0, 12))
        cipher.updateAAD(sessionId + HybridCrypto.sha256(sealedMeta))
        val plain = cipher.doFinal(blob, 12, blob.size - 12)
        val seq = ByteBuffer.wrap(blob, 4, 8).long
        if (!c2sReplay.checkAndMark(seq)) throw SecurityException("Replayed chunk nonce")
        return plain
    }

    fun sealDownloadChunk(fid: String, reqBlob: ByteArray, plain: ByteArray): ByteArray {
        val nonce = HybridCrypto.makeNonce(HybridCrypto.DIR_S2C, HybridCrypto.PURPOSE_CHUNK, nextS2cSeq())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, downloadKeySpec(fid), GCMParameterSpec(128, nonce))
        cipher.updateAAD(sessionId + HybridCrypto.sha256(reqBlob))
        val ct = cipher.doFinal(plain)
        return nonce + ct
    }
}

private class PendingHostHandshake(
    val sessionId: ByteArray,
    val clientNonce: ByteArray,
    val serverNonce: ByteArray,
    val clientX25519Pk: ByteArray,
    val serverX25519Sk: X25519PrivateKeyParameters,
    val serverX25519Pk: ByteArray,
    val serverMlkemEk: ByteArray,
    var serverMlkemSk: MLKEMPrivateKeyParameters?,
    val createdAtMs: Long = System.currentTimeMillis()
)

/**
 * Thread-safe server-side one-time QR handshake & session store for Android Phone-to-Phone Host mode.
 * Burns PSK immediately upon the first successful /k2 so a second device cannot pair until rotated.
 */
class HostSessionManager(
    initialPsk: ByteArray,
    initialFpHex: String,
    private val onPaired: ((String) -> Unit)? = null
) {
    private val lock = Any()
    private val rng = SecureRandom()
    private var psk: ByteArray = initialPsk.copyOf()
    private var fpHex: String = initialFpHex.lowercase()
    private var authKey: ByteArray? = HybridCrypto.deriveAuthKey(psk, fpHex)
    private var paired: Boolean = false
    private var pairedIp: String = ""
    private val pending = LinkedHashMap<String, PendingHostHandshake>()
    private var activeSession: HybridServerSession? = null

    fun rotate(newPsk: ByteArray, newFpHex: String) {
        synchronized(lock) {
            psk.fill(0)
            authKey?.fill(0)
            psk = newPsk.copyOf()
            fpHex = newFpHex.lowercase()
            authKey = HybridCrypto.deriveAuthKey(psk, fpHex)
            paired = false
            pairedIp = ""
            pending.clear()
            activeSession = null
        }
    }

    fun status(): Pair<Boolean, String> = synchronized(lock) { Pair(paired, pairedIp) }

    fun getSession(sidHex: String?): HybridServerSession? {
        if (sidHex.isNullOrEmpty() || sidHex.length != 32) return null
        val cur = synchronized(lock) { activeSession } ?: return null
        return if (MessageDigest.isEqual(cur.sessionHex.toByteArray(), sidHex.lowercase().toByteArray())) cur else null
    }

    fun handleK1(sealedBody: ByteArray): ByteArray {
        val (ak, fp) = synchronized(lock) {
            val k = authKey
            if (paired || k == null) throw SecurityException("QR already used")
            Pair(k.copyOf(), fpHex)
        }
        if (sealedBody.size != 12 + 64 + 16) throw IllegalArgumentException("Invalid /k1 size")
        val fpBytes = fp.toByteArray(Charsets.US_ASCII)
        val plain = HybridCrypto.aeadDecrypt(ak, sealedBody, "SD-K1|".toByteArray(Charsets.US_ASCII) + fpBytes)
        val clientNonce = plain.copyOfRange(0, 32)
        val clientXPk = plain.copyOfRange(32, 64)

        val srvXSk = X25519PrivateKeyParameters(rng)
        val srvXPk = srvXSk.generatePublicKey().encoded

        val kpg = MLKEMKeyPairGenerator()
        kpg.init(MLKEMKeyGenerationParameters(rng, MLKEMParameters.ml_kem_768))
        val kp = kpg.generateKeyPair()
        val ek = (kp.public as MLKEMPublicKeyParameters).encoded
        val dk = kp.private as MLKEMPrivateKeyParameters

        val sessionId = ByteArray(16).also { rng.nextBytes(it) }
        val serverNonce = ByteArray(32).also { rng.nextBytes(it) }
        val sidHex = sessionId.toHex()

        val entry = PendingHostHandshake(
            sessionId = sessionId,
            clientNonce = clientNonce,
            serverNonce = serverNonce,
            clientX25519Pk = clientXPk,
            serverX25519Sk = srvXSk,
            serverX25519Pk = srvXPk,
            serverMlkemEk = ek,
            serverMlkemSk = dk
        )
        synchronized(lock) {
            if (paired) throw SecurityException("QR already used")
            val cutoff = System.currentTimeMillis() - 60_000L
            pending.entries.removeIf { it.value.createdAtMs < cutoff }
            while (pending.size >= 32) {
                val firstKey = pending.keys.firstOrNull() ?: break
                pending.remove(firstKey)
            }
            pending[sidHex] = entry
        }

        val respPlain = sessionId + serverNonce + srvXPk + ek
        val iv = ByteArray(12).also { rng.nextBytes(it) }
        val aad = "SD-K1-RESP|".toByteArray(Charsets.US_ASCII) + fpBytes + clientNonce
        return HybridCrypto.aeadEncrypt(ak, iv, respPlain, aad)
    }

    fun handleK2(sealedBody: ByteArray, clientIp: String): ByteArray {
        val (ak, fp, curPsk) = synchronized(lock) {
            val k = authKey
            if (paired || k == null) throw SecurityException("QR already used")
            Triple(k.copyOf(), fpHex, psk.copyOf())
        }
        val expected = 12 + 16 + HybridCrypto.MLKEM_CT_BYTES + 32 + 16
        if (sealedBody.size != expected) throw IllegalArgumentException("Invalid /k2 size")
        val fpBytes = fp.toByteArray(Charsets.US_ASCII)
        val plain = HybridCrypto.aeadDecrypt(ak, sealedBody, "SD-K2|".toByteArray(Charsets.US_ASCII) + fpBytes)
        val sessionId = plain.copyOfRange(0, 16)
        val mlkemCt = plain.copyOfRange(16, 16 + HybridCrypto.MLKEM_CT_BYTES)
        val clientConfirm = plain.copyOfRange(16 + HybridCrypto.MLKEM_CT_BYTES, plain.size)

        val sidHex = sessionId.toHex()
        val hs = synchronized(lock) {
            if (paired) throw SecurityException("QR already used")
            pending.remove(sidHex)
        } ?: throw SecurityException("Unknown handshake")

        val dk = hs.serverMlkemSk ?: throw SecurityException("Consumed handshake")
        val ssPq = MLKEMExtractor(dk).extractSecret(mlkemCt)
        hs.serverMlkemSk = null

        val agreement = X25519Agreement()
        agreement.init(hs.serverX25519Sk)
        val ssCl = ByteArray(32)
        agreement.calculateAgreement(X25519PublicKeyParameters(hs.clientX25519Pk, 0), ssCl, 0)

        val th = HybridCrypto.buildTranscriptHash(
            fpHex = fp,
            clientNonce = hs.clientNonce,
            serverNonce = hs.serverNonce,
            sessionId = sessionId,
            clientX25519Pk = hs.clientX25519Pk,
            serverX25519Pk = hs.serverX25519Pk,
            serverMlkemEk = hs.serverMlkemEk,
            mlkemCt = mlkemCt
        )
        val master = HybridCrypto.combineHybridSecret(th, ssPq, ssCl, curPsk, mlkemCt, hs.serverMlkemEk)
        val session = HybridServerSession(sessionId, master, th)
        ssPq.fill(0)
        ssCl.fill(0)
        master.fill(0)
        curPsk.fill(0)

        if (!MessageDigest.isEqual(clientConfirm, session.clientConfirmMac())) {
            throw SecurityException("Client key confirmation failed")
        }

        synchronized(lock) {
            if (paired) throw SecurityException("QR already used")
            paired = true
            pairedIp = clientIp
            activeSession = session
            psk.fill(0)
            psk = ByteArray(0)
            authKey?.fill(0)
            authKey = null
            pending.clear()
        }

        try {
            onPaired?.invoke(clientIp)
        } catch (_: Exception) {}

        val iv = ByteArray(12).also { rng.nextBytes(it) }
        val aad = "SD-K2-RESP|".toByteArray(Charsets.US_ASCII) + fpBytes + sessionId
        val out = HybridCrypto.aeadEncrypt(ak, iv, session.serverConfirmMac(), aad)
        ak.fill(0)
        return out
    }
}

object HostNetworkUtils {
    private val SKIP_PREFIXES = listOf("tun", "tap", "ppp", "wg", "utun", "tailscale", "neko", "rmnet", "ccmni", "p2p")

    fun buildQrLink(ip: String, port: Int, fpHex: String, psk: ByteArray): String {
        val k = Base64.getUrlEncoder().withoutPadding().encodeToString(psk)
        return "https://$ip:$port/?fp=${fpHex.lowercase()}&v=2#$k"
    }

    /** Discovers local Wi-Fi / Hotspot IPv4 addresses on Android (prioritizing wlan/ap/swlan, skipping VPN & cellular). */
    fun findLocalIpv4Addresses(): List<Pair<String, String>> {
        val scored = mutableListOf<Triple<Int, String, String>>() // (priority, label, ip)
        val seen = HashSet<String>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (ni in ifaces) {
                if (!ni.isUp || ni.isLoopback || ni.isVirtual) continue
                val name = ni.name.orEmpty().lowercase()
                if (SKIP_PREFIXES.any { name.startsWith(it) }) continue
                for (addr in ni.inetAddresses) {
                    if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                    val ip = addr.hostAddress ?: continue
                    if (!isPrivateLanIpv4(ip) || !seen.add(ip)) continue
                    val (prio, label) = when {
                        name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap") ->
                            0 to "Точка доступа"
                        name.startsWith("wlan") || name.startsWith("wifi") ->
                            1 to "Wi-Fi"
                        name.startsWith("eth") || name.startsWith("rndis") ->
                            2 to "Сеть"
                        else ->
                            3 to "Локальная сеть"
                    }
                    scored.add(Triple(prio, label, ip))
                }
            }
        } catch (_: Exception) {}
        return scored.sortedBy { it.first }.map { it.second to it.third }
    }

    fun isPrivateLanIpv4(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        val c = parts[2].toIntOrNull() ?: return false
        val d = parts[3].toIntOrNull() ?: return false
        if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) return false
        return a == 10 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            (a == 100 && b in 64..127) ||
            (a == 169 && b == 254)
    }
}
