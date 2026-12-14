package com.securedrop.app

import com.securedrop.app.net.AppThemeId
import com.securedrop.app.ui.theme.neuroColorsFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Neuro-Slider Verification Gate:
 * 1. Ensures all 3 signature themes (Journey, Light, Classic) are defined with distinct palettes & 4-bar swatches.
 * 2. Forbids raw hardcoded hex Color(0x...) literals anywhere outside NeuroSliderTheme.kt.
 */
class ThemeTokenGuardTest {

    @Test
    fun allThreeSignatureThemesHaveValidTokensAndSwatches() {
        val journey = neuroColorsFor(AppThemeId.JOURNEY)
        val light = neuroColorsFor(AppThemeId.LIGHT)
        val classic = neuroColorsFor(AppThemeId.CLASSIC)

        assertTrue(journey.isDark)
        assertFalse(light.isDark)
        assertTrue(classic.isDark)

        assertEquals(4, journey.swatches.size)
        assertEquals(4, light.swatches.size)
        assertEquals(4, classic.swatches.size)

        assertNotEquals(journey.bg, classic.bg)
        assertNotEquals(journey.bg, light.bg)
        assertNotEquals(journey.accent, light.accent)
    }

    @Test
    fun noHardcodedHexColorsOutsideThemeDefinition() {
        val srcRoot = File("src/main/java/com/securedrop/app")
        assertTrue("Expected source root at ${srcRoot.absolutePath}", srcRoot.exists())

        val hexColorRegex = Regex("""Color\s*\(\s*0x[0-9A-Fa-f]{6,8}""")
        val violations = mutableListOf<String>()

        srcRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.name != "NeuroSliderTheme.kt" }
            .forEach { file ->
                val text = file.readText()
                hexColorRegex.findAll(text).forEach { m ->
                    violations.add("${file.name}: ${m.value}")
                }
            }

        assertTrue("Hardcoded hex colors found outside NeuroSliderTheme.kt: $violations", violations.isEmpty())
    }
}
