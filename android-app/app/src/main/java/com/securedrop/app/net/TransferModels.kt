package com.securedrop.app.net

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class AppThemeId(val key: String, val title: String, val hint: String) {
    JOURNEY("journey", "Странствие", "темно-синяя, с золотом"),
    LIGHT("light", "Светлая", "простая светлая"),
    CLASSIC("classic", "Классическая", "темная с терракотой");

    companion object {
        fun fromKey(k: String?): AppThemeId = entries.firstOrNull { it.key == k } ?: JOURNEY
    }
}

enum class ItemStatus { WAIT, SEND, OK, ERR }

data class SelectedFile(
    val id: String,
    val name: String,        // Relative display/transfer path (e.g. "Camera/IMG_001.jpg")
    val size: Long,
    val filePath: String? = null, // Direct filesystem path (when picked via built-in explorer)
    val uriString: String? = null, // SAF content:// URI (when picked via system picker)
    val textBytes: ByteArray? = null,
    val lastModified: Long = 0L
)

data class TransferItemState(
    val ref: String,
    val name: String,
    val size: Long,
    val status: ItemStatus,
    val note: String,
    val progress: Float,
    val filePath: String? = null,
    val uriString: String? = null,
    val canDeleteLocal: Boolean = false
)

data class ConfirmedFile(
    val ref: String,
    val name: String,
    val size: Long,
    val filePath: String?,
    val uriString: String?,
    val confirmedAtMs: Long = System.currentTimeMillis()
)

data class ReceivedFile(
    val id: String,
    val name: String,
    val size: Long,
    val filePath: String?,
    val uriString: String?,
    val receivedAtMs: Long = System.currentTimeMillis()
) {
    val isApk: Boolean
        get() = name.substringAfterLast('.', "").equals("apk", ignoreCase = true)
    val isTextFile: Boolean
        get() = name.substringAfterLast('.', "").equals("txt", ignoreCase = true) && size in 1..(128 * 1024)
    val isImage: Boolean
        get() = name.substringAfterLast('.', "").lowercase() in ExplorerEntry.IMAGE_EXTS
}

data class PastePreview(
    val fileCount: Int,
    val totalBytes: Long,
    val pathLabel: String? = null,
    val thumbPath: String? = null,
    val strippedImages: Int = 0
)

/**
 * Process-scoped UI draft state so selected files, text draft, and active tab
 * survive screen rotation, theme changes, and returning from external pickers/installers.
 */
object DraftStore {
    private val _queuedFiles = MutableStateFlow<List<SelectedFile>>(emptyList())
    val queuedFiles: StateFlow<List<SelectedFile>> = _queuedFiles.asStateFlow()

    private val _textDraft = MutableStateFlow("")
    val textDraft: StateFlow<String> = _textDraft.asStateFlow()

    private val _textSyncSeq = MutableStateFlow(0)
    val textSyncSeq: StateFlow<Int> = _textSyncSeq.asStateFlow()

    private val _activeTab = MutableStateFlow(0)
    val activeTab: StateFlow<Int> = _activeTab.asStateFlow()

    private val _shareNotice = MutableStateFlow<String?>(null)
    val shareNotice: StateFlow<String?> = _shareNotice.asStateFlow()

    private val _pastePreview = MutableStateFlow<PastePreview?>(null)
    val pastePreview: StateFlow<PastePreview?> = _pastePreview.asStateFlow()

    fun addFiles(files: List<SelectedFile>): Int {
        if (files.isEmpty()) return 0
        val cur = _queuedFiles.value
        val existing = cur.map { it.id }.toSet()
        val added = files.filter { it.id !in existing }
        if (added.isNotEmpty()) {
            _queuedFiles.value = cur + added
        }
        return added.size
    }

    fun toggleFile(file: SelectedFile) {
        val cur = _queuedFiles.value
        _queuedFiles.value = if (cur.any { it.id == file.id }) {
            cur.filterNot { it.id == file.id }
        } else {
            cur + file
        }
    }

    fun removeById(id: String) {
        _queuedFiles.value = _queuedFiles.value.filterNot { it.id == id }
    }

    fun removeByIds(ids: Set<String>) {
        if (ids.isEmpty()) return
        _queuedFiles.value = _queuedFiles.value.filterNot { it.id in ids }
    }

    fun clearQueue() {
        _queuedFiles.value = emptyList()
        _pastePreview.value = null
    }

    fun setPastePreview(preview: PastePreview?) {
        _pastePreview.value = preview
    }

    fun setTextDraft(value: String) {
        _textDraft.value = value
        _textSyncSeq.value = _textSyncSeq.value + 1
    }

    fun appendSharedText(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val cur = _textDraft.value
        _textDraft.value = if (cur.isBlank()) trimmed else "$cur\n$trimmed"
    }

    fun setActiveTab(tab: Int) {
        _activeTab.value = tab
    }

    fun postShareNotice(msg: String) {
        _shareNotice.value = msg
    }

    fun consumeShareNotice(): String? {
        val m = _shareNotice.value
        _shareNotice.value = null
        return m
    }
}

data class UploadState(
    val running: Boolean = false,
    val totalBytes: Long = 0L,
    val sentBytes: Long = 0L,
    val elapsedSec: Double = 0.0,
    val speedMbps: Double = 0.0,
    val etaSec: Long = -1L,
    val message: String = "",
    val succeeded: Boolean = false,
    val cancelled: Boolean = false,
    val items: List<TransferItemState> = emptyList(),
    val confirmedFiles: List<ConfirmedFile> = emptyList()
) {
    val percent: Int
        get() = if (totalBytes <= 0L) 0 else ((sentBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
}

data class DownloadState(
    val running: Boolean = false,
    val totalBytes: Long = 0L,
    val gotBytes: Long = 0L,
    val filesTotal: Int = 0,
    val filesDone: Int = 0,
    val currentFile: String = "",
    val speedMbps: Double = 0.0,
    val etaSec: Long = -1L,
    val message: String = "",
    val succeeded: Boolean = false,
    val cancelled: Boolean = false,
    val receivedFiles: List<ReceivedFile> = emptyList()
) {
    val percent: Int
        get() = if (totalBytes <= 0L) 0 else ((gotBytes * 100L) / totalBytes).toInt().coerceAtLeast(0).coerceAtMost(100)
}

data class HostNetworkOption(
    val label: String,
    val ip: String
)

data class HostState(
    val running: Boolean = false,
    val port: Int = 8443,
    val networks: List<HostNetworkOption> = emptyList(),
    val selectedIp: String? = null,
    val qrLink: String? = null,
    val paired: Boolean = false,
    val receivingActive: Boolean = false,
    val currentRxFile: String = "",
    val rxGotBytes: Long = 0L,
    val rxTotalBytes: Long = 0L,
    val rxSpeedMbps: Double = 0.0,
    val receivedFiles: List<ReceivedFile> = emptyList(),
    val error: String? = null
) {
    val rxPercent: Int
        get() = if (rxTotalBytes <= 0L) 0 else ((rxGotBytes * 100L) / rxTotalBytes).toInt().coerceIn(0, 100)
}

enum class SortMode(val label: String) {
    DATE_DESC("Сначала новые"),
    DATE_ASC("Сначала старые"),
    NAME_ASC("По имени (А-Я)"),
    SIZE_DESC("По размеру (↓)")
}

enum class ExplorerViewMode { LIST, GRID }

data class ExplorerEntry(
    val path: String,
    val name: String,
    val isDir: Boolean,
    val size: Long,
    val lastModified: Long,
    val childCount: Int = 0,
    val extension: String = ""
) {
    val isImage: Boolean
        get() = extension in IMAGE_EXTS
    val isVideo: Boolean
        get() = extension in VIDEO_EXTS
    val isMedia: Boolean
        get() = isImage || isVideo

    companion object {
        val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif")
        val VIDEO_EXTS = setOf("mp4", "mkv", "mov", "avi", "webm", "3gp", "m4v")
    }
}

fun formatBytes(n: Long): String = when {
    n < 1024L -> "$n Б"
    n < 1048576L -> "${n / 1024L} КБ"
    n < 1073741824L -> "%.1f МБ".format(n / 1048576.0)
    else -> "%.2f ГБ".format(n / 1073741824.0)
}

fun formatEta(etaSec: Long): String {
    if (etaSec < 0L) return ""
    if (etaSec < 60L) return "ост. ${etaSec.coerceAtLeast(1L)} с"
    val mins = etaSec / 60L
    val secs = etaSec % 60L
    if (mins < 10L) return if (secs > 0L) "ост. $mins мин $secs с" else "ост. $mins мин"
    if (mins < 60L) return "ост. $mins мин"
    val hrs = mins / 60L
    val remMins = mins % 60L
    return if (remMins > 0L) "ост. $hrs ч $remMins мин" else "ост. $hrs ч"
}

/**
 * Sliding-window throughput & ETA estimator (measures only newly transferred bytes
 * over the most recent [windowMs], never diluted by history or resumed chunks).
 */
class SlidingSpeedTracker(private val windowMs: Long = 4000L) {
    private val samples = ArrayDeque<Pair<Long, Long>>() // (timestampMs, cumulativeNewBytes)
    private var smoothedBps: Double = 0.0

    @Synchronized
    fun reset(nowMs: Long = System.currentTimeMillis()) {
        samples.clear()
        samples.addLast(nowMs to 0L)
        smoothedBps = 0.0
    }

    @Synchronized
    fun record(cumulativeNewBytes: Long, nowMs: Long = System.currentTimeMillis()): Pair<Double, Long> {
        val last = samples.lastOrNull()
        if (last == null || nowMs - last.first >= 150L || cumulativeNewBytes != last.second) {
            samples.addLast(nowMs to cumulativeNewBytes)
        }
        val cutoff = nowMs - windowMs
        while (samples.size > 2 && samples.first().first < cutoff) {
            samples.removeFirst()
        }
        val oldest = samples.firstOrNull() ?: return Pair(0.0, -1L)
        val dtMs = nowMs - oldest.first
        val dBytes = (cumulativeNewBytes - oldest.second).coerceAtLeast(0L)
        if (dtMs < 350L) {
            return Pair(smoothedBps / 1048576.0, -1L)
        }
        val rawBps = dBytes * 1000.0 / dtMs.toDouble()
        smoothedBps = if (dBytes == 0L) {
            smoothedBps * 0.5
        } else if (smoothedBps <= 1.0) {
            rawBps
        } else {
            smoothedBps * 0.35 + rawBps * 0.65
        }
        if (smoothedBps < 1024.0) smoothedBps = 0.0
        return Pair(smoothedBps / 1048576.0, smoothedBps.toLong())
    }

    @Synchronized
    fun estimateEtaSec(remainingBytes: Long): Long {
        if (remainingBytes <= 0L) return 0L
        if (smoothedBps < 16_384.0) return -1L
        return kotlin.math.ceil(remainingBytes / smoothedBps).toLong().coerceAtLeast(1L)
    }
}
