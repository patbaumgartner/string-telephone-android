package com.patbaumgartner.android.stringtelephone.ui.theme

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.TextUnit
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Guards the full Manrope scale. Any slot left at Material's default would
 * silently render in the platform font, which is exactly the inconsistency
 * this scale fixes on the contacts screen and in chat metadata.
 */
class TypographyTest {

    private val allStyles: List<Pair<String, TextStyle>> = with(StringTelephoneTypography) {
        listOf(
            "displayLarge" to displayLarge,
            "displayMedium" to displayMedium,
            "displaySmall" to displaySmall,
            "headlineLarge" to headlineLarge,
            "headlineMedium" to headlineMedium,
            "headlineSmall" to headlineSmall,
            "titleLarge" to titleLarge,
            "titleMedium" to titleMedium,
            "titleSmall" to titleSmall,
            "bodyLarge" to bodyLarge,
            "bodyMedium" to bodyMedium,
            "bodySmall" to bodySmall,
            "labelLarge" to labelLarge,
            "labelMedium" to labelMedium,
            "labelSmall" to labelSmall,
        )
    }

    @Test
    fun `every type slot uses the bundled Manrope family`() {
        for ((name, style) in allStyles) {
            assertEquals(StringTelephoneFontFamily, style.fontFamily, "$name is not Manrope")
        }
        assertEquals(15, allStyles.size, "Material 3 exposes fifteen type slots")
    }

    @Test
    fun `every type slot declares a readable size and line height`() {
        for ((name, style) in allStyles) {
            assertTrue(style.fontSize.isSpecified && style.fontSize.value > 0f, "$name has no size")
            if (style.lineHeight.isSpecified) {
                assertTrue(
                    style.lineHeight.value >= style.fontSize.value,
                    "$name line height is smaller than its size",
                )
            }
        }
    }

    @Test
    fun `body and label slots stay in their intended size bands`() {
        val body = with(StringTelephoneTypography) { listOf(bodyLarge, bodyMedium, bodySmall) }
        val labels = with(StringTelephoneTypography) { listOf(labelLarge, labelMedium, labelSmall) }
        assertTrue(body[0].fontSize.value > body[1].fontSize.value, "bodyLarge must lead bodyMedium")
        assertTrue(body[1].fontSize.value > body[2].fontSize.value, "bodyMedium must lead bodySmall")
        assertTrue(labels[0].fontSize.value > labels[1].fontSize.value, "labelLarge must lead labelMedium")
        assertTrue(labels[1].fontSize.value > labels[2].fontSize.value, "labelMedium must lead labelSmall")
    }

    private val TextUnit.isSpecified: Boolean
        get() = this != TextUnit.Unspecified
}
