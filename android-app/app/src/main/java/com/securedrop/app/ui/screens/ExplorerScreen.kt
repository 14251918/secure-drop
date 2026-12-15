package com.securedrop.app.ui.screens

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.DriveFileRenameOutline
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayCircleFilled
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.securedrop.app.explorer.BatchRenameMode
import com.securedrop.app.explorer.FileExplorerRepo
import com.securedrop.app.net.ExplorerEntry
import com.securedrop.app.net.ExplorerViewMode
import com.securedrop.app.net.SelectedFile
import com.securedrop.app.net.SortMode
import com.securedrop.app.net.formatBytes
import com.securedrop.app.ui.components.NeuroCheckBadge
import com.securedrop.app.ui.theme.LocalNeuroColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class BreadcrumbSegment(
    val label: String,
    val path: String,
    val isCurrent: Boolean,
    val isForwardDimmed: Boolean
)

internal fun isSameOrDescendantPath(candidate: String, ancestor: String): Boolean {
    val normCand = candidate.trimEnd('/')
    val normAnc = ancestor.trimEnd('/')
    if (normCand == normAnc) return true
    return normCand.startsWith("$normAnc/")
}

internal fun nextBreadcrumbTrail(currentTrail: String, targetDir: String): String {
    // Keep deeper path dimmed to the right when stepping up to an ancestor (Linux path bar)
    return if (isSameOrDescendantPath(currentTrail, targetDir)) currentTrail else targetDir
}

internal fun buildLinuxBreadcrumbs(
    rootPath: String,
    currentDir: String,
    trailDir: String
): List<BreadcrumbSegment> {
    val normRoot = rootPath.trimEnd('/')
    val normCurr = currentDir.trimEnd('/')
    val effectiveTrail = if (isSameOrDescendantPath(trailDir, normCurr)) trailDir.trimEnd('/') else normCurr

    val rawPairs: List<Pair<String, String>> = if (effectiveTrail == normRoot) {
        listOf("Память" to normRoot)
    } else if (effectiveTrail.startsWith("$normRoot/")) {
        val rel = effectiveTrail.removePrefix(normRoot).trimStart('/')
        val segs = rel.split('/').filter { it.isNotEmpty() }
        val list = mutableListOf("Память" to normRoot)
        var acc = normRoot
        for (s in segs) {
            acc = "$acc/$s"
            list.add(s to acc)
        }
        list
    } else {
        listOf(File(effectiveTrail).name.ifEmpty { effectiveTrail } to effectiveTrail)
    }

    var passedCurrent = false
    return rawPairs.map { (label, path) ->
        val isCurr = path == normCurr
        val isDimmed = passedCurrent
        if (isCurr) passedCurrent = true
        BreadcrumbSegment(
            label = label,
            path = path,
            isCurrent = isCurr,
            isForwardDimmed = isDimmed
        )
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun ExplorerScreen(
    hasAllFilesAccess: Boolean,
    currentDir: String,
    onDirChanged: (String) -> Unit,
    queuedFiles: List<SelectedFile>,
    connectedHost: String?,
    onRequestAllFilesAccess: () -> Unit,
    onPickSafFiles: () -> Unit,
    onPickSafFolder: () -> Unit,
    onToggleFile: (ExplorerEntry) -> Unit,
    onOpenEntry: (ExplorerEntry) -> Unit,
    onAddFiles: (List<SelectedFile>, String) -> Unit,
    onRemoveQueuedPaths: (Set<String>) -> Unit,
    onClearQueue: () -> Unit,
    onGoToTransfer: () -> Unit,
    onBackToPreviousTab: () -> Unit
) {
    val nc = LocalNeuroColors.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    val rootPath = remember { FileExplorerRepo.primaryRoot().absolutePath }
    var refreshTick by remember { mutableIntStateOf(0) }

    // Linux Nautilus-style breadcrumb trail: remembers deeper path when stepping up so it stays dimmed to the right
    var trailDir by remember { mutableStateOf(currentDir) }
    LaunchedEffect(currentDir) {
        trailDir = nextBreadcrumbTrail(trailDir, currentDir)
    }

    var dirHistory by remember { mutableStateOf<List<String>>(emptyList()) }
    var searchQuery by remember { mutableStateOf("") }
    var sortMode by remember { mutableStateOf(SortMode.DATE_DESC) }
    var viewMode by remember { mutableStateOf(ExplorerViewMode.LIST) }
    var entries by remember { mutableStateOf<List<ExplorerEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var isPullRefreshing by remember { mutableStateOf(false) }
    var sortMenuOpen by remember { mutableStateOf(false) }

    // File manager operations state (copy / cut / paste / rename / delete / new folder)
    var clipPaths by remember { mutableStateOf<List<String>>(emptyList()) }
    var clipIsCut by remember { mutableStateOf(false) }
    var opNotice by remember { mutableStateOf<String?>(null) }
    var opNoticeIsErr by remember { mutableStateOf(false) }
    var showNewFolderDialog by remember { mutableStateOf(false) }
    var newFolderInput by remember { mutableStateOf("") }
    var renameTarget by remember { mutableStateOf<Pair<String, String>?>(null) } // (path, currentName)
    var renameInput by remember { mutableStateOf("") }
    var batchRenamePaths by remember { mutableStateOf<List<String>?>(null) }
    var deleteTargets by remember { mutableStateOf<List<Pair<String, String>>?>(null) } // list of (path, name)

    LaunchedEffect(opNotice) {
        if (opNotice != null) {
            delay(3500L)
            opNotice = null
        }
    }

    fun postNotice(msg: String, isErr: Boolean = false) {
        opNotice = msg
        opNoticeIsErr = isErr
    }

    // Auto-refresh open folder silently whenever user returns from another app (e.g. screenshot/Telegram)
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        var wasPaused = false
        val obs = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> wasPaused = true
                Lifecycle.Event.ON_RESUME -> {
                    if (wasPaused) {
                        wasPaused = false
                        refreshTick++
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    fun navigateTo(targetPath: String) {
        val targetFile = File(targetPath)
        if (!targetFile.isDirectory) {
            // Prune stale forward breadcrumb if that folder was removed/renamed
            trailDir = currentDir
            postNotice("Папка больше не существует", isErr = true)
            return
        }
        if (targetPath == currentDir) return
        dirHistory = dirHistory + currentDir
        trailDir = nextBreadcrumbTrail(trailDir, targetPath)
        onDirChanged(targetPath)
        searchQuery = ""
    }

    fun navigateBack(): Boolean {
        if (searchQuery.isNotEmpty()) {
            searchQuery = ""
            return true
        }
        if (dirHistory.isNotEmpty()) {
            val prev = dirHistory.last()
            dirHistory = dirHistory.dropLast(1)
            if (File(prev).isDirectory) {
                trailDir = nextBreadcrumbTrail(trailDir, prev)
                onDirChanged(prev)
                return true
            }
        }
        if (hasAllFilesAccess && currentDir != rootPath && currentDir.startsWith(rootPath)) {
            val parent = File(currentDir).parentFile
            if (parent != null && parent.canRead()) {
                trailDir = nextBreadcrumbTrail(trailDir, parent.absolutePath)
                onDirChanged(parent.absolutePath)
                return true
            }
        }
        return false
    }

    // System Back inside Explorer steps back through previous folders/shortcuts,
    // and when at top level switches back to the Transfer tab instead of closing the app.
    BackHandler(enabled = true) {
        if (!navigateBack()) {
            onBackToPreviousTab()
        }
    }

    val selectedPaths = remember(queuedFiles) {
        queuedFiles.mapNotNull { it.filePath }.toSet()
    }

    LaunchedEffect(currentDir, searchQuery, sortMode, hasAllFilesAccess, refreshTick) {
        if (!hasAllFilesAccess) return@LaunchedEffect
        loading = true
        entries = FileExplorerRepo.listDirectory(currentDir, searchQuery, sortMode)
        loading = false
    }

    // Permission onboarding card when MANAGE_EXTERNAL_STORAGE is not yet granted
    if (!hasAllFilesAccess) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(20.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = nc.surface,
                border = BorderStroke(1.dp, nc.border),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .size(56.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(nc.accentTint)
                            .border(1.dp, nc.accentBorder, RoundedCornerShape(14.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Rounded.FolderOpen, contentDescription = null, tint = nc.accent, modifier = Modifier.size(28.dp))
                    }
                    Text(
                        text = "Встроенный проводник",
                        color = nc.text,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Разрешите доступ к файлам, чтобы открывать папки, видеть превью фото и быстро удалять уже отправленные файлы.",
                        color = nc.textMuted,
                        fontSize = 13.sp,
                        lineHeight = 19.sp
                    )
                    Button(
                        onClick = onRequestAllFilesAccess,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = nc.accent, contentColor = nc.onAccent),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                    ) {
                        Text("Разрешить доступ к файлам", fontWeight = FontWeight.SemiBold)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onPickSafFiles,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, nc.border),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Выбрать файлы", color = nc.text, fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = onPickSafFolder,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, nc.border),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Выбрать папку", color = nc.text, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
        return
    }

    val breadcrumbs = remember(currentDir, trailDir, rootPath) {
        buildLinuxBreadcrumbs(rootPath, currentDir, trailDir)
    }

    val visibleFiles = remember(entries) { entries.filter { !it.isDir } }
    val allVisibleSelected = remember(visibleFiles, selectedPaths) {
        visibleFiles.isNotEmpty() && visibleFiles.all { it.path in selectedPaths }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Minimal Explorer Header (status bar + Linux-style Breadcrumbs + Toolbar; top app bar & quick folders live on Main screen)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(nc.surface.copy(alpha = 0.96f))
                .statusBarsPadding()
                .padding(top = 6.dp)
        ) {
            // 1. Clickable Linux Breadcrumbs (dimmed forward path to the right when stepped up) + Up + Refresh
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val parent = File(currentDir).parentFile
                val canGoUp = parent != null && currentDir != rootPath && parent.canRead()
                if (canGoUp) {
                    Surface(
                        onClick = { navigateTo(parent!!.absolutePath) },
                        shape = RoundedCornerShape(8.dp),
                        color = nc.raised,
                        border = BorderStroke(1.dp, nc.border),
                        modifier = Modifier.size(34.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Наверх", tint = nc.text, modifier = Modifier.size(17.dp))
                        }
                    }
                }
                val crumbScroll = rememberScrollState()
                LaunchedEffect(breadcrumbs) {
                    crumbScroll.animateScrollTo(crumbScroll.maxValue)
                }
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(crumbScroll),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    breadcrumbs.forEachIndexed { idx, seg ->
                        if (idx > 0) {
                            Icon(
                                Icons.Rounded.ChevronRight,
                                contentDescription = null,
                                tint = if (seg.isForwardDimmed) nc.textHint.copy(alpha = 0.42f) else nc.textHint,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                        val textCol = when {
                            seg.isCurrent -> nc.text
                            seg.isForwardDimmed -> nc.textHint.copy(alpha = 0.55f)
                            else -> nc.textMuted
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(7.dp))
                                .then(
                                    if (seg.isCurrent) {
                                        Modifier
                                            .background(nc.accentTint)
                                            .border(1.dp, nc.accentBorder, RoundedCornerShape(7.dp))
                                    } else {
                                        Modifier
                                    }
                                )
                                .clickable { navigateTo(seg.path) }
                                .padding(horizontal = 7.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = seg.label,
                                color = textCol,
                                fontSize = 13.sp,
                                fontWeight = if (seg.isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1
                            )
                        }
                    }
                }
                Surface(
                    onClick = {
                        FileExplorerRepo.clearThumbCache()
                        refreshTick++
                    },
                    shape = RoundedCornerShape(8.dp),
                    color = if (loading) nc.accentTint else nc.raised,
                    border = BorderStroke(1.dp, if (loading) nc.accentBorder else nc.border),
                    modifier = Modifier.size(34.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "Обновить папку",
                            tint = if (loading) nc.accentSoft else nc.text,
                            modifier = Modifier.size(17.dp)
                        )
                    }
                }
            }

            // 2. Single-Row Neuro-Slider Explorer Toolbar (Search + Sort + View + SelectAll + New Folder)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
            // Compact Search Pill
            Row(
                modifier = Modifier
                    .weight(1f)
                    .height(36.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(nc.surface)
                    .border(1.dp, nc.border, RoundedCornerShape(9.dp))
                    .padding(horizontal = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(Icons.Rounded.Search, contentDescription = null, tint = nc.textHint, modifier = Modifier.size(16.dp))
                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (searchQuery.isEmpty()) {
                        Text("Поиск в папке…", color = nc.textHint, fontSize = 12.sp, maxLines = 1)
                    }
                    BasicTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        singleLine = true,
                        textStyle = TextStyle(color = nc.text, fontSize = 13.sp),
                        cursorBrush = SolidColor(nc.accent),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                if (searchQuery.isNotEmpty()) {
                    IconButton(onClick = { searchQuery = "" }, modifier = Modifier.size(22.dp)) {
                        Icon(Icons.Rounded.Close, contentDescription = "Очистить поиск", tint = nc.textMuted, modifier = Modifier.size(14.dp))
                    }
                }
            }

            // Sort dropdown trigger
            Box {
                ToolbarIconButton(
                    icon = Icons.AutoMirrored.Rounded.Sort,
                    contentDesc = "Сортировка",
                    active = sortMenuOpen,
                    onClick = { sortMenuOpen = true }
                )
                DropdownMenu(
                    expanded = sortMenuOpen,
                    onDismissRequest = { sortMenuOpen = false },
                    containerColor = nc.panel
                ) {
                    SortMode.entries.forEach { sm ->
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = sm.label,
                                    color = if (sm == sortMode) nc.accentSoft else nc.text,
                                    fontWeight = if (sm == sortMode) FontWeight.SemiBold else FontWeight.Normal,
                                    fontSize = 13.sp
                                )
                            },
                            onClick = {
                                sortMode = sm
                                sortMenuOpen = false
                            }
                        )
                    }
                }
            }

            // List / Grid toggle
            ToolbarIconButton(
                icon = if (viewMode == ExplorerViewMode.LIST) Icons.Rounded.GridView else Icons.AutoMirrored.Rounded.ViewList,
                contentDesc = "Вид списка",
                active = viewMode == ExplorerViewMode.GRID,
                onClick = {
                    viewMode = if (viewMode == ExplorerViewMode.LIST) ExplorerViewMode.GRID else ExplorerViewMode.LIST
                }
            )

            // Select all visible files in current folder
            ToolbarIconButton(
                icon = Icons.Rounded.DoneAll,
                contentDesc = "Выбрать все файлы в папке",
                active = allVisibleSelected,
                onClick = {
                    if (allVisibleSelected) {
                        visibleFiles.forEach { onToggleFile(it) }
                    } else {
                        val toAdd = visibleFiles.filter { it.path !in selectedPaths }.map { e ->
                            SelectedFile(
                                id = "file:${e.path}",
                                name = e.name,
                                size = e.size,
                                filePath = e.path,
                                lastModified = e.lastModified
                            )
                        }
                        if (toAdd.isNotEmpty()) {
                            onAddFiles(toAdd, "Добавлено файлов: ${toAdd.size}")
                        }
                    }
                }
            )

            // Create new folder in current directory
            ToolbarIconButton(
                icon = Icons.Rounded.CreateNewFolder,
                contentDesc = "Создать папку",
                active = false,
                onClick = {
                    newFolderInput = ""
                    showNewFolderDialog = true
                }
            )
            }
        }

        // File clipboard Paste Bar (shown whenever items are copied or cut)
        if (clipPaths.isNotEmpty()) {
            Surface(
                color = nc.accentTint,
                border = BorderStroke(1.dp, nc.accentBorder),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = if (clipIsCut) Icons.Rounded.ContentCut else Icons.Rounded.ContentCopy,
                        contentDescription = null,
                        tint = nc.accentSoft,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = (if (clipIsCut) "Вырезано: " else "Скопировано: ") + "${clipPaths.size}",
                        color = nc.text,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f)
                    )
                    Surface(
                        onClick = {
                            val srcs = clipPaths
                            val cut = clipIsCut
                            scope.launch {
                                val res = FileExplorerRepo.copyOrMoveEntries(ctx, srcs, currentDir, cut)
                                if (cut && res.affectedPaths.isNotEmpty()) {
                                    onRemoveQueuedPaths(res.affectedPaths)
                                    clipPaths = emptyList()
                                    clipIsCut = false
                                }
                                postNotice(res.message, res.okCount == 0)
                                FileExplorerRepo.clearThumbCache()
                                refreshTick++
                            }
                        },
                        shape = RoundedCornerShape(8.dp),
                        color = nc.accent
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(Icons.Rounded.ContentPaste, contentDescription = null, tint = nc.onAccent, modifier = Modifier.size(14.dp))
                            Text("Вставить", color = nc.onAccent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    IconButton(
                        onClick = {
                            clipPaths = emptyList()
                            clipIsCut = false
                        },
                        modifier = Modifier.size(26.dp)
                    ) {
                        Icon(Icons.Rounded.Close, contentDescription = "Отмена", tint = nc.textMuted, modifier = Modifier.size(15.dp))
                    }
                }
            }
        }

        // Compact operation feedback strip
        opNotice?.let { msg ->
            Surface(
                color = if (opNoticeIsErr) nc.errorTint else nc.successTint,
                border = BorderStroke(1.dp, if (opNoticeIsErr) nc.errorBorder else nc.successBorder),
                shape = RoundedCornerShape(9.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = msg,
                        color = if (opNoticeIsErr) nc.error else nc.success,
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = { opNotice = null }, modifier = Modifier.size(22.dp)) {
                        Icon(Icons.Rounded.Close, contentDescription = null, tint = nc.textMuted, modifier = Modifier.size(14.dp))
                    }
                }
            }
        }

        HorizontalDivider(color = nc.borderSubtle, thickness = 1.dp)

        // 4. Directory Contents (List or Thumbnail Grid) with Browser-style Pull-to-Refresh
        val pullState = rememberPullToRefreshState()
        PullToRefreshBox(
            isRefreshing = isPullRefreshing,
            onRefresh = {
                if (!isPullRefreshing) {
                    scope.launch {
                        isPullRefreshing = true
                        FileExplorerRepo.clearThumbCache()
                        val t0 = System.currentTimeMillis()
                        entries = FileExplorerRepo.listDirectory(currentDir, searchQuery, sortMode)
                        refreshTick++
                        val elapsed = System.currentTimeMillis() - t0
                        if (elapsed < 240L) delay(240L - elapsed)
                        isPullRefreshing = false
                    }
                }
            },
            state = pullState,
            indicator = {
                PullToRefreshDefaults.Indicator(
                    state = pullState,
                    isRefreshing = isPullRefreshing,
                    containerColor = nc.surface,
                    color = nc.accent,
                    modifier = Modifier.align(Alignment.TopCenter)
                )
            },
            modifier = Modifier.weight(1f).fillMaxWidth()
        ) {
            if (!loading && !isPullRefreshing && entries.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (searchQuery.isNotEmpty()) "Ничего не найдено по запросу «$searchQuery»" else "Папка пуста",
                        color = nc.textMuted,
                        fontSize = 14.sp
                    )
                }
            } else if (viewMode == ExplorerViewMode.LIST) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(entries, key = { it.path }) { entry ->
                        val selected = entry.path in selectedPaths
                        ExplorerListRow(
                            entry = entry,
                            selected = selected,
                            onClick = {
                                if (entry.isDir) {
                                    navigateTo(entry.path)
                                } else {
                                    onToggleFile(entry)
                                }
                            },
                            onOpenClick = { onOpenEntry(entry) },
                            onSendFolder = {
                                scope.launch {
                                    val (collected, skipped) = FileExplorerRepo.collectFolder(entry.path)
                                    val note = if (collected.isEmpty()) "Папка «${entry.name}» пуста"
                                    else "Добавлена папка «${entry.name}» (${collected.size} ф.)" +
                                        if (skipped > 0) ", пропущено: $skipped" else ""
                                    onAddFiles(collected, note)
                                    postNotice(note, collected.isEmpty())
                                }
                            },
                            onCopy = {
                                clipPaths = listOf(entry.path)
                                clipIsCut = false
                                postNotice("Скопировано: ${entry.name}")
                            },
                            onCut = {
                                clipPaths = listOf(entry.path)
                                clipIsCut = true
                                postNotice("Вырезано: ${entry.name}")
                            },
                            onRename = {
                                renameTarget = entry.path to entry.name
                                renameInput = entry.name
                            },
                            onDelete = {
                                deleteTargets = listOf(entry.path to entry.name)
                            }
                        )
                    }
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(entries, key = { it.path }) { entry ->
                        val selected = entry.path in selectedPaths
                        ExplorerGridTile(
                            entry = entry,
                            selected = selected,
                            onClick = {
                                if (entry.isDir) {
                                    navigateTo(entry.path)
                                } else {
                                    onToggleFile(entry)
                                }
                            },
                            onOpenClick = { onOpenEntry(entry) },
                            onSendFolder = {
                                scope.launch {
                                    val (collected, _) = FileExplorerRepo.collectFolder(entry.path)
                                    val note = if (collected.isEmpty()) "Папка «${entry.name}» пуста"
                                    else "Добавлена папка «${entry.name}» (${collected.size} ф.)"
                                    onAddFiles(collected, note)
                                    postNotice(note, collected.isEmpty())
                                }
                            },
                            onCopy = {
                                clipPaths = listOf(entry.path)
                                clipIsCut = false
                                postNotice("Скопировано: ${entry.name}")
                            },
                            onCut = {
                                clipPaths = listOf(entry.path)
                                clipIsCut = true
                                postNotice("Вырезано: ${entry.name}")
                            },
                            onRename = {
                                renameTarget = entry.path to entry.name
                                renameInput = entry.name
                            },
                            onDelete = {
                                deleteTargets = listOf(entry.path to entry.name)
                            }
                        )
                    }
                }
            }
        }

        // 5. Sticky Selection Action Bar (Transfer + Copy/Cut/Rename/Delete)
        if (queuedFiles.isNotEmpty()) {
            val localSelected = remember(queuedFiles) {
                queuedFiles.mapNotNull { sf -> sf.filePath?.let { it to File(it).name } }
            }
            Surface(
                color = nc.surface,
                border = BorderStroke(1.dp, nc.accentBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (localSelected.isNotEmpty()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            ExplorerBarChip(
                                icon = Icons.Rounded.ContentCopy,
                                label = "Копировать",
                                onClick = {
                                    clipPaths = localSelected.map { it.first }
                                    clipIsCut = false
                                    postNotice("Скопировано: ${localSelected.size}")
                                },
                                modifier = Modifier.weight(1f)
                            )
                            ExplorerBarChip(
                                icon = Icons.Rounded.ContentCut,
                                label = "Вырезать",
                                onClick = {
                                    clipPaths = localSelected.map { it.first }
                                    clipIsCut = true
                                    postNotice("Вырезано: ${localSelected.size}")
                                },
                                modifier = Modifier.weight(1f)
                            )
                            ExplorerBarChip(
                                icon = Icons.Rounded.DriveFileRenameOutline,
                                label = "Имя",
                                onClick = {
                                    if (localSelected.size == 1) {
                                        renameTarget = localSelected[0]
                                        renameInput = localSelected[0].second
                                    } else {
                                        batchRenamePaths = localSelected.map { it.first }
                                    }
                                }
                            )
                            ExplorerBarChip(
                                icon = Icons.Rounded.DeleteOutline,
                                label = "Удалить",
                                danger = true,
                                onClick = { deleteTargets = localSelected }
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Выбрано: ${queuedFiles.size} ф.",
                                color = nc.text,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp
                            )
                            Text(
                                text = formatBytes(queuedFiles.sumOf { it.size }),
                                color = nc.accentSoft,
                                fontSize = 11.sp
                            )
                        }
                        IconButton(onClick = onClearQueue, modifier = Modifier.size(34.dp)) {
                            Icon(Icons.Rounded.Close, contentDescription = "Снять выбор", tint = nc.textMuted, modifier = Modifier.size(18.dp))
                        }
                        Button(
                            onClick = onGoToTransfer,
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = nc.accent, contentColor = nc.onAccent),
                            modifier = Modifier.height(40.dp)
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = if (connectedHost != null) "К отправке" else "В очередь",
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp
                            )
                        }
                    }
                }
            }
        }
    }

    // Create Folder Dialog
    if (showNewFolderDialog) {
        ExplorerInputDialog(
            title = "Новая папка",
            placeholder = "Имя папки",
            confirmLabel = "Создать",
            value = newFolderInput,
            onValueChange = { newFolderInput = it },
            onDismiss = { showNewFolderDialog = false },
            onConfirm = {
                val name = newFolderInput
                showNewFolderDialog = false
                scope.launch {
                    val (created, err) = FileExplorerRepo.createFolder(currentDir, name)
                    if (created != null) {
                        postNotice("Создана папка: ${created.name}")
                        refreshTick++
                    } else {
                        postNotice(err ?: "Не удалось создать папку", isErr = true)
                    }
                }
            }
        )
    }

    // Rename Dialog
    renameTarget?.let { (path, _) ->
        ExplorerInputDialog(
            title = "Переименовать",
            placeholder = "Новое имя",
            confirmLabel = "Сохранить",
            value = renameInput,
            onValueChange = { renameInput = it },
            onDismiss = { renameTarget = null },
            onConfirm = {
                val nextName = renameInput
                renameTarget = null
                scope.launch {
                    val (renamed, err) = FileExplorerRepo.renameEntry(ctx, path, nextName)
                    if (renamed != null) {
                        onRemoveQueuedPaths(setOf(path))
                        postNotice("Переименовано: ${renamed.name}")
                        FileExplorerRepo.clearThumbCache()
                        refreshTick++
                    } else {
                        postNotice(err ?: "Не удалось переименовать", isErr = true)
                    }
                }
            }
        )
    }

    // Batch Rename Dialog (for 2+ selected files)
    batchRenamePaths?.let { paths ->
        BatchRenameDialog(
            paths = paths,
            onDismiss = { batchRenamePaths = null },
            onConfirm = { plan ->
                batchRenamePaths = null
                scope.launch {
                    val res = FileExplorerRepo.batchRenameEntries(ctx, plan)
                    if (res.affectedPaths.isNotEmpty()) {
                        onRemoveQueuedPaths(res.affectedPaths)
                    }
                    postNotice(res.message, res.okCount == 0)
                    FileExplorerRepo.clearThumbCache()
                    refreshTick++
                }
            }
        )
    }

    // Delete Confirmation Dialog
    deleteTargets?.let { targets ->
        val label = if (targets.size == 1) "«${targets[0].second}»" else "выбранные элементы (${targets.size} шт.)"
        AlertDialog(
            onDismissRequest = { deleteTargets = null },
            containerColor = nc.surface,
            titleContentColor = nc.text,
            textContentColor = nc.textSecondary,
            shape = RoundedCornerShape(18.dp),
            title = { Text("Удалить?", fontWeight = FontWeight.SemiBold, fontSize = 17.sp) },
            text = { Text("Удалить $label без возможности восстановления?", fontSize = 14.sp) },
            confirmButton = {
                Button(
                    onClick = {
                        val paths = targets.map { it.first }
                        deleteTargets = null
                        scope.launch {
                            val res = FileExplorerRepo.deleteEntries(ctx, paths)
                            if (res.affectedPaths.isNotEmpty()) {
                                onRemoveQueuedPaths(res.affectedPaths)
                                clipPaths = clipPaths.filterNot { it in res.affectedPaths }
                            }
                            postNotice(res.message, res.okCount == 0)
                            FileExplorerRepo.clearThumbCache()
                            refreshTick++
                        }
                    },
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = nc.error, contentColor = nc.onAccent)
                ) {
                    Text("Удалить", fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = { deleteTargets = null },
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, nc.border)
                ) {
                    Text("Отмена", color = nc.text)
                }
            }
        )
    }
}

@Composable
private fun ExplorerBarChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    danger: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val nc = LocalNeuroColors.current
    val bg = if (danger) nc.errorTint else nc.raised
    val bd = if (danger) nc.errorBorder else nc.border
    val fg = if (danger) nc.error else nc.text
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(8.dp),
        color = bg,
        border = BorderStroke(1.dp, bd),
        modifier = modifier.height(34.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(4.dp))
            Text(label, color = fg, fontSize = 11.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun BatchRenameDialog(
    paths: List<String>,
    onDismiss: () -> Unit,
    onConfirm: (List<com.securedrop.app.explorer.BatchRenamePreviewItem>) -> Unit
) {
    val nc = LocalNeuroColors.current
    var mode by remember { mutableStateOf(BatchRenameMode.TEMPLATE) }
    var template by remember { mutableStateOf("") }
    var findText by remember { mutableStateOf("") }
    var replaceText by remember { mutableStateOf("") }

    val plan = remember(paths, mode, template, findText, replaceText) {
        FileExplorerRepo.planBatchRename(
            paths = paths,
            mode = mode,
            template = template,
            findText = findText,
            replaceText = replaceText
        )
    }
    val changedCount = remember(plan) { plan.count { it.oldName != it.newName } }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = nc.surface,
        titleContentColor = nc.text,
        textContentColor = nc.textSecondary,
        shape = RoundedCornerShape(18.dp),
        title = { Text("Переименовать (${paths.size})", fontWeight = FontWeight.SemiBold, fontSize = 17.sp) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                // Mode switch pills: Template + Numbering | Find & Replace
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        BatchRenameMode.TEMPLATE to "Шаблон + №",
                        BatchRenameMode.REPLACE to "Заменить"
                    ).forEach { (m, label) ->
                        val active = mode == m
                        Surface(
                            onClick = { mode = m },
                            shape = RoundedCornerShape(9.dp),
                            color = if (active) nc.accentTint else nc.raised,
                            border = BorderStroke(1.dp, if (active) nc.accentBorder else nc.border),
                            modifier = Modifier.weight(1f)
                        ) {
                            Box(
                                modifier = Modifier.padding(vertical = 7.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = label,
                                    color = if (active) nc.accentSoft else nc.textSecondary,
                                    fontSize = 12.sp,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
                                )
                            }
                        }
                    }
                }

                if (mode == BatchRenameMode.TEMPLATE) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(nc.deep)
                            .border(1.dp, nc.border, RoundedCornerShape(10.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        if (template.isEmpty()) {
                            Text("Имя, например: photo (или img_{n})", color = nc.textHint, fontSize = 13.sp)
                        }
                        BasicTextField(
                            value = template,
                            onValueChange = { template = it },
                            singleLine = true,
                            textStyle = TextStyle(color = nc.text, fontSize = 14.sp),
                            cursorBrush = SolidColor(nc.accent),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(nc.deep)
                            .border(1.dp, nc.border, RoundedCornerShape(10.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        if (findText.isEmpty()) {
                            Text("Найти в имени...", color = nc.textHint, fontSize = 13.sp)
                        }
                        BasicTextField(
                            value = findText,
                            onValueChange = { findText = it },
                            singleLine = true,
                            textStyle = TextStyle(color = nc.text, fontSize = 14.sp),
                            cursorBrush = SolidColor(nc.accent),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(nc.deep)
                            .border(1.dp, nc.border, RoundedCornerShape(10.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        if (replaceText.isEmpty()) {
                            Text("Заменить на (пусто - удалить)", color = nc.textHint, fontSize = 13.sp)
                        }
                        BasicTextField(
                            value = replaceText,
                            onValueChange = { replaceText = it },
                            singleLine = true,
                            textStyle = TextStyle(color = nc.text, fontSize = 14.sp),
                            cursorBrush = SolidColor(nc.accent),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }

                // Live Preview of first 3 renamed items
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = nc.raised,
                    border = BorderStroke(1.dp, nc.border),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text("Предпросмотр:", color = nc.textMuted, fontSize = 11.sp)
                        plan.take(3).forEach { item ->
                            val changed = item.oldName != item.newName
                            Text(
                                text = "${item.oldName} → ${item.newName}",
                                color = if (changed) nc.accentSoft else nc.textHint,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (plan.size > 3) {
                            Text(
                                text = "и еще ${plan.size - 3}...",
                                color = nc.textMuted,
                                fontSize = 11.sp
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(plan) },
                enabled = changedCount > 0,
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(containerColor = nc.accent, contentColor = nc.onAccent)
            ) {
                Text("Переименовать ($changedCount)", fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onDismiss,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, nc.border)
            ) {
                Text("Отмена", color = nc.text)
            }
        }
    )
}

@Composable
private fun ExplorerInputDialog(
    title: String,
    placeholder: String,
    confirmLabel: String,
    value: String,
    onValueChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    val nc = LocalNeuroColors.current
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = nc.surface,
        titleContentColor = nc.text,
        textContentColor = nc.textSecondary,
        shape = RoundedCornerShape(18.dp),
        title = { Text(title, fontWeight = FontWeight.SemiBold, fontSize = 17.sp) },
        text = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(nc.deep)
                    .border(1.dp, nc.border, RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
                if (value.isEmpty()) {
                    Text(placeholder, color = nc.textHint, fontSize = 14.sp)
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    singleLine = true,
                    textStyle = TextStyle(color = nc.text, fontSize = 14.sp),
                    cursorBrush = SolidColor(nc.accent),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = value.trim().isNotEmpty(),
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(containerColor = nc.accent, contentColor = nc.onAccent)
            ) {
                Text(confirmLabel, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onDismiss,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, nc.border)
            ) {
                Text("Отмена", color = nc.text)
            }
        }
    )
}

@Composable
private fun ToolbarIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDesc: String,
    active: Boolean,
    onClick: () -> Unit
) {
    val nc = LocalNeuroColors.current
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(9.dp),
        color = if (active) nc.accentTint else nc.raised,
        border = BorderStroke(1.dp, if (active) nc.accentBorder else nc.border),
        modifier = Modifier.size(36.dp)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = contentDesc,
                tint = if (active) nc.accentSoft else nc.text,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ExplorerListRow(
    entry: ExplorerEntry,
    selected: Boolean,
    onClick: () -> Unit,
    onOpenClick: () -> Unit,
    onSendFolder: () -> Unit,
    onCopy: () -> Unit,
    onCut: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit
) {
    val nc = LocalNeuroColors.current
    val ctx = LocalContext.current
    val isApk = !entry.isDir && entry.extension == "apk"
    var menuOpen by remember { mutableStateOf(false) }
    var thumb by remember(entry.path) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(entry.path) {
        thumb = when {
            entry.isMedia -> FileExplorerRepo.loadThumbnail(entry, 128)
            isApk -> FileExplorerRepo.loadApkIcon(ctx, entry.path, 96)
            else -> null
        }
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (selected) nc.accentTint else nc.surface,
        border = BorderStroke(1.dp, if (selected) nc.accentBorder else nc.border),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .combinedClickable(onClick = onClick, onLongClick = { menuOpen = true })
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(nc.raised),
                contentAlignment = Alignment.Center
            ) {
                if (thumb != null) {
                    Image(
                        bitmap = thumb!!.asImageBitmap(),
                        contentDescription = null,
                        contentScale = if (isApk) ContentScale.Fit else ContentScale.Crop,
                        modifier = if (isApk) Modifier.size(34.dp).clip(RoundedCornerShape(7.dp)) else Modifier.fillMaxSize()
                    )
                    if (entry.isVideo) {
                        Icon(
                            Icons.Rounded.PlayCircleFilled,
                            contentDescription = null,
                            tint = nc.onAccent,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                } else {
                    Icon(
                        imageVector = when {
                            entry.isDir -> Icons.Rounded.Folder
                            isApk -> Icons.Rounded.Android
                            else -> fileIconForName(entry.name)
                        },
                        contentDescription = null,
                        tint = when {
                            entry.isDir -> nc.gold
                            isApk -> nc.success
                            else -> nc.accent
                        },
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entry.name,
                    color = nc.text,
                    fontSize = 14.sp,
                    fontWeight = if (entry.isDir || isApk) FontWeight.Medium else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val subtitle = if (entry.isDir) {
                    "Папка · ${entry.childCount} эл."
                } else {
                    "${formatBytes(entry.size)} · ${formatShortDate(entry.lastModified)}"
                }
                Text(
                    text = subtitle,
                    color = nc.textMuted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (isApk) {
                Surface(
                    onClick = onOpenClick,
                    shape = RoundedCornerShape(8.dp),
                    color = nc.accent,
                    modifier = Modifier.height(30.dp)
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 9.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("Уст.", color = nc.onAccent, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            Box {
                IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(30.dp)) {
                    Icon(Icons.Rounded.MoreVert, contentDescription = "Действия", tint = nc.textMuted, modifier = Modifier.size(18.dp))
                }
                ExplorerEntryMenu(
                    expanded = menuOpen,
                    isDir = entry.isDir,
                    isApk = isApk,
                    onDismiss = { menuOpen = false },
                    onOpen = { menuOpen = false; onOpenClick() },
                    onSendFolder = { menuOpen = false; onSendFolder() },
                    onCopy = { menuOpen = false; onCopy() },
                    onCut = { menuOpen = false; onCut() },
                    onRename = { menuOpen = false; onRename() },
                    onDelete = { menuOpen = false; onDelete() }
                )
            }

            if (entry.isDir) {
                Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = nc.textHint, modifier = Modifier.size(18.dp))
            } else {
                NeuroCheckBadge(checked = selected)
            }
        }
    }
}

@Composable
private fun ExplorerEntryMenu(
    expanded: Boolean,
    isDir: Boolean,
    isApk: Boolean,
    onDismiss: () -> Unit,
    onOpen: () -> Unit,
    onSendFolder: () -> Unit,
    onCopy: () -> Unit,
    onCut: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit
) {
    val nc = LocalNeuroColors.current
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        containerColor = nc.panel
    ) {
        if (isDir) {
            DropdownMenuItem(
                text = { Text("Отправить папку", color = nc.accentSoft, fontSize = 13.sp, fontWeight = FontWeight.Medium) },
                leadingIcon = { Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = null, tint = nc.accentSoft, modifier = Modifier.size(17.dp)) },
                onClick = onSendFolder
            )
        } else {
            DropdownMenuItem(
                text = { Text(if (isApk) "Установить" else "Открыть", color = nc.text, fontSize = 13.sp) },
                leadingIcon = { Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null, tint = nc.textSecondary, modifier = Modifier.size(17.dp)) },
                onClick = onOpen
            )
        }
        DropdownMenuItem(
            text = { Text("Копировать", color = nc.text, fontSize = 13.sp) },
            leadingIcon = { Icon(Icons.Rounded.ContentCopy, contentDescription = null, tint = nc.textSecondary, modifier = Modifier.size(17.dp)) },
            onClick = onCopy
        )
        DropdownMenuItem(
            text = { Text("Вырезать", color = nc.text, fontSize = 13.sp) },
            leadingIcon = { Icon(Icons.Rounded.ContentCut, contentDescription = null, tint = nc.textSecondary, modifier = Modifier.size(17.dp)) },
            onClick = onCut
        )
        DropdownMenuItem(
            text = { Text("Переименовать", color = nc.text, fontSize = 13.sp) },
            leadingIcon = { Icon(Icons.Rounded.DriveFileRenameOutline, contentDescription = null, tint = nc.textSecondary, modifier = Modifier.size(17.dp)) },
            onClick = onRename
        )
        DropdownMenuItem(
            text = { Text("Удалить", color = nc.error, fontSize = 13.sp, fontWeight = FontWeight.Medium) },
            leadingIcon = { Icon(Icons.Rounded.DeleteOutline, contentDescription = null, tint = nc.error, modifier = Modifier.size(17.dp)) },
            onClick = onDelete
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ExplorerGridTile(
    entry: ExplorerEntry,
    selected: Boolean,
    onClick: () -> Unit,
    onOpenClick: () -> Unit,
    onSendFolder: () -> Unit,
    onCopy: () -> Unit,
    onCut: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit
) {
    val nc = LocalNeuroColors.current
    val ctx = LocalContext.current
    val isApk = !entry.isDir && entry.extension == "apk"
    var menuOpen by remember { mutableStateOf(false) }
    var thumb by remember(entry.path) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(entry.path) {
        thumb = when {
            entry.isMedia -> FileExplorerRepo.loadThumbnail(entry, 240)
            isApk -> FileExplorerRepo.loadApkIcon(ctx, entry.path, 128)
            else -> null
        }
    }

    Box {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = if (selected) nc.accentTint else nc.surface,
            border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) nc.accent else nc.border),
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .combinedClickable(onClick = onClick, onLongClick = { menuOpen = true })
        ) {
            Column {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(1f)
                        .background(nc.raised),
                    contentAlignment = Alignment.Center
                ) {
                    if (thumb != null) {
                        Image(
                            bitmap = thumb!!.asImageBitmap(),
                            contentDescription = null,
                            contentScale = if (isApk) ContentScale.Fit else ContentScale.Crop,
                            modifier = if (isApk) Modifier.size(56.dp).clip(RoundedCornerShape(12.dp)) else Modifier.fillMaxSize()
                        )
                        if (entry.isVideo) {
                            Icon(
                                Icons.Rounded.PlayCircleFilled,
                                contentDescription = null,
                                tint = nc.onAccent,
                                modifier = Modifier.size(26.dp)
                            )
                        }
                    } else {
                        Icon(
                            imageVector = when {
                                entry.isDir -> Icons.Rounded.Folder
                                isApk -> Icons.Rounded.Android
                                else -> fileIconForName(entry.name)
                            },
                            contentDescription = null,
                            tint = when {
                                entry.isDir -> nc.gold
                                isApk -> nc.success
                                else -> nc.accent
                            },
                            modifier = Modifier.size(34.dp)
                        )
                    }
                    if (!entry.isDir) {
                        NeuroCheckBadge(
                            checked = selected,
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(6.dp)
                        )
                    }
                }
                Column(modifier = Modifier.padding(horizontal = 7.dp, vertical = 6.dp)) {
                    Text(
                        text = entry.name,
                        color = nc.text,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (entry.isDir) "${entry.childCount} эл." else formatBytes(entry.size),
                        color = nc.textMuted,
                        fontSize = 10.sp,
                        maxLines = 1
                    )
                }
            }
        }
        ExplorerEntryMenu(
            expanded = menuOpen,
            isDir = entry.isDir,
            isApk = isApk,
            onDismiss = { menuOpen = false },
            onOpen = { menuOpen = false; onOpenClick() },
            onSendFolder = { menuOpen = false; onSendFolder() },
            onCopy = { menuOpen = false; onCopy() },
            onCut = { menuOpen = false; onCut() },
            onRename = { menuOpen = false; onRename() },
            onDelete = { menuOpen = false; onDelete() }
        )
    }
}

private val DATE_FMT = SimpleDateFormat("dd.MM.yy HH:mm", Locale.getDefault())

private fun formatShortDate(ms: Long): String = if (ms > 0L) DATE_FMT.format(Date(ms)) else ""
