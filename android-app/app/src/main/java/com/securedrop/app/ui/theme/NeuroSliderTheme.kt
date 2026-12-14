package com.securedrop.app.ui.theme

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.securedrop.app.net.AppThemeId

/**
 * Neuro-Slider Visual Design System — 3 Signature Themes (Journey default, Light, Classic).
 * ALL raw color literals live exclusively in this file; UI components only read LocalNeuroColors / MaterialTheme.
 */
@Immutable
data class NeuroColors(
    val id: AppThemeId,
    val isDark: Boolean,
    val bg: Color,
    val deep: Color,
    val surface: Color,
    val panel: Color,
    val raised: Color,
    val border: Color,
    val borderSubtle: Color,
    val accent: Color,
    val accentHover: Color,
    val accentSoft: Color,
    val accentSoft2: Color,
    val accentTint: Color,
    val accentBorder: Color,
    val onAccent: Color,
    val gold: Color,
    val text: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val textHint: Color,
    val success: Color,
    val successTint: Color,
    val successBorder: Color,
    val warning: Color,
    val warningTint: Color,
    val error: Color,
    val errorTint: Color,
    val errorBorder: Color,
    val checkboxIdleFill: Color,
    val checkboxIdleBorder: Color,
    val swatches: List<Color>,
    val glowTopLeft: Color,
    val glowTopRight: Color,
    val bgGradTop: Color,
    val bgGradBottom: Color
)

val JourneyNeuroColors = NeuroColors(
    id = AppThemeId.JOURNEY,
    isDark = true,
    bg = Color(0xFF0A111F),
    deep = Color(0xFF080E1A),
    surface = Color(0xFF111B2E),
    panel = Color(0xFF162238),
    raised = Color(0xFF1B2942),
    border = Color(0xFF2C3E5E),
    borderSubtle = Color(0xFF1E2D47),
    accent = Color(0xFF21897C),
    accentHover = Color(0xFF1B7267),
    accentSoft = Color(0xFFA8E6D9),
    accentSoft2 = Color(0xFF8CDCCB),
    accentTint = Color(0x2621897C),
    accentBorder = Color(0x8021897C),
    onAccent = Color(0xFFFFFFFF),
    gold = Color(0xFFE2BE70),
    text = Color(0xFFEEF3F8),
    textSecondary = Color(0xFFCBD5E1),
    textMuted = Color(0xFF94A3B8),
    textHint = Color(0xFF697992),
    success = Color(0xFF34D399),
    successTint = Color(0x2134D399),
    successBorder = Color(0x5534D399),
    warning = Color(0xFFFBBF24),
    warningTint = Color(0x21FBBF24),
    error = Color(0xFFF87171),
    errorTint = Color(0x24EF4444),
    errorBorder = Color(0x66EF4444),
    checkboxIdleFill = Color(0xF2FFFFFF),
    checkboxIdleBorder = Color(0xFF64748B),
    swatches = listOf(Color(0xFF0A111F), Color(0xFF1B2942), Color(0xFF21897C), Color(0xFFE2BE70)),
    glowTopLeft = Color(0x3321897C),
    glowTopRight = Color(0x384A6EBE),
    bgGradTop = Color(0xFF0D1629),
    bgGradBottom = Color(0xFF09101D)
)

val LightNeuroColors = NeuroColors(
    id = AppThemeId.LIGHT,
    isDark = false,
    bg = Color(0xFFF4F4F6),
    deep = Color(0xFFECECEF),
    surface = Color(0xFFFFFFFF),
    panel = Color(0xFFFFFFFF),
    raised = Color(0xFFEEEEF1),
    border = Color(0xFFD4D4DA),
    borderSubtle = Color(0xFFE4E4E7),
    accent = Color(0xFFD84A26),
    accentHover = Color(0xFFBF3E1E),
    accentSoft = Color(0xFFA03014),
    accentSoft2 = Color(0xFFB03818),
    accentTint = Color(0x1FD84A26),
    accentBorder = Color(0x73D84A26),
    onAccent = Color(0xFFFFFFFF),
    gold = Color(0xFFD84A26),
    text = Color(0xFF18181B),
    textSecondary = Color(0xFF3F3F46),
    textMuted = Color(0xFF52525B),
    textHint = Color(0xFF71717A),
    success = Color(0xFF047857),
    successTint = Color(0x1A047857),
    successBorder = Color(0x4D047857),
    warning = Color(0xFF92540C),
    warningTint = Color(0x1F92540C),
    error = Color(0xFFB91C1C),
    errorTint = Color(0x1AB91C1C),
    errorBorder = Color(0x55B91C1C),
    checkboxIdleFill = Color(0xF5FFFFFF),
    checkboxIdleBorder = Color(0xFF71717A),
    swatches = listOf(Color(0xFFF4F4F6), Color(0xFFD4D4DA), Color(0xFFD84A26), Color(0xFF18181B)),
    glowTopLeft = Color.Transparent,
    glowTopRight = Color.Transparent,
    bgGradTop = Color(0xFFF4F4F6),
    bgGradBottom = Color(0xFFF4F4F6)
)

val ClassicNeuroColors = NeuroColors(
    id = AppThemeId.CLASSIC,
    isDark = true,
    bg = Color(0xFF0C0C0F),
    deep = Color(0xFF111116),
    surface = Color(0xFF16161B),
    panel = Color(0xFF1C1C23),
    raised = Color(0xFF22222B),
    border = Color(0xFF2E2E3D),
    borderSubtle = Color(0xFF242430),
    accent = Color(0xFFD84A26),
    accentHover = Color(0xFFBF3E1E),
    accentSoft = Color(0xFFFFB39F),
    accentSoft2 = Color(0xFFFF9B80),
    accentTint = Color(0x26D84A26),
    accentBorder = Color(0x80D84A26),
    onAccent = Color(0xFFFFFFFF),
    gold = Color(0xFFD84A26),
    text = Color(0xFFF5F5F6),
    textSecondary = Color(0xFFD4D4D8),
    textMuted = Color(0xFFA1A1AA),
    textHint = Color(0xFF71717A),
    success = Color(0xFF34D399),
    successTint = Color(0x2134D399),
    successBorder = Color(0x5534D399),
    warning = Color(0xFFFBBF24),
    warningTint = Color(0x21FBBF24),
    error = Color(0xFFF87171),
    errorTint = Color(0x24EF4444),
    errorBorder = Color(0x66EF4444),
    checkboxIdleFill = Color(0xF2FFFFFF),
    checkboxIdleBorder = Color(0xFF71717A),
    swatches = listOf(Color(0xFF0C0C0F), Color(0xFF22222B), Color(0xFFD84A26), Color(0xFFF5F5F6)),
    glowTopLeft = Color.Transparent,
    glowTopRight = Color.Transparent,
    bgGradTop = Color(0xFF0C0C0F),
    bgGradBottom = Color(0xFF0C0C0F)
)

fun neuroColorsFor(id: AppThemeId): NeuroColors = when (id) {
    AppThemeId.JOURNEY -> JourneyNeuroColors
    AppThemeId.LIGHT -> LightNeuroColors
    AppThemeId.CLASSIC -> ClassicNeuroColors
}

val LocalNeuroColors = staticCompositionLocalOf { JourneyNeuroColors }

object ThemePrefs {
    private const val PREFS = "securedrop_ui_prefs"
    private const val KEY_THEME = "theme_id"

    fun load(ctx: Context): AppThemeId {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_THEME, AppThemeId.JOURNEY.key)
        return AppThemeId.fromKey(raw)
    }

    fun save(ctx: Context, themeId: AppThemeId) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_THEME, themeId.key).apply()
    }
}

@Composable
fun SecureDropTheme(
    themeId: AppThemeId,
    content: @Composable () -> Unit
) {
    val nc = neuroColorsFor(themeId)
    val m3Scheme = if (nc.isDark) {
        darkColorScheme(
            primary = nc.accent,
            onPrimary = nc.onAccent,
            primaryContainer = nc.accentTint,
            onPrimaryContainer = nc.accentSoft,
            secondary = nc.gold,
            onSecondary = nc.bg,
            background = nc.bg,
            onBackground = nc.text,
            surface = nc.surface,
            onSurface = nc.text,
            surfaceVariant = nc.raised,
            onSurfaceVariant = nc.textMuted,
            surfaceContainerLow = nc.deep,
            surfaceContainerHigh = nc.panel,
            outline = nc.border,
            outlineVariant = nc.borderSubtle,
            error = nc.error,
            onError = nc.onAccent
        )
    } else {
        lightColorScheme(
            primary = nc.accent,
            onPrimary = nc.onAccent,
            primaryContainer = nc.accentTint,
            onPrimaryContainer = nc.accentSoft,
            background = nc.bg,
            onBackground = nc.text,
            surface = nc.surface,
            onSurface = nc.text,
            surfaceVariant = nc.raised,
            onSurfaceVariant = nc.textMuted,
            surfaceContainerLow = nc.deep,
            surfaceContainerHigh = nc.panel,
            outline = nc.border,
            outlineVariant = nc.borderSubtle,
            error = nc.error,
            onError = nc.onAccent
        )
    }

    CompositionLocalProvider(LocalNeuroColors provides nc) {
        MaterialTheme(
            colorScheme = m3Scheme,
            typography = Typography(),
            content = content
        )
    }
}

/**
 * Journey atmospheric night-sky background with dual radial glows, subtle starfield,
 * and delicate corner botanical line art (only shown on Journey theme home/transfer screens).
 */
@Composable
fun NeuroPageBackdrop(
    decorative: Boolean = true,
    content: @Composable () -> Unit
) {
    val nc = LocalNeuroColors.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                if (nc.id == AppThemeId.JOURNEY && decorative) {
                    Brush.verticalGradient(listOf(nc.bgGradTop, nc.bg, nc.bgGradBottom))
                } else {
                    Brush.verticalGradient(listOf(nc.bg, nc.bg))
                }
            )
    ) {
        if (nc.id == AppThemeId.JOURNEY && decorative) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                // Top-left teal atmospheric glow
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(nc.glowTopLeft, Color.Transparent),
                        center = Offset(size.width * 0.14f, size.height * 0.06f),
                        radius = size.width * 0.72f
                    ),
                    radius = size.width * 0.72f,
                    center = Offset(size.width * 0.14f, size.height * 0.06f)
                )
                // Top-right indigo glow
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(nc.glowTopRight, Color.Transparent),
                        center = Offset(size.width * 0.90f, size.height * 0.10f),
                        radius = size.width * 0.68f
                    ),
                    radius = size.width * 0.68f,
                    center = Offset(size.width * 0.90f, size.height * 0.10f)
                )
                // Subtle starfield
                val stars = listOf(
                    Triple(0.12f, 0.14f, 1.5f),
                    Triple(0.28f, 0.09f, 1.2f),
                    Triple(0.47f, 0.18f, 1.4f),
                    Triple(0.73f, 0.11f, 1.8f),
                    Triple(0.86f, 0.22f, 1.2f),
                    Triple(0.18f, 0.34f, 1.1f),
                    Triple(0.64f, 0.29f, 1.5f),
                    Triple(0.91f, 0.42f, 1.3f)
                )
                stars.forEachIndexed { i, (fx, fy, r) ->
                    val col = when (i % 3) {
                        0 -> nc.text.copy(alpha = 0.35f)
                        1 -> nc.gold.copy(alpha = 0.50f)
                        else -> nc.accentSoft.copy(alpha = 0.45f)
                    }
                    drawCircle(col, radius = r.dp.toPx(), center = Offset(size.width * fx, size.height * fy))
                }
            }
        }
        content()
    }
}

/**
 * Neuro-Slider Journey botanical corner meadow (faithful to journey-flowers.svg):
 * 9 curved teal stems with tiny leaves, 9 five-petal periwinkle flowers with gold centers,
 * and 4 drifting petals fading gently from left to right in the bottom-right corner.
 * Rendered ONLY in Journey theme; Light and Classic stay clean.
 */
@Composable
fun JourneyFlowersBackdrop(modifier: Modifier = Modifier) {
    val nc = LocalNeuroColors.current
    if (nc.id != AppThemeId.JOURNEY) return

    val stemColor = Color(0xFF2F8F7F)
    val petalColor = Color(0xFF6F9DF2)
    val driftColor = Color(0xFF8FB4F7)
    val centerColor = Color(0xFFE2BE70)

    Canvas(modifier = modifier) {
        // Fit 520x260 artwork cleanly in the bottom-right corner of the content viewport
        val targetW = minOf(size.width * 0.92f, 360.dp.toPx())
        val sc = targetW / 520f
        val targetH = 260f * sc
        val ox = size.width - targetW
        val oy = size.height - targetH

        fun tx(x: Float) = ox + x * sc
        fun ty(y: Float) = oy + y * sc
        fun fade(x: Float, base: Float = 0.52f): Float =
            base * (x / 286f).coerceIn(0f, 1f)

        // 9 curved stems
        val stems = listOf(
            floatArrayOf(96f, 260f, 98f, 236f, 92f, 222f, 100f, 204f),
            floatArrayOf(150f, 260f, 146f, 240f, 158f, 224f, 152f, 198f),
            floatArrayOf(204f, 260f, 210f, 238f, 198f, 226f, 206f, 210f),
            floatArrayOf(252f, 260f, 248f, 232f, 262f, 214f, 256f, 176f),
            floatArrayOf(300f, 260f, 306f, 242f, 296f, 228f, 304f, 206f),
            floatArrayOf(344f, 260f, 338f, 236f, 352f, 212f, 346f, 168f),
            floatArrayOf(392f, 260f, 398f, 240f, 386f, 222f, 394f, 196f),
            floatArrayOf(436f, 260f, 430f, 230f, 446f, 204f, 440f, 150f),
            floatArrayOf(480f, 260f, 486f, 238f, 474f, 220f, 482f, 186f)
        )
        val stemStroke = Stroke(width = (1.6f * sc).coerceAtLeast(1.2.dp.toPx()), cap = StrokeCap.Round)
        for (s in stems) {
            val p = Path().apply {
                moveTo(tx(s[0]), ty(s[1]))
                cubicTo(tx(s[2]), ty(s[3]), tx(s[4]), ty(s[5]), tx(s[6]), ty(s[7]))
            }
            drawPath(p, color = stemColor.copy(alpha = fade(s[6], 0.58f)), style = stemStroke)
        }

        // 4 delicate side leaf shoots
        val leaves = listOf(
            floatArrayOf(252f, 226f, 240f, 220f, 234f, 208f),
            floatArrayOf(346f, 220f, 360f, 214f, 364f, 200f),
            floatArrayOf(440f, 214f, 426f, 206f, 422f, 192f),
            floatArrayOf(152f, 232f, 162f, 228f, 166f, 218f)
        )
        for (l in leaves) {
            val p = Path().apply {
                moveTo(tx(l[0]), ty(l[1]))
                quadraticTo(tx(l[2]), ty(l[3]), tx(l[4]), ty(l[5]))
            }
            drawPath(p, color = stemColor.copy(alpha = fade(l[0], 0.50f)), style = stemStroke)
        }

        // 9 five-petal flowers with golden centers
        val flowers = listOf(
            floatArrayOf(100f, 204f, 10f, 1.00f),
            floatArrayOf(152f, 198f, -14f, 1.15f),
            floatArrayOf(206f, 210f, 30f, 1.00f),
            floatArrayOf(256f, 176f, 0f, 1.30f),
            floatArrayOf(304f, 206f, -20f, 1.00f),
            floatArrayOf(346f, 168f, 18f, 1.40f),
            floatArrayOf(394f, 196f, -8f, 1.10f),
            floatArrayOf(440f, 150f, 24f, 1.50f),
            floatArrayOf(482f, 186f, -26f, 1.20f)
        )
        for (f in flowers) {
            val cx = tx(f[0])
            val cy = ty(f[1])
            val rot = f[2]
            val fsc = f[3] * sc
            val al = fade(f[0], 0.55f)
            val rx = 5.2f * fsc
            val ry = 8.0f * fsc
            val dist = 9.0f * fsc
            for (k in 0 until 5) {
                val deg = rot + k * 72f
                rotate(degrees = deg, pivot = Offset(cx, cy)) {
                    drawOval(
                        color = petalColor.copy(alpha = al),
                        topLeft = Offset(cx - rx, cy - dist - ry),
                        size = Size(rx * 2f, ry * 2f)
                    )
                }
            }
            drawCircle(
                color = centerColor.copy(alpha = (al * 1.25f).coerceAtMost(0.78f)),
                radius = 3.2f * fsc,
                center = Offset(cx, cy)
            )
        }

        // 4 floating petals
        val drifting = listOf(
            floatArrayOf(318f, 112f, 3.0f, 5.0f, 40f),
            floatArrayOf(402f, 84f, 3.0f, 5.0f, -30f),
            floatArrayOf(470f, 104f, 2.6f, 4.4f, 65f),
            floatArrayOf(226f, 140f, 2.6f, 4.4f, -55f)
        )
        for (d in drifting) {
            val cx = tx(d[0])
            val cy = ty(d[1])
            val rx = d[2] * sc
            val ry = d[3] * sc
            rotate(degrees = d[4], pivot = Offset(cx, cy)) {
                drawOval(
                    color = driftColor.copy(alpha = fade(d[0], 0.44f)),
                    topLeft = Offset(cx - rx, cy - ry),
                    size = Size(rx * 2f, ry * 2f)
                )
            }
        }
    }
}

/** Journey serif title with 1dp fading gold underline; clean sans-serif in Light/Classic. */
@Composable
fun BrandHeaderTitle(text: String, modifier: Modifier = Modifier) {
    val nc = LocalNeuroColors.current
    Column(modifier = modifier) {
        Text(
            text = text,
            color = nc.text,
            fontSize = if (nc.id == AppThemeId.JOURNEY) 20.sp else 19.sp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = if (nc.id == AppThemeId.JOURNEY) FontFamily.Serif else FontFamily.SansSerif,
            letterSpacing = if (nc.id == AppThemeId.JOURNEY) 0.3.sp else 0.sp,
            maxLines = 1
        )
        if (nc.id == AppThemeId.JOURNEY) {
            Spacer(Modifier.height(1.dp))
            Box(
                modifier = Modifier
                    .width(104.dp)
                    .height(1.dp)
                    .background(Brush.horizontalGradient(listOf(nc.gold.copy(alpha = 0.9f), Color.Transparent)))
            )
        }
    }
}
