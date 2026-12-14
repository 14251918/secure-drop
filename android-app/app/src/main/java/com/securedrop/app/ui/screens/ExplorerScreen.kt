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
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.PlayCircleFilled
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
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

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun ExplorerScreen(
    hasAllFilesAccess: Boolean,
    initialDirPath: String? = null,
    queuedFiles: List<SelectedFile>,
    connectedHost: String?,
    onRequestAllFilesAccess: () -> Unit,
    onPickSafFiles: () -> Unit,
    onPickSafFolder: () -> Unit,
    onToggleFile: (ExplorerEntry) -> Unit,
    onOpenEntry: (ExplorerEntry) -> Unit,
    onAddFiles: (List<SelectedFile>, String) -> Unit,
    onGoToTransfer: () -> Unit,
    onBackToPreviousTab: () -> Unit
) {
    val nc = LocalNeuroColors.current
    val scope = rememberCoroutineScope()

    val rootPath = remember { FileExplorerRepo.primaryRoot().absolutePath }
    var refreshTick by remember { mutableIntStateOf(0) }
    val shortcuts = remember(hasAllFilesAccess, refreshTick) { FileExplorerRepo.shortcuts() }

    var currentDir by remember(initialDirPath) { mutableStateOf(initialDirPath ?: rootPath) }
    var dirHistory by remember { mutableStateOf<List<String>>(emptyList()) }
    var searchQuery by remember { mutableStateOf("") }
    var sortMode by remember { mutableStateOf(SortMode.DATE_DESC) }
    var viewMode by remember { mutableStateOf(ExplorerViewMode.LIST) }
    var entries by remember { mutableStateOf<List<ExplorerEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var isPullRefreshing by remember { mutableStateOf(false) }
    var sortMenuOpen by remember { mutableStateOf(false) }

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
        if (targetPath == currentDir) return
        dirHistory = dirHistory + currentDir
        currentDir = targetPath
        searchQuery = ""
    }

    fun navigateBack(): Boolean {
        if (searchQuery.isNotEmpty()) {
            searchQuery = ""
            return true
        }
        if (dirHistory.isNotEmpty()) {
            currentDir = dirHistory.last()
            dirHistory = dirHistory.dropLast(1)
            return true
        }
        if (hasAllFilesAccess && currentDir != rootPath && currentDir.startsWith(rootPath)) {
            val parent = File(currentDir).parentFile
            if (parent != null && parent.canRead()) {
                currentDir = parent.absolutePath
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

    val breadcrumbs = remember(currentDir, rootPath) {
        if (currentDir == rootPath) {
            listOf("Память" to rootPath)
        } else if (currentDir.startsWith(rootPath)) {
            val rel = currentDir.removePrefix(rootPath).trimStart('/')
            val segs = rel.split('/').filter { it.isNotEmpty() }
            val list = mutableListOf("Память" to rootPath)
            var acc = rootPath
            for (s in segs) {
                acc = "$acc/$s"
                list.add(s to acc)
            }
            list
        } else {
            listOf(File(currentDir).name.ifEmpty { currentDir } to currentDir)
        }
    }

    val visibleFiles = remember(entries) { entries.filter { !it.isDir } }
    val allVisibleSelected = remember(visibleFiles, selectedPaths) {
        visibleFiles.isNotEmpty() && visibleFiles.all { it.path in selectedPaths }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // 1. Quick-Access Shortcuts Strip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            shortcuts.forEach { sc ->
                val active = currentDir == sc.path
                Surface(
                    onClick = { navigateTo(sc.path) },
                    shape = RoundedCornerShape(9.dp),
                    color = if (active) nc.accentTint else nc.raised,
                    border = BorderStroke(1.dp, if (active) nc.accentBorder else nc.border)
                ) {
                    Text(
                        text = sc.label,
                        color = if (active) nc.accentSoft else nc.textSecondary,
                        fontSize = 12.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp)
                    )
                }
            }
        }

        // 2. Clickable Breadcrumbs + Up Button
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 2.dp),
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
                    modifier = Modifier.size(32.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Наверх", tint = nc.text, modifier = Modifier.size(16.dp))
                    }
                }
            }
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically
            ) {
                breadcrumbs.forEachIndexed { idx, (label, path) ->
                    if (idx > 0) {
                        Icon(
                            Icons.Rounded.ChevronRight,
                            contentDescription = null,
                            tint = nc.textHint,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    val isLast = idx == breadcrumbs.lastIndex
                    Text(
                        text = label,
                        color = if (isLast) nc.text else nc.textMuted,
                        fontSize = 12.sp,
                        fontWeight = if (isLast) FontWeight.SemiBold else FontWeight.Normal,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { navigateTo(path) }
                            .padding(horizontal = 5.dp, vertical = 3.dp)
                    )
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
                modifier = Modifier.size(32.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "Обновить папку",
                        tint = if (loading) nc.accentSoft else nc.text,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }

        // 3. Single-Row Neuro-Slider Explorer Toolbar (Search + Sort + View + SelectAll + Add Folder)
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

            // Add entire current folder recursively (preserving subfolder tree)
            ToolbarIconButton(
                icon = Icons.Rounded.CreateNewFolder,
                contentDesc = "Добавить всю папку с подпапками",
                active = false,
                onClick = {
                    scope.launch {
                        val (collected, skipped) = FileExplorerRepo.collectFolder(currentDir)
                        val note = if (collected.isEmpty()) "В папке нет файлов"
                        else "Добавлена папка (${collected.size} ф.)" + if (skipped > 0) ", пропущено: $skipped" else ""
                        onAddFiles(collected, note)
                    }
                }
            )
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
                            onLongClick = {
                                if (entry.isDir) {
                                    scope.launch {
                                        val (collected, skipped) = FileExplorerRepo.collectFolder(entry.path)
                                        val note = if (collected.isEmpty()) "Папка «${entry.name}» пуста"
                                        else "Добавлена папка «${entry.name}» (${collected.size} ф.)" +
                                            if (skipped > 0) ", пропущено: $skipped" else ""
                                        onAddFiles(collected, note)
                                    }
                                } else {
                                    onOpenEntry(entry)
                                }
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
                            onLongClick = {
                                if (entry.isDir) {
                                    scope.launch {
                                        val (collected, _) = FileExplorerRepo.collectFolder(entry.path)
                                        onAddFiles(collected, "Добавлена папка «${entry.name}» (${collected.size} ф.)")
                                    }
                                } else {
                                    onOpenEntry(entry)
                                }
                            }
                        )
                    }
                }
            }
        }

        // 5. Sticky Selection Action Bar
        if (queuedFiles.isNotEmpty()) {
            Surface(
                color = nc.surface,
                border = BorderStroke(1.dp, nc.accentBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Выбрано: ${queuedFiles.size} ф.",
                            color = nc.text,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 14.sp
                        )
                        Text(
                            text = formatBytes(queuedFiles.sumOf { it.size }),
                            color = nc.accentSoft,
                            fontSize = 12.sp
                        )
                    }
                    Button(
                        onClick = onGoToTransfer,
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = nc.accent, contentColor = nc.onAccent),
                        modifier = Modifier.height(42.dp)
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = null, modifier = Modifier.size(16.dp))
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
    onLongClick: () -> Unit
) {
    val nc = LocalNeuroColors.current
    val ctx = LocalContext.current
    val isApk = !entry.isDir && entry.extension == "apk"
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
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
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
                    "Папка · ${entry.childCount} эл. (удерживайте, чтобы выбрать целиком)"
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

            if (entry.isDir) {
                Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = nc.textHint, modifier = Modifier.size(20.dp))
            } else {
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
                } else {
                    Surface(
                        onClick = onOpenClick,
                        shape = RoundedCornerShape(8.dp),
                        color = nc.raised,
                        border = BorderStroke(1.dp, nc.border),
                        modifier = Modifier.size(30.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.AutoMirrored.Rounded.OpenInNew,
                                contentDescription = "Открыть файл",
                                tint = nc.textSecondary,
                                modifier = Modifier.size(15.dp)
                            )
                        }
                    }
                }
                NeuroCheckBadge(checked = selected)
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ExplorerGridTile(
    entry: ExplorerEntry,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val nc = LocalNeuroColors.current
    val ctx = LocalContext.current
    val isApk = !entry.isDir && entry.extension == "apk"
    var thumb by remember(entry.path) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(entry.path) {
        thumb = when {
            entry.isMedia -> FileExplorerRepo.loadThumbnail(entry, 240)
            isApk -> FileExplorerRepo.loadApkIcon(ctx, entry.path, 128)
            else -> null
        }
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (selected) nc.accentTint else nc.surface,
        border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) nc.accent else nc.border),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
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
}

private val DATE_FMT = SimpleDateFormat("dd.MM.yy HH:mm", Locale.getDefault())

private fun formatShortDate(ms: Long): String = if (ms > 0L) DATE_FMT.format(Date(ms)) else ""
