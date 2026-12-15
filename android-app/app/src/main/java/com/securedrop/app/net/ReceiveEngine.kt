package com.securedrop.app.net

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.securedrop.app.crypto.AdaptiveConcurrencyGate
import com.securedrop.app.crypto.HttpStatusException
import com.securedrop.app.crypto.HybridClientSession
import com.securedrop.app.crypto.HybridCrypto
import com.securedrop.app.crypto.ParsedLink
import com.securedrop.app.crypto.SessionStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Parallel 4-worker post-quantum authenticated receiver (PC «отдать» -> Download/SecureDrop).
 * Preserves subfolders, supports resumable downloads, verifies chunk-tree SHA-256 before publish.
 */
object ReceiveEngine {
    private const val PARALLEL_WORKERS = 6
    private const val STALE_MS = 7L * 24 * 60 * 60 * 1000
    private val ID_REGEX = Regex("^[0-9a-f]{16}$")

    private val _state = MutableStateFlow(DownloadState())
    val state: StateFlow<DownloadState> = _state.asStateFlow()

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
    @Volatile private var totalBytes: Long = 0L
    @Volatile private var filesTotal: Int = 0
    @Volatile private var filesDone: Int = 0
    @Volatile private var currentFile: String = ""
    @Volatile private var message: String = ""
    @Volatile private var succeededFlag: Boolean = false
    @Volatile private var startedAt: Long = 0L
    private val gotBytes = AtomicLong(0L)
    private val newlyGotBytes = AtomicLong(0L)
    private val speedTracker = SlidingSpeedTracker(windowMs = 4000L)
    private val receivedList = mutableListOf<ReceivedFile>()
    private val receivedLock = Any()

    @Synchronized
    fun prepare(): String? {
        if (running || TransferEngine.running) return "Передача уже выполняется"
        val paired = SessionStore.current() ?: return "Сначала отсканируйте QR на ПК"
        activeLink = paired.link
        activeSession = paired.session
        cancelled = false
        claimed.set(false)
        totalBytes = 0L
        filesTotal = 0
        filesDone = 0
        currentFile = ""
        message = "Подключение к ПК..."
        succeededFlag = false
        startedAt = System.currentTimeMillis()
        gotBytes.set(0L)
        newlyGotBytes.set(0L)
        synchronized(receivedLock) { receivedList.clear() }
        speedTracker.reset()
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
        message = "Отмена приема..."
        activeGate?.wakeAll()
        val client = activeClient
        val threads = activeThreads
        val runThread = activeRunThread
        // Close sockets off Main Thread to avoid NetworkOnMainThreadException
        Thread({
            try { client?.dispatcher?.cancelAll() } catch (_: Exception) {}
            try { client?.connectionPool?.evictAll() } catch (_: Exception) {}
            try { runThread?.interrupt() } catch (_: Exception) {}
            threads.forEach { t -> try { t.interrupt() } catch (_: Exception) {} }
        }, "sd-dn-cancel").start()
        publishSnapshot()
    }

    fun clearReceivedList() {
        synchronized(receivedLock) { receivedList.clear() }
        publishSnapshot()
    }

    private fun recordReceived(rf: ReceivedFile) {
        synchronized(receivedLock) {
            receivedList.removeAll { it.id == rf.id }
            receivedList.add(0, rf)
        }
    }

    private fun receivedSnapshot(): List<ReceivedFile> = synchronized(receivedLock) { receivedList.toList() }

    fun percent(): Int = _state.value.percent
    fun succeeded(): Boolean = _state.value.succeeded

    fun tickSpeed() {
        if (running) publishSnapshot()
    }

    fun notificationLine(isFinal: Boolean = false): String {
        val st = _state.value
        if (isFinal) return st.message.ifEmpty { "Прием завершен" }
        val spd = if (st.speedMbps >= 0.1) " · %.1f МБ/с".format(st.speedMbps) else ""
        val eta = formatEta(st.etaSec).let { if (it.isNotEmpty()) " · $it" else "" }
        return "Прием ${st.filesDone}/${st.filesTotal} · ${st.percent}%$spd$eta"
    }

    fun run(ctx: Context) {
        val link = activeLink ?: run { abort(); return }
        val client = HybridCrypto.buildPinnedClient(link.fingerprint)
        activeClient = client
        activeRunThread = Thread.currentThread()
        try {
            val rxDir = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "rx").apply { mkdirs() }
            val now = System.currentTimeMillis()
            rxDir.listFiles()?.forEach { if (now - it.lastModified() > STALE_MS) it.delete() }

            val session = activeSession ?: throw IOException("Нет подключения - отсканируйте QR на ПК")

            if (cancelled) throw IOException("Отменено")
            val listPlain = try {
                session.callCtrl(client, link.baseUrl, "/l", "ls".toByteArray(Charsets.US_ASCII))
            } catch (e: HttpStatusException) {
                if (e.code == 403) {
                    SessionStore.clear()
                    throw IOException("Подключение сброшено на ПК - отсканируйте новый QR")
                }
                throw e
            }
            val listObj = JSONObject(String(listPlain, Charsets.UTF_8))
            val chunkSize = listObj.optInt("chunk", HybridCrypto.CHUNK_SIZE)
            val arr = listObj.getJSONArray("files")
            filesTotal = arr.length()
            if (filesTotal == 0) {
                succeededFlag = true
                message = "На ПК в папке «отдать» нет файлов"
                return
            }

            for (i in 0 until filesTotal) {
                totalBytes += arr.getJSONObject(i).getLong("size")
            }
            publishSnapshot()

            var skipped = 0
            for (i in 0 until filesTotal) {
                if (cancelled) break
                val o = arr.getJSONObject(i)
                val fid = o.getString("id")
                val size = o.getLong("size")
                if (!ID_REGEX.matches(fid) || size < 0L) {
                    throw IOException("Некорректный список файлов от сервера")
                }
                val relPath = cleanRelPath(o.getString("name"))
                currentFile = relPath
                publishSnapshot()

                val existingLoc = findExisting(ctx, relPath, size)
                if (existingLoc != null) {
                    // Already on phone: skip downloading and do NOT clutter the "Newly received" install list
                    gotBytes.addAndGet(size)
                    skipped++
                } else {
                    val savedLoc = downloadParallel(ctx, client, link, session, rxDir, fid, relPath, size, chunkSize)
                    recordReceived(ReceivedFile(fid, relPath, size, savedLoc.first, savedLoc.second))
                }
                filesDone++
                publishSnapshot()
            }

            if (cancelled) {
                message = "Прием отменен"
            } else {
                succeededFlag = true
                val received = filesDone - skipped
                message = "Получено файлов: $received" +
                    (if (skipped > 0) " (уже были: $skipped)" else "") +
                    " → Download/SecureDrop"
            }
        } catch (e: Exception) {
            message = if (cancelled) "Прием отменен" else (e.message ?: "Ошибка приема")
        } finally {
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

    private fun downloadParallel(
        ctx: Context,
        client: OkHttpClient,
        link: ParsedLink,
        session: HybridClientSession,
        rxDir: File,
        fid: String,
        relPath: String,
        size: Long,
        chunkSize: Int
    ): Pair<String?, String?> {
        val part = File(rxDir, "$fid.part")
        val meta = File(rxDir, "$fid.meta")
        val totalChunks = maxOf(1, ((size + chunkSize - 1) / chunkSize).toInt())
        val chunkHashes = arrayOfNulls<ByteArray>(totalChunks)
        val headerSize = 20L // "SDM2"(4) + size(8) + chunkSize(4) + totalChunks(4)
        val slotSize = 33L   // flag(1) + sha256(32)
        val expectedMetaSize = headerSize + totalChunks.toLong() * slotSize

        val metaLock = Any()
        val canResume = part.exists() && part.length() == size && meta.exists() && meta.length() == expectedMetaSize
        val metaRaf = RandomAccessFile(meta, "rw")
        val raf = RandomAccessFile(part, "rw")
        try {
            var resumedBytes = 0L
            var validMeta = false
            if (canResume) {
                val hdr = ByteArray(20)
                metaRaf.seek(0)
                if (metaRaf.read(hdr) == 20) {
                    val bb = ByteBuffer.wrap(hdr)
                    val magicOk = hdr[0] == 'S'.code.toByte() && hdr[1] == 'D'.code.toByte() &&
                        hdr[2] == 'M'.code.toByte() && hdr[3] == '2'.code.toByte()
                    bb.position(4)
                    val mSize = bb.long
                    val mChunk = bb.int
                    val mTotal = bb.int
                    if (magicOk && mSize == size && mChunk == chunkSize && mTotal == totalChunks) {
                        validMeta = true
                        val slot = ByteArray(33)
                        for (i in 0 until totalChunks) {
                            metaRaf.readFully(slot)
                            if (slot[0] == 1.toByte()) {
                                chunkHashes[i] = slot.copyOfRange(1, 33)
                                val cLen = minOf(chunkSize.toLong(), size - i.toLong() * chunkSize).coerceAtLeast(0L)
                                resumedBytes += cLen
                            }
                        }
                    }
                }
            }
            if (!validMeta) {
                raf.setLength(size)
                metaRaf.setLength(expectedMetaSize)
                metaRaf.seek(0)
                val hdr = ByteBuffer.allocate(20)
                hdr.put("SDM2".toByteArray(Charsets.US_ASCII))
                hdr.putLong(size)
                hdr.putInt(chunkSize)
                hdr.putInt(totalChunks)
                metaRaf.write(hdr.array())
                val zeros = ByteArray(33 * minOf(totalChunks, 256))
                var left = totalChunks.toLong() * slotSize
                while (left > 0L) {
                    val step = minOf(zeros.size.toLong(), left).toInt()
                    metaRaf.write(zeros, 0, step)
                    left -= step
                }
            } else if (resumedBytes > 0L) {
                // Resumed bytes count toward progress bar, NOT toward newlyGotBytes speed tracker!
                gotBytes.addAndGet(resumedBytes)
                publishSnapshot()
            }

            val todo = (0 until totalChunks).filter { chunkHashes[it] == null }
            val ch = raf.channel
            val nextTodoPos = AtomicInteger(0)
            val firstErr = AtomicReference<Throwable?>(null)
            val workerCount = minOf(PARALLEL_WORKERS, todo.size)
            val gate = AdaptiveConcurrencyGate(maxLimit = maxOf(1, workerCount), initialLimit = minOf(2, maxOf(1, workerCount)))
            activeGate = gate
            val workers = (0 until workerCount).map {
                Thread({
                    val md = MessageDigest.getInstance("SHA-256")
                    while (!cancelled && firstErr.get() == null) {
                        if (!gate.acquire { cancelled || firstErr.get() != null }) break
                        try {
                            val posIdx = nextTodoPos.getAndIncrement()
                            if (posIdx >= todo.size) break
                            val idx = todo[posIdx]
                            val data = fetchChunkWithRetry(client, link, session, fid, idx, gate)
                            val expectedLen = minOf(chunkSize.toLong(), size - idx.toLong() * chunkSize).coerceAtLeast(0L)
                            if (data.size.toLong() != expectedLen) {
                                throw IOException("Файл на ноутбуке изменился: $relPath")
                            }
                            md.reset()
                            md.update(data)
                            val digest = md.digest()

                            val bb = ByteBuffer.wrap(data)
                            var pos = idx.toLong() * chunkSize
                            while (bb.hasRemaining()) {
                                pos += ch.write(bb, pos)
                            }
                            chunkHashes[idx] = digest
                            synchronized(metaLock) {
                                metaRaf.seek(headerSize + idx.toLong() * slotSize)
                                metaRaf.write(1)
                                metaRaf.write(digest)
                            }
                            gotBytes.addAndGet(data.size.toLong())
                            newlyGotBytes.addAndGet(data.size.toLong())
                            publishSnapshot()
                        } catch (t: Throwable) {
                            firstErr.compareAndSet(null, t)
                            break
                        } finally {
                            gate.release()
                        }
                    }
                }, "sd-dn-$it").also { it.start() }
            }
            activeThreads = workers
            workers.forEach {
                try { it.join() } catch (_: InterruptedException) {}
            }
            activeThreads = emptyList()
            activeGate?.wakeAll()
            activeGate = null
            firstErr.get()?.let { throw it }
            if (cancelled) throw IOException("Отменено")
        } finally {
            try { metaRaf.close() } catch (_: Exception) {}
            try { raf.close() } catch (_: Exception) {}
        }

        val mine = HybridCrypto.treeRoot(size, chunkHashes.map { it ?: ByteArray(32) })
        val remote = fetchRemoteHash(client, link, session, fid)
        if (!mine.equals(remote, ignoreCase = true)) {
            part.delete()
            meta.delete()
            gotBytes.addAndGet(-size)
            throw IOException("Ошибка проверки файла $relPath - повторите прием")
        }
        val saved = publishToDownloads(ctx, part, relPath)
        part.delete()
        meta.delete()
        return saved
    }

    private fun fetchChunkWithRetry(
        client: OkHttpClient,
        link: ParsedLink,
        session: HybridClientSession,
        fid: String,
        idx: Int,
        gate: AdaptiveConcurrencyGate
    ): ByteArray {
        val reqPlain = JSONObject().put("id", fid).put("idx", idx).toString().toByteArray(Charsets.UTF_8)
        var attempt = 0
        while (true) {
            if (cancelled) throw IOException("Отменено")
            try {
                val t0 = System.currentTimeMillis()
                val reqBlob = session.sealCtrl("/d", reqPlain)
                val respBlob = HybridCrypto.postRaw(
                    client = client,
                    url = link.baseUrl + "/d",
                    body = reqBlob,
                    headers = mapOf("X-SD-Session" to session.sessionHex)
                )
                gate.onSuccess(System.currentTimeMillis() - t0)
                return session.openDownloadChunk(fid, reqBlob, respBlob)
            } catch (e: Exception) {
                if (cancelled) throw e
                gate.onFailure()
                if (e is HttpStatusException && e.code == 403) {
                    throw IOException("ПК отклонил ключ - отсканируйте QR заново")
                }
                if (e is HttpStatusException && e.code == 404) {
                    throw IOException("Файл на ПК был удален")
                }
                attempt++
                if (attempt > 25) throw IOException("Нет связи с ноутбуком: ${e.message}")
                try {
                    Thread.sleep(minOf(400L * attempt, 3000L))
                } catch (_: InterruptedException) {
                    throw IOException("Отменено")
                }
            }
        }
    }

    private fun fetchRemoteHash(
        client: OkHttpClient,
        link: ParsedLink,
        session: HybridClientSession,
        fid: String
    ): String {
        val reqPlain = JSONObject().put("id", fid).toString().toByteArray(Charsets.UTF_8)
        val t0 = System.currentTimeMillis()
        while (true) {
            if (cancelled) throw IOException("Отменено")
            val resp = JSONObject(String(session.callCtrl(client, link.baseUrl, "/h", reqPlain), Charsets.UTF_8))
            when (resp.optString("s")) {
                "ok" -> return resp.getString("sha")
                "wait" -> {
                    if (System.currentTimeMillis() - t0 > 600_000L) throw IOException("Таймаут проверки на ПК")
                    try {
                        Thread.sleep(350)
                    } catch (_: InterruptedException) {
                        throw IOException("Отменено")
                    }
                }
                else -> throw IOException("Ноутбук не смог прочитать файл")
            }
        }
    }

    private fun cleanRelPath(raw: String): String {
        val parts = raw.replace('\\', '/').split('/')
            .map { seg -> seg.replace(Regex("[<>:\"|?*\\x00-\\x1f]"), "_").trim().trimEnd('.', ' ').take(120) }
            .filter { it.isNotEmpty() && it != "." && it != ".." }
            .takeLast(6)
        return if (parts.isEmpty()) "file" else parts.joinToString("/")
    }

    internal fun matchesSameOrSuffixedName(candidateName: String, targetName: String): Boolean {
        if (candidateName == targetName) return true
        val dot = targetName.lastIndexOf('.')
        val base = if (dot > 0) targetName.substring(0, dot) else targetName
        val ext = if (dot > 0) targetName.substring(dot) else ""
        if (!candidateName.startsWith(base) || !candidateName.endsWith(ext)) return false
        val middle = candidateName.substring(base.length, candidateName.length - ext.length)
        if (middle.isEmpty()) return true
        val trimmed = if (middle.startsWith(" ")) middle.substring(1) else middle
        return trimmed.length >= 3 && trimmed.startsWith("(") && trimmed.endsWith(")") &&
            trimmed.substring(1, trimmed.length - 1).all { it.isDigit() }
    }

    internal fun findExistingInDir(baseDir: File, relPath: String, size: Long): File? {
        val direct = File(baseDir, relPath)
        if (direct.isFile && direct.length() == size) return direct
        val parent = direct.parentFile ?: return null
        val targetName = direct.name
        val siblings = parent.listFiles() ?: return null
        return siblings.firstOrNull { f ->
            f.isFile && f.length() == size && matchesSameOrSuffixedName(f.name, targetName)
        }
    }

    private fun findExisting(ctx: Context, relPath: String, size: Long): Pair<String?, String?>? {
        val baseDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "SecureDrop"
        )
        findExistingInDir(baseDir, relPath, size)?.let { return Pair(it.absolutePath, null) }

        if (Build.VERSION.SDK_INT >= 29) {
            val fileName = relPath.substringAfterLast('/')
            val dot = fileName.lastIndexOf('.')
            val base = if (dot > 0) fileName.substring(0, dot) else fileName
            val ext = if (dot > 0) fileName.substring(dot) else ""
            return try {
                ctx.contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME),
                    "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? AND ${MediaStore.MediaColumns.SIZE}=? AND " +
                        "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                    arrayOf("$base%$ext", size.toString(), Environment.DIRECTORY_DOWNLOADS + "/SecureDrop%"),
                    null
                )?.use { c ->
                    while (c.moveToNext()) {
                        val disp = c.getString(1) ?: continue
                        if (matchesSameOrSuffixedName(disp, fileName)) {
                            val id = c.getLong(0)
                            val uri = android.content.ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                            return@use Pair(null, uri.toString())
                        }
                    }
                    null
                }
            } catch (_: Exception) {
                null
            }
        }
        return null
    }

    private fun publishToDownloads(ctx: Context, part: File, relPath: String): Pair<String?, String?> {
        // Direct write when MANAGE_EXTERNAL_STORAGE is granted (instant, preserves nested folders!)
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

    private fun publishSnapshot() {
        val now = System.currentTimeMillis()
        val elapsed = if (startedAt > 0L) (now - startedAt).coerceAtLeast(1L) / 1000.0 else 0.0
        val got = gotBytes.get()
        val (speed, eta) = if (running) {
            val (mbps, _) = speedTracker.record(newlyGotBytes.get(), now)
            val rem = (totalBytes - got).coerceAtLeast(0L)
            Pair(mbps, speedTracker.estimateEtaSec(rem))
        } else {
            val avg = if (elapsed > 0.2) (newlyGotBytes.get() / 1048576.0) / elapsed else 0.0
            Pair(avg, -1L)
        }
        _state.value = DownloadState(
            running = running,
            totalBytes = totalBytes,
            gotBytes = got,
            filesTotal = filesTotal,
            filesDone = filesDone,
            currentFile = currentFile,
            speedMbps = speed,
            etaSec = eta,
            message = message,
            succeeded = succeededFlag && !cancelled,
            cancelled = cancelled,
            receivedFiles = receivedSnapshot()
        )
    }
}
