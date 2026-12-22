package com.securedrop.app.explorer

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.LruCache
import android.util.Size
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import com.securedrop.app.net.ConfirmedFile
import com.securedrop.app.net.ExplorerEntry
import com.securedrop.app.net.SelectedFile
import com.securedrop.app.net.SortMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class StorageShortcut(
    val id: String,
    val label: String,
    val path: String
)

data class DeleteResult(
    val deletedCount: Int,
    val freedBytes: Long,
    val failedNames: List<String>,
    val deletedRefs: Set<String>
)

enum class OpenFileResult {
    OPENED,
    NEED_INSTALL_PERMISSION,
    NOT_FOUND,
    NO_APP_FOUND
}

data class ClipboardImportResult(
    val files: List<SelectedFile> = emptyList(),
    val text: String? = null,
    val strippedImages: Int = 0,
    val sourcePaths: List<String> = emptyList(),
    val error: String? = null
)

data class StagedClipUri(
    val uri: Uri,
    val pfd: ParcelFileDescriptor?,
    val mime: String?,
    val displayName: String?
)

data class CapturedClip(
    val uris: List<StagedClipUri> = emptyList(),
    val textItems: List<String> = emptyList(),
    val clipTimestampMs: Long = 0L,
    val fromSystemClipboard: Boolean = false
) {
    val hasMediaUris: Boolean get() = uris.isNotEmpty()
    val isEmpty: Boolean get() = uris.isEmpty() && textItems.isEmpty()
}

data class FileOpResult(
    val okCount: Int,
    val failedNames: List<String>,
    val message: String,
    val affectedPaths: Set<String> = emptySet()
)

enum class BatchRenameMode {
    TEMPLATE,
    REPLACE
}

data class BatchRenamePreviewItem(
    val sourcePath: String,
    val oldName: String,
    val newName: String
)

object FileExplorerRepo {
    private const val MAX_RECURSIVE_FILES = 2000
    private const val MAX_DEPTH = 7

    private val thumbCache = object : LruCache<String, Bitmap>(120) {}

    fun clearThumbCache() {
        thumbCache.evictAll()
    }

    fun hasAllFilesAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= 30) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
    }

    fun primaryRoot(): File = Environment.getExternalStorageDirectory()

    fun receivedFolder(): File = File(
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
        "SecureDrop"
    )

    fun shortcuts(): List<StorageShortcut> {
        val root = primaryRoot()
        val list = mutableListOf(
            StorageShortcut("root", "Память", root.absolutePath)
        )
        val candidates = listOf(
            "camera" to ("Камера" to File(root, "DCIM/Camera")),
            "downloads" to ("Загрузки" to File(root, Environment.DIRECTORY_DOWNLOADS)),
            "received" to ("Принятые" to receivedFolder()),
            "screenshots" to ("Скриншоты" to File(root, "Pictures/Screenshots")),
            "dcim_shots" to ("Скриншоты" to File(root, "DCIM/Screenshots")),
            "telegram" to ("Telegram" to File(root, "Android/media/org.telegram.messenger/Telegram")),
            "tg_legacy" to ("Telegram" to File(root, "Telegram")),
            "docs" to ("Документы" to File(root, Environment.DIRECTORY_DOCUMENTS)),
            "pictures" to ("Картинки" to File(root, Environment.DIRECTORY_PICTURES)),
            "movies" to ("Видео" to File(root, Environment.DIRECTORY_MOVIES))
        )
        val seenLabels = mutableSetOf("Память")
        for ((id, pair) in candidates) {
            val (label, dir) = pair
            if (label in seenLabels) continue
            if (id == "received") {
                dir.mkdirs()
                list.add(StorageShortcut(id, label, dir.absolutePath))
                seenLabels.add(label)
            } else if (dir.exists() && dir.isDirectory) {
                list.add(StorageShortcut(id, label, dir.absolutePath))
                seenLabels.add(label)
            }
        }
        // Detect removable SD card if mounted
        try {
            File("/storage").listFiles()?.forEach { f ->
                val name = f.name
                if (name != "emulated" && name != "self" && f.isDirectory && f.canRead()) {
                    list.add(StorageShortcut("sd_$name", "SD-карта", f.absolutePath))
                }
            }
        } catch (_: Exception) {}
        return list
    }

    suspend fun listDirectory(
        dirPath: String,
        query: String,
        sortMode: SortMode,
        showHidden: Boolean = false
    ): List<ExplorerEntry> = withContext(Dispatchers.IO) {
        val dir = File(dirPath)
        val raw = dir.listFiles() ?: return@withContext emptyList()
        val q = query.trim().lowercase()
        val entries = raw.mapNotNull { f ->
            if (!showHidden && f.name.startsWith(".")) return@mapNotNull null
            if (q.isNotEmpty() && !f.name.lowercase().contains(q)) return@mapNotNull null
            val isDir = f.isDirectory
            val ext = if (isDir) "" else f.extension.lowercase()
            val count = if (isDir) (f.list()?.count { showHidden || !it.startsWith(".") } ?: 0) else 0
            ExplorerEntry(
                path = f.absolutePath,
                name = f.name,
                isDir = isDir,
                size = if (isDir) 0L else f.length(),
                lastModified = f.lastModified(),
                childCount = count,
                extension = ext
            )
        }
        val comparator: Comparator<ExplorerEntry> = when (sortMode) {
            SortMode.DATE_DESC -> compareByDescending<ExplorerEntry> { it.isDir }.thenByDescending { it.lastModified }
            SortMode.DATE_ASC -> compareByDescending<ExplorerEntry> { it.isDir }.thenBy { it.lastModified }
            SortMode.NAME_ASC -> compareByDescending<ExplorerEntry> { it.isDir }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
            SortMode.SIZE_DESC -> compareByDescending<ExplorerEntry> { it.isDir }.thenByDescending { it.size }
        }
        entries.sortedWith(comparator)
    }

    /** Recursively collects files in a folder while preserving relative subfolder names for PC transfer. */
    suspend fun collectFolder(folderPath: String): Pair<List<SelectedFile>, Int> = withContext(Dispatchers.IO) {
        val root = File(folderPath)
        if (!root.isDirectory) return@withContext Pair(emptyList(), 0)
        val result = ArrayList<SelectedFile>()
        var skipped = 0
        val stack = ArrayDeque<Triple<File, String, Int>>()
        stack.addLast(Triple(root, root.name, 0))
        while (stack.isNotEmpty()) {
            val (dir, relBase, depth) = stack.removeLast()
            val children = dir.listFiles()?.sortedBy { it.name.lowercase() } ?: continue
            for (child in children) {
                if (child.name.startsWith(".")) continue
                val rel = "$relBase/${child.name}"
                if (child.isDirectory) {
                    if (depth < MAX_DEPTH) stack.addLast(Triple(child, rel, depth + 1)) else skipped++
                } else if (child.isFile && child.canRead()) {
                    if (result.size >= MAX_RECURSIVE_FILES) {
                        skipped++
                        continue
                    }
                    result.add(
                        SelectedFile(
                            id = "file:${child.absolutePath}",
                            name = rel,
                            size = child.length(),
                            filePath = child.absolutePath,
                            lastModified = child.lastModified()
                        )
                    )
                }
            }
        }
        Pair(result, skipped)
    }

    /** Collects files from a SAF Document Tree URI (fallback when user prefers SAF). */
    suspend fun collectSafTree(ctx: Context, treeUri: Uri): Pair<List<SelectedFile>, Int> = withContext(Dispatchers.IO) {
        val cr = ctx.contentResolver
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        var rootName = "Папка"
        try {
            cr.query(
                DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId),
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null
            )?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) rootName = c.getString(0)
            }
        } catch (_: Exception) {}

        val files = ArrayList<SelectedFile>()
        var skipped = 0
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_FLAGS,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        val stack = ArrayDeque<Triple<String, String, Int>>()
        stack.addLast(Triple(rootId, rootName, 0))
        while (stack.isNotEmpty()) {
            val (dirId, path, depth) = stack.removeLast()
            cr.query(DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, dirId), cols, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = if (c.isNull(0)) continue else c.getString(0)
                    val name = (if (c.isNull(1)) "file" else c.getString(1)).replace('/', '_')
                    val mime = if (c.isNull(2)) "" else c.getString(2)
                    val rel = "$path/$name"
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (depth < MAX_DEPTH) stack.addLast(Triple(id, rel, depth + 1)) else skipped++
                        continue
                    }
                    val flags = if (c.isNull(4)) 0 else c.getInt(4)
                    val virtual = (flags and DocumentsContract.Document.FLAG_VIRTUAL_DOCUMENT) != 0
                    if (virtual || files.size >= MAX_RECURSIVE_FILES) {
                        skipped++
                        continue
                    }
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id).toString()
                    val size = if (c.isNull(3)) 0L else c.getLong(3)
                    val lm = if (c.isNull(5)) 0L else c.getLong(5)
                    files.add(
                        SelectedFile(
                            id = "uri:$docUri",
                            name = rel,
                            size = size,
                            uriString = docUri,
                            lastModified = lm
                        )
                    )
                }
            }
        }
        Pair(files, skipped)
    }

    fun fromSafUri(ctx: Context, uri: Uri): SelectedFile {
        var name = "file"
        var size = 0L
        var lm = 0L
        try {
            ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                    val li = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    if (li >= 0 && !c.isNull(li)) lm = c.getLong(li)
                }
            }
        } catch (_: Exception) {}
        return SelectedFile(
            id = "uri:$uri",
            name = name,
            size = size,
            uriString = uri.toString(),
            lastModified = lm
        )
    }

    /**
     * Deletes ONLY files that were explicitly confirmed received & integrity-checked by the PC.
     * Refreshes Android MediaStore via MediaScannerConnection so Gallery updates immediately.
     */
    suspend fun deleteConfirmedFiles(ctx: Context, targets: List<ConfirmedFile>): DeleteResult =
        withContext(Dispatchers.IO) {
            var deleted = 0
            var freed = 0L
            val failed = mutableListOf<String>()
            val deletedRefs = mutableSetOf<String>()
            val pathsToScan = mutableListOf<String>()

            for (item in targets) {
                var ok = false
                if (item.filePath != null) {
                    val f = File(item.filePath)
                    ok = if (!f.exists()) true else try { f.delete() } catch (_: Exception) { false }
                    if (ok) pathsToScan.add(item.filePath)
                } else if (item.uriString != null) {
                    val uri = Uri.parse(item.uriString)
                    ok = try {
                        DocumentsContract.deleteDocument(ctx.contentResolver, uri)
                    } catch (_: Exception) {
                        try {
                            ctx.contentResolver.delete(uri, null, null) > 0
                        } catch (_: Exception) {
                            false
                        }
                    }
                }
                if (ok) {
                    deleted++
                    freed += item.size
                    deletedRefs.add(item.ref)
                } else {
                    failed.add(item.name)
                }
            }

            if (pathsToScan.isNotEmpty()) {
                try {
                    MediaScannerConnection.scanFile(ctx, pathsToScan.toTypedArray(), null, null)
                } catch (_: Exception) {}
            }
            DeleteResult(deleted, freed, failed, deletedRefs)
        }

    fun openFileExternally(ctx: Context, entry: ExplorerEntry): OpenFileResult =
        openOrInstallFile(ctx, entry.path, null, entry.name)

    /**
     * Opens any local or MediaStore file with an appropriate viewer, or directly launches
     * the Android package installer for .apk files (guiding user to Unknown Sources permission if needed).
     */
    fun openOrInstallFile(
        ctx: Context,
        filePath: String?,
        uriString: String?,
        fileName: String
    ): OpenFileResult {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        val isApk = ext == "apk"

        val contentUri: Uri = when {
            filePath != null -> {
                val file = File(filePath)
                if (!file.exists()) return OpenFileResult.NOT_FOUND
                FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
            }
            uriString != null -> Uri.parse(uriString)
            else -> return OpenFileResult.NOT_FOUND
        }

        if (isApk) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !ctx.packageManager.canRequestPackageInstalls()) {
                try {
                    val permIntent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                        data = Uri.parse("package:${ctx.packageName}")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    ctx.startActivity(permIntent)
                } catch (_: Exception) {}
                return OpenFileResult.NEED_INSTALL_PERMISSION
            }
            return try {
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(contentUri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ctx.startActivity(installIntent)
                OpenFileResult.OPENED
            } catch (_: Exception) {
                OpenFileResult.NO_APP_FOUND
            }
        }

        val mime = guessMimeType(ext)
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            ctx.startActivity(viewIntent)
            OpenFileResult.OPENED
        } catch (_: Exception) {
            try {
                val chooser = Intent.createChooser(viewIntent, "Открыть «${fileName.substringAfterLast('/')}»").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ctx.startActivity(chooser)
                OpenFileResult.OPENED
            } catch (_: Exception) {
                OpenFileResult.NO_APP_FOUND
            }
        }
    }

    private fun guessMimeType(ext: String): String {
        if (ext.isEmpty()) return "*/*"
        val explicit = when (ext) {
            "apk" -> "application/vnd.android.package-archive"
            "pdf" -> "application/pdf"
            "txt", "log", "md", "jsonl", "csv", "ini", "cfg" -> "text/plain"
            "json" -> "application/json"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "mp3" -> "audio/mpeg"
            "ogg" -> "audio/ogg"
            "wav" -> "audio/wav"
            "zip" -> "application/zip"
            else -> null
        }
        return explicit ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
    }

    suspend fun loadApkIcon(ctx: Context, filePath: String?, sizePx: Int = 96): Bitmap? {
        if (filePath.isNullOrEmpty()) return null
        val file = File(filePath)
        if (!file.isFile) return null
        val key = "apk|$filePath|${file.lastModified()}|$sizePx"
        thumbCache.get(key)?.let { return it }
        return withContext(Dispatchers.IO) {
            val bmp = try {
                val pm = ctx.packageManager
                @Suppress("DEPRECATION")
                val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageArchiveInfo(filePath, PackageManager.PackageInfoFlags.of(0))
                } else {
                    pm.getPackageArchiveInfo(filePath, 0)
                }
                val appInfo = pkgInfo?.applicationInfo ?: return@withContext null
                appInfo.sourceDir = filePath
                appInfo.publicSourceDir = filePath
                val drawable = appInfo.loadIcon(pm) ?: return@withContext null
                val out = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(out)
                drawable.setBounds(0, 0, sizePx, sizePx)
                drawable.draw(canvas)
                out
            } catch (_: Exception) {
                null
            }
            if (bmp != null) thumbCache.put(key, bmp)
            bmp
        }
    }

    suspend fun loadThumbnail(entry: ExplorerEntry, targetPx: Int = 220): Bitmap? {
        if (!entry.isMedia) return null
        val key = "${entry.path}|${entry.lastModified}|$targetPx"
        thumbCache.get(key)?.let { return it }
        return withContext(Dispatchers.IO) {
            val bmp = try {
                if (entry.isImage) decodeSampledImage(entry.path, targetPx)
                else decodeVideoFrame(entry.path)
            } catch (_: Exception) {
                null
            }
            if (bmp != null) thumbCache.put(key, bmp)
            bmp
        }
    }

    private fun decodeSampledImage(path: String, reqSize: Int): Bitmap? {
        // On Android 10+, ThumbnailUtils handles EXIF rotation (portrait photos), HEIC, and WebP natively!
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                return ThumbnailUtils.createImageThumbnail(File(path), Size(reqSize, reqSize), null)
            } catch (_: Exception) {
                // Fall back to BitmapFactory below
            }
        }
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        var sample = 1
        while (opts.outWidth / (sample * 2) >= reqSize && opts.outHeight / (sample * 2) >= reqSize) {
            sample *= 2
        }
        val decOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeFile(path, decOpts)
    }

    private fun decodeVideoFrame(path: String): Bitmap? {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(path)
            val frame = mmr.getFrameAtTime(500_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: mmr.frameAtTime
            if (frame != null && (frame.width > 240 || frame.height > 240)) {
                val scale = 240f / maxOf(frame.width, frame.height)
                val scaled = Bitmap.createScaledBitmap(
                    frame,
                    (frame.width * scale).toInt().coerceAtLeast(1),
                    (frame.height * scale).toInt().coerceAtLeast(1),
                    true
                )
                if (scaled !== frame) frame.recycle()
                scaled
            } else {
                frame
            }
        } catch (_: Exception) {
            null
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
    }

    /** Reads small UTF-8 text file (up to 128 KB) for 1-tap clipboard copy on Android. */
    suspend fun readSmallText(ctx: Context, filePath: String?, uriString: String?): String? = withContext(Dispatchers.IO) {
        val limit = 128 * 1024
        try {
            val bytes = when {
                filePath != null -> {
                    val f = File(filePath)
                    if (!f.isFile || f.length() > limit) return@withContext null
                    f.readBytes()
                }
                uriString != null -> {
                    ctx.contentResolver.openInputStream(Uri.parse(uriString))?.use { ins ->
                        val buf = java.io.ByteArrayOutputStream()
                        val chunk = ByteArray(8192)
                        var total = 0
                        while (true) {
                            val r = ins.read(chunk)
                            if (r <= 0) break
                            total += r
                            if (total > limit) return@withContext null
                            buf.write(chunk, 0, r)
                        }
                        buf.toByteArray()
                    } ?: return@withContext null
                }
                else -> return@withContext null
            }
            String(bytes, Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    /** Losslessly strips all PNG metadata chunks (tEXt, iTXt, zTXt, eXIf, tIME, c2pa, iCCP, etc.). */
    fun stripPngMetadata(data: ByteArray): ByteArray {
        val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        if (data.size < 8) return data
        for (i in 0 until 8) if (data[i] != sig[i]) return data
        val keep = setOf("IHDR", "PLTE", "IDAT", "IEND", "tRNS")
        val out = java.io.ByteArrayOutputStream(data.size)
        out.write(sig)
        var pos = 8
        while (pos + 12 <= data.size) {
            val len = ((data[pos].toInt() and 0xFF) shl 24) or
                ((data[pos + 1].toInt() and 0xFF) shl 16) or
                ((data[pos + 2].toInt() and 0xFF) shl 8) or
                (data[pos + 3].toInt() and 0xFF)
            if (len < 0) return data
            val ctype = String(data, pos + 4, 4, Charsets.US_ASCII)
            val end = pos + 12 + len
            if (end > data.size) return data
            if (ctype in keep) {
                out.write(data, pos, 12 + len)
            }
            pos = end
            if (ctype == "IEND") break
        }
        return if (out.size() > 8) out.toByteArray() else data
    }

    /** Losslessly strips JPEG APP1..APP15 (EXIF, GPS, XMP, ICC, C2PA) and COM comment segments. */
    fun stripJpegMetadata(data: ByteArray): ByteArray {
        if (data.size < 4 || (data[0].toInt() and 0xFF) != 0xFF || (data[1].toInt() and 0xFF) != 0xD8) {
            return data
        }
        val out = java.io.ByteArrayOutputStream(data.size)
        out.write(0xFF); out.write(0xD8)
        var pos = 2
        while (pos < data.size) {
            if ((data[pos].toInt() and 0xFF) != 0xFF) return data
            while (pos < data.size && (data[pos].toInt() and 0xFF) == 0xFF) pos++
            if (pos >= data.size) break
            val marker = data[pos].toInt() and 0xFF
            pos++
            if (marker == 0xD9) {
                out.write(0xFF); out.write(0xD9)
                break
            }
            if (marker == 0xDA) {
                out.write(0xFF); out.write(0xDA)
                out.write(data, pos, data.size - pos)
                break
            }
            if (marker == 0x01 || marker in 0xD0..0xD7) {
                out.write(0xFF); out.write(marker)
                continue
            }
            if (pos + 2 > data.size) return data
            val segLen = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
            if (segLen < 2 || pos + segLen > data.size) return data
            if (marker !in 0xE1..0xEF && marker != 0xFE) {
                out.write(0xFF); out.write(marker)
                out.write(data, pos, segLen)
            }
            pos += segLen
        }
        return out.toByteArray()
    }

    /** Losslessly strips EXIF, XMP, and ICCP chunks from RIFF/WebP files. */
    fun stripWebpMetadata(data: ByteArray): ByteArray {
        if (data.size < 12) return data
        if (String(data, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(data, 8, 4, Charsets.US_ASCII) != "WEBP"
        ) return data
        val drop = setOf("EXIF", "XMP ", "ICCP")
        val chunks = java.io.ByteArrayOutputStream(data.size)
        var pos = 12
        while (pos + 8 <= data.size) {
            val fourcc = String(data, pos, 4, Charsets.US_ASCII)
            val clen = (data[pos + 4].toInt() and 0xFF) or
                ((data[pos + 5].toInt() and 0xFF) shl 8) or
                ((data[pos + 6].toInt() and 0xFF) shl 16) or
                ((data[pos + 7].toInt() and 0xFF) shl 24)
            if (clen < 0) return data
            val padded = clen + (clen and 1)
            val end = pos + 8 + padded
            if (end > data.size) return data
            if (fourcc !in drop) {
                if (fourcc == "VP8X" && clen >= 10) {
                    val vp8x = data.copyOfRange(pos + 8, pos + 8 + clen)
                    vp8x[0] = (vp8x[0].toInt() and ((1 shl 5) or (1 shl 3) or (1 shl 2)).inv()).toByte()
                    chunks.write(data, pos, 8)
                    chunks.write(vp8x)
                    if ((clen and 1) != 0) chunks.write(0)
                } else {
                    chunks.write(data, pos, 8 + padded)
                }
            }
            pos = end
        }
        val body = chunks.toByteArray()
        val riffSize = 4 + body.size
        val out = java.io.ByteArrayOutputStream(12 + body.size)
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        out.write(riffSize and 0xFF)
        out.write((riffSize ushr 8) and 0xFF)
        out.write((riffSize ushr 16) and 0xFF)
        out.write((riffSize ushr 24) and 0xFF)
        out.write("WEBP".toByteArray(Charsets.US_ASCII))
        out.write(body)
        return out.toByteArray()
    }

    fun stripImageMetadataBytes(data: ByteArray, fileName: String): ByteArray {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return when {
            ext == "png" || (data.size >= 8 && (data[0].toInt() and 0xFF) == 0x89 && data[1] == 0x50.toByte()) ->
                stripPngMetadata(data)
            ext == "jpg" || ext == "jpeg" || (data.size >= 2 && (data[0].toInt() and 0xFF) == 0xFF && (data[1].toInt() and 0xFF) == 0xD8) ->
                stripJpegMetadata(data)
            ext == "webp" || (data.size >= 12 && String(data, 0, 4, Charsets.US_ASCII) == "RIFF" && String(data, 8, 4, Charsets.US_ASCII) == "WEBP") ->
                stripWebpMetadata(data)
            else -> data
        }
    }

    private fun parseExistingLocalPaths(raw: String): List<File> {
        val lines = raw.replace("\r\n", "\n").split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty() || lines.size > 200) return emptyList()
        val out = ArrayList<File>(lines.size)
        for (ln in lines) {
            var p = ln
            if (p.length >= 2 && p.first() == p.last() && (p.first() == '"' || p.first() == '\'')) {
                p = p.substring(1, p.length - 1).trim()
            }
            if (p.startsWith("file://", ignoreCase = true)) {
                p = Uri.parse(p).path.orEmpty()
            }
            if (!p.startsWith("/")) return emptyList()
            val f = File(p)
            if (f.exists() && f.canRead()) {
                out.add(f)
            } else {
                return emptyList()
            }
        }
        return out
    }

    private fun writeCleanClipImage(clipDir: File, rawBytes: ByteArray, fileName: String, mime: String?): Pair<File, String> {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        val cleanName: String
        val cleanBytes: ByteArray
        if (ext in setOf("png", "jpg", "jpeg", "webp")) {
            cleanName = fileName
            cleanBytes = stripImageMetadataBytes(rawBytes, fileName)
        } else if (mime?.startsWith("image/") == true || ext in ExplorerEntry.IMAGE_EXTS) {
            // Re-encode uncommon formats (HEIC/BMP) to clean PNG with zero EXIF/XMP
            val bmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size)
            if (bmp != null) {
                val baos = java.io.ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
                bmp.recycle()
                val base = fileName.substringBeforeLast('.')
                cleanName = "$base.png"
                cleanBytes = stripPngMetadata(baos.toByteArray())
            } else {
                cleanName = fileName
                cleanBytes = rawBytes
            }
        } else {
            cleanName = fileName
            cleanBytes = rawBytes
        }
        val outFile = File(clipDir, "${System.currentTimeMillis()}_${cleanName.replace('/', '_')}")
        outFile.writeBytes(cleanBytes)
        return outFile to cleanName
    }

    /**
     * Resolves best MIME type for a clipboard URI using ContentResolver first,
     * then falling back to ClipDescription MIME types (critical for Gboard/Samsung screenshot chips).
     */
    internal fun resolveClipMime(resolverMime: String?, descriptionMimes: List<String>): String? {
        if (!resolverMime.isNullOrBlank() && resolverMime != "*/*") return resolverMime
        return descriptionMimes.firstOrNull { it.startsWith("image/", ignoreCase = true) }
            ?: descriptionMimes.firstOrNull {
                it.isNotBlank() && !it.startsWith("text/", ignoreCase = true) && it != "*/*"
            }
            ?: resolverMime
    }

    /**
     * Pure helper for selecting a newly captured screenshot that is strictly newer than
     * the system clipboard text timestamp (matches Gboard/Samsung clipboard behavior on Android,
     * where taking a screenshot saves to Screenshots/ without updating ClipboardManager.primaryClip).
     */
    internal fun findNewestScreenshotInDirs(
        dirs: List<File>,
        afterMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = 15L * 60_000L
    ): File? {
        val effectiveMaxAge = if (afterMs > 0L) maxAgeMs else minOf(maxAgeMs, 3L * 60_000L)
        var best: File? = null
        var bestMod = Long.MIN_VALUE
        for (dir in dirs) {
            if (!dir.isDirectory) continue
            val children = dir.listFiles() ?: continue
            for (f in children) {
                if (!f.isFile || f.name.startsWith(".") || f.length() <= 0L) continue
                val ext = f.extension.lowercase()
                if (ext !in ExplorerEntry.IMAGE_EXTS) continue
                val mod = f.lastModified()
                if (mod <= 0L || mod > nowMs + 5_000L) continue
                if (nowMs - mod > effectiveMaxAge) continue
                if (afterMs > 0L && mod <= afterMs) continue
                if (mod > bestMod) {
                    bestMod = mod
                    best = f
                }
            }
        }
        return best
    }

    private fun screenshotDirs(): List<File> {
        val root = primaryRoot()
        return listOf(
            File(root, "Pictures/Screenshots"),
            File(root, "DCIM/Screenshots"),
            File(root, "Screenshots")
        )
    }

    private fun findNewerScreenshotViaMediaStore(
        ctx: Context,
        afterMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = 15L * 60_000L
    ): Pair<Uri, String>? {
        val effectiveMaxAge = if (afterMs > 0L) maxAgeMs else minOf(maxAgeMs, 3L * 60_000L)
        val minTimeMs = maxOf(nowMs - effectiveMaxAge, if (afterMs > 0L) afterMs + 1L else 0L)
        val cols = mutableListOf(
            android.provider.MediaStore.Images.Media._ID,
            android.provider.MediaStore.Images.Media.DISPLAY_NAME,
            android.provider.MediaStore.Images.Media.DATE_ADDED,
            android.provider.MediaStore.Images.Media.DATE_MODIFIED
        )
        if (Build.VERSION.SDK_INT >= 29) {
            cols.add(android.provider.MediaStore.Images.Media.RELATIVE_PATH)
        }
        return try {
            ctx.contentResolver.query(
                android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                cols.toTypedArray(),
                "${android.provider.MediaStore.Images.Media.DATE_ADDED} >= ?",
                arrayOf(((minTimeMs / 1000L) - 2L).coerceAtLeast(0L).toString()),
                "${android.provider.MediaStore.Images.Media.DATE_ADDED} DESC"
            )?.use { c ->
                var checked = 0
                while (c.moveToNext() && checked < 20) {
                    checked++
                    val id = c.getLong(0)
                    val name = c.getString(1) ?: continue
                    if (name.startsWith(".")) continue
                    val addedMs = c.getLong(2) * 1000L
                    val modMs = c.getLong(3) * 1000L
                    val ts = maxOf(addedMs, modMs)
                    if (ts < minTimeMs || ts > nowMs + 5_000L) continue
                    val relPath = if (Build.VERSION.SDK_INT >= 29 && cols.size > 4) c.getString(4).orEmpty() else ""
                    val isShot = relPath.contains("Screenshot", ignoreCase = true) ||
                        name.startsWith("Screenshot", ignoreCase = true) ||
                        name.startsWith("Screen_", ignoreCase = true)
                    if (isShot) {
                        val uri = android.content.ContentUris.withAppendedId(
                            android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                            id
                        )
                        return@use Pair(uri, name)
                    }
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * MUST be called synchronously on the receiving thread (e.g. inside ReceiveContentListener.onReceive
     * or immediately after ClipboardManager.primaryClip) BEFORE Android revokes transient URI read permissions!
     * Opens kernel ParcelFileDescriptors right away and enforces strict URI-over-text priority.
     */
    fun captureClipDataSync(ctx: Context, clip: ClipData, fromSystemClipboard: Boolean = false): CapturedClip {
        if (clip.itemCount <= 0) return CapturedClip(fromSystemClipboard = fromSystemClipboard)
        val descMimes = ArrayList<String>()
        val desc = clip.description
        val clipTs = if (Build.VERSION.SDK_INT >= 26) (desc?.timestamp ?: 0L) else 0L
        if (desc != null) {
            for (mIdx in 0 until desc.mimeTypeCount) {
                desc.getMimeType(mIdx)?.let { descMimes.add(it) }
            }
        }

        // Pass 1: capture ALL URI items synchronously while InputContentInfo / clipboard URI grants are alive
        val stagedUris = ArrayList<StagedClipUri>()
        for (i in 0 until clip.itemCount) {
            val uri = clip.getItemAt(i).uri ?: continue
            val pfd = try {
                ctx.contentResolver.openFileDescriptor(uri, "r")
                    ?: ctx.contentResolver.openAssetFileDescriptor(uri, "r")?.parcelFileDescriptor
            } catch (_: Exception) {
                null
            }
            val resolverMime = try { ctx.contentResolver.getType(uri) } catch (_: Exception) { null }
            val mime = resolveClipMime(resolverMime, descMimes)
            var displayName: String? = null
            try {
                ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) displayName = c.getString(0)
                }
            } catch (_: Exception) {}
            stagedUris.add(StagedClipUri(uri = uri, pfd = pfd, mime = mime, displayName = displayName))
        }
        // Strict priority: if the clip carries any image/file URI, ignore companion caption/label text
        if (stagedUris.isNotEmpty()) {
            return CapturedClip(
                uris = stagedUris,
                clipTimestampMs = clipTs,
                fromSystemClipboard = fromSystemClipboard
            )
        }

        // Pass 2: text items (only when no URI items exist in the ClipData)
        val texts = ArrayList<String>()
        for (i in 0 until clip.itemCount) {
            val item = clip.getItemAt(i)
            val txt = (item.text ?: item.coerceToText(ctx))?.toString()?.trim().orEmpty()
            if (txt.isNotEmpty()) texts.add(txt)
        }
        return CapturedClip(
            textItems = texts,
            clipTimestampMs = clipTs,
            fromSystemClipboard = fromSystemClipboard
        )
    }

    /** Captures the current system clipboard synchronously (safe to call on Main thread before launching IO work). */
    fun captureSystemClipboardSync(ctx: Context): CapturedClip {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return CapturedClip(fromSystemClipboard = true)
        val clip = cm.primaryClip ?: return CapturedClip(fromSystemClipboard = true)
        return captureClipDataSync(ctx, clip, fromSystemClipboard = true)
    }

    /**
     * Processes a synchronously captured [CapturedClip] on Dispatchers.IO:
     * reads already-opened ParcelFileDescriptors (survives permission revocation), strips image metadata,
     * checks for screenshots newer than the clipboard text when triggered by the Paste button,
     * and never silently falls back to stale text if a media URI failed to read.
     */
    suspend fun importCapturedClip(ctx: Context, captured: CapturedClip): ClipboardImportResult = withContext(Dispatchers.IO) {
        val clipDir = File(ctx.cacheDir, "clip").apply { mkdirs() }
        val cutoff = System.currentTimeMillis() - 12 * 3600_000L
        clipDir.listFiles()?.forEach { if (it.lastModified() < cutoff) it.delete() }

        val files = ArrayList<SelectedFile>()
        val sourcePaths = ArrayList<String>()
        var stripped = 0

        if (captured.hasMediaUris) {
            for (staged in captured.uris) {
                try {
                    val mime = staged.mime
                    val guessedExt = mime?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
                        ?.takeIf { it.isNotBlank() } ?: "png"
                    val name = staged.displayName?.takeIf { it.isNotBlank() }
                        ?: "clipboard-${System.currentTimeMillis()}.$guessedExt"
                    val ext = name.substringAfterLast('.', "").lowercase()
                    val isImg = mime?.startsWith("image/", ignoreCase = true) == true || ext in ExplorerEntry.IMAGE_EXTS

                    val inputStream: java.io.InputStream? = staged.pfd?.let { java.io.FileInputStream(it.fileDescriptor) }
                        ?: try { ctx.contentResolver.openInputStream(staged.uri) } catch (_: Exception) { null }

                    if (inputStream == null) continue
                    try {
                        if (isImg) {
                            val raw = inputStream.use { it.readBytes() }
                            if (raw.isEmpty()) continue
                            val (outFile, cleanName) = writeCleanClipImage(clipDir, raw, name, mime)
                            stripped++
                            files.add(
                                SelectedFile(
                                    id = "clip:${outFile.absolutePath}",
                                    name = cleanName,
                                    size = outFile.length(),
                                    filePath = outFile.absolutePath,
                                    lastModified = outFile.lastModified()
                                )
                            )
                        } else {
                            val outFile = File(clipDir, "${System.currentTimeMillis()}_${name.replace('/', '_')}")
                            inputStream.use { ins ->
                                outFile.outputStream().use { outs -> ins.copyTo(outs, 64 * 1024) }
                            }
                            files.add(
                                SelectedFile(
                                    id = "clip:${outFile.absolutePath}",
                                    name = name,
                                    size = outFile.length(),
                                    filePath = outFile.absolutePath,
                                    lastModified = outFile.lastModified()
                                )
                            )
                        }
                    } finally {
                        try { staged.pfd?.close() } catch (_: Exception) {}
                    }
                } catch (_: Exception) {
                    try { staged.pfd?.close() } catch (_: Exception) {}
                }
            }
            return@withContext if (files.isNotEmpty()) {
                ClipboardImportResult(files = files, strippedImages = stripped, sourcePaths = sourcePaths)
            } else {
                ClipboardImportResult(error = "Не удалось прочитать изображение из буфера")
            }
        }

        // On Android, taking a screenshot saves to Screenshots/ without updating ClipboardManager.primaryClip.
        // When user taps "Вставить" and a screenshot is strictly newer than the last clipboard text, paste the screenshot!
        if (captured.fromSystemClipboard) {
            val newerShot = findNewestScreenshotInDirs(screenshotDirs(), afterMs = captured.clipTimestampMs)
            if (newerShot != null && newerShot.length() <= 64L * 1024 * 1024) {
                try {
                    val (outFile, cleanName) = writeCleanClipImage(clipDir, newerShot.readBytes(), newerShot.name, null)
                    return@withContext ClipboardImportResult(
                        files = listOf(
                            SelectedFile(
                                id = "shot:${newerShot.absolutePath}:${newerShot.lastModified()}",
                                name = cleanName,
                                size = outFile.length(),
                                filePath = outFile.absolutePath,
                                lastModified = outFile.lastModified()
                            )
                        ),
                        strippedImages = 1,
                        sourcePaths = listOf(newerShot.absolutePath)
                    )
                } catch (_: Exception) {}
            } else if (newerShot == null) {
                val msShot = findNewerScreenshotViaMediaStore(ctx, afterMs = captured.clipTimestampMs)
                if (msShot != null) {
                    try {
                        val (uri, shotName) = msShot
                        val raw = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        if (raw != null && raw.isNotEmpty()) {
                            val mime = ctx.contentResolver.getType(uri)
                            val (outFile, cleanName) = writeCleanClipImage(clipDir, raw, shotName, mime)
                            return@withContext ClipboardImportResult(
                                files = listOf(
                                    SelectedFile(
                                        id = "clip:${outFile.absolutePath}",
                                        name = cleanName,
                                        size = outFile.length(),
                                        filePath = outFile.absolutePath,
                                        lastModified = outFile.lastModified()
                                    )
                                ),
                                strippedImages = 1,
                                sourcePaths = listOf(cleanName)
                            )
                        }
                    } catch (_: Exception) {}
                }
            }
        }

        if (captured.isEmpty) return@withContext ClipboardImportResult()

        var plainText: String? = null
        for (text in captured.textItems) {
            val res = importLocalPathsText(ctx, text)
            if (res.files.isNotEmpty()) {
                files.addAll(res.files)
                sourcePaths.addAll(res.sourcePaths)
                stripped += res.strippedImages
            } else if (plainText == null) {
                plainText = text
            }
        }
        ClipboardImportResult(files = files, text = plainText, strippedImages = stripped, sourcePaths = sourcePaths)
    }

    /**
     * Imports photos/files/paths/text from Android clipboard into send queue,
     * stripping all EXIF/XMP/C2PA/comment metadata from images automatically.
     */
    suspend fun readClipboardForSend(ctx: Context): ClipboardImportResult =
        importCapturedClip(ctx, captureSystemClipboardSync(ctx))

    /**
     * Imports any ClipData (from keyboard rich-paste / Gboard clipboard / drag-and-drop / Ctrl+V),
     * stripping EXIF/GPS/XMP/C2PA/comment metadata from images automatically.
     */
    suspend fun importClipData(ctx: Context, clip: ClipData): ClipboardImportResult =
        importCapturedClip(ctx, captureClipDataSync(ctx, clip))

    /** If [raw] consists solely of 1+ existing local file/folder paths, imports them (stripping image metadata). */
    suspend fun importLocalPathsText(ctx: Context, raw: String): ClipboardImportResult = withContext(Dispatchers.IO) {
        val localPaths = parseExistingLocalPaths(raw)
        if (localPaths.isEmpty()) return@withContext ClipboardImportResult()
        val clipDir = File(ctx.cacheDir, "clip").apply { mkdirs() }
        val files = ArrayList<SelectedFile>()
        var stripped = 0
        for (f in localPaths) {
            if (f.isFile) {
                val ext = f.extension.lowercase()
                if (ext in setOf("png", "jpg", "jpeg", "webp") && f.length() <= 64L * 1024 * 1024) {
                    try {
                        val (outFile, cleanName) = writeCleanClipImage(clipDir, f.readBytes(), f.name, null)
                        stripped++
                        files.add(
                            SelectedFile(
                                id = "clip:${outFile.absolutePath}",
                                name = cleanName,
                                size = outFile.length(),
                                filePath = outFile.absolutePath,
                                lastModified = outFile.lastModified()
                            )
                        )
                    } catch (_: Exception) {}
                } else {
                    files.add(
                        SelectedFile(
                            id = "file:${f.absolutePath}",
                            name = f.name,
                            size = f.length(),
                            filePath = f.absolutePath,
                            lastModified = f.lastModified()
                        )
                    )
                }
            } else if (f.isDirectory) {
                val (collected, _) = collectFolder(f.absolutePath)
                for (sf in collected) {
                    val srcFile = sf.filePath?.let { File(it) }
                    val ext = srcFile?.extension?.lowercase().orEmpty()
                    if (srcFile != null && ext in setOf("png", "jpg", "jpeg", "webp") && srcFile.length() <= 64L * 1024 * 1024) {
                        try {
                            val (outFile, _) = writeCleanClipImage(clipDir, srcFile.readBytes(), srcFile.name, null)
                            stripped++
                            files.add(sf.copy(id = "clip:${outFile.absolutePath}", filePath = outFile.absolutePath, size = outFile.length()))
                        } catch (_: Exception) {
                            files.add(sf)
                        }
                    } else {
                        files.add(sf)
                    }
                }
            }
        }
        return@withContext ClipboardImportResult(
            files = files,
            strippedImages = stripped,
            sourcePaths = localPaths.map { it.absolutePath }
        )
    }

    /**
     * Copies a received image/file to Android clipboard as a FileProvider URI.
     * Images are copied via a metadata-stripped clean file in cacheDir/clip_share/.
     */
    suspend fun copyReceivedFileToClipboard(
        ctx: Context,
        filePath: String?,
        uriString: String?,
        fileName: String,
        isImage: Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@withContext false
        val shortName = fileName.substringAfterLast('/')
        try {
            val targetUri: Uri = if (isImage) {
                val shareDir = File(ctx.cacheDir, "clip_share").apply { mkdirs() }
                val cutoff = System.currentTimeMillis() - 12 * 3600_000L
                shareDir.listFiles()?.forEach { if (it.lastModified() < cutoff) it.delete() }
                val raw = when {
                    filePath != null && File(filePath).isFile -> File(filePath).readBytes()
                    uriString != null -> ctx.contentResolver.openInputStream(Uri.parse(uriString))?.use { it.readBytes() }
                    else -> null
                } ?: return@withContext false
                val (cleanFile, _) = writeCleanClipImage(shareDir, raw, shortName, null)
                FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", cleanFile)
            } else {
                when {
                    filePath != null && File(filePath).isFile ->
                        FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", File(filePath))
                    uriString != null -> Uri.parse(uriString)
                    else -> return@withContext false
                }
            }
            val clip = ClipData.newUri(ctx.contentResolver, shortName, targetUri)
            cm.setPrimaryClip(clip)
            true
        } catch (_: Exception) {
            false
        }
    }

    // ---------- Built-in File Manager Operations (Copy / Cut / Paste / Rename / Delete / New Folder) ----------

    internal fun uniqueTargetFile(destDir: File, rawName: String): File {
        val candidate = File(destDir, rawName)
        if (!candidate.exists()) return candidate
        val dot = rawName.lastIndexOf('.')
        val hasExt = dot > 0 && dot < rawName.length - 1
        val base = if (hasExt) rawName.substring(0, dot) else rawName
        val ext = if (hasExt) rawName.substring(dot) else ""
        var n = 1
        while (true) {
            val next = File(destDir, "$base ($n)$ext")
            if (!next.exists()) return next
            n++
        }
    }

    private fun isValidEntryName(name: String): Boolean {
        if (name.isEmpty() || name == "." || name == "..") return false
        if (name.contains('/') || name.contains('\\') || name.contains('\u0000')) return false
        return true
    }

    private fun scanPaths(ctx: Context?, paths: Collection<String>) {
        if (ctx == null || paths.isEmpty()) return
        try {
            MediaScannerConnection.scanFile(ctx, paths.toTypedArray(), null, null)
        } catch (_: Exception) {}
    }

    private fun copyRecursivelySafe(src: File, dst: File): Boolean {
        return try {
            if (src.isDirectory) {
                if (!dst.exists() && !dst.mkdirs()) return false
                val children = src.listFiles() ?: emptyArray()
                for (child in children) {
                    if (!copyRecursivelySafe(child, File(dst, child.name))) return false
                }
                true
            } else {
                dst.parentFile?.mkdirs()
                src.inputStream().use { inp ->
                    dst.outputStream().use { out -> inp.copyTo(out, 1 shl 18) }
                }
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    suspend fun createFolder(dirPath: String, rawName: String): Pair<File?, String?> = withContext(Dispatchers.IO) {
        val clean = rawName.trim()
        if (!isValidEntryName(clean)) return@withContext Pair(null, "Некорректное имя папки")
        val target = File(dirPath, clean)
        if (target.exists()) return@withContext Pair(null, "Уже существует: $clean")
        if (target.mkdirs()) Pair(target, null) else Pair(null, "Не удалось создать папку")
    }

    suspend fun renameEntry(ctx: Context?, path: String, rawNewName: String): Pair<File?, String?> = withContext(Dispatchers.IO) {
        val clean = rawNewName.trim()
        if (!isValidEntryName(clean)) return@withContext Pair(null, "Некорректное имя")
        val src = File(path)
        if (!src.exists()) return@withContext Pair(null, "Элемент не найден")
        val parent = src.parentFile ?: return@withContext Pair(null, "Нет родительской папки")
        val dst = File(parent, clean)
        if (dst.absolutePath == src.absolutePath) return@withContext Pair(src, null)
        if (dst.exists()) return@withContext Pair(null, "Уже существует: $clean")
        if (src.renameTo(dst)) {
            scanPaths(ctx, listOf(src.absolutePath, dst.absolutePath))
            Pair(dst, null)
        } else {
            Pair(null, "Не удалось переименовать")
        }
    }

    /**
     * Pure deterministic preview builder for batch renaming selected files/folders.
     * - TEMPLATE: uses [template] + zero-padded index (or replaces `{n}`), preserving file extension.
     * - REPLACE: replaces [findText] with [replaceText] in the base name (preserving extension for files).
     */
    fun planBatchRename(
        paths: List<String>,
        mode: BatchRenameMode,
        template: String,
        findText: String = "",
        replaceText: String = "",
        startIndex: Int = 1
    ): List<BatchRenamePreviewItem> {
        val uniquePaths = paths.distinct()
        val width = maxOf(2, (startIndex + uniquePaths.size - 1).toString().length)
        return uniquePaths.mapIndexed { idx, p ->
            val f = File(p)
            val oldName = f.name
            val isDir = f.isDirectory
            val dot = if (isDir) -1 else oldName.lastIndexOf('.')
            val hasExt = dot > 0 && dot < oldName.length - 1
            val base = if (hasExt) oldName.substring(0, dot) else oldName
            val ext = if (hasExt) oldName.substring(dot) else ""

            val candidate = when (mode) {
                BatchRenameMode.TEMPLATE -> {
                    val t = template.trim()
                    if (t.isEmpty()) {
                        oldName
                    } else {
                        val num = (startIndex + idx).toString().padStart(width, '0')
                        val newBase = if (t.contains("{n}")) {
                            t.replace("{n}", num)
                        } else if (t.endsWith("_") || t.endsWith("-") || t.endsWith(" ")) {
                            "$t$num"
                        } else {
                            "${t}_$num"
                        }
                        "$newBase$ext"
                    }
                }
                BatchRenameMode.REPLACE -> {
                    if (findText.isEmpty()) {
                        oldName
                    } else {
                        val replacedBase = base.replace(findText, replaceText).trim()
                        if (replacedBase.isEmpty()) oldName else "$replacedBase$ext"
                    }
                }
            }
            val safeName = if (isValidEntryName(candidate)) candidate else oldName
            BatchRenamePreviewItem(sourcePath = p, oldName = oldName, newName = safeName)
        }
    }

    /**
     * Collision-safe two-phase batch rename (supports cyclic/overlapping renames and never overwrites external files).
     */
    suspend fun batchRenameEntries(
        ctx: Context?,
        plan: List<BatchRenamePreviewItem>
    ): FileOpResult = withContext(Dispatchers.IO) {
        val activeItems = plan.filter { it.oldName != it.newName && File(it.sourcePath).exists() }
        if (activeItems.isEmpty()) {
            return@withContext FileOpResult(0, emptyList(), "Нет изменений для переименования")
        }

        val sourceSet = activeItems.map { File(it.sourcePath).absolutePath }.toSet()
        val claimedTargets = mutableSetOf<String>()
        val resolved = mutableListOf<Pair<File, File>>()

        for (item in activeItems) {
            val src = File(item.sourcePath)
            val parent = src.parentFile ?: continue
            var dst = File(parent, item.newName)
            // Avoid overwriting any external file or colliding with an earlier target in the same batch
            if ((dst.exists() && dst.absolutePath !in sourceSet) || dst.absolutePath in claimedTargets) {
                val dot = if (src.isDirectory) -1 else item.newName.lastIndexOf('.')
                val hasExt = dot > 0 && dot < item.newName.length - 1
                val base = if (hasExt) item.newName.substring(0, dot) else item.newName
                val ext = if (hasExt) item.newName.substring(dot) else ""
                var n = 1
                while (true) {
                    val cand = File(parent, "$base ($n)$ext")
                    if ((!cand.exists() || cand.absolutePath in sourceSet) && cand.absolutePath !in claimedTargets) {
                        dst = cand
                        break
                    }
                    n++
                }
            }
            claimedTargets.add(dst.absolutePath)
            resolved.add(src to dst)
        }

        // Phase 1: move sources to temporary sibling names so overlapping/swapped names never collide
        val stamp = System.nanoTime().toString(16)
        val staged = mutableListOf<Triple<File, File, File>>() // (origSrc, tempFile, finalDst)
        val failed = mutableListOf<String>()
        for ((idx, pair) in resolved.withIndex()) {
            val (src, dst) = pair
            val tmp = File(src.parentFile, ".sd_ren_${stamp}_$idx")
            if (src.renameTo(tmp)) {
                staged.add(Triple(src, tmp, dst))
            } else {
                failed.add(src.name)
            }
        }

        // Phase 2: move temp files to their final target names (roll back individual failure to original name)
        var ok = 0
        val scan = mutableListOf<String>()
        val changedSources = mutableSetOf<String>()
        for ((origSrc, tmp, dst) in staged) {
            if (tmp.renameTo(dst)) {
                ok++
                changedSources.add(origSrc.absolutePath)
                scan.add(origSrc.absolutePath)
                scan.add(dst.absolutePath)
            } else {
                tmp.renameTo(origSrc)
                failed.add(origSrc.name)
            }
        }
        scanPaths(ctx, scan)
        val msg = when {
            ok > 0 && failed.isEmpty() -> "Переименовано: $ok"
            ok > 0 -> "Переименовано: $ok, ошибок: ${failed.size}"
            else -> "Не удалось переименовать"
        }
        FileOpResult(ok, failed, msg, changedSources)
    }

    suspend fun copyOrMoveEntries(
        ctx: Context?,
        srcPaths: List<String>,
        destDirPath: String,
        cut: Boolean
    ): FileOpResult = withContext(Dispatchers.IO) {
        val destDir = File(destDirPath)
        if (!destDir.isDirectory) {
            return@withContext FileOpResult(0, srcPaths.map { File(it).name }, "Папка назначения недоступна")
        }
        val destCanonical = try { destDir.canonicalPath } catch (_: Exception) { destDir.absolutePath }
        var ok = 0
        val failed = mutableListOf<String>()
        val scan = mutableListOf<String>()
        val movedSources = mutableSetOf<String>()

        for (srcPath in srcPaths.distinct()) {
            val src = File(srcPath)
            if (!src.exists()) {
                failed.add(src.name)
                continue
            }
            val srcCanonical = try { src.canonicalPath } catch (_: Exception) { src.absolutePath }
            // Guard against copying/moving a folder into itself or a nested subfolder
            if (src.isDirectory && (destCanonical == srcCanonical || destCanonical.startsWith(srcCanonical + File.separator))) {
                failed.add(src.name)
                continue
            }
            // Cutting into the exact same parent directory is a no-op
            val srcParentCanonical = try { src.parentFile?.canonicalPath } catch (_: Exception) { src.parentFile?.absolutePath }
            if (cut && srcParentCanonical == destCanonical) {
                ok++
                continue
            }

            val dst = uniqueTargetFile(destDir, src.name)
            val success = if (cut) {
                if (src.renameTo(dst)) {
                    true
                } else {
                    val copied = copyRecursivelySafe(src, dst)
                    if (copied) {
                        src.deleteRecursively()
                        true
                    } else {
                        dst.deleteRecursively()
                        false
                    }
                }
            } else {
                copyRecursivelySafe(src, dst)
            }

            if (success) {
                ok++
                scan.add(dst.absolutePath)
                if (cut) {
                    scan.add(src.absolutePath)
                    movedSources.add(src.absolutePath)
                }
            } else {
                failed.add(src.name)
            }
        }
        scanPaths(ctx, scan)
        val verb = if (cut) "Перемещено" else "Скопировано"
        val msg = when {
            ok > 0 && failed.isEmpty() -> "$verb: $ok"
            ok > 0 -> "$verb: $ok, ошибок: ${failed.size}"
            else -> "Не удалось выполнить операцию"
        }
        FileOpResult(ok, failed, msg, movedSources)
    }

    suspend fun deleteEntries(ctx: Context?, paths: List<String>): FileOpResult = withContext(Dispatchers.IO) {
        var ok = 0
        val failed = mutableListOf<String>()
        val deleted = mutableSetOf<String>()
        for (p in paths.distinct()) {
            val f = File(p)
            if (!f.exists()) {
                deleted.add(p)
                continue
            }
            val removed = try {
                if (f.isDirectory) f.deleteRecursively() else f.delete()
            } catch (_: Exception) {
                false
            }
            if (removed) {
                ok++
                deleted.add(p)
            } else {
                failed.add(f.name)
            }
        }
        scanPaths(ctx, deleted)
        val msg = when {
            ok > 0 && failed.isEmpty() -> "Удалено: $ok"
            ok > 0 -> "Удалено: $ok, не удалось: ${failed.size}"
            else -> "Не удалось удалить"
        }
        FileOpResult(ok, failed, msg, deleted)
    }
}
