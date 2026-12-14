package com.securedrop.app.net

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.util.Base64
import com.securedrop.app.crypto.AdaptiveConcurrencyGate
import com.securedrop.app.crypto.HttpStatusException
import com.securedrop.app.crypto.HybridClientSession
import com.securedrop.app.crypto.HybridCrypto
import com.securedrop.app.crypto.ParsedLink
import com.securedrop.app.crypto.SessionStore
import com.securedrop.app.crypto.toHex
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

private class FatalTransferError(msg: String) : Exception(msg)

private interface ByteSource {
    fun read(off: Long, buf: ByteArray, len: Int): Int
    fun close()
}

private class MemorySource(private val data: ByteArray) : ByteSource {
    override fun read(off: Long, buf: ByteArray, len: Int): Int {
        val s = off.toInt()
        val n = minOf(len, data.size - s)
        if (n <= 0) return 0
        System.arraycopy(data, s, buf, 0, n)
        return n
    }
    override fun close() {}
}

private class DirectFileSource(private val raf: RandomAccessFile, private val ch: FileChannel) : ByteSource {
    override fun read(off: Long, buf: ByteArray, len: Int): Int {
        val bb = ByteBuffer.wrap(buf, 0, len)
        var pos = off
        while (bb.hasRemaining()) {
            val n = ch.read(bb, pos)
            if (n < 0) break
            pos += n
        }
        return bb.position()
    }
    override fun close() {
        try { ch.close() } catch (_: Exception) {}
        try { raf.close() } catch (_: Exception) {}
    }
}

private class SafChannelSource(
    private val pfd: ParcelFileDescriptor,
    private val ch: FileChannel,
    private val tmp: File?
) : ByteSource {
    override fun read(off: Long, buf: ByteArray, len: Int): Int {
        val bb = ByteBuffer.wrap(buf, 0, len)
        var pos = off
        while (bb.hasRemaining()) {
            val n = ch.read(bb, pos)
            if (n < 0) break
            pos += n
        }
        return bb.position()
    }
    override fun close() {
        try { ch.close() } catch (_: Exception) {}
        try { pfd.close() } catch (_: Exception) {}
        try { tmp?.delete() } catch (_: Exception) {}
    }
}

private class UploadItem(
    val ref: String,
    val filePath: String?,
    val uriString: String?,
    val textBytes: ByteArray?,
    val name: String,
    val size: Long,
    val fid: String
) {
    @Volatile var chunkSize: Int = HybridCrypto.CHUNK_SIZE
    @Volatile var totalChunks: Int = maxOf(1, ((size + HybridCrypto.CHUNK_SIZE - 1) / HybridCrypto.CHUNK_SIZE).toInt())
    @Volatile var chunkHashes: Array<ByteArray?> = arrayOfNulls(totalChunks)
    val done = AtomicInteger(0)
    val remaining = AtomicInteger(0)

    fun configureChunkSize(cs: Int) {
        chunkSize = cs
        totalChunks = maxOf(1, ((size + cs - 1) / cs).toInt())
        chunkHashes = arrayOfNulls(totalChunks)
    }

    @Volatile var status: ItemStatus = ItemStatus.WAIT
    @Volatile var note: String = ""
    @Volatile var srv: String = "new"
    @Volatile var got: Set<Int> = emptySet()
    @Volatile var failed: Boolean = false
    @Volatile var src: ByteSource? = null
}

private class ChunkJob(val item: UploadItem, val idx: Int)

private class WorkerBuffers(chunkSize: Int) {
    val plain = ByteArray(chunkSize)
    val out = ByteArray(12 + chunkSize + 16)
    val cipher: Cipher = Cipher.getInstance("AES/GCM/NoPadding")
    val sha: MessageDigest = MessageDigest.getInstance("SHA-256")
}

object TransferEngine {
    private const val PARALLEL_WORKERS = 8
    private const val DEAD_MS = 180_000L

    private val _state = MutableStateFlow(UploadState())
    val state: StateFlow<UploadState> = _state.asStateFlow()

    @Volatile var running: Boolean = false
        private set
    private val claimed = AtomicBoolean(false)
    @Volatile private var cancelled: Boolean = false
    @Volatile private var activeClient: OkHttpClient? = null
    @Volatile private var activeGate: AdaptiveConcurrencyGate? = null
    @Volatile private var activeThreads: List<Thread> = emptyList()
    @Volatile private var activeRunThread: Thread? = null
    @Volatile private var activeLink: ParsedLink? = null
    @Volatile private var activeSession: HybridClientSession? = null
    @Volatile private var activeItems: List<UploadItem> = emptyList()
    @Volatile private var totalBytes: Long = 0L
    @Volatile private var startedAt: Long = 0L
    @Volatile private var endedAt: Long = 0L
    @Volatile private var message: String = ""
    private val sentBytes = AtomicLong(0L)
    private val newlySentBytes = AtomicLong(0L)
    private val lastOkMs = AtomicLong(0L)
    private val speedTracker = SlidingSpeedTracker(windowMs = 4000L)
    private val confirmedList = mutableListOf<ConfirmedFile>()
    private val confirmedLock = Any()

    @Synchronized
    fun prepare(ctx: Context, selected: List<SelectedFile>): String? {
        if (running || ReceiveEngine.running) return "Передача уже выполняется"
        val paired = SessionStore.current() ?: return "Сначала отсканируйте QR на ПК"
        val parsed = paired.link
        val list = ArrayList<UploadItem>()
        val seen = HashSet<String>()
        for (sf in selected) {
            if (sf.textBytes != null) {
                val fid = shaId("text|${System.nanoTime()}|${sf.name}")
                list.add(UploadItem(sf.id, null, null, sf.textBytes, sf.name, sf.textBytes.size.toLong(), fid))
            } else if (sf.filePath != null) {
                val f = File(sf.filePath)
                if (!f.isFile || !f.canRead()) continue
                val size = f.length()
                val lm = f.lastModified()
                val fid = shaId("${sf.name}|$size|$lm")
                if (!seen.add(fid)) continue
                list.add(UploadItem(sf.id, sf.filePath, null, null, sf.name, size, fid))
            } else if (sf.uriString != null) {
                val (size, lm) = statUri(ctx, sf.uriString, sf.size)
                val key = if (lm > 0L) "${sf.name}|$size|$lm" else "${sf.name}|$size|${sf.uriString}"
                val fid = shaId(key)
                if (!seen.add(fid)) continue
                list.add(UploadItem(sf.id, null, sf.uriString, null, sf.name, size, fid))
            }
        }
        if (list.isEmpty()) return "Нет доступных файлов для отправки"

        activeLink = parsed
        activeSession = paired.session
        activeItems = list
        totalBytes = list.sumOf { it.size }
        sentBytes.set(0L)
        newlySentBytes.set(0L)
        speedTracker.reset()
        cancelled = false
        claimed.set(false)
        startedAt = System.currentTimeMillis()
        endedAt = 0L
        message = "Подключение к ПК..."
        running = true
        publishSnapshot()
        return null
    }

    fun claim(): Boolean = running && claimed.compareAndSet(false, true)

    @Synchronized
    fun abort() {
        running = false
        claimed.set(false)
        publishSnapshot()
    }

    fun cancel() {
        if (!running) return
        cancelled = true
        message = "Отмена…"
        activeGate?.wakeAll()
        val client = activeClient
        val threads = activeThreads
        val runThread = activeRunThread
        // Never close sockets on Android Main Thread (avoids NetworkOnMainThreadException!)
        Thread({
            try { client?.dispatcher?.cancelAll() } catch (_: Exception) {}
            try { client?.connectionPool?.evictAll() } catch (_: Exception) {}
            try { runThread?.interrupt() } catch (_: Exception) {}
            threads.forEach { t -> try { t.interrupt() } catch (_: Exception) {} }
        }, "sd-up-cancel").start()
        publishSnapshot()
    }

    fun removeConfirmed(refs: Set<String>) {
        synchronized(confirmedLock) {
            confirmedList.removeAll { it.ref in refs }
        }
        publishSnapshot()
    }

    fun clearConfirmed() {
        synchronized(confirmedLock) {
            confirmedList.clear()
        }
        publishSnapshot()
    }

    fun confirmedSnapshot(): List<ConfirmedFile> = synchronized(confirmedLock) { confirmedList.toList() }

    fun percent(): Int = _state.value.percent
    fun succeeded(): Boolean = _state.value.succeeded

    fun tickSpeed() {
        if (running) publishSnapshot()
    }

    fun notificationLine(isFinal: Boolean = false): String {
        val st = _state.value
        if (isFinal) return st.message.ifEmpty { "Передача завершена" }
        val ok = st.items.count { it.status == ItemStatus.OK }
        val spd = if (st.speedMbps >= 0.1) " · %.1f МБ/с".format(st.speedMbps) else ""
        val eta = formatEta(st.etaSec).let { if (it.isNotEmpty()) " · $it" else "" }
        return "$ok/${st.items.size} · ${st.percent}%$spd$eta"
    }

    fun run(ctx: Context) {
        val link = activeLink ?: run { abort(); return }
        val client = HybridCrypto.buildPinnedClient(link.fingerprint)
        activeClient = client
        activeRunThread = Thread.currentThread()
        try {
            // Clean any leftover temp files from previous interrupted cloud streams
            try {
                ctx.cacheDir.listFiles()?.forEach {
                    if (it.name.startsWith("sd2_") && it.name.endsWith(".tmp")) it.delete()
                }
            } catch (_: Exception) {}

            // 1. Reuse already-established Post-Quantum session (paired at QR scan time)
            val session = activeSession ?: throw IOException("Нет подключения - отсканируйте QR на ПК")

            if (cancelled) throw IOException("Отменено")
            message = "Проверка файлов на ПК..."
            publishSnapshot()

            // 2. Query server state (/q)
            val qArr = JSONArray()
            for (x in activeItems) {
                qArr.put(JSONObject().put("id", x.fid).put("name", x.name).put("size", x.size))
            }
            val qRespBytes = try {
                session.callCtrl(client, link.baseUrl, "/q", qArr.toString().toByteArray(Charsets.UTF_8))
            } catch (e: HttpStatusException) {
                if (e.code == 403) {
                    SessionStore.clear()
                    throw IOException("Подключение сброшено на ПК - отсканируйте новый QR")
                }
                throw e
            }
            val qObj = JSONObject(String(qRespBytes, Charsets.UTF_8))
            val negotiatedChunk = qObj.optInt("chunk", HybridCrypto.CHUNK_SIZE).coerceIn(64 * 1024, 4 * 1024 * 1024)
            val itemsMap = qObj.getJSONObject("items")
            for (x in activeItems) {
                x.configureChunkSize(negotiatedChunk)
                val r = itemsMap.optJSONObject(x.fid)
                x.srv = r?.optString("s", "new") ?: "new"
                val g = r?.optJSONArray("got")
                if (g != null) {
                    x.got = (0 until g.length()).map { g.getInt(it) }.toSet()
                }
            }

            val ordered = activeItems.filter { it.srv != "have" } + activeItems.filter { it.srv == "have" }
            totalBytes = ordered.filter { it.srv != "done" }.sumOf { it.size }
            sentBytes.set(0L)
            newlySentBytes.set(0L)
            speedTracker.reset()
            lastOkMs.set(System.currentTimeMillis())
            message = "Передача файлов…"

            val jobs = ArrayList<ChunkJob>()
            for (x in ordered) {
                if (x.srv == "done") {
                    x.status = ItemStatus.OK
                    x.note = "подтвержден на ПК"
                    x.done.set(x.totalChunks)
                    recordConfirmed(x)
                    continue
                }
                val todo = (0 until x.totalChunks).filter { it !in x.got }
                x.done.set(x.totalChunks - todo.size)
                for (i in x.got) sentBytes.addAndGet(chunkLen(x, i).toLong())
                if (todo.isEmpty()) {
                    x.remaining.set(1)
                    jobs.add(ChunkJob(x, -1))
                } else {
                    x.remaining.set(todo.size)
                    x.note = if (x.srv == "part") "докачка" else ""
                    for (i in todo) jobs.add(ChunkJob(x, i))
                }
            }
            publishSnapshot()

            val nextIdx = AtomicInteger(0)
            val workerCount = minOf(PARALLEL_WORKERS, jobs.size)
            val gate = AdaptiveConcurrencyGate(maxLimit = maxOf(1, workerCount), initialLimit = minOf(2, maxOf(1, workerCount)))
            activeGate = gate
            val threads = (0 until workerCount).map {
                Thread({
                    workerLoop(ctx, client, link, session, jobs, nextIdx, negotiatedChunk, gate)
                }, "sd-up-$it").also { it.start() }
            }
            activeThreads = threads
            threads.forEach {
                try { it.join() } catch (_: InterruptedException) {}
            }
            activeThreads = emptyList()

            for (x in ordered) {
                closeSource(x)
                if (x.status == ItemStatus.WAIT || x.status == ItemStatus.SEND) {
                    x.status = ItemStatus.ERR
                    x.note = if (cancelled) "отменено" else "не завершен"
                }
            }

            val okCount = activeItems.count { it.status == ItemStatus.OK }
            message = when {
                cancelled -> "Отменено"
                okCount == activeItems.size -> "Готово: отправлено файлов - $okCount"
                else -> "Подтверждено $okCount из ${activeItems.size}"
            }
        } catch (e: Exception) {
            message = if (cancelled) "Отменено" else (e.message ?: "Ошибка передачи")
            for (x in activeItems) {
                closeSource(x)
                if (x.status == ItemStatus.WAIT || x.status == ItemStatus.SEND) {
                    x.status = ItemStatus.ERR
                    x.note = message
                }
            }
        } finally {
            endedAt = System.currentTimeMillis()
            running = false
            claimed.set(false)
            activeGate?.wakeAll()
            activeGate = null
            activeThreads = emptyList()
            activeRunThread = null
            try {
                client.dispatcher.cancelAll()
                client.connectionPool.evictAll()
            } catch (_: Exception) {}
            activeClient = null
            publishSnapshot()
        }
    }

    private fun workerLoop(
        ctx: Context,
        client: OkHttpClient,
        link: ParsedLink,
        session: HybridClientSession,
        jobs: List<ChunkJob>,
        nextIdx: AtomicInteger,
        chunkSize: Int,
        gate: AdaptiveConcurrencyGate
    ) {
        val bufs = WorkerBuffers(chunkSize)
        while (!cancelled) {
            if (!gate.acquire { cancelled }) break
            try {
                val k = nextIdx.getAndIncrement()
                if (k >= jobs.size) break
                val job = jobs[k]
                val item = job.item
                if (!item.failed && job.idx >= 0) {
                    try {
                        val src = openOrGetSource(ctx, item)
                        if (sendChunkWithRetry(client, link, session, item, src, job.idx, bufs, gate)) {
                            item.done.incrementAndGet()
                        }
                    } catch (e: Exception) {
                        markFailed(item, e)
                    }
                }
                finishChunk(ctx, client, link, session, item, bufs)
                publishSnapshot()
            } finally {
                gate.release()
            }
        }
    }

    private fun sendChunkWithRetry(
        client: OkHttpClient,
        link: ParsedLink,
        session: HybridClientSession,
        item: UploadItem,
        src: ByteSource,
        idx: Int,
        bufs: WorkerBuffers,
        gate: AdaptiveConcurrencyGate
    ): Boolean {
        val off = idx.toLong() * item.chunkSize
        val len = chunkLen(item, idx)
        val readN = try {
            src.read(off, bufs.plain, len)
        } catch (e: Exception) {
            throw FatalTransferError("Файл не читается: ${e.message}")
        }
        if (readN != len) throw FatalTransferError("Файл изменился во время чтения")

        // Single-pass per-chunk SHA-256 while bytes are hot in CPU cache (zero extra disk pass!)
        bufs.sha.reset()
        bufs.sha.update(bufs.plain, 0, len)
        item.chunkHashes[idx] = bufs.sha.digest()

        val metaJson = JSONObject()
            .put("id", item.fid)
            .put("name", item.name)
            .put("idx", idx)
            .put("total", item.totalChunks)
            .put("off", off)
            .put("size", item.size)
            .toString()
            .toByteArray(Charsets.UTF_8)

        val t0 = System.currentTimeMillis()
        var attempt = 0
        while (!cancelled) {
            try {
                // Fresh deterministic nonce on every attempt (even retries!)
                val sealedMeta = session.sealMeta(metaJson)
                val chunkNonce = HybridCrypto.makeNonce(
                    HybridCrypto.DIR_C2S,
                    HybridCrypto.PURPOSE_CHUNK,
                    session.nextSeq()
                )
                System.arraycopy(chunkNonce, 0, bufs.out, 0, 12)
                bufs.cipher.init(
                    Cipher.ENCRYPT_MODE,
                    session.uploadKeySpec(item.fid),
                    GCMParameterSpec(128, chunkNonce)
                )
                bufs.cipher.updateAAD(session.sessionId + HybridCrypto.sha256(sealedMeta))
                val encLen = bufs.cipher.doFinal(bufs.plain, 0, len, bufs.out, 12)

                val reqStart = System.currentTimeMillis()
                HybridCrypto.postRaw(
                    client = client,
                    url = link.baseUrl + "/u",
                    body = bufs.out,
                    length = 12 + encLen,
                    headers = mapOf(
                        "X-SD-Session" to session.sessionHex,
                        "X-M" to Base64.encodeToString(sealedMeta, Base64.NO_WRAP)
                    )
                )
                gate.onSuccess(System.currentTimeMillis() - reqStart)
                sentBytes.addAndGet(len.toLong())
                newlySentBytes.addAndGet(len.toLong())
                lastOkMs.set(System.currentTimeMillis())
                if (!item.failed && item.note.startsWith("повтор")) item.note = ""
                return true
            } catch (e: FatalTransferError) {
                throw e
            } catch (e: Exception) {
                if (cancelled) return false
                gate.onFailure()
                if (e is HttpStatusException && e.code == 507) {
                    throw FatalTransferError("На ноутбуке закончилось место на диске")
                }
                if (e is HttpStatusException && e.code in intArrayOf(400, 403, 404, 413)) {
                    throw FatalTransferError("Ноутбук отклонил кусок (код ${e.code})")
                }
                attempt++
                val now = System.currentTimeMillis()
                if (now - t0 > DEAD_MS || now - lastOkMs.get() > DEAD_MS) {
                    throw IOException("Обрыв связи на куске ${idx + 1}/${item.totalChunks}: ${e.message}")
                }
                if (!item.failed) item.note = "повтор #$attempt…"
                publishSnapshot()
                try {
                    Thread.sleep(minOf(400L * attempt, 3000L))
                } catch (_: InterruptedException) {
                    return false
                }
            }
        }
        return false
    }

    private fun finishChunk(
        ctx: Context,
        client: OkHttpClient,
        link: ParsedLink,
        session: HybridClientSession,
        item: UploadItem,
        bufs: WorkerBuffers
    ) {
        if (item.remaining.decrementAndGet() != 0) return
        if (!item.failed && !cancelled && item.done.get() >= item.totalChunks) {
            try {
                verifyAndConfirm(ctx, client, link, session, item, bufs)
            } catch (e: Exception) {
                markFailed(item, e)
            }
        }
        closeSource(item)
        synchronized(item) {
            if (!item.failed) {
                if (item.done.get() >= item.totalChunks && !cancelled) {
                    item.status = ItemStatus.OK
                    item.note = "подтвержден на ПК"
                    recordConfirmed(item)
                } else {
                    item.status = ItemStatus.ERR
                    item.note = if (cancelled) "отменено" else "не все части доставлены"
                }
            }
        }
    }

    private fun verifyAndConfirm(
        ctx: Context,
        client: OkHttpClient,
        link: ParsedLink,
        session: HybridClientSession,
        item: UploadItem,
        bufs: WorkerBuffers
    ) {
        item.note = "сверка…"
        publishSnapshot()

        // Fill any missing chunk hashes ONLY for resumed chunks that came from a prior partial upload
        val src = openOrGetSource(ctx, item)
        for (i in 0 until item.totalChunks) {
            if (item.chunkHashes[i] == null) {
                if (cancelled) throw IOException("Отменено")
                val off = i.toLong() * item.chunkSize
                val len = chunkLen(item, i)
                val n = src.read(off, bufs.plain, len)
                if (n != len) throw FatalTransferError("Файл изменился до завершения проверки")
                bufs.sha.reset()
                bufs.sha.update(bufs.plain, 0, n)
                item.chunkHashes[i] = bufs.sha.digest()
            }
        }
        val hashes = item.chunkHashes.map { it ?: ByteArray(32) }
        val rootSha = HybridCrypto.treeRoot(item.size, hashes)
        val reqPlain = JSONObject().put("id", item.fid).put("sha", rootSha).toString().toByteArray(Charsets.UTF_8)

        val t0 = System.currentTimeMillis()
        var attempt = 0
        while (true) {
            if (cancelled) throw IOException("Отменено")
            val resp = try {
                JSONObject(String(session.callCtrl(client, link.baseUrl, "/f", reqPlain), Charsets.UTF_8))
            } catch (e: Exception) {
                if (e is HttpStatusException && e.code in intArrayOf(400, 403, 404)) {
                    throw FatalTransferError("Ноутбук отклонил подтверждение (код ${e.code})")
                }
                if (System.currentTimeMillis() - t0 > DEAD_MS) {
                    throw IOException("Нет подтверждения от ПК: ${e.message}")
                }
                attempt++
                try {
                    Thread.sleep(minOf(400L * attempt, 3000L))
                } catch (_: InterruptedException) {
                    throw IOException("Отменено")
                }
                continue
            }
            when (resp.optString("s")) {
                "ok" -> return
                "wait" -> try {
                    Thread.sleep(300)
                } catch (_: InterruptedException) {
                    throw IOException("Отменено")
                }
                "bad" -> throw FatalTransferError("Ошибка проверки файла - отправьте его еще раз")
                else -> throw FatalTransferError("ПК не подтвердил файл")
            }
        }
    }

    private fun recordConfirmed(item: UploadItem) {
        if (item.filePath == null && item.uriString == null) return
        synchronized(confirmedLock) {
            if (confirmedList.none { it.ref == item.ref }) {
                confirmedList.add(
                    ConfirmedFile(
                        ref = item.ref,
                        name = item.name,
                        size = item.size,
                        filePath = item.filePath,
                        uriString = item.uriString
                    )
                )
            }
        }
    }

    private fun openOrGetSource(ctx: Context, item: UploadItem): ByteSource = synchronized(item) {
        item.src ?: openSource(ctx, item).also {
            item.src = it
            if (!item.failed) item.status = ItemStatus.SEND
        }
    }

    private fun openSource(ctx: Context, item: UploadItem): ByteSource {
        if (item.textBytes != null) return MemorySource(item.textBytes)
        if (item.filePath != null) {
            val raf = RandomAccessFile(File(item.filePath), "r")
            return DirectFileSource(raf, raf.channel)
        }
        val uri = Uri.parse(item.uriString)
        val pfd = ctx.contentResolver.openFileDescriptor(uri, "r")
            ?: throw FatalTransferError("Не удалось открыть файл")
        val ch = FileInputStream(pfd.fileDescriptor).channel
        try {
            ch.position()
            return SafChannelSource(pfd, ch, null)
        } catch (_: Exception) {
            try { ch.close() } catch (_: Exception) {}
            try { pfd.close() } catch (_: Exception) {}
        }
        val tmp = File.createTempFile("sd2_", ".tmp", ctx.cacheDir)
        val ins = ctx.contentResolver.openInputStream(uri)
            ?: throw FatalTransferError("Не удалось прочитать файл")
        try {
            ins.use { i ->
                tmp.outputStream().use { o ->
                    val copyBuf = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelled) throw IOException("Отменено")
                        val n = i.read(copyBuf)
                        if (n < 0) break
                        o.write(copyBuf, 0, n)
                    }
                }
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
        val pfd2 = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY)
        return SafChannelSource(pfd2, FileInputStream(pfd2.fileDescriptor).channel, tmp)
    }

    private fun closeSource(item: UploadItem) {
        synchronized(item) {
            try { item.src?.close() } catch (_: Exception) {}
            item.src = null
        }
    }

    private fun markFailed(item: UploadItem, e: Exception) {
        synchronized(item) {
            if (!item.failed) {
                item.failed = true
                item.status = ItemStatus.ERR
                item.note = e.message ?: "ошибка"
            }
        }
    }

    private fun chunkLen(item: UploadItem, idx: Int): Int =
        minOf(item.chunkSize.toLong(), item.size - idx.toLong() * item.chunkSize)
            .toInt()
            .coerceAtLeast(0)

    private fun statUri(ctx: Context, uriStr: String, fallback: Long): Pair<Long, Long> {
        var size = 0L
        var lm = 0L
        try {
            ctx.contentResolver.query(Uri.parse(uriStr), null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                    val li = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    if (li >= 0 && !c.isNull(li)) lm = c.getLong(li)
                }
            }
        } catch (_: Exception) {}
        if (size <= 0L) size = fallback
        if (size <= 0L) {
            try {
                ctx.contentResolver.openFileDescriptor(Uri.parse(uriStr), "r")?.use { size = it.statSize }
            } catch (_: Exception) {}
        }
        return Pair(size.coerceAtLeast(0L), lm)
    }

    private fun shaId(s: String): String =
        HybridCrypto.sha256(s.toByteArray(Charsets.UTF_8)).toHex().substring(0, 16)

    private fun publishSnapshot() {
        val now = if (running) System.currentTimeMillis() else endedAt
        val elapsed = if (startedAt > 0L) ((now - startedAt).coerceAtLeast(0L)) / 1000.0 else 0.0
        val sent = sentBytes.get()
        val (speed, eta) = if (running) {
            val (mbps, _) = speedTracker.record(newlySentBytes.get(), now)
            val rem = (totalBytes - sent).coerceAtLeast(0L)
            Pair(mbps, speedTracker.estimateEtaSec(rem))
        } else {
            val avg = if (elapsed > 0.2) (newlySentBytes.get() / 1048576.0) / elapsed else 0.0
            Pair(avg, -1L)
        }
        val itemStates = activeItems.map { x ->
            TransferItemState(
                ref = x.ref,
                name = x.name,
                size = x.size,
                status = x.status,
                note = x.note,
                progress = if (x.status == ItemStatus.OK) 1f else (x.done.get().toFloat() / x.totalChunks),
                filePath = x.filePath,
                uriString = x.uriString,
                canDeleteLocal = x.status == ItemStatus.OK && (x.filePath != null || x.uriString != null)
            )
        }
        val allOk = !cancelled && activeItems.isNotEmpty() && activeItems.all { it.status == ItemStatus.OK }
        _state.value = UploadState(
            running = running,
            totalBytes = totalBytes,
            sentBytes = sent,
            elapsedSec = elapsed,
            speedMbps = speed,
            etaSec = eta,
            message = message,
            succeeded = allOk,
            cancelled = cancelled,
            items = itemStates,
            confirmedFiles = confirmedSnapshot()
        )
    }
}
