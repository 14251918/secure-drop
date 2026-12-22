package com.securedrop.app.net

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.securedrop.app.crypto.EphemeralTlsCert
import com.securedrop.app.crypto.EphemeralTlsIdentity
import com.securedrop.app.crypto.HostNetworkUtils
import com.securedrop.app.crypto.HostSessionManager
import com.securedrop.app.crypto.HybridCrypto
import com.securedrop.app.crypto.HybridServerSession
import com.securedrop.app.crypto.SessionStore
import com.securedrop.app.crypto.toHex
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

data class HostOutboxEntry(
    val fid: String,
    val name: String,
    val size: Long,
    val readChunk: (offset: Long, maxLen: Int) -> ByteArray
)

private class IncomingUploadState(
    val fid: String,
    val relPath: String,
    val partFile: File,
    val totalChunks: Int,
    val size: Long
) {
    val lock = Any()
    var raf: RandomAccessFile? = null
    val got = HashSet<Int>()
    val hashes: Array<ByteArray?> = arrayOfNulls(totalChunks)
    var bytesReceived: Long = 0L
    var finished: Boolean = false
    var digest: String? = null
    var closing: Boolean = false

    fun closeQuietly() {
        try { raf?.close() } catch (_: Exception) {}
        raf = null
    }
}

/**
 * Embedded HTTP/1.1 Keep-Alive TLS 1.3 Protocol v2 server (pure JVM + Kotlin, fully unit-testable).
 * Implements all 8 endpoints (/k1, /k2, /q, /u, /f, /l, /d, /h) matching transit.py byte-for-byte.
 */
class ProtocolV2HttpServer(
    private val bindAddress: InetAddress,
    requestedPort: Int,
    private val tlsIdentity: EphemeralTlsIdentity,
    val sessionManager: HostSessionManager,
    private val stagingDir: File,
    private val publishReceivedFile: (partFile: File, relPath: String) -> Pair<String?, String?>,
    private val checkExistingFile: (relPath: String, size: Long) -> Boolean,
    private val outboxProvider: () -> List<HostOutboxEntry>,
    private val allowLoopback: Boolean = false,
    private val onRxActivity: ((active: Boolean, fileName: String, got: Long, total: Long, speedMbps: Double) -> Unit)? = null,
    private val onFileReceived: ((ReceivedFile) -> Unit)? = null
) {
    private val fidRegex = Regex("^[0-9a-f]{16}$")
    private val shaRegex = Regex("^[0-9a-f]{64}$")
    private val maxSizeBytes = 64L * 1024 * 1024 * 1024
    private val maxMetaBytes = 8192
    private val chunkSize = HybridCrypto.CHUNK_SIZE

    private val running = AtomicBoolean(false)
    private val connPermits = Semaphore(24)
    private val pool: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "sd-host-worker").apply { isDaemon = true }
    }

    private val stateLock = Any()
    private val doneFids = HashSet<String>()
    private val activeUploads = HashMap<String, IncomingUploadState>()
    private val outboxMap = ConcurrentHashMap<String, HostOutboxEntry>()
    private val outboxHashes = ConcurrentHashMap<String, String>()
    private val cumulativeRxBytes = AtomicLong(0L)
    private val rxSpeedTracker = SlidingSpeedTracker(windowMs = 4000L)

    private var serverSocket: SSLServerSocket? = null
    private var acceptThread: Thread? = null

    val actualPort: Int
        get() = serverSocket?.localPort ?: 0

    init {
        stagingDir.mkdirs()
        val factory = tlsIdentity.sslContext.serverSocketFactory
        val ss = try {
            factory.createServerSocket(requestedPort, 64, bindAddress) as SSLServerSocket
        } catch (_: IOException) {
            factory.createServerSocket(0, 64, bindAddress) as SSLServerSocket
        }
        ss.reuseAddress = true
        ss.enabledProtocols = arrayOf("TLSv1.3")
        serverSocket = ss
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        rxSpeedTracker.reset()
        acceptThread = Thread({
            val ss = serverSocket ?: return@Thread
            while (running.get()) {
                val sock = try {
                    ss.accept() as SSLSocket
                } catch (_: Exception) {
                    if (!running.get()) break
                    continue
                }
                val remoteIp = sock.inetAddress?.hostAddress.orEmpty()
                val allowed = HostNetworkUtils.isPrivateLanIpv4(remoteIp) ||
                    (allowLoopback && (remoteIp == "127.0.0.1" || remoteIp == "::1"))
                if (!allowed || !connPermits.tryAcquire()) {
                    try { sock.close() } catch (_: Exception) {}
                    continue
                }
                pool.execute {
                    try {
                        handleConnection(sock, remoteIp)
                    } catch (_: Exception) {
                    } finally {
                        try { sock.close() } catch (_: Exception) {}
                        connPermits.release()
                    }
                }
            }
        }, "sd-host-accept").apply {
            isDaemon = true
            start()
        }
    }

    fun clearSessionTransfers() {
        synchronized(stateLock) {
            activeUploads.values.forEach { st ->
                synchronized(st.lock) {
                    st.closeQuietly()
                    st.partFile.delete()
                }
            }
            activeUploads.clear()
            doneFids.clear()
            outboxMap.clear()
            outboxHashes.clear()
        }
        emitRxProgress()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        try { acceptThread?.interrupt() } catch (_: Exception) {}
        acceptThread = null
        clearSessionTransfers()
        pool.shutdownNow()
    }

    private fun handleConnection(sock: SSLSocket, remoteIp: String) {
        sock.enabledProtocols = arrayOf("TLSv1.3")
        sock.tcpNoDelay = true
        sock.soTimeout = 45_000
        try {
            sock.sendBufferSize = 512 * 1024
            sock.receiveBufferSize = 512 * 1024
        } catch (_: Exception) {}
        sock.startHandshake()

        val inp = BufferedInputStream(sock.inputStream, 64 * 1024)
        val out = BufferedOutputStream(sock.outputStream, 64 * 1024)

        while (running.get() && !sock.isClosed) {
            val reqLine = try {
                readHeaderLine(inp)
            } catch (_: SocketTimeoutException) {
                break
            } catch (_: IOException) {
                break
            } ?: break
            if (reqLine.isEmpty()) continue

            val parts = reqLine.split(' ')
            if (parts.size < 2) {
                writeResponse(out, 400, ByteArray(0), keepAlive = false)
                break
            }
            val method = parts[0].uppercase()
            val rawTarget = parts[1]
            val path = rawTarget.substringBefore('?')

            val headers = HashMap<String, String>()
            var headerCount = 0
            var malformed = false
            while (true) {
                val line = readHeaderLine(inp)
                if (line == null) {
                    malformed = true
                    break
                }
                if (line.isEmpty()) break
                headerCount++
                if (headerCount > 64) {
                    malformed = true
                    break
                }
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }
            if (malformed) {
                writeResponse(out, 400, ByteArray(0), keepAlive = false)
                break
            }

            if (headers["expect"]?.equals("100-continue", ignoreCase = true) == true) {
                out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
            }

            val connClose = headers["connection"]?.equals("close", ignoreCase = true) == true
            val contentLength = headers["content-length"]?.toIntOrNull() ?: 0

            if (method != "POST") {
                if (contentLength in 1..(chunkSize + 1024)) skipExact(inp, contentLength)
                writeResponse(out, 404, ByteArray(0), keepAlive = !connClose)
                if (connClose) break
                continue
            }

            val keepGoing = dispatchPost(path, headers, contentLength, inp, out, remoteIp, !connClose)
            if (!keepGoing || connClose) break
        }
    }

    private fun dispatchPost(
        path: String,
        headers: Map<String, String>,
        contentLength: Int,
        inp: InputStream,
        out: BufferedOutputStream,
        remoteIp: String,
        keepAlive: Boolean
    ): Boolean {
        return try {
            when (path) {
                "/k1" -> {
                    val body = readBody(inp, contentLength, 256)
                    val resp = sessionManager.handleK1(body)
                    writeResponse(out, 200, resp, keepAlive)
                    true
                }
                "/k2" -> {
                    val body = readBody(inp, contentLength, 4096)
                    val resp = sessionManager.handleK2(body, remoteIp)
                    writeResponse(out, 200, resp, keepAlive)
                    true
                }
                "/q" -> handleQuery(headers, contentLength, inp, out, keepAlive)
                "/u" -> handleUploadChunk(headers, contentLength, inp, out, keepAlive)
                "/f" -> handleFinish(headers, contentLength, inp, out, keepAlive)
                "/l" -> handleList(headers, contentLength, inp, out, keepAlive)
                "/d" -> handleDownloadChunk(headers, contentLength, inp, out, keepAlive)
                "/h" -> handleHash(headers, contentLength, inp, out, keepAlive)
                else -> {
                    if (contentLength in 1..(chunkSize + 1024)) skipExact(inp, contentLength)
                    writeResponse(out, 404, ByteArray(0), keepAlive)
                    true
                }
            }
        } catch (_: SecurityException) {
            writeResponse(out, 403, ByteArray(0), keepAlive = false)
            false
        } catch (_: IllegalArgumentException) {
            writeResponse(out, 400, ByteArray(0), keepAlive = false)
            false
        } catch (_: Exception) {
            try { writeResponse(out, 500, ByteArray(0), keepAlive = false) } catch (_: Exception) {}
            false
        }
    }

    private fun requireSession(headers: Map<String, String>): HybridServerSession =
        sessionManager.getSession(headers["x-sd-session"]) ?: throw SecurityException("Missing session")

    private fun handleQuery(
        headers: Map<String, String>,
        contentLength: Int,
        inp: InputStream,
        out: BufferedOutputStream,
        keepAlive: Boolean
    ): Boolean {
        val sess = requireSession(headers)
        val reqBlob = readBody(inp, contentLength, 512 * 1024)
        val plain = sess.openC2sCtrl(reqBlob, "/q")
        val arr = JSONArray(String(plain, Charsets.UTF_8))
        val itemsObj = JSONObject()
        val count = minOf(arr.length(), 5000)
        for (i in 0 until count) {
            val it = arr.getJSONObject(i)
            val fid = it.optString("id")
            if (!fidRegex.matches(fid)) continue
            val name = cleanRelPath(it.optString("name", "file"))
            val size = it.optLong("size", -1L)
            val entryObj = synchronized(stateLock) {
                when {
                    fid in doneFids -> JSONObject().put("s", "done")
                    fid in activeUploads -> {
                        val st = activeUploads[fid]!!
                        val gotArr = JSONArray()
                        synchronized(st.lock) {
                            st.got.sorted().forEach { idx -> gotArr.put(idx) }
                        }
                        JSONObject().put("s", "part").put("got", gotArr)
                    }
                    else -> {
                        val have = size >= 0L && checkExistingFile(name, size)
                        JSONObject().put("s", if (have) "have" else "new")
                    }
                }
            }
            itemsObj.put(fid, entryObj)
        }
        val respJson = JSONObject().put("chunk", chunkSize).put("items", itemsObj).toString()
        val sealed = sess.sealS2cCtrl(reqBlob, respJson.toByteArray(Charsets.UTF_8))
        writeResponse(out, 200, sealed, keepAlive)
        return true
    }

    private fun handleUploadChunk(
        headers: Map<String, String>,
        contentLength: Int,
        inp: InputStream,
        out: BufferedOutputStream,
        keepAlive: Boolean
    ): Boolean {
        val sess = requireSession(headers)
        val xm = headers["x-m"] ?: throw SecurityException("Missing X-M")
        val sealedMeta = Base64.getDecoder().decode(xm)
        if (sealedMeta.size !in 29..maxMetaBytes) throw SecurityException("Bad X-M length")
        val metaJson = JSONObject(String(sess.openUploadMeta(sealedMeta), Charsets.UTF_8))

        val fid = metaJson.optString("id")
        val idx = metaJson.optInt("idx", -1)
        val total = metaJson.optInt("total", -1)
        val off = metaJson.optLong("off", -1L)
        val size = metaJson.optLong("size", -1L)
        val expectedTotal = maxOf(1, ((size + chunkSize - 1) / chunkSize).toInt())
        val want = minOf(chunkSize.toLong(), size - off).toInt()

        val valid = fidRegex.matches(fid) &&
            size in 0L..maxSizeBytes &&
            total == expectedTotal &&
            idx in 0 until total &&
            off == idx.toLong() * chunkSize &&
            want >= 0 &&
            contentLength == 28 + want

        if (!valid) {
            if (contentLength in 1..(chunkSize + 64)) skipExact(inp, contentLength)
            writeResponse(out, 400, ByteArray(0), keepAlive)
            return true
        }

        val rawChunk = readBody(inp, contentLength, chunkSize + 64)
        val data = sess.openUploadChunk(fid, sealedMeta, rawChunk)
        val chunkDigest = HybridCrypto.sha256(data)

        val st: IncomingUploadState = synchronized(stateLock) {
            if (fid in doneFids) {
                writeResponse(out, 200, "ok".toByteArray(Charsets.US_ASCII), keepAlive)
                return true
            }
            activeUploads[fid]?.also { existing ->
                if (existing.totalChunks != total || existing.size != size) {
                    throw IllegalArgumentException("Upload metadata mismatch")
                }
            } ?: run {
                val rel = cleanRelPath(metaJson.optString("name", "file"))
                val free = stagingDir.usableSpace
                if (free > 0L && free < size + 32L * 1024 * 1024) {
                    writeResponse(out, 507, ByteArray(0), keepAlive = false)
                    return false
                }
                stagingDir.mkdirs()
                val partFile = File(stagingDir, "${fid.take(8)}_${System.nanoTime()}.part")
                val raf = RandomAccessFile(partFile, "rw")
                if (size > 0L) raf.setLength(size)
                IncomingUploadState(fid, rel, partFile, total, size).also { created ->
                    created.raf = raf
                    activeUploads[fid] = created
                }
            }
        }

        var added = 0
        synchronized(st.lock) {
            if (!st.finished && idx !in st.got) {
                val raf = st.raf ?: RandomAccessFile(st.partFile, "rw").also { st.raf = it }
                raf.seek(off)
                if (data.isNotEmpty()) raf.write(data)
                st.got.add(idx)
                st.hashes[idx] = chunkDigest
                added = data.size
                st.bytesReceived += added
                if (st.got.size == st.totalChunks) {
                    st.closeQuietly()
                    st.finished = true
                    st.digest = HybridCrypto.treeRoot(st.size, st.hashes.map { it ?: ByteArray(32) })
                }
            }
        }
        if (added > 0) {
            cumulativeRxBytes.addAndGet(added.toLong())
        }
        emitRxProgress()
        writeResponse(out, 200, "ok".toByteArray(Charsets.US_ASCII), keepAlive)
        return true
    }

    private fun handleFinish(
        headers: Map<String, String>,
        contentLength: Int,
        inp: InputStream,
        out: BufferedOutputStream,
        keepAlive: Boolean
    ): Boolean {
        val sess = requireSession(headers)
        val reqBlob = readBody(inp, contentLength, 4096)
        val req = JSONObject(String(sess.openC2sCtrl(reqBlob, "/f"), Charsets.UTF_8))
        val fid = req.optString("id")
        val sha = req.optString("sha").lowercase()
        if (!fidRegex.matches(fid) || !shaRegex.matches(sha)) {
            throw SecurityException("Invalid finish params")
        }

        val st: IncomingUploadState? = synchronized(stateLock) {
            if (fid in doneFids) {
                val resp = JSONObject().put("s", "ok").toString().toByteArray(Charsets.UTF_8)
                writeResponse(out, 200, sess.sealS2cCtrl(reqBlob, resp), keepAlive)
                return true
            }
            activeUploads[fid]
        }
        if (st == null) {
            val resp = JSONObject().put("s", "none").toString().toByteArray(Charsets.UTF_8)
            writeResponse(out, 200, sess.sealS2cCtrl(reqBlob, resp), keepAlive)
            return true
        }

        val digest: String? = synchronized(st.lock) {
            if (!st.finished) {
                val resp = JSONObject().put("s", "part").toString().toByteArray(Charsets.UTF_8)
                writeResponse(out, 200, sess.sealS2cCtrl(reqBlob, resp), keepAlive)
                return true
            }
            if (st.digest == null || st.closing) {
                val resp = JSONObject().put("s", "wait").toString().toByteArray(Charsets.UTF_8)
                writeResponse(out, 200, sess.sealS2cCtrl(reqBlob, resp), keepAlive)
                return true
            }
            st.closing = true
            st.digest
        }

        if (digest != null && MessageDigest.isEqual(digest.toByteArray(), sha.toByteArray())) {
            val saved = publishReceivedFile(st.partFile, st.relPath)
            synchronized(st.lock) {
                st.closeQuietly()
                st.partFile.delete()
            }
            synchronized(stateLock) {
                activeUploads.remove(fid)
                doneFids.add(fid)
            }
            onFileReceived?.invoke(ReceivedFile(fid, st.relPath, st.size, saved.first, saved.second))
            emitRxProgress()
            val resp = JSONObject()
                .put("s", "ok")
                .put("file", st.relPath)
                .put("dup", false)
                .toString()
                .toByteArray(Charsets.UTF_8)
            writeResponse(out, 200, sess.sealS2cCtrl(reqBlob, resp), keepAlive)
            return true
        }

        synchronized(stateLock) { activeUploads.remove(fid) }
        synchronized(st.lock) {
            st.closeQuietly()
            st.partFile.delete()
        }
        emitRxProgress()
        val resp = JSONObject().put("s", "bad").toString().toByteArray(Charsets.UTF_8)
        writeResponse(out, 200, sess.sealS2cCtrl(reqBlob, resp), keepAlive)
        return true
    }

    private fun handleList(
        headers: Map<String, String>,
        contentLength: Int,
        inp: InputStream,
        out: BufferedOutputStream,
        keepAlive: Boolean
    ): Boolean {
        val sess = requireSession(headers)
        val reqBlob = readBody(inp, contentLength, 4096)
        val plain = sess.openC2sCtrl(reqBlob, "/l")
        if (!plain.contentEquals("ls".toByteArray(Charsets.US_ASCII))) {
            throw SecurityException("Expected ls")
        }
        val entries = outboxProvider()
        val filesArr = JSONArray()
        val freshIds = HashSet<String>()
        outboxMap.clear()
        for (e in entries) {
            outboxMap[e.fid] = e
            freshIds.add(e.fid)
            filesArr.put(JSONObject().put("id", e.fid).put("name", e.name).put("size", e.size))
        }
        outboxHashes.keys.removeIf { it !in freshIds }
        val resp = JSONObject().put("chunk", chunkSize).put("files", filesArr).toString().toByteArray(Charsets.UTF_8)
        writeResponse(out, 200, sess.sealS2cCtrl(reqBlob, resp), keepAlive)
        return true
    }

    private fun handleDownloadChunk(
        headers: Map<String, String>,
        contentLength: Int,
        inp: InputStream,
        out: BufferedOutputStream,
        keepAlive: Boolean
    ): Boolean {
        val sess = requireSession(headers)
        val reqBlob = readBody(inp, contentLength, 4096)
        val req = JSONObject(String(sess.openC2sCtrl(reqBlob, "/d"), Charsets.UTF_8))
        val fid = req.optString("id")
        val idx = req.optInt("idx", -1)
        val entry = outboxMap[fid]
        if (entry == null || idx < 0 || idx.toLong() * chunkSize > entry.size) {
            writeResponse(out, 404, ByteArray(0), keepAlive)
            return true
        }
        val off = idx.toLong() * chunkSize
        val want = minOf(chunkSize.toLong(), entry.size - off).toInt().coerceAtLeast(0)
        val data = try {
            if (want == 0) ByteArray(0) else entry.readChunk(off, want)
        } catch (_: Exception) {
            writeResponse(out, 404, ByteArray(0), keepAlive)
            return true
        }
        val sealed = sess.sealDownloadChunk(fid, reqBlob, data)
        writeResponse(out, 200, sealed, keepAlive)
        return true
    }

    private fun handleHash(
        headers: Map<String, String>,
        contentLength: Int,
        inp: InputStream,
        out: BufferedOutputStream,
        keepAlive: Boolean
    ): Boolean {
        val sess = requireSession(headers)
        val reqBlob = readBody(inp, contentLength, 4096)
        val req = JSONObject(String(sess.openC2sCtrl(reqBlob, "/h"), Charsets.UTF_8))
        val fid = req.optString("id")
        val entry = outboxMap[fid]
        if (entry == null) {
            writeResponse(out, 404, ByteArray(0), keepAlive)
            return true
        }
        val existing = outboxHashes[fid]
        val respObj = when {
            existing == null -> {
                if (outboxHashes.putIfAbsent(fid, "") == null) {
                    pool.execute {
                        val computed = try {
                            computeEntryTreeHash(entry)
                        } catch (_: Exception) {
                            "!"
                        }
                        outboxHashes[fid] = computed
                    }
                }
                JSONObject().put("s", "wait")
            }
            existing.isEmpty() -> JSONObject().put("s", "wait")
            existing == "!" -> JSONObject().put("s", "err")
            else -> JSONObject().put("s", "ok").put("sha", existing)
        }
        writeResponse(out, 200, sess.sealS2cCtrl(reqBlob, respObj.toString().toByteArray(Charsets.UTF_8)), keepAlive)
        return true
    }

    private fun computeEntryTreeHash(entry: HostOutboxEntry): String {
        val totalChunks = maxOf(1, ((entry.size + chunkSize - 1) / chunkSize).toInt())
        val hashes = ArrayList<ByteArray>(totalChunks)
        for (i in 0 until totalChunks) {
            val off = i.toLong() * chunkSize
            val want = minOf(chunkSize.toLong(), entry.size - off).toInt().coerceAtLeast(0)
            val data = if (want == 0) ByteArray(0) else entry.readChunk(off, want)
            hashes.add(HybridCrypto.sha256(data))
        }
        return HybridCrypto.treeRoot(entry.size, hashes)
    }

    private fun emitRxProgress() {
        val cb = onRxActivity ?: return
        var active = false
        var name = ""
        var got = 0L
        var total = 0L
        synchronized(stateLock) {
            if (activeUploads.isNotEmpty()) {
                active = true
                val list = activeUploads.values.toList()
                name = list.first().relPath.substringAfterLast('/')
                if (list.size > 1) name += " (+${list.size - 1})"
                for (st in list) {
                    synchronized(st.lock) {
                        got += st.bytesReceived
                        total += st.size
                    }
                }
            }
        }
        val speed = if (active) rxSpeedTracker.record(cumulativeRxBytes.get()).first else 0.0
        if (!active) rxSpeedTracker.reset()
        cb(active, name, got, total, speed)
    }

    private fun cleanRelPath(raw: String): String {
        val parts = raw.replace('\\', '/').split('/')
            .map { seg -> seg.replace(Regex("[<>:\"|?*\\x00-\\x1f]"), "_").trim().trimEnd('.', ' ').take(120) }
            .filter { it.isNotEmpty() && it != "." && it != ".." }
            .takeLast(6)
        return if (parts.isEmpty()) "file" else parts.joinToString("/")
    }

    private fun readHeaderLine(inp: InputStream): String? {
        val buf = ByteArrayOutputStream(128)
        var prev = -1
        while (true) {
            val b = inp.read()
            if (b == -1) return if (buf.size() == 0) null else buf.toString("ISO-8859-1")
            if (b == '\n'.code) {
                val arr = buf.toByteArray()
                val end = if (prev == '\r'.code && arr.isNotEmpty()) arr.size - 1 else arr.size
                return String(arr, 0, end, Charsets.ISO_8859_1)
            }
            if (buf.size() > 16 * 1024) throw IllegalArgumentException("Header too long")
            buf.write(b)
            prev = b
        }
    }

    private fun readBody(inp: InputStream, length: Int, limit: Int): ByteArray {
        if (length !in 1..limit) throw IllegalArgumentException("Invalid Content-Length: $length")
        val out = ByteArray(length)
        var off = 0
        while (off < length) {
            val n = inp.read(out, off, length - off)
            if (n < 0) throw IOException("Truncated body")
            off += n
        }
        return out
    }

    private fun skipExact(inp: InputStream, length: Int) {
        val buf = ByteArray(minOf(length, 8192))
        var left = length
        while (left > 0) {
            val n = inp.read(buf, 0, minOf(buf.size, left))
            if (n < 0) break
            left -= n
        }
    }

    private fun writeResponse(out: BufferedOutputStream, code: Int, body: ByteArray, keepAlive: Boolean) {
        val reason = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            507 -> "Insufficient Storage"
            else -> "Error"
        }
        val conn = if (keepAlive) "keep-alive" else "close"
        val head = "HTTP/1.1 $code $reason\r\nContent-Length: ${body.size}\r\nConnection: $conn\r\n\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }
}

/**
 * Android singleton controller for Phone-to-Phone Host Mode (starts local TLS 1.3 Protocol v2 server
 * and exposes live QR code, pairing state, received files, and DraftStore outbox).
 */
object PhoneHostServer {
    private const val DEFAULT_PORT = 8443

    private val _state = MutableStateFlow(HostState())
    val state: StateFlow<HostState> = _state.asStateFlow()

    private val lock = Any()
    private val rng = SecureRandom()
    @Volatile private var server: ProtocolV2HttpServer? = null
    @Volatile private var currentPsk: ByteArray = ByteArray(0)
    @Volatile private var currentFp: String = ""
    @Volatile private var networks: List<HostNetworkOption> = emptyList()
    @Volatile private var selectedIp: String? = null
    @Volatile private var pairedFlag: Boolean = false
    @Volatile private var rxActive: Boolean = false
    @Volatile private var rxFile: String = ""
    @Volatile private var rxGot: Long = 0L
    @Volatile private var rxTotal: Long = 0L
    @Volatile private var rxSpeed: Double = 0.0
    @Volatile private var lastError: String? = null
    private val receivedList = mutableListOf<ReceivedFile>()
    private val receivedLock = Any()

    val isRunning: Boolean
        get() = _state.value.running

    fun start(ctx: Context): String? {
        val appCtx = ctx.applicationContext
        synchronized(lock) {
            if (server != null) return null
            if (TransferEngine.running || ReceiveEngine.running) {
                return "Дождитесь завершения текущей передачи"
            }
            val found = HostNetworkUtils.findLocalIpv4Addresses().map { HostNetworkOption(it.first, it.second) }
            if (found.isEmpty()) {
                lastError = "Подключитесь к Wi-Fi или включите точку доступа"
                publish()
                return lastError
            }
            try {
                // Close any old client session when switching this phone into Host mode
                SessionStore.clear()
                val identity = EphemeralTlsCert.generate()
                val psk = ByteArray(32).also { rng.nextBytes(it) }
                val stagingDir = File(appCtx.getExternalFilesDir(null) ?: appCtx.filesDir, "host_rx").apply { mkdirs() }
                stagingDir.listFiles()?.forEach { it.delete() }

                val sm = HostSessionManager(psk, identity.fingerprintHex) {
                    pairedFlag = true
                    currentPsk = ByteArray(0)
                    publish()
                }
                val srv = ProtocolV2HttpServer(
                    bindAddress = InetAddress.getByName("0.0.0.0"),
                    requestedPort = DEFAULT_PORT,
                    tlsIdentity = identity,
                    sessionManager = sm,
                    stagingDir = stagingDir,
                    publishReceivedFile = { part, rel -> publishToDownloads(appCtx, part, rel) },
                    checkExistingFile = { rel, size -> checkExisting(rel, size) },
                    outboxProvider = { buildAndroidOutbox(appCtx) },
                    onRxActivity = { act, fn, g, t, spd ->
                        rxActive = act
                        rxFile = fn
                        rxGot = g
                        rxTotal = t
                        rxSpeed = spd
                        publish()
                    },
                    onFileReceived = { rf ->
                        synchronized(receivedLock) {
                            receivedList.removeAll { it.id == rf.id }
                            receivedList.add(0, rf)
                        }
                        publish()
                    }
                )
                srv.start()
                server = srv
                currentPsk = psk
                currentFp = identity.fingerprintHex
                networks = found
                selectedIp = found.first().ip
                pairedFlag = false
                rxActive = false
                rxFile = ""
                rxGot = 0L
                rxTotal = 0L
                rxSpeed = 0.0
                lastError = null
                publish()
                return null
            } catch (e: Exception) {
                lastError = "Не удалось запустить сервер: ${e.message}"
                publish()
                return lastError
            }
        }
    }

    fun rotateQr() {
        synchronized(lock) {
            val srv = server ?: return
            val found = HostNetworkUtils.findLocalIpv4Addresses().map { HostNetworkOption(it.first, it.second) }
            if (found.isNotEmpty()) {
                networks = found
                if (selectedIp !in found.map { it.ip }) selectedIp = found.first().ip
            }
            val newPsk = ByteArray(32).also { rng.nextBytes(it) }
            srv.clearSessionTransfers()
            srv.sessionManager.rotate(newPsk, currentFp)
            currentPsk = newPsk
            pairedFlag = false
            rxActive = false
            rxFile = ""
            rxGot = 0L
            rxTotal = 0L
            rxSpeed = 0.0
            lastError = null
            publish()
        }
    }

    fun selectIp(ip: String) {
        synchronized(lock) {
            if (networks.any { it.ip == ip }) {
                selectedIp = ip
                publish()
            }
        }
    }

    fun clearReceivedList() {
        synchronized(receivedLock) { receivedList.clear() }
        publish()
    }

    fun stop() {
        synchronized(lock) {
            val srv = server
            server = null
            srv?.stop()
            currentPsk.fill(0)
            currentPsk = ByteArray(0)
            currentFp = ""
            networks = emptyList()
            selectedIp = null
            pairedFlag = false
            rxActive = false
            rxFile = ""
            rxGot = 0L
            rxTotal = 0L
            rxSpeed = 0.0
            lastError = null
            publish()
        }
    }

    fun notificationLine(): String {
        val st = _state.value
        return when {
            !st.running -> "Режим приема остановлен"
            st.receivingActive -> {
                val spd = if (st.rxSpeedMbps >= 0.1) " · %.1f МБ/с".format(st.rxSpeedMbps) else ""
                "Прием ${st.rxPercent}%$spd · ${st.currentRxFile}"
            }
            st.paired -> "Телефон подключен · обмен активен"
            else -> "Ожидание подключения по QR..."
        }
    }

    private fun publish() {
        val srv = server
        val ip = selectedIp
        val link = if (srv != null && !pairedFlag && ip != null && currentPsk.size == 32 && currentFp.length == 64) {
            HostNetworkUtils.buildQrLink(ip, srv.actualPort, currentFp, currentPsk)
        } else {
            null
        }
        val rxCopy = synchronized(receivedLock) { receivedList.toList() }
        _state.value = HostState(
            running = srv != null,
            port = srv?.actualPort ?: DEFAULT_PORT,
            networks = networks,
            selectedIp = ip,
            qrLink = link,
            paired = pairedFlag,
            receivingActive = rxActive,
            currentRxFile = rxFile,
            rxGotBytes = rxGot,
            rxTotalBytes = rxTotal,
            rxSpeedMbps = rxSpeed,
            receivedFiles = rxCopy,
            error = lastError
        )
    }

    private fun checkExisting(relPath: String, size: Long): Boolean {
        val baseDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "SecureDrop"
        )
        return ReceiveEngine.findExistingInDir(baseDir, relPath, size) != null
    }

    private fun publishToDownloads(ctx: Context, part: File, relPath: String): Pair<String?, String?> {
        val hasAllFiles = Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()
        if (hasAllFiles) {
            val root = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "SecureDrop"
            )
            val target = uniqueFile(File(root, relPath))
            target.parentFile?.mkdirs()
            part.copyTo(target, overwrite = false)
            MediaScannerConnection.scanFile(ctx, arrayOf(target.absolutePath), null, null)
            return Pair(target.absolutePath, null)
        }
        if (Build.VERSION.SDK_INT >= 29) {
            val subDir = relPath.substringBeforeLast('/', "")
            val fileName = relPath.substringAfterLast('/')
            val relMedia = Environment.DIRECTORY_DOWNLOADS + "/SecureDrop" +
                if (subDir.isNotEmpty()) "/$subDir" else ""
            val resolver = ctx.contentResolver
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relMedia)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                ?: throw IOException("Не удалось создать файл $fileName")
            try {
                val out = resolver.openOutputStream(uri) ?: throw IOException("Не удалось записать $fileName")
                out.use { o -> FileInputStream(part).use { it.copyTo(o, 1 shl 20) } }
                cv.clear()
                cv.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, cv, null, null)
                return Pair(null, uri.toString())
            } catch (e: Exception) {
                try { resolver.delete(uri, null, null) } catch (_: Exception) {}
                throw e
            }
        }
        return Pair(null, null)
    }

    private fun uniqueFile(target: File): File {
        if (!target.exists()) return target
        val parent = target.parentFile
        val name = target.name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var n = 1
        while (true) {
            val cand = File(parent, "$base($n)$ext")
            if (!cand.exists()) return cand
            n++
        }
    }

    private fun buildAndroidOutbox(ctx: Context): List<HostOutboxEntry> {
        val result = ArrayList<HostOutboxEntry>()
        val seen = HashSet<String>()

        for (sf in DraftStore.queuedFiles.value) {
            if (sf.textBytes != null) {
                val bytes = sf.textBytes
                val fid = HybridCrypto.sha256("txt|${sf.id}|${bytes.size}".toByteArray()).toHex().take(16)
                if (seen.add(fid)) {
                    result.add(
                        HostOutboxEntry(fid, sf.name, bytes.size.toLong()) { off, maxLen ->
                            val s = off.toInt()
                            val end = minOf(bytes.size, s + maxLen)
                            bytes.copyOfRange(s, end)
                        }
                    )
                }
            } else if (sf.filePath != null) {
                val f = File(sf.filePath)
                if (!f.isFile || !f.canRead()) continue
                val size = f.length()
                val fid = HybridCrypto.sha256("${sf.name}|$size|${f.lastModified()}".toByteArray()).toHex().take(16)
                if (seen.add(fid)) {
                    result.add(
                        HostOutboxEntry(fid, sf.name, size) { off, maxLen ->
                            RandomAccessFile(f, "r").use { raf ->
                                raf.seek(off)
                                val buf = ByteArray(maxLen)
                                val n = raf.read(buf)
                                if (n <= 0) ByteArray(0) else if (n == buf.size) buf else buf.copyOf(n)
                            }
                        }
                    )
                }
            } else if (sf.uriString != null) {
                val uri = Uri.parse(sf.uriString)
                val size = sf.size.coerceAtLeast(0L)
                val fid = HybridCrypto.sha256("${sf.name}|$size|${sf.uriString}".toByteArray()).toHex().take(16)
                if (seen.add(fid)) {
                    result.add(
                        HostOutboxEntry(fid, sf.name, size) { off, maxLen ->
                            ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                                FileInputStream(pfd.fileDescriptor).channel.use { ch ->
                                    val buf = ByteArray(maxLen)
                                    val bb = java.nio.ByteBuffer.wrap(buf)
                                    var pos = off
                                    while (bb.hasRemaining()) {
                                        val n = ch.read(bb, pos)
                                        if (n < 0) break
                                        pos += n
                                    }
                                    val got = bb.position()
                                    if (got == buf.size) buf else buf.copyOf(got)
                                }
                            } ?: ByteArray(0)
                        }
                    )
                }
            }
        }

        val draftText = DraftStore.textDraft.value.trim()
        if (draftText.isNotEmpty()) {
            val bytes = draftText.toByteArray(Charsets.UTF_8)
            val hash = HybridCrypto.sha256(bytes).toHex()
            val fid = hash.take(16)
            if (seen.add(fid)) {
                val name = "text-${hash.take(6)}.txt"
                result.add(
                    HostOutboxEntry(fid, name, bytes.size.toLong()) { off, maxLen ->
                        val s = off.toInt()
                        val end = minOf(bytes.size, s + maxLen)
                        bytes.copyOfRange(s, end)
                    }
                )
            }
        }
        return result
    }

    /** Renders a crisp black-on-white QR code Bitmap using ZXing (no hardcoded Compose Color literals). */
    fun renderQrBitmap(content: String, sizePx: Int = 560): Bitmap? {
        return try {
            val hints = mapOf(
                EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
                EncodeHintType.MARGIN to 2
            )
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
            val w = matrix.width
            val h = matrix.height
            val pixels = IntArray(w * h)
            val dark = android.graphics.Color.BLACK
            val light = android.graphics.Color.WHITE
            for (y in 0 until h) {
                val rowOff = y * w
                for (x in 0 until w) {
                    pixels[rowOff + x] = if (matrix.get(x, y)) dark else light
                }
            }
            Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
        } catch (_: Exception) {
            null
        }
    }
}
