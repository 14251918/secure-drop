package com.securedrop.app.explorer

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
}
