package com.securedrop.app.crypto

import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.TlsVersion
import okio.BufferedSink
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPublicKeyParameters
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

data class ParsedLink(
    val baseUrl: String,
    val hostPort: String,
    val fingerprint: String,
    val psk: ByteArray,
    val version: Int
)

class HttpStatusException(val code: Int) : IOException("Сервер ответил кодом $code")

object HybridCrypto {
    const val CHUNK_SIZE = 512 * 1024
    const val MLKEM_EK_BYTES = 1184
    const val MLKEM_CT_BYTES = 1088

    val PROTOCOL_TAG: ByteArray = "SD-V2-HYBRID-MLKEM768-X25519".toByteArray(Charsets.US_ASCII)
    val TREE_TAG: ByteArray = "SD-TREE-V2|".toByteArray(Charsets.US_ASCII)

    const val DIR_C2S: Byte = 0x01
    const val DIR_S2C: Byte = 0x02
    const val PURPOSE_CTRL: Byte = 0x01
    const val PURPOSE_META: Byte = 0x02
    const val PURPOSE_CHUNK: Byte = 0x03

    private val rng = SecureRandom()
    private val OCTET = "application/octet-stream".toMediaType()

    fun parseLink(raw: String): ParsedLink {
        val trimmed = raw.trim()
        val hi = trimmed.indexOf('#')
        if (hi <= 0 || !trimmed.startsWith("https://")) {
            throw IllegalArgumentException("Это не QR от Secure Drop")
        }
        var frag = trimmed.substring(hi + 1)
        val head = trimmed.substring(0, hi)
        val qi = head.indexOf('?')
        val base = (if (qi >= 0) head.substring(0, qi) else head).trimEnd('/')
        if (!isLocalIpv4(base)) {
            throw IllegalArgumentException("Адрес в QR не относится к локальной сети")
        }
        val query = if (qi >= 0) head.substring(qi + 1) else ""
        val params = query.split('&').mapNotNull { part ->
            val eq = part.indexOf('=')
            if (eq > 0) part.substring(0, eq) to part.substring(eq + 1) else null
        }.toMap()

        val fp = params["fp"]?.lowercase() ?: ""
        if (!Regex("^[0-9a-f]{64}$").matches(fp)) {
            throw IllegalArgumentException("В QR отсутствует корректный отпечаток сертификата")
        }
        val version = params["v"]?.toIntOrNull() ?: 1
        if (version < 2) {
            throw IllegalArgumentException("Обновите Secure Drop на ПК до новой версии")
        }

        while (frag.length % 4 != 0) frag += "="
        val psk = Base64.decode(frag, Base64.URL_SAFE or Base64.NO_WRAP)
        if (psk.size != 32) {
            throw IllegalArgumentException("Ключ в QR поврежден")
        }
        val hostPort = base.removePrefix("https://")
        return ParsedLink(base, hostPort, fp, psk, version)
    }

    internal fun isLocalIpv4(base: String): Boolean {
        val m = Regex("^https://(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})(:\\d{1,5})?$").matchEntire(base)
            ?: return false
        val a = m.groupValues[1].toInt()
        val b = m.groupValues[2].toInt()
        val c = m.groupValues[3].toInt()
        val d = m.groupValues[4].toInt()
        if (a > 255 || b > 255 || c > 255 || d > 255) return false
        return a == 10 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            (a == 100 && b in 64..127) ||
            (a == 169 && b == 254)
    }

    fun sha256(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        for (p in parts) md.update(p)
        return md.digest()
    }

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    fun hkdfExtract(salt: ByteArray, ikm: ByteArray): ByteArray = hmacSha256(salt, ikm)

    fun hkdfExpand(prk: ByteArray, info: ByteArray, length: Int = 32): ByteArray {
        val out = ByteArrayOutputStream(length + 32)
        var t = ByteArray(0)
        var counter = 1
        while (out.size() < length) {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            out.write(t)
            counter++
        }
        return out.toByteArray().copyOf(length)
    }

    fun deriveAuthKey(psk: ByteArray, fpHex: String): ByteArray {
        val salt = ("sd-v2-auth-salt|" + fpHex.lowercase()).toByteArray(Charsets.US_ASCII)
        val prk = hkdfExtract(salt, psk)
        return hkdfExpand(prk, "sd-v2-auth-aead".toByteArray(Charsets.US_ASCII), 32)
    }

    fun buildTranscriptHash(
        fpHex: String,
        clientNonce: ByteArray,
        serverNonce: ByteArray,
        sessionId: ByteArray,
        clientX25519Pk: ByteArray,
        serverX25519Pk: ByteArray,
        serverMlkemEk: ByteArray,
        mlkemCt: ByteArray
    ): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        val lenBuf = ByteBuffer.allocate(4)
        val parts = listOf(
            PROTOCOL_TAG,
            fpHex.lowercase().toByteArray(Charsets.US_ASCII),
            clientNonce,
            serverNonce,
            sessionId,
            clientX25519Pk,
            serverX25519Pk,
            serverMlkemEk,
            mlkemCt
        )
        for (p in parts) {
            lenBuf.clear()
            lenBuf.putInt(p.size)
            md.update(lenBuf.array())
            md.update(p)
        }
        return md.digest()
    }

    fun combineHybridSecret(
        th: ByteArray,
        ssPq: ByteArray,
        ssCl: ByteArray,
        psk: ByteArray,
        mlkemCt: ByteArray,
        serverMlkemEk: ByteArray
    ): ByteArray {
        val kemCtx = sha256(mlkemCt, serverMlkemEk)
        val ikm = ByteArray(ssPq.size + ssCl.size + psk.size + kemCtx.size)
        var off = 0
        System.arraycopy(ssPq, 0, ikm, off, ssPq.size); off += ssPq.size
        System.arraycopy(ssCl, 0, ikm, off, ssCl.size); off += ssCl.size
        System.arraycopy(psk, 0, ikm, off, psk.size); off += psk.size
        System.arraycopy(kemCtx, 0, ikm, off, kemCtx.size)
        return hkdfExtract(th, ikm)
    }

    fun makeNonce(direction: Byte, purpose: Byte, seq: Long): ByteArray {
        val buf = ByteBuffer.allocate(12)
        buf.put(direction)
        buf.put(purpose)
        buf.putShort(0)
        buf.putLong(seq)
        return buf.array()
    }

    fun treeRoot(size: Long, chunkHashes: List<ByteArray>): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(TREE_TAG)
        val hdr = ByteBuffer.allocate(12)
        hdr.putLong(size)
        hdr.putInt(chunkHashes.size)
        md.update(hdr.array())
        for (ch in chunkHashes) md.update(ch)
        return md.digest().toHex()
    }

    fun aeadEncrypt(key: ByteArray, nonce: ByteArray, plain: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        val ct = cipher.doFinal(plain)
        return nonce + ct
    }

    fun aeadDecrypt(key: ByteArray, blob: ByteArray, aad: ByteArray): ByteArray {
        if (blob.size < 28) throw IllegalArgumentException("Truncated AEAD ciphertext")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, blob, 0, 12))
        cipher.updateAAD(aad)
        return cipher.doFinal(blob, 12, blob.size - 12)
    }

    fun buildPinnedClient(fpHex: String): OkHttpClient {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                if (chain.isEmpty()) throw CertificateException("Пустая цепочка сертификатов")
                val digest = MessageDigest.getInstance("SHA-256").digest(chain[0].encoded).toHex()
                if (!MessageDigest.isEqual(digest.toByteArray(), fpHex.lowercase().toByteArray())) {
                    throw CertificateException("Отпечаток сертификата не совпал")
                }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val sslCtx = SSLContext.getInstance("TLSv1.3")
        sslCtx.init(null, arrayOf<TrustManager>(tm), rng)
        val tls13Factory = Tls13OnlySocketFactory(sslCtx.socketFactory)
        val spec = ConnectionSpec.Builder(ConnectionSpec.RESTRICTED_TLS)
            .tlsVersions(TlsVersion.TLS_1_3)
            .build()

        return OkHttpClient.Builder()
            .sslSocketFactory(tls13Factory, tm)
            .hostnameVerifier(HostnameVerifier { _, _ -> true })
            .connectionSpecs(listOf(spec))
            .connectionPool(ConnectionPool(10, 2, TimeUnit.MINUTES))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(45, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    /** Executes 1-RTT Transcript-Bound Hybrid PQ-AKE (/k1 -> /k2) using ML-KEM-768 + X25519 + PSK. */
    fun establishSession(client: OkHttpClient, link: ParsedLink): HybridClientSession {
        val authKey = deriveAuthKey(link.psk, link.fingerprint)
        val fpBytes = link.fingerprint.toByteArray(Charsets.US_ASCII)

        val clientNonce = ByteArray(32).also { rng.nextBytes(it) }
        val xSk = X25519PrivateKeyParameters(rng)
        val xPk = xSk.generatePublicKey().encoded

        // /k1
        val k1Plain = clientNonce + xPk
        val k1Iv = ByteArray(12).also { rng.nextBytes(it) }
        val k1Body = aeadEncrypt(authKey, k1Iv, k1Plain, "SD-K1|".toByteArray(Charsets.US_ASCII) + fpBytes)
        val k1RespBlob = postRaw(client, link.baseUrl + "/k1", k1Body)
        val k1Resp = aeadDecrypt(
            authKey,
            k1RespBlob,
            "SD-K1-RESP|".toByteArray(Charsets.US_ASCII) + fpBytes + clientNonce
        )
        val expectedK1Resp = 16 + 32 + 32 + MLKEM_EK_BYTES
        if (k1Resp.size != expectedK1Resp) {
            throw IOException("Неверный ответ сервера при подключении")
        }
        val sessionId = k1Resp.copyOfRange(0, 16)
        val serverNonce = k1Resp.copyOfRange(16, 48)
        val serverXPk = k1Resp.copyOfRange(48, 80)
        val serverMlkemEk = k1Resp.copyOfRange(80, 80 + MLKEM_EK_BYTES)

        // Encapsulate FIPS 203 ML-KEM-768
        val mlkemPub = MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_768, serverMlkemEk)
        val encap = MLKEMGenerator(rng).generateEncapsulated(mlkemPub)
        val mlkemCt = encap.encapsulation
        val ssPq = encap.secret

        // Classical X25519 ECDH
        val agreement = X25519Agreement()
        agreement.init(xSk)
        val ssCl = ByteArray(32)
        agreement.calculateAgreement(X25519PublicKeyParameters(serverXPk, 0), ssCl, 0)

        // Transcript-bound hybrid combiner
        val th = buildTranscriptHash(
            fpHex = link.fingerprint,
            clientNonce = clientNonce,
            serverNonce = serverNonce,
            sessionId = sessionId,
            clientX25519Pk = xPk,
            serverX25519Pk = serverXPk,
            serverMlkemEk = serverMlkemEk,
            mlkemCt = mlkemCt
        )
        val master = combineHybridSecret(th, ssPq, ssCl, link.psk, mlkemCt, serverMlkemEk)
        val session = HybridClientSession(sessionId, master, th)

        // Wipe temporary secrets
        ssPq.fill(0)
        ssCl.fill(0)
        master.fill(0)

        // /k2
        val k2Plain = sessionId + mlkemCt + session.clientConfirmMac()
        val k2Iv = ByteArray(12).also { rng.nextBytes(it) }
        val k2Body = aeadEncrypt(authKey, k2Iv, k2Plain, "SD-K2|".toByteArray(Charsets.US_ASCII) + fpBytes)
        val k2RespBlob = postRaw(client, link.baseUrl + "/k2", k2Body)
        val serverConfirm = aeadDecrypt(
            authKey,
            k2RespBlob,
            "SD-K2-RESP|".toByteArray(Charsets.US_ASCII) + fpBytes + sessionId
        )
        if (!MessageDigest.isEqual(serverConfirm, session.serverConfirmMac())) {
            throw IOException("Проверка ключа сервера не прошла")
        }
        return session
    }

    fun postRaw(
        client: OkHttpClient,
        url: String,
        body: ByteArray,
        length: Int = body.size,
        headers: Map<String, String> = emptyMap()
    ): ByteArray {
        val reqBody = SlicedByteArrayRequestBody(OCTET, body, length)
        val reqBuilder = Request.Builder()
            .url(url)
            .post(reqBody)
        for ((k, v) in headers) reqBuilder.header(k, v)
        client.newCall(reqBuilder.build()).execute().use { resp ->
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            if (!resp.isSuccessful) throw HttpStatusException(resp.code)
            return bytes
        }
    }
}

/**
 * Writes payload in 32 KB slices so OkHttp resets its write timeout on every forward TCP slice
 * instead of falsely timing out slow-but-alive 1-2 bar Wi-Fi links.
 */
private class SlicedByteArrayRequestBody(
    private val mediaType: MediaType,
    private val data: ByteArray,
    private val length: Int
) : RequestBody() {
    override fun contentType(): MediaType = mediaType
    override fun contentLength(): Long = length.toLong()
    override fun writeTo(sink: BufferedSink) {
        var off = 0
        while (off < length) {
            val step = minOf(32 * 1024, length - off)
            sink.write(data, off, step)
            off += step
        }
    }
}

/**
 * AIMD adaptive concurrency limiter:
 * - Starts gently at [initialLimit] (2) to avoid bufferbloat on weak 1-2 bar Wi-Fi.
 * - Scales up to [maxLimit] (4..6) when chunks complete fast (< 450 ms) on strong Wi-Fi.
 * - Drops smoothly down to 1 worker on slow chunks (> 1800 ms) or network errors/timeouts.
 */
class AdaptiveConcurrencyGate(
    private val maxLimit: Int,
    initialLimit: Int = minOf(2, maxLimit)
) {
    private val lock = Object()
    private var limit: Int = initialLimit.coerceIn(1, maxLimit)
    private var active: Int = 0
    private var fastStreak: Int = 0

    fun currentLimit(): Int = synchronized(lock) { limit }

    fun acquire(isCancelled: () -> Boolean): Boolean {
        synchronized(lock) {
            while (active >= limit && !isCancelled()) {
                try {
                    lock.wait(250L)
                } catch (_: InterruptedException) {
                    return false
                }
            }
            if (isCancelled()) return false
            active++
            return true
        }
    }

    fun release() {
        synchronized(lock) {
            if (active > 0) active--
            lock.notifyAll()
        }
    }

    fun onSuccess(rttMs: Long) {
        synchronized(lock) {
            when {
                rttMs < 450L -> {
                    fastStreak++
                    if (fastStreak >= 3 && limit < maxLimit) {
                        limit++
                        fastStreak = 0
                        lock.notifyAll()
                    }
                }
                rttMs > 1800L -> {
                    fastStreak = 0
                    if (limit > 1) limit--
                }
                else -> {
                    fastStreak = 0
                }
            }
        }
    }

    fun onFailure() {
        synchronized(lock) {
            fastStreak = 0
            limit = maxOf(1, limit / 2)
        }
    }

    fun wakeAll() {
        synchronized(lock) { lock.notifyAll() }
    }
}

class ReplayWindow(private val width: Int = 256) {
    private val lock = Any()
    private val words = LongArray((width + 63) / 64)
    private var maxSeq: Long = 0L

    fun checkAndMark(seq: Long): Boolean {
        if (seq <= 0L) return false
        synchronized(lock) {
            if (seq > maxSeq) {
                val shift = (seq - maxSeq).toInt()
                if (shift >= width) {
                    words.fill(0L)
                } else {
                    shiftLeft(shift)
                }
                words[0] = words[0] or 1L
                maxSeq = seq
                return true
            }
            val diff = (maxSeq - seq).toInt()
            if (diff >= width) return false
            val wordIdx = diff ushr 6
            val bitMask = 1L shl (diff and 63)
            if ((words[wordIdx] and bitMask) != 0L) return false
            words[wordIdx] = words[wordIdx] or bitMask
            return true
        }
    }

    private fun shiftLeft(bits: Int) {
        val wordShift = bits ushr 6
        val bitShift = bits and 63
        for (i in words.lastIndex downTo 0) {
            val src = i - wordShift
            var v = if (src >= 0) words[src] shl bitShift else 0L
            if (bitShift > 0 && src - 1 >= 0) {
                v = v or (words[src - 1] ushr (64 - bitShift))
            }
            words[i] = v
        }
        val rem = width and 63
        if (rem != 0) {
            words[words.lastIndex] = words[words.lastIndex] and ((1L shl rem) - 1L)
        }
    }
}

class HybridClientSession(
    val sessionId: ByteArray,
    masterSecret: ByteArray,
    val transcriptHash: ByteArray
) {
    val sessionHex: String = sessionId.toHex()

    val kC2sCtrl: ByteArray = HybridCrypto.hkdfExpand(masterSecret, "sd-v2-c2s-ctrl".toByteArray(Charsets.US_ASCII), 32)
    val kS2cCtrl: ByteArray = HybridCrypto.hkdfExpand(masterSecret, "sd-v2-s2c-ctrl".toByteArray(Charsets.US_ASCII), 32)
    private val kUploadRoot: ByteArray = HybridCrypto.hkdfExpand(masterSecret, "sd-v2-upload-root".toByteArray(Charsets.US_ASCII), 32)
    private val kDownloadRoot: ByteArray = HybridCrypto.hkdfExpand(masterSecret, "sd-v2-download-root".toByteArray(Charsets.US_ASCII), 32)
    private val kConfirm: ByteArray = HybridCrypto.hkdfExpand(masterSecret, "sd-v2-confirm".toByteArray(Charsets.US_ASCII), 32)

    private val c2sSeq = AtomicLong(0)
    private val s2cReplay = ReplayWindow(256)
    private val upFileKeys = ConcurrentHashMap<String, SecretKeySpec>()
    private val dnFileKeys = ConcurrentHashMap<String, SecretKeySpec>()

    fun clientConfirmMac(): ByteArray =
        HybridCrypto.hmacSha256(kConfirm, "client-confirm|".toByteArray(Charsets.US_ASCII) + transcriptHash)

    fun serverConfirmMac(): ByteArray =
        HybridCrypto.hmacSha256(kConfirm, "server-confirm|".toByteArray(Charsets.US_ASCII) + transcriptHash)

    fun nextSeq(): Long = c2sSeq.incrementAndGet()

    fun uploadKeySpec(fid: String): SecretKeySpec = upFileKeys.computeIfAbsent(fid) {
        SecretKeySpec(
            HybridCrypto.hkdfExpand(kUploadRoot, ("file-up|$fid").toByteArray(Charsets.US_ASCII), 32),
            "AES"
        )
    }

    fun downloadKeySpec(fid: String): SecretKeySpec = dnFileKeys.computeIfAbsent(fid) {
        SecretKeySpec(
            HybridCrypto.hkdfExpand(kDownloadRoot, ("file-dn|$fid").toByteArray(Charsets.US_ASCII), 32),
            "AES"
        )
    }

    fun sealCtrl(path: String, plain: ByteArray): ByteArray {
        val nonce = HybridCrypto.makeNonce(HybridCrypto.DIR_C2S, HybridCrypto.PURPOSE_CTRL, nextSeq())
        val aad = sessionId + path.toByteArray(Charsets.US_ASCII)
        return HybridCrypto.aeadEncrypt(kC2sCtrl, nonce, plain, aad)
    }

    fun openCtrlResponse(reqBlob: ByteArray, respBlob: ByteArray): ByteArray {
        if (respBlob.size < 28 || respBlob[0] != HybridCrypto.DIR_S2C || respBlob[1] != HybridCrypto.PURPOSE_CTRL) {
            throw IOException("Неверный заголовок зашифрованного ответа")
        }
        val aad = sessionId + HybridCrypto.sha256(reqBlob)
        val plain = HybridCrypto.aeadDecrypt(kS2cCtrl, respBlob, aad)
        val seq = ByteBuffer.wrap(respBlob, 4, 8).long
        if (!s2cReplay.checkAndMark(seq)) {
            throw IOException("Обнаружен повтор зашифрованного ответа")
        }
        return plain
    }

    fun sealMeta(metaPlain: ByteArray): ByteArray {
        val nonce = HybridCrypto.makeNonce(HybridCrypto.DIR_C2S, HybridCrypto.PURPOSE_META, nextSeq())
        val aad = sessionId + "/u-meta".toByteArray(Charsets.US_ASCII)
        return HybridCrypto.aeadEncrypt(kC2sCtrl, nonce, metaPlain, aad)
    }

    fun openDownloadChunk(fid: String, reqBlob: ByteArray, respBlob: ByteArray): ByteArray {
        if (respBlob.size < 28 || respBlob[0] != HybridCrypto.DIR_S2C || respBlob[1] != HybridCrypto.PURPOSE_CHUNK) {
            throw IOException("Неверный заголовок зашифрованного куска")
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, downloadKeySpec(fid), GCMParameterSpec(128, respBlob, 0, 12))
        cipher.updateAAD(sessionId + HybridCrypto.sha256(reqBlob))
        val plain = cipher.doFinal(respBlob, 12, respBlob.size - 12)
        val seq = ByteBuffer.wrap(respBlob, 4, 8).long
        if (!s2cReplay.checkAndMark(seq)) {
            throw IOException("Обнаружен повтор зашифрованного куска")
        }
        return plain
    }

    fun callCtrl(client: OkHttpClient, baseUrl: String, path: String, plain: ByteArray): ByteArray {
        val reqBlob = sealCtrl(path, plain)
        val respBlob = HybridCrypto.postRaw(
            client = client,
            url = baseUrl + path,
            body = reqBlob,
            headers = mapOf("X-SD-Session" to sessionHex)
        )
        return openCtrlResponse(reqBlob, respBlob)
    }
}

private class Tls13OnlySocketFactory(private val delegate: SSLSocketFactory) : SSLSocketFactory() {
    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
    override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket =
        patch(delegate.createSocket(s, host, port, autoClose))
    override fun createSocket(host: String?, port: Int): Socket = patch(delegate.createSocket(host, port))
    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        patch(delegate.createSocket(host, port, localHost, localPort))
    override fun createSocket(host: InetAddress?, port: Int): Socket = patch(delegate.createSocket(host, port))
    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        patch(delegate.createSocket(address, port, localAddress, localPort))

    private fun patch(socket: Socket): Socket {
        if (socket is SSLSocket) {
            socket.enabledProtocols = arrayOf("TLSv1.3")
            socket.tcpNoDelay = true
            try {
                socket.sendBufferSize = 512 * 1024
                socket.receiveBufferSize = 512 * 1024
            } catch (_: Exception) {}
        }
        return socket
    }
}

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

/** Parses standard WPA Wi-Fi QR string (`WIFI:T:WPA;S:<ssid>;P:<pass>;;`) into (ssid, password). */
fun parseWifiQr(raw: String): Pair<String, String>? {
    val s = raw.trim()
    if (!s.startsWith("WIFI:", ignoreCase = true)) return null
    val body = s.substring(5)
    var ssid = ""
    var pass = ""
    val sb = StringBuilder()
    var key = ""
    var inKey = true
    var esc = false
    for (ch in body) {
        if (esc) {
            sb.append(ch)
            esc = false
            continue
        }
        if (ch == '\\') {
            esc = true
            continue
        }
        if (inKey && ch == ':') {
            key = sb.toString().uppercase()
            sb.clear()
            inKey = false
        } else if (!inKey && ch == ';') {
            val v = sb.toString()
            when (key) {
                "S" -> ssid = v
                "P" -> pass = v
            }
            sb.clear()
            key = ""
            inKey = true
        } else {
            sb.append(ch)
        }
    }
    return if (ssid.isNotEmpty()) Pair(ssid, pass) else null
}

data class PairedSession(
    val link: ParsedLink,
    val session: HybridClientSession
)

/**
 * Holds the single paired PQ session in RAM.
 * Pairing runs immediately upon scanning the QR code so the PC destroys the one-time QR
 * and locks out any second device right away.
 */
object SessionStore {
    @Volatile
    private var active: PairedSession? = null

    private val _activeHost = MutableStateFlow<String?>(null)
    val activeHost: StateFlow<String?> = _activeHost.asStateFlow()

    fun current(): PairedSession? = active

    fun clear() {
        active = null
        _activeHost.value = null
    }

    /** Executes immediate ML-KEM-768 + X25519 pairing against the PC and stores the session. */
    fun pair(rawQr: String): PairedSession {
        val parsed = HybridCrypto.parseLink(rawQr)
        val client = HybridCrypto.buildPinnedClient(parsed.fingerprint)
        try {
            val session = try {
                HybridCrypto.establishSession(client, parsed)
            } catch (e: HttpStatusException) {
                if (e.code == 403) {
                    throw IOException("QR уже использован или устарел - нажмите «Новый QR» на ПК")
                }
                throw e
            }
            val paired = PairedSession(parsed, session)
            active = paired
            _activeHost.value = parsed.hostPort
            return paired
        } finally {
            try {
                client.dispatcher.cancelAll()
                client.connectionPool.evictAll()
            } catch (_: Exception) {}
        }
    }
}

