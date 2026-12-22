package com.securedrop.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.wifi.WifiNetworkSuggestion
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.integration.android.IntentIntegrator
import com.securedrop.app.crypto.SessionStore
import com.securedrop.app.crypto.parseWifiQr
import com.securedrop.app.explorer.FileExplorerRepo
import com.securedrop.app.explorer.OpenFileResult
import com.securedrop.app.net.AppThemeId
import com.securedrop.app.net.ConfirmedFile
import com.securedrop.app.net.DraftStore
import com.securedrop.app.net.ExplorerEntry
import com.securedrop.app.net.ItemStatus
import com.securedrop.app.net.PastePreview
import com.securedrop.app.net.PhoneHostServer
import com.securedrop.app.net.ReceiveEngine
import com.securedrop.app.net.ReceivedFile
import com.securedrop.app.net.SelectedFile
import com.securedrop.app.net.TransferEngine
import com.securedrop.app.net.formatBytes
import com.securedrop.app.service.TransferService
import com.securedrop.app.ui.components.AboutAppDialog
import com.securedrop.app.ui.components.BannerTone
import com.securedrop.app.ui.components.NeuroTopBar
import com.securedrop.app.ui.components.ThemeSelectorDialog
import com.securedrop.app.ui.screens.ExplorerScreen
import com.securedrop.app.ui.screens.TransferScreen
import com.securedrop.app.ui.theme.JourneyFlowersBackdrop
import com.securedrop.app.ui.theme.LocalNeuroColors
import com.securedrop.app.ui.theme.NeuroPageBackdrop
import com.securedrop.app.ui.theme.SecureDropTheme
import com.securedrop.app.ui.theme.ThemePrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)

        // Load saved Neuro-Slider theme synchronously BEFORE first Compose frame (zero FOUC)
        val initialTheme = ThemePrefs.load(this)
        TransferService.ensureChannels(this)
        TransferService.clearResultNotification(this)
        if (savedInstanceState == null) {
            handleShareIntent(intent)
        }

        setContent {
            var themeId by remember { mutableStateOf(initialTheme) }
            val isDark = themeId != AppThemeId.LIGHT

            SideEffect {
                val transparent = Color.Transparent.toArgb()
                enableEdgeToEdge(
                    statusBarStyle = if (isDark) SystemBarStyle.dark(transparent)
                    else SystemBarStyle.light(transparent, transparent),
                    navigationBarStyle = if (isDark) SystemBarStyle.dark(transparent)
                    else SystemBarStyle.light(transparent, transparent)
                )
            }

            SecureDropTheme(themeId = themeId) {
                SecureDropRoot(
                    themeId = themeId,
                    onChangeTheme = { next ->
                        themeId = next
                        ThemePrefs.save(this, next)
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Automatically clear finished summary notification when returning to app
        TransferService.clearResultNotification(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    @Suppress("DEPRECATION")
    private fun handleShareIntent(src: Intent?) {
        if (src == null) return
        when (src.action) {
            Intent.ACTION_SEND -> {
                val streamUri: Uri? = if (Build.VERSION.SDK_INT >= 33) {
                    src.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    src.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                val sharedText = src.getStringExtra(Intent.EXTRA_TEXT)
                if (streamUri != null) {
                    val picked = FileExplorerRepo.fromSafUri(this, streamUri)
                    DraftStore.addFiles(listOf(picked))
                    DraftStore.setActiveTab(0)
                    DraftStore.postShareNotice("Добавлено через «Поделиться»: ${picked.name}")
                } else if (!sharedText.isNullOrBlank()) {
                    DraftStore.appendSharedText(sharedText)
                    DraftStore.setActiveTab(0)
                    DraftStore.postShareNotice("Текст добавлен - нажмите «Отправить»")
                }
                src.action = Intent.ACTION_MAIN
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris: ArrayList<Uri>? = if (Build.VERSION.SDK_INT >= 33) {
                    src.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    src.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                if (!uris.isNullOrEmpty()) {
                    val picked = uris.map { FileExplorerRepo.fromSafUri(this, it) }
                    val added = DraftStore.addFiles(picked)
                    DraftStore.setActiveTab(0)
                    DraftStore.postShareNotice("Добавлено через «Поделиться»: ${if (added > 0) added else picked.size} ф.")
                }
                src.action = Intent.ACTION_MAIN
            }
        }
    }
}

@Composable
private fun SecureDropRoot(
    themeId: AppThemeId,
    onChangeTheme: (AppThemeId) -> Unit
) {
    val nc = LocalNeuroColors.current
    val ctx = LocalContext.current
    val activity = ctx as? ComponentActivity
    val scope = rememberCoroutineScope()

    val activeTab by DraftStore.activeTab.collectAsState() // 0 = Передача, 1 = Проводник
    val prefs = remember { ctx.getSharedPreferences("sd_prefs", Context.MODE_PRIVATE) }
    val rootExplorerPath = remember { FileExplorerRepo.primaryRoot().absolutePath }
    var currentExplorerDir by remember {
        val saved = prefs.getString("last_explorer_dir", null)
        val initial = if (!saved.isNullOrBlank() && java.io.File(saved).isDirectory) saved else rootExplorerPath
        mutableStateOf(initial)
    }
    fun updateExplorerDir(path: String) {
        currentExplorerDir = path
        prefs.edit().putString("last_explorer_dir", path).apply()
    }

    var pendingApkToInstall by remember { mutableStateOf<Triple<String?, String?, String>?>(null) }
    val connectedHost by SessionStore.activeHost.collectAsState()
    val queuedFiles by DraftStore.queuedFiles.collectAsState()
    val textDraft by DraftStore.textDraft.collectAsState()
    val textSyncSeq by DraftStore.textSyncSeq.collectAsState()
    val shareNotice by DraftStore.shareNotice.collectAsState()
    val pastePreview by DraftStore.pastePreview.collectAsState()
    var bannerText by remember { mutableStateOf<String?>(null) }
    var bannerTone by remember { mutableStateOf(BannerTone.INFO) }
    var showThemeDialog by remember { mutableStateOf(false) }
    var showAboutDialog by remember { mutableStateOf(false) }
    var showConfirmRescanDialog by remember { mutableStateOf(false) }
    var hasAllFiles by remember { mutableStateOf(FileExplorerRepo.hasAllFilesAccess()) }
    val explorerShortcuts = remember(hasAllFiles) { FileExplorerRepo.shortcuts() }

    val uploadState by TransferEngine.state.collectAsState()
    val downloadState by ReceiveEngine.state.collectAsState()
    val hostState by PhoneHostServer.state.collectAsState()

    // Safe Back on Transfer tab: hide app to background without destroying Activity or draft state
    BackHandler(enabled = activeTab == 0) {
        activity?.moveTaskToBack(true)
    }

    LaunchedEffect(shareNotice) {
        val msg = DraftStore.consumeShareNotice()
        if (!msg.isNullOrBlank()) {
            bannerText = msg
            bannerTone = BannerTone.INFO
        }
    }

    // Refresh MANAGE_EXTERNAL_STORAGE state and auto-resume pending APK install when returning from Settings
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasAllFiles = FileExplorerRepo.hasAllFilesAccess()
                val pending = pendingApkToInstall
                if (pending != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && ctx.packageManager.canRequestPackageInstalls()) {
                    pendingApkToInstall = null
                    FileExplorerRepo.openOrInstallFile(ctx, pending.first, pending.second, pending.third)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    // Automatically remove successfully confirmed files from the pending send queue
    LaunchedEffect(uploadState.running, uploadState.items) {
        if (!uploadState.running && uploadState.items.isNotEmpty()) {
            val okRefs = uploadState.items.filter { it.status == ItemStatus.OK }.map { it.ref }.toSet()
            if (okRefs.isNotEmpty()) {
                DraftStore.removeByIds(okRefs)
            }
        }
    }

    fun showBanner(msg: String, tone: BannerTone) {
        bannerText = msg
        bannerTone = tone
    }

    // Notification permission launcher (Android 13+)
    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional */ }

    fun ensureNotifPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // QR Scanner (ZXing) — handles both Secure Drop PQ QR and Laptop Hotspot WIFI: QR!
    val qrLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val parsedResult = IntentIntegrator.parseActivityResult(res.resultCode, res.data)
        val raw = parsedResult?.contents?.trim().orEmpty()
        if (raw.isEmpty()) return@rememberLauncherForActivityResult

        val wifi = parseWifiQr(raw)
        if (wifi != null) {
            val (ssid, pass) = wifi
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    val b = WifiNetworkSuggestion.Builder().setSsid(ssid)
                    if (pass.isNotEmpty()) b.setWpa2Passphrase(pass)
                    val intent = Intent(Settings.ACTION_WIFI_ADD_NETWORKS).apply {
                        putParcelableArrayListExtra(Settings.EXTRA_WIFI_NETWORK_LIST, arrayListOf(b.build()))
                    }
                    ctx.startActivity(intent)
                    showBanner("Подключитесь к Wi-Fi «$ssid», затем отсканируйте «QR Secure Drop»", BannerTone.INFO)
                } catch (_: Exception) {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("Wi-Fi", pass))
                    ctx.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
                    showBanner("Пароль скопирован - выберите сеть «$ssid» в настройках Wi-Fi", BannerTone.INFO)
                }
            } else {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("Wi-Fi", pass))
                ctx.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
                showBanner("Пароль скопирован - выберите сеть «$ssid» в настройках Wi-Fi", BannerTone.INFO)
            }
            return@rememberLauncherForActivityResult
        }

        showBanner("Подключаюсь...", BannerTone.INFO)
        scope.launch {
            try {
                PhoneHostServer.stop()
                withContext(Dispatchers.IO) { SessionStore.pair(raw) }
                showBanner("Подключено", BannerTone.SUCCESS)
            } catch (e: Exception) {
                showBanner(e.message ?: "Не удалось подключиться", BannerTone.ERROR)
            }
        }
    }

    fun launchQrScan() {
        val act = activity ?: return
        val busy = uploadState.running || downloadState.running
        if (busy) {
            showConfirmRescanDialog = true
            return
        }
        try {
            val intent = IntentIntegrator(act)
                .setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
                .setPrompt("Наведите на QR-код в окне Secure Drop на ПК")
                .setBeepEnabled(false)
                .setBarcodeImageEnabled(false)
                .createScanIntent()
            qrLauncher.launch(intent)
        } catch (e: Exception) {
            showBanner("Не удалось открыть сканер QR: ${e.message}", BannerTone.ERROR)
        }
    }

    // SAF Multi-File Picker Fallback
    val safFilesLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val picked = uris.map { FileExplorerRepo.fromSafUri(ctx, it) }
        DraftStore.addFiles(picked)
        showBanner("Добавлено файлов: ${picked.size}", BannerTone.INFO)
    }

    // SAF Folder Picker Fallback
    val safFolderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val (picked, skipped) = FileExplorerRepo.collectSafTree(ctx, treeUri)
            if (picked.isEmpty()) {
                showBanner("В выбранной папке нет файлов", BannerTone.INFO)
            } else {
                DraftStore.addFiles(picked)
                val note = "Добавлено из папки: ${picked.size}" + if (skipped > 0) " (пропущено: $skipped)" else ""
                showBanner(note, BannerTone.INFO)
            }
        }
    }

    fun openAllFilesSettings() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                val i = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:${ctx.packageName}")
                }
                ctx.startActivity(i)
            } catch (_: Exception) {
                ctx.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        }
    }

    fun startHostMode() {
        ensureNotifPermission()
        scope.launch {
            val err = withContext(Dispatchers.IO) { PhoneHostServer.start(ctx) }
            if (err != null) {
                showBanner(err, BannerTone.ERROR)
            } else {
                bannerText = null
                try {
                    TransferService.launchHost(ctx)
                } catch (_: Exception) {}
            }
        }
    }

    fun stopHostMode() {
        PhoneHostServer.stop()
        showBanner("Режим приема остановлен", BannerTone.INFO)
    }

    fun rotateHostQr() {
        scope.launch {
            withContext(Dispatchers.IO) { PhoneHostServer.rotateQr() }
            showBanner("Создан новый QR", BannerTone.SUCCESS)
        }
    }

    fun startUpload() {
        if (SessionStore.current() == null) {
            showBanner("Сначала отсканируйте QR на ПК", BannerTone.ERROR)
            return
        }
        val payload = ArrayList<SelectedFile>(queuedFiles)
        if (textDraft.isNotBlank()) {
            val ts = System.currentTimeMillis()
            payload.add(
                SelectedFile(
                    id = "text:$ts",
                    name = "text-$ts.txt",
                    size = textDraft.toByteArray(Charsets.UTF_8).size.toLong(),
                    textBytes = textDraft.toByteArray(Charsets.UTF_8)
                )
            )
        }
        if (payload.isEmpty()) {
            showBanner("Выберите файлы или введите текст", BannerTone.INFO)
            return
        }
        ensureNotifPermission()
        val err = TransferEngine.prepare(ctx, payload)
        if (err != null) {
            showBanner(err, BannerTone.ERROR)
            return
        }
        DraftStore.setTextDraft("")
        DraftStore.setPastePreview(null)
        bannerText = null
        try {
            TransferService.launch(ctx, isReceive = false)
        } catch (e: Exception) {
            TransferEngine.abort()
            showBanner("Не удалось запустить службу передачи: ${e.message}", BannerTone.ERROR)
        }
    }

    fun startDownload() {
        if (SessionStore.current() == null) {
            showBanner("Сначала отсканируйте QR на ПК", BannerTone.ERROR)
            return
        }
        ensureNotifPermission()
        val err = ReceiveEngine.prepare()
        if (err != null) {
            showBanner(err, BannerTone.ERROR)
            return
        }
        bannerText = null
        try {
            TransferService.launch(ctx, isReceive = true)
        } catch (e: Exception) {
            ReceiveEngine.abort()
            showBanner("Не удалось запустить прием: ${e.message}", BannerTone.ERROR)
        }
    }

    fun toggleExplorerFile(entry: ExplorerEntry) {
        DraftStore.toggleFile(
            SelectedFile(
                id = "file:${entry.path}",
                name = entry.name,
                size = entry.size,
                filePath = entry.path,
                lastModified = entry.lastModified
            )
        )
    }

    fun copyReceivedText(rf: ReceivedFile) {
        scope.launch {
            val text = FileExplorerRepo.readSmallText(ctx, rf.filePath, rf.uriString)
            if (text != null) {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText(rf.name.substringAfterLast('/'), text))
                showBanner("Текст скопирован в буфер обмена (${rf.name.substringAfterLast('/')})", BannerTone.SUCCESS)
            } else {
                showBanner("Не удалось прочитать текст из файла", BannerTone.ERROR)
            }
        }
    }

    fun copyReceivedFile(rf: ReceivedFile) {
        scope.launch {
            val ok = FileExplorerRepo.copyReceivedFileToClipboard(ctx, rf.filePath, rf.uriString, rf.name, rf.isImage)
            if (ok) {
                val note = if (rf.isImage) " (без метаданных)" else ""
                showBanner("Скопировано в буфер: ${rf.name.substringAfterLast('/')}$note", BannerTone.SUCCESS)
            } else {
                showBanner("Не удалось скопировать файл в буфер", BannerTone.ERROR)
            }
        }
    }

    fun applyClipboardImport(res: com.securedrop.app.explorer.ClipboardImportResult, showEmpty: Boolean) {
        when {
            res.files.isNotEmpty() -> {
                val added = DraftStore.addFiles(res.files)
                val count = if (added > 0) added else res.files.size
                val totalSz = res.files.sumOf { it.size }
                val thumbPath = res.files.firstOrNull { sf ->
                    val ext = sf.name.substringAfterLast('.', "").lowercase()
                    sf.filePath != null && ext in com.securedrop.app.net.ExplorerEntry.IMAGE_EXTS
                }?.filePath
                val pathLabel = when {
                    res.sourcePaths.size == 1 -> res.sourcePaths[0]
                    res.sourcePaths.size > 1 -> "${res.sourcePaths[0]} (+${res.sourcePaths.size - 1})"
                    else -> res.files.firstOrNull()?.name
                }
                DraftStore.setPastePreview(
                    PastePreview(
                        fileCount = count,
                        totalBytes = totalSz,
                        pathLabel = pathLabel,
                        thumbPath = thumbPath,
                        strippedImages = res.strippedImages
                    )
                )
            }
            !res.error.isNullOrBlank() -> {
                showBanner(res.error, BannerTone.ERROR)
            }
            !res.text.isNullOrBlank() -> {
                DraftStore.appendSharedText(res.text)
                showBanner("Текст добавлен", BannerTone.INFO)
            }
            showEmpty -> {
                showBanner("Буфер обмена пуст", BannerTone.INFO)
            }
        }
    }

    fun pasteClipData(clip: ClipData) {
        // Capture ParcelFileDescriptors synchronously BEFORE ReceiveContentListener returns & revokes URI grants!
        val captured = FileExplorerRepo.captureClipDataSync(ctx, clip)
        scope.launch {
            applyClipboardImport(FileExplorerRepo.importCapturedClip(ctx, captured), showEmpty = false)
        }
    }

    fun pasteFromClipboard() {
        val captured = FileExplorerRepo.captureSystemClipboardSync(ctx)
        scope.launch {
            applyClipboardImport(FileExplorerRepo.importCapturedClip(ctx, captured), showEmpty = true)
        }
    }

    fun onTextDraftEdited(next: String) {
        val trimmed = next.trim()
        if (trimmed.startsWith("/") || trimmed.startsWith("file://", ignoreCase = true) || trimmed.startsWith("\"/")) {
            scope.launch {
                val res = FileExplorerRepo.importLocalPathsText(ctx, trimmed)
                if (res.files.isNotEmpty()) {
                    DraftStore.setTextDraft("")
                    applyClipboardImport(res, showEmpty = false)
                } else {
                    DraftStore.setTextDraft(next)
                }
            }
        } else {
            DraftStore.setTextDraft(next)
        }
    }

    fun openOrInstall(filePath: String?, uriString: String?, fileName: String) {
        when (FileExplorerRepo.openOrInstallFile(ctx, filePath, uriString, fileName)) {
            OpenFileResult.OPENED -> {
                pendingApkToInstall = null
            }
            OpenFileResult.NEED_INSTALL_PERMISSION -> {
                pendingApkToInstall = Triple(filePath, uriString, fileName)
                showBanner(
                    "Разрешите установку приложений для Secure Drop - после возврата установка начнется сама",
                    BannerTone.INFO
                )
            }
            OpenFileResult.NOT_FOUND -> {
                showBanner("Файл не найден: ${fileName.substringAfterLast('/')}", BannerTone.ERROR)
            }
            OpenFileResult.NO_APP_FOUND -> {
                showBanner("Нет приложения для открытия «${fileName.substringAfterLast('/')}»", BannerTone.ERROR)
            }
        }
    }

    fun deleteConfirmed(targets: List<ConfirmedFile>) {
        scope.launch {
            val res = FileExplorerRepo.deleteConfirmedFiles(ctx, targets)
            if (res.deletedRefs.isNotEmpty()) {
                TransferEngine.removeConfirmed(res.deletedRefs)
            }
            if (res.failedNames.isEmpty()) {
                showBanner(
                    "Освобождено ${formatBytes(res.freedBytes)} (удалено файлов: ${res.deletedCount})",
                    BannerTone.SUCCESS
                )
            } else {
                showBanner(
                    "Удалено: ${res.deletedCount}, не удалось удалить: ${res.failedNames.size} (проверьте доступ к файлам)",
                    BannerTone.ERROR
                )
            }
        }
    }

    if (showThemeDialog) {
        ThemeSelectorDialog(
            current = themeId,
            onSelect = onChangeTheme,
            onDismiss = { showThemeDialog = false }
        )
    }

    if (showAboutDialog) {
        val ver = remember {
            try {
                @Suppress("DEPRECATION")
                ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "2.4.0"
            } catch (_: Exception) {
                "2.4.0"
            }
        }
        AboutAppDialog(
            versionName = ver,
            connectedHost = connectedHost,
            onDismiss = { showAboutDialog = false }
        )
    }

    if (showConfirmRescanDialog) {
        AlertDialog(
            onDismissRequest = { showConfirmRescanDialog = false },
            containerColor = nc.surface,
            titleContentColor = nc.text,
            textContentColor = nc.textSecondary,
            title = { Text("Переподключить QR?", fontWeight = FontWeight.SemiBold) },
            text = { Text("Сейчас идет передача. Остановить ее и отсканировать новый QR?") },
            confirmButton = {
                Button(
                    onClick = {
                        showConfirmRescanDialog = false
                        TransferEngine.cancel()
                        ReceiveEngine.cancel()
                        activity?.let { act ->
                            val intent = IntentIntegrator(act)
                                .setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
                                .setPrompt("Наведите на QR-код в окне Secure Drop на ПК")
                                .setBeepEnabled(false)
                                .setBarcodeImageEnabled(false)
                                .createScanIntent()
                            qrLauncher.launch(intent)
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = nc.error, contentColor = nc.onAccent)
                ) {
                    Text("Отменить и сканировать")
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { showConfirmRescanDialog = false }) {
                    Text("Назад", color = nc.text)
                }
            }
        )
    }

    NeuroPageBackdrop(decorative = activeTab == 0) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Top App Bar (QR / About / Theme) lives on the Main screen only so Explorer stays clean & spacious
            if (activeTab == 0) {
                NeuroTopBar(
                    connectedHost = connectedHost,
                    hostRunning = hostState.running,
                    hostPaired = hostState.paired,
                    onScanQr = ::launchQrScan,
                    onOpenAbout = { showAboutDialog = true },
                    onOpenTheme = { showThemeDialog = true }
                )
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                if (activeTab == 0) {
                    JourneyFlowersBackdrop(modifier = Modifier.fillMaxSize())
                    TransferScreen(
                        connectedHost = connectedHost,
                        hostState = hostState,
                        queuedFiles = queuedFiles,
                        textDraft = textDraft,
                        textSyncSeq = textSyncSeq,
                        onTextDraftChange = ::onTextDraftEdited,
                        uploadState = uploadState,
                        downloadState = downloadState,
                        bannerText = bannerText,
                        bannerTone = bannerTone,
                        onDismissBanner = { bannerText = null },
                        onScanQr = ::launchQrScan,
                        onStartHostMode = ::startHostMode,
                        onStopHostMode = ::stopHostMode,
                        onRotateHostQr = ::rotateHostQr,
                        onSelectHostIp = { ip -> PhoneHostServer.selectIp(ip) },
                        onDismissHostReceivedList = { PhoneHostServer.clearReceivedList() },
                        onOpenExplorer = { DraftStore.setActiveTab(1) },
                        shortcuts = explorerShortcuts,
                        onOpenExplorerDir = { dir ->
                            updateExplorerDir(dir)
                            DraftStore.setActiveTab(1)
                        },
                        onPickSystemFiles = { safFilesLauncher.launch(arrayOf("*/*")) },
                        onPickSystemFolder = { safFolderLauncher.launch(null) },
                        onPasteFromClipboard = ::pasteFromClipboard,
                        onPasteClipData = ::pasteClipData,
                        pastePreview = pastePreview,
                        onDismissPastePreview = { DraftStore.setPastePreview(null) },
                        onRemoveQueued = { id -> DraftStore.removeById(id) },
                        onClearQueue = { DraftStore.clearQueue() },
                        onStartUpload = ::startUpload,
                        onCancelUpload = { TransferEngine.cancel() },
                        onStartDownload = ::startDownload,
                        onCancelDownload = { ReceiveEngine.cancel() },
                        onDeleteConfirmed = ::deleteConfirmed,
                        onDismissConfirmedList = { TransferEngine.clearConfirmed() },
                        onOpenReceivedFile = { rf: ReceivedFile -> openOrInstall(rf.filePath, rf.uriString, rf.name) },
                        onCopyReceivedText = ::copyReceivedText,
                        onCopyReceivedFile = ::copyReceivedFile,
                        onDismissReceivedList = { ReceiveEngine.clearReceivedList() },
                        onOpenReceivedFolder = {
                            val dir = FileExplorerRepo.receivedFolder().apply { mkdirs() }
                            updateExplorerDir(dir.absolutePath)
                            DraftStore.setActiveTab(1)
                        }
                    )
                } else {
                    ExplorerScreen(
                        hasAllFilesAccess = hasAllFiles,
                        currentDir = currentExplorerDir,
                        onDirChanged = ::updateExplorerDir,
                        queuedFiles = queuedFiles,
                        connectedHost = connectedHost,
                        onRequestAllFilesAccess = ::openAllFilesSettings,
                        onPickSafFiles = { safFilesLauncher.launch(arrayOf("*/*")) },
                        onPickSafFolder = { safFolderLauncher.launch(null) },
                        onToggleFile = ::toggleExplorerFile,
                        onOpenEntry = { e -> openOrInstall(e.path, null, e.name) },
                        onAddFiles = { files, note ->
                            DraftStore.addFiles(files)
                            showBanner(note, BannerTone.INFO)
                        },
                        onRemoveQueuedPaths = { paths ->
                            val ids = queuedFiles.filter { it.filePath != null && it.filePath in paths }.map { it.id }.toSet()
                            if (ids.isNotEmpty()) DraftStore.removeByIds(ids)
                        },
                        onClearQueue = { DraftStore.clearQueue() },
                        onGoToTransfer = { DraftStore.setActiveTab(0) },
                        onBackToPreviousTab = { DraftStore.setActiveTab(0) }
                    )
                }
            }

            // Clean Bottom Navigation Bar
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(nc.surface)
                    .navigationBarsPadding()
            ) {
                HorizontalDivider(color = nc.border, thickness = 1.dp)
                NavigationBar(
                    containerColor = nc.surface,
                    tonalElevation = 0.dp
                ) {
                    NavigationBarItem(
                        selected = activeTab == 0,
                        onClick = { DraftStore.setActiveTab(0) },
                        icon = { Icon(Icons.Rounded.SwapVert, contentDescription = null) },
                        label = {
                            Text(
                                text = if (queuedFiles.isNotEmpty()) "Передача (${queuedFiles.size})" else "Передача",
                                fontSize = 12.sp
                            )
                        },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = nc.accentSoft,
                            selectedTextColor = nc.accentSoft,
                            indicatorColor = nc.accentTint,
                            unselectedIconColor = nc.textMuted,
                            unselectedTextColor = nc.textMuted
                        )
                    )
                    NavigationBarItem(
                        selected = activeTab == 1,
                        onClick = { DraftStore.setActiveTab(1) },
                        icon = { Icon(Icons.Rounded.FolderOpen, contentDescription = null) },
                        label = { Text("Проводник", fontSize = 12.sp) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = nc.accentSoft,
                            selectedTextColor = nc.accentSoft,
                            indicatorColor = nc.accentTint,
                            unselectedIconColor = nc.textMuted,
                            unselectedTextColor = nc.textMuted
                        )
                    )
                }
            }
        }
    }
}
