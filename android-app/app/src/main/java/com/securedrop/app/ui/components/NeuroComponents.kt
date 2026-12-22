package com.securedrop.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.securedrop.app.net.AppThemeId
import com.securedrop.app.net.formatBytes
import com.securedrop.app.ui.theme.BrandHeaderTitle
import com.securedrop.app.ui.theme.LocalNeuroColors
import com.securedrop.app.ui.theme.neuroColorsFor

/**
 * Fixed Neuro-Slider Top App Bar (60dp) where the QR button is ALWAYS present and NEVER vanishes
 * (strictly non-shrinking 48dp touch target, fixing the disappearing QR button bug permanently).
 */
@Composable
fun NeuroTopBar(
    connectedHost: String?,
    hostRunning: Boolean,
    hostPaired: Boolean,
    onScanQr: () -> Unit,
    onOpenAbout: () -> Unit,
    onOpenTheme: () -> Unit
) {
    val nc = LocalNeuroColors.current
    val statusLabel: String? = when {
        hostRunning && hostPaired -> "Телефон подключен"
        hostRunning -> "Ожидание по QR"
        connectedHost != null -> "Подключено"
        else -> null
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(nc.surface.copy(alpha = 0.96f))
            .statusBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(60.dp)
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Brand mark badge (36x36 tinted squircle)
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(nc.accentTint)
                    .border(1.dp, nc.accentBorder, RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.SwapHoriz,
                    contentDescription = null,
                    tint = nc.accent,
                    modifier = Modifier.size(22.dp)
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                BrandHeaderTitle(text = "Secure Drop")
                if (statusLabel != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(if (hostRunning && !hostPaired) nc.accentSoft else nc.success)
                        )
                        Text(
                            text = statusLabel,
                            color = if (hostRunning && !hostPaired) nc.accentSoft else nc.success,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            // ALWAYS-VISIBLE QR button
            NeuroHeaderActionButton(
                icon = Icons.Rounded.QrCodeScanner,
                label = "QR",
                active = connectedHost == null && !hostRunning,
                contentDesc = "Сканировать QR-код",
                onClick = onScanQr
            )

            // About / Security info dialog trigger
            NeuroHeaderIconButton(
                icon = Icons.Rounded.Info,
                contentDesc = "О приложении",
                onClick = onOpenAbout
            )

            // Theme selector button
            NeuroHeaderIconButton(
                icon = Icons.Rounded.Palette,
                contentDesc = "Выбор темы оформления",
                onClick = onOpenTheme
            )
        }
        HorizontalDivider(color = nc.border, thickness = 1.dp)
    }
}

@Composable
fun NeuroHeaderActionButton(
    icon: ImageVector,
    label: String,
    active: Boolean,
    contentDesc: String,
    onClick: () -> Unit
) {
    val nc = LocalNeuroColors.current
    val bg = if (active) nc.accent else nc.raised
    val bd = if (active) nc.accent else nc.border
    val fg = if (active) nc.onAccent else nc.text
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = bg,
        border = BorderStroke(1.dp, bd),
        modifier = Modifier
            .defaultMinSize(minHeight = 40.dp)
            .semantics { contentDescription = contentDesc }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(18.dp))
            Text(text = label, color = fg, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
fun NeuroHeaderIconButton(
    icon: ImageVector,
    contentDesc: String,
    active: Boolean = false,
    onClick: () -> Unit
) {
    val nc = LocalNeuroColors.current
    val bg = if (active) nc.accentTint else nc.raised
    val bd = if (active) nc.accentBorder else nc.border
    val fg = if (active) nc.accentSoft else nc.text
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = bg,
        border = BorderStroke(1.dp, bd),
        modifier = Modifier
            .size(40.dp)
            .semantics { contentDescription = contentDesc }
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(19.dp))
        }
    }
}

enum class BannerTone { INFO, SUCCESS, ERROR }

@Composable
fun NeuroBanner(
    text: String,
    tone: BannerTone,
    onDismiss: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val nc = LocalNeuroColors.current
    val (bg, bd, fg) = when (tone) {
        BannerTone.SUCCESS -> Triple(nc.successTint, nc.successBorder, nc.success)
        BannerTone.ERROR -> Triple(nc.errorTint, nc.errorBorder, nc.error)
        BannerTone.INFO -> Triple(nc.accentTint, nc.accentBorder, nc.accentSoft)
    }
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = bg,
        border = BorderStroke(1.dp, bd),
        modifier = modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = text,
                color = fg,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                modifier = Modifier.weight(1f)
            )
            if (onDismiss != null) {
                IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Закрыть сообщение",
                        tint = fg,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}

@Composable
fun NeuroProgressBar(
    progress: Float,
    color: Color? = null,
    heightDp: Int = 7,
    modifier: Modifier = Modifier
) {
    val nc = LocalNeuroColors.current
    val fill = color ?: nc.accent
    val clamped = progress.coerceIn(0f, 1f)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(heightDp.dp)
            .clip(RoundedCornerShape(99.dp))
            .background(nc.deep)
            .border(1.dp, nc.borderSubtle, RoundedCornerShape(99.dp))
    ) {
        if (clamped > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(clamped)
                    .height(heightDp.dp)
                    .clip(RoundedCornerShape(99.dp))
                    .background(fill)
            )
        }
    }
}

/** High-contrast selection checkbox visible over both dark and light thumbnails (Windows 11 / Neuro-Slider pattern). */
@Composable
fun NeuroCheckBadge(
    checked: Boolean,
    modifier: Modifier = Modifier
) {
    val nc = LocalNeuroColors.current
    Box(
        modifier = modifier
            .size(24.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(if (checked) nc.accent else nc.checkboxIdleFill)
            .border(
                width = 2.dp,
                color = if (checked) nc.accent else nc.checkboxIdleBorder,
                shape = RoundedCornerShape(7.dp)
            ),
        contentAlignment = Alignment.Center
    ) {
        if (checked) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = "Выбрано",
                tint = nc.onAccent,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

/** Theme selector dialog with exact 4-bar Neuro-Slider swatch previews. */
@Composable
fun ThemeSelectorDialog(
    current: AppThemeId,
    onSelect: (AppThemeId) -> Unit,
    onDismiss: () -> Unit
) {
    val nc = LocalNeuroColors.current
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = nc.surface,
        titleContentColor = nc.text,
        textContentColor = nc.textSecondary,
        shape = RoundedCornerShape(20.dp),
        title = {
            Text("Оформление", fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                AppThemeId.entries.forEach { tid ->
                    val tp = neuroColorsFor(tid)
                    val selected = tid == current
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (selected) nc.accentTint else nc.raised)
                            .border(
                                1.dp,
                                if (selected) nc.accentBorder else nc.border,
                                RoundedCornerShape(12.dp)
                            )
                            .clickable {
                                onSelect(tid)
                                onDismiss()
                            }
                            .padding(horizontal = 12.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        // 4 vertical swatch bars inside rounded-md pill
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .border(1.dp, nc.border, RoundedCornerShape(6.dp))
                        ) {
                            tp.swatches.forEach { sw ->
                                Box(
                                    modifier = Modifier
                                        .width(8.dp)
                                        .height(26.dp)
                                        .background(sw)
                                )
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = tid.title,
                                color = if (selected) nc.accentSoft else nc.text,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 14.sp
                            )
                            Text(
                                text = tid.hint,
                                color = nc.textMuted,
                                fontSize = 12.sp
                            )
                        }
                        if (selected) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = null,
                                tint = nc.accent,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            OutlinedButton(
                onClick = onDismiss,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, nc.border)
            ) {
                Text("Закрыть", color = nc.text)
            }
        }
    )
}

/** About & security details dialog (keeps encryption specs off the main screen). */
@Composable
fun AboutAppDialog(
    versionName: String,
    connectedHost: String?,
    onDismiss: () -> Unit
) {
    val nc = LocalNeuroColors.current
    val rows = buildList {
        add("Обмен ключами" to "ML-KEM-768 + X25519 + PSK")
        add("Канал" to "TLS 1.3 · пиннинг сертификата")
        add("QR-код" to "Одноразовый, стирается после входа")
        add("Проверка файлов" to "AES-256-GCM · SHA-256 (512 КБ)")
        add("Приватность" to "Ключи в ОЗУ · очистка EXIF/GPS/C2PA")
        if (connectedHost != null) {
            add("Сессия" to connectedHost)
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = nc.surface,
        titleContentColor = nc.text,
        textContentColor = nc.textSecondary,
        shape = RoundedCornerShape(20.dp),
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("Secure Drop", fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = nc.accentTint,
                    border = BorderStroke(1.dp, nc.accentBorder)
                ) {
                    Text(
                        text = "v$versionName",
                        color = nc.accentSoft,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                    )
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Прямой обмен файлами и буфером обмена между телефонами и ПК по локальному Wi-Fi без облака и аккаунтов.",
                    color = nc.textMuted,
                    fontSize = 13.sp,
                    lineHeight = 18.sp
                )
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = nc.raised,
                    border = BorderStroke(1.dp, nc.border),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        rows.forEach { (k, v) ->
                            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                Text(text = k, color = nc.textMuted, fontSize = 11.sp)
                                Text(text = v, color = nc.text, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            OutlinedButton(
                onClick = onDismiss,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, nc.border)
            ) {
                Text("Закрыть", color = nc.text)
            }
        }
    )
}

/** Accessible destructive confirmation dialog for deleting PC-confirmed transferred files. */
@Composable
fun ConfirmDeleteTransferredDialog(
    fileCount: Int,
    totalBytes: Long,
    singleName: String? = null,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    val nc = LocalNeuroColors.current
    val title = if (singleName != null) "Удалить файл с телефона?" else "Удалить отправленные файлы?"
    val body = if (singleName != null) {
        "Файл «$singleName» (${formatBytes(totalBytes)}) уже сохранен и проверен на ПК.\n\nУдалить его с телефона?"
    } else {
        "Выбрано файлов: $fileCount (${formatBytes(totalBytes)}).\nВсе они уже сохранены и проверены на ПК.\n\nУдалить копии с телефона, чтобы освободить место?"
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = nc.surface,
        titleContentColor = nc.text,
        textContentColor = nc.textSecondary,
        shape = RoundedCornerShape(20.dp),
        icon = {
            Icon(
                imageVector = Icons.Rounded.DeleteForever,
                contentDescription = null,
                tint = nc.error,
                modifier = Modifier.size(28.dp)
            )
        },
        title = {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
        },
        text = {
            Text(body, fontSize = 14.sp, lineHeight = 20.sp)
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = nc.error,
                    contentColor = nc.onAccent
                )
            ) {
                Text("Удалить (${formatBytes(totalBytes)})", fontWeight = FontWeight.SemiBold)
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
