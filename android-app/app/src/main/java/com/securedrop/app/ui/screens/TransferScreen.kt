package com.securedrop.app.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.automirrored.rounded.NoteAdd
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.FolderZip
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material.icons.rounded.VideoFile
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.graphics.Bitmap
import com.securedrop.app.explorer.FileExplorerRepo
import com.securedrop.app.net.ConfirmedFile
import com.securedrop.app.net.DownloadState
import com.securedrop.app.net.ItemStatus
import com.securedrop.app.net.ReceivedFile
import com.securedrop.app.net.SelectedFile
import com.securedrop.app.net.UploadState
import com.securedrop.app.net.formatBytes
import com.securedrop.app.net.formatEta
import com.securedrop.app.ui.components.BannerTone
import com.securedrop.app.ui.components.ConfirmDeleteTransferredDialog
import com.securedrop.app.ui.components.NeuroBanner
import com.securedrop.app.ui.components.NeuroProgressBar
import com.securedrop.app.ui.theme.LocalNeuroColors

@Composable
fun TransferScreen(
    connectedHost: String?,
    queuedFiles: List<SelectedFile>,
    textDraft: String,
    onTextDraftChange: (String) -> Unit,
    uploadState: UploadState,
    downloadState: DownloadState,
    bannerText: String?,
    bannerTone: BannerTone,
    onDismissBanner: () -> Unit,
    onScanQr: () -> Unit,
    onOpenExplorer: () -> Unit,
    onPickSystemFiles: () -> Unit,
    onPickSystemFolder: () -> Unit,
    onRemoveQueued: (String) -> Unit,
    onClearQueue: () -> Unit,
    onStartUpload: () -> Unit,
    onCancelUpload: () -> Unit,
    onStartDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onDeleteConfirmed: (List<ConfirmedFile>) -> Unit,
    onDismissConfirmedList: () -> Unit,
    onOpenReceivedFile: (ReceivedFile) -> Unit,
    onCopyReceivedText: (ReceivedFile) -> Unit,
    onDismissReceivedList: () -> Unit,
    onOpenReceivedFolder: () -> Unit
) {
    val nc = LocalNeuroColors.current
    var showTextBox by remember { mutableStateOf(textDraft.isNotBlank()) }
    LaunchedEffect(textDraft) {
        if (textDraft.isNotBlank()) showTextBox = true
    }
    var pendingDeleteTargets by remember { mutableStateOf<List<ConfirmedFile>?>(null) }

    pendingDeleteTargets?.let { targets ->
        val totalSz = targets.sumOf { it.size }
        ConfirmDeleteTransferredDialog(
            fileCount = targets.size,
            totalBytes = totalSz,
            singleName = if (targets.size == 1) targets[0].name.substringAfterLast('/') else null,
            onConfirm = {
                pendingDeleteTargets = null
                onDeleteConfirmed(targets)
            },
            onDismiss = { pendingDeleteTargets = null }
        )
    }

    val busy = uploadState.running || downloadState.running

    // Hero Connect Screen when not paired with a PC yet
    if (connectedHost == null && !busy && uploadState.confirmedFiles.isEmpty() && downloadState.receivedFiles.isEmpty()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (!bannerText.isNullOrEmpty()) {
                NeuroBanner(text = bannerText, tone = bannerTone, onDismiss = onDismissBanner)
            } else {
                Spacer(Modifier.height(4.dp))
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
                modifier = Modifier.padding(horizontal = 8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(84.dp)
                        .clip(RoundedCornerShape(22.dp))
                        .background(nc.accentTint)
                        .border(1.5.dp, nc.accentBorder, RoundedCornerShape(22.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Shield,
                        contentDescription = null,
                        tint = nc.accent,
                        modifier = Modifier.size(42.dp)
                    )
                }

                Text(
                    text = "Быстрый обмен по Wi-Fi",
                    color = nc.text,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center
                )

                Text(
                    text = "Запустите Secure Drop на ПК и наведите камеру на QR-код. " +
                        "Файлы передаются напрямую по Wi-Fi с шифрованием.",
                    color = nc.textMuted,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    textAlign = TextAlign.Center
                )

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = nc.surface,
                    border = BorderStroke(1.dp, nc.border),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        SecurityRow("Защита", "ML-KEM-768 + X25519 · TLS 1.3")
                        SecurityRow("Одноразовый QR", "Ключ стирается после подключения")
                        SecurityRow("Проверка файлов", "SHA-256 по блокам 512 КБ")
                    }
                }
            }

            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Button(
                    onClick = onScanQr,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = nc.accent,
                        contentColor = nc.onAccent
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                ) {
                    Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Сканировать QR на ПК", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }

                OutlinedButton(
                    onClick = onOpenExplorer,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, nc.border),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = nc.raised,
                        contentColor = nc.text
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                ) {
                    Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(19.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (queuedFiles.isNotEmpty())
                            "Проводник (в очереди: ${queuedFiles.size})"
                        else
                            "Выбрать файлы в проводнике",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        return
    }

    // Main Connected / Transferring Workspace
    Column(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (!bannerText.isNullOrEmpty()) {
                item(key = "banner") {
                    NeuroBanner(text = bannerText, tone = bannerTone, onDismiss = onDismissBanner)
                }
            }

            // Quick Actions Grid (Explorer / System Pick / Receive from PC)
            item(key = "actions") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        ActionTile(
                            icon = Icons.Rounded.FolderOpen,
                            title = "Проводник",
                            subtitle = "Фото, видео, папки",
                            highlighted = true,
                            enabled = !busy,
                            onClick = onOpenExplorer,
                            modifier = Modifier.weight(1f)
                        )
                        ActionTile(
                            icon = Icons.Rounded.Download,
                            title = if (downloadState.running) "Отменить" else "Забрать с ПК",
                            subtitle = if (downloadState.running) "Идет прием..." else "Папка «отдать»",
                            danger = downloadState.running,
                            enabled = !uploadState.running && connectedHost != null,
                            onClick = if (downloadState.running) onCancelDownload else onStartDownload,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        SmallSecondaryAction(
                            icon = Icons.AutoMirrored.Rounded.InsertDriveFile,
                            label = "Системные файлы",
                            enabled = !busy,
                            onClick = onPickSystemFiles,
                            modifier = Modifier.weight(1f)
                        )
                        SmallSecondaryAction(
                            icon = Icons.AutoMirrored.Rounded.NoteAdd,
                            label = if (showTextBox) "Скрыть текст" else "Текст",
                            enabled = !busy,
                            onClick = { showTextBox = !showTextBox },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            if (showTextBox && !busy) {
                item(key = "textbox") {
                    OutlinedTextField(
                        value = textDraft,
                        onValueChange = onTextDraftChange,
                        placeholder = { Text("Введите текст или ссылку для ПК...", color = nc.textHint) },
                        minLines = 3,
                        maxLines = 6,
                        shape = RoundedCornerShape(12.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = nc.accent,
                            unfocusedBorderColor = nc.border,
                            focusedContainerColor = nc.surface,
                            unfocusedContainerColor = nc.surface,
                            focusedTextColor = nc.text,
                            unfocusedTextColor = nc.text
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            // Active Download Card
            if (downloadState.running || downloadState.message.isNotEmpty()) {
                item(key = "rx_card") {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = nc.surface,
                        border = BorderStroke(1.dp, if (downloadState.running) nc.accentBorder else nc.border),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = if (downloadState.running) "Прием с ПК" else "Прием завершен",
                                    color = nc.text,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 14.sp
                                )
                                if (downloadState.running && downloadState.speedMbps >= 0.1) {
                                    val etaStr = formatEta(downloadState.etaSec)
                                    Text(
                                        text = "%.1f МБ/с".format(downloadState.speedMbps) +
                                            if (etaStr.isNotEmpty()) " · $etaStr" else "",
                                        color = nc.accentSoft,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                            if (downloadState.totalBytes > 0L) {
                                NeuroProgressBar(
                                    progress = downloadState.gotBytes.toFloat() / downloadState.totalBytes.coerceAtLeast(1L),
                                    color = nc.success
                                )
                                Text(
                                    text = "${formatBytes(downloadState.gotBytes)} / ${formatBytes(downloadState.totalBytes)} · " +
                                        "файлов ${downloadState.filesDone}/${downloadState.filesTotal}",
                                    color = nc.textMuted,
                                    fontSize = 12.sp
                                )
                            }
                            if (downloadState.running && downloadState.currentFile.isNotEmpty()) {
                                Text(
                                    text = downloadState.currentFile,
                                    color = nc.textSecondary,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (!downloadState.running && downloadState.message.isNotEmpty()) {
                                Text(
                                    text = downloadState.message,
                                    color = if (downloadState.succeeded) nc.success else nc.error,
                                    fontSize = 13.sp
                                )
                            }
                        }
                    }
                }
            }

            // 1-TAP OPEN / INSTALL RECEIVED FILES CARD
            if (!downloadState.running && downloadState.receivedFiles.isNotEmpty()) {
                item(key = "received_panel") {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = nc.surface,
                        border = BorderStroke(1.dp, nc.accentBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Новые с ПК: ${downloadState.receivedFiles.size} ф.",
                                        color = nc.text,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 14.sp
                                    )
                                    Text(
                                        text = "Нажмите на файл, чтобы открыть или установить",
                                        color = nc.textMuted,
                                        fontSize = 11.sp
                                    )
                                }
                                OutlinedButton(
                                    onClick = onOpenReceivedFolder,
                                    shape = RoundedCornerShape(8.dp),
                                    border = BorderStroke(1.dp, nc.border),
                                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp),
                                    modifier = Modifier.height(30.dp)
                                ) {
                                    Text("Папка", color = nc.text, fontSize = 11.sp)
                                }
                                Spacer(Modifier.width(4.dp))
                                IconButton(
                                    onClick = onDismissReceivedList,
                                    modifier = Modifier.size(30.dp)
                                ) {
                                    Icon(
                                        Icons.Rounded.Close,
                                        contentDescription = "Скрыть полученные файлы",
                                        tint = nc.textMuted,
                                        modifier = Modifier.size(17.dp)
                                    )
                                }
                            }

                            val ctx = LocalContext.current
                            downloadState.receivedFiles.take(8).forEach { rf ->
                                var apkIcon by remember(rf.id, rf.filePath) { mutableStateOf<Bitmap?>(null) }
                                LaunchedEffect(rf.id, rf.filePath) {
                                    if (rf.isApk && rf.filePath != null) {
                                        apkIcon = FileExplorerRepo.loadApkIcon(ctx, rf.filePath, 96)
                                    }
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(nc.raised)
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(9.dp)
                                ) {
                                    if (apkIcon != null) {
                                        Image(
                                            bitmap = apkIcon!!.asImageBitmap(),
                                            contentDescription = null,
                                            contentScale = ContentScale.Fit,
                                            modifier = Modifier
                                                .size(32.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                        )
                                    } else {
                                        Icon(
                                            imageVector = if (rf.isApk) Icons.Rounded.Android else fileIconForName(rf.name),
                                            contentDescription = null,
                                            tint = if (rf.isApk) nc.success else nc.accent,
                                            modifier = Modifier.size(24.dp)
                                        )
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = rf.name.substringAfterLast('/'),
                                            color = nc.text,
                                            fontSize = 13.sp,
                                            fontWeight = if (rf.isApk) FontWeight.Medium else FontWeight.Normal,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = formatBytes(rf.size),
                                            color = nc.textMuted,
                                            fontSize = 11.sp
                                        )
                                    }
                                    if (rf.isTextFile) {
                                        Surface(
                                            onClick = { onCopyReceivedText(rf) },
                                            shape = RoundedCornerShape(8.dp),
                                            color = nc.accent,
                                            border = BorderStroke(1.dp, nc.accent)
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Rounded.ContentCopy,
                                                    contentDescription = null,
                                                    tint = nc.onAccent,
                                                    modifier = Modifier.size(14.dp)
                                                )
                                                Text(
                                                    text = "В буфер",
                                                    color = nc.onAccent,
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.SemiBold
                                                )
                                            }
                                        }
                                        Surface(
                                            onClick = { onOpenReceivedFile(rf) },
                                            shape = RoundedCornerShape(8.dp),
                                            color = nc.accentTint,
                                            border = BorderStroke(1.dp, nc.accentBorder),
                                            modifier = Modifier.size(30.dp)
                                        ) {
                                            Box(contentAlignment = Alignment.Center) {
                                                Icon(
                                                    imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                                    contentDescription = "Открыть файл",
                                                    tint = nc.accentSoft,
                                                    modifier = Modifier.size(15.dp)
                                                )
                                            }
                                        }
                                    } else {
                                        Surface(
                                            onClick = { onOpenReceivedFile(rf) },
                                            shape = RoundedCornerShape(8.dp),
                                            color = if (rf.isApk) nc.accent else nc.accentTint,
                                            border = BorderStroke(1.dp, if (rf.isApk) nc.accent else nc.accentBorder)
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                                            ) {
                                                Icon(
                                                    imageVector = if (rf.isApk) Icons.Rounded.Download else Icons.AutoMirrored.Rounded.OpenInNew,
                                                    contentDescription = null,
                                                    tint = if (rf.isApk) nc.onAccent else nc.accentSoft,
                                                    modifier = Modifier.size(14.dp)
                                                )
                                                Text(
                                                    text = if (rf.isApk) "Установить" else "Открыть",
                                                    color = if (rf.isApk) nc.onAccent else nc.accentSoft,
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.SemiBold
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            if (downloadState.receivedFiles.size > 8) {
                                Text(
                                    text = "И еще ${downloadState.receivedFiles.size - 8} ф. - остальные в папке «Принятые»",
                                    color = nc.textMuted,
                                    fontSize = 11.sp
                                )
                            }
                        }
                    }
                }
            }

            // Active Upload Progress Card
            if (uploadState.running || (uploadState.message.isNotEmpty() && uploadState.items.isNotEmpty())) {
                item(key = "tx_card") {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = nc.surface,
                        border = BorderStroke(1.dp, if (uploadState.running) nc.accentBorder else nc.border),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = if (uploadState.running) "Отправка на ПК" else uploadState.message,
                                    color = when {
                                        uploadState.running -> nc.text
                                        uploadState.succeeded -> nc.success
                                        else -> nc.warning
                                    },
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 14.sp,
                                    modifier = Modifier.weight(1f)
                                )
                                if (uploadState.speedMbps >= 0.1) {
                                    val etaStr = if (uploadState.running) formatEta(uploadState.etaSec) else ""
                                    Text(
                                        text = "%.1f МБ/с".format(uploadState.speedMbps) +
                                            if (etaStr.isNotEmpty()) " · $etaStr" else "",
                                        color = nc.accentSoft,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                            if (uploadState.totalBytes > 0L) {
                                NeuroProgressBar(
                                    progress = uploadState.sentBytes.toFloat() / uploadState.totalBytes.coerceAtLeast(1L),
                                    color = if (uploadState.succeeded) nc.success else nc.accent
                                )
                                Text(
                                    text = "${formatBytes(uploadState.sentBytes)} / ${formatBytes(uploadState.totalBytes)} (${uploadState.percent}%)" +
                                        if (uploadState.running) " · работает в фоне" else "",
                                    color = nc.textMuted,
                                    fontSize = 12.sp
                                )
                            }
                        }
                    }
                }
            }

            // FAST POST-TRANSFER DELETION PANEL (ONLY FOR PC-CONFIRMED FILES!)
            if (!uploadState.running && uploadState.confirmedFiles.isNotEmpty()) {
                val confirmedTotalSize = uploadState.confirmedFiles.sumOf { it.size }
                item(key = "confirmed_panel") {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = nc.surface,
                        border = BorderStroke(1.dp, nc.successBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(
                                        Icons.Rounded.CheckCircle,
                                        contentDescription = null,
                                        tint = nc.success,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Column {
                                        Text(
                                            text = "Подтверждено на ПК: ${uploadState.confirmedFiles.size} ф.",
                                            color = nc.text,
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 14.sp
                                        )
                                        Text(
                                            text = "Сохранено и проверено на ПК · ${formatBytes(confirmedTotalSize)}",
                                            color = nc.textMuted,
                                            fontSize = 12.sp
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = onDismissConfirmedList,
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(
                                        Icons.Rounded.Close,
                                        contentDescription = "Скрыть список",
                                        tint = nc.textMuted,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }

                            // Primary fast-delete action button (strictly red destructive CTA)
                            Button(
                                onClick = { pendingDeleteTargets = uploadState.confirmedFiles },
                                shape = RoundedCornerShape(10.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = nc.error,
                                    contentColor = nc.onAccent
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(44.dp)
                            ) {
                                Icon(Icons.Rounded.DeleteSweep, contentDescription = null, modifier = Modifier.size(19.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "Удалить отправленные с телефона (${formatBytes(confirmedTotalSize)})",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            // Individual confirmed files (up to 6 shown inline with single-file delete button)
                            val previewList = uploadState.confirmedFiles.take(6)
                            previewList.forEach { cf ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(nc.raised)
                                        .padding(horizontal = 10.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        fileIconForName(cf.name),
                                        contentDescription = null,
                                        tint = nc.success,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = cf.name.substringAfterLast('/'),
                                            color = nc.text,
                                            fontSize = 13.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = formatBytes(cf.size),
                                            color = nc.textMuted,
                                            fontSize = 11.sp
                                        )
                                    }
                                    Surface(
                                        onClick = { pendingDeleteTargets = listOf(cf) },
                                        shape = RoundedCornerShape(8.dp),
                                        color = nc.errorTint,
                                        border = BorderStroke(1.dp, nc.errorBorder)
                                    ) {
                                        Text(
                                            text = "Удалить",
                                            color = nc.error,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
                                        )
                                    }
                                }
                            }
                            if (uploadState.confirmedFiles.size > 6) {
                                Text(
                                    text = "И еще ${uploadState.confirmedFiles.size - 6} проверенных файлов",
                                    color = nc.textMuted,
                                    fontSize = 12.sp
                                )
                            }
                        }
                    }
                }
            }

            // Active Upload Item Rows (while uploading)
            if (uploadState.running) {
                items(uploadState.items, key = { "up_${it.ref}" }) { item ->
                    val tint = when (item.status) {
                        ItemStatus.OK -> nc.success
                        ItemStatus.ERR -> nc.error
                        else -> nc.accent
                    }
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = nc.surface,
                        border = BorderStroke(1.dp, nc.border),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(tint.copy(alpha = 0.16f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = when (item.status) {
                                        ItemStatus.OK -> Icons.Rounded.CheckCircle
                                        ItemStatus.ERR -> Icons.Rounded.ErrorOutline
                                        ItemStatus.SEND -> Icons.Rounded.Upload
                                        ItemStatus.WAIT -> fileIconForName(item.name)
                                    },
                                    contentDescription = null,
                                    tint = tint,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = item.name,
                                    color = nc.text,
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = formatBytes(item.size) + if (item.note.isNotEmpty()) " · ${item.note}" else "",
                                    color = if (item.status == ItemStatus.ERR) nc.error else nc.textMuted,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                NeuroProgressBar(progress = item.progress, color = tint, heightDp = 5)
                            }
                        }
                    }
                }
            } else if (queuedFiles.isNotEmpty()) {
                // Queued Files Ready to Send
                item(key = "queue_hdr") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Очередь отправки: ${queuedFiles.size} · ${formatBytes(queuedFiles.sumOf { it.size })}",
                            color = nc.textSecondary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        OutlinedButton(
                            onClick = onClearQueue,
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(1.dp, nc.border),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier.height(30.dp)
                        ) {
                            Text("Очистить", color = nc.textMuted, fontSize = 12.sp)
                        }
                    }
                }
                items(queuedFiles, key = { "q_${it.id}" }) { f ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = nc.surface,
                        border = BorderStroke(1.dp, nc.border),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(nc.raised),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    fileIconForName(f.name),
                                    contentDescription = null,
                                    tint = nc.accent,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = f.name,
                                    color = nc.text,
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = formatBytes(f.size),
                                    color = nc.textMuted,
                                    fontSize = 11.sp
                                )
                            }
                            IconButton(
                                onClick = { onRemoveQueued(f.id) },
                                modifier = Modifier.size(34.dp)
                            ) {
                                Icon(
                                    Icons.Rounded.Close,
                                    contentDescription = "Убрать из очереди",
                                    tint = nc.textMuted,
                                    modifier = Modifier.size(17.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        // Fixed Bottom Primary CTA Bar
        Surface(
            color = nc.surface,
            border = BorderStroke(1.dp, nc.border),
            modifier = Modifier.fillMaxWidth()
        ) {
            Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                if (uploadState.running) {
                    OutlinedButton(
                        onClick = onCancelUpload,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, nc.errorBorder),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = nc.errorTint,
                            contentColor = nc.error
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                    ) {
                        Text("Отменить отправку", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    }
                } else {
                    val canSend = connectedHost != null && !downloadState.running &&
                        (queuedFiles.isNotEmpty() || textDraft.isNotBlank())
                    Button(
                        onClick = if (connectedHost == null) onScanQr else onStartUpload,
                        enabled = connectedHost == null || canSend,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = nc.accent,
                            contentColor = nc.onAccent,
                            disabledContainerColor = nc.raised,
                            disabledContentColor = nc.textHint
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                    ) {
                        Icon(
                            imageVector = if (connectedHost == null) Icons.Rounded.QrCodeScanner else Icons.AutoMirrored.Rounded.Send,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = when {
                                connectedHost == null -> "Сканировать QR для отправки"
                                queuedFiles.isNotEmpty() -> "Отправить (${queuedFiles.size} · ${formatBytes(queuedFiles.sumOf { it.size })})"
                                textDraft.isNotBlank() -> "Отправить текст"
                                else -> "Выберите файлы для отправки"
                            },
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SecurityRow(label: String, value: String) {
    val nc = LocalNeuroColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = label,
            color = nc.textMuted,
            fontSize = 12.sp,
            modifier = Modifier.weight(0.42f)
        )
        Text(
            text = value,
            color = nc.text,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(0.58f)
        )
    }
}

@Composable
private fun ActionTile(
    icon: ImageVector,
    title: String,
    subtitle: String,
    highlighted: Boolean = false,
    danger: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val nc = LocalNeuroColors.current
    val bg = when {
        danger -> nc.errorTint
        highlighted -> nc.accentTint
        else -> nc.surface
    }
    val bd = when {
        danger -> nc.errorBorder
        highlighted -> nc.accentBorder
        else -> nc.border
    }
    val icCol = when {
        danger -> nc.error
        highlighted -> nc.accent
        else -> nc.text
    }
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(14.dp),
        color = if (enabled) bg else nc.raised.copy(alpha = 0.5f),
        border = BorderStroke(1.dp, if (enabled) bd else nc.borderSubtle),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(icon, contentDescription = null, tint = if (enabled) icCol else nc.textHint, modifier = Modifier.size(24.dp))
            Text(
                text = title,
                color = if (enabled) (if (danger) nc.error else nc.text) else nc.textHint,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp,
                maxLines = 1
            )
            Text(
                text = subtitle,
                color = nc.textMuted,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun SmallSecondaryAction(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val nc = LocalNeuroColors.current
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(10.dp),
        color = nc.raised,
        border = BorderStroke(1.dp, nc.border),
        modifier = modifier.height(40.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(icon, contentDescription = null, tint = if (enabled) nc.textSecondary else nc.textHint, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(label, color = if (enabled) nc.text else nc.textHint, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1)
        }
    }
}

fun fileIconForName(name: String): ImageVector {
    val ext = name.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "jpg", "jpeg", "png", "webp", "gif", "heic", "bmp" -> Icons.Rounded.Image
        "mp4", "mkv", "mov", "avi", "webm", "3gp" -> Icons.Rounded.VideoFile
        "mp3", "wav", "flac", "m4a", "ogg", "aac" -> Icons.Rounded.AudioFile
        "zip", "rar", "7z", "tar", "gz", "apk" -> Icons.Rounded.FolderZip
        else -> Icons.AutoMirrored.Rounded.InsertDriveFile
    }
}
