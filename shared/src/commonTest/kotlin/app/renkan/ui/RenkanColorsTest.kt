package app.renkan.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import kotlin.math.max
import kotlin.math.min
import kotlin.test.Test
import kotlin.test.assertTrue

class RenkanColorsTest {

    @Test
    fun lightTextMeetsNormalTextContrast() = assertReadable(LightColors)

    @Test
    fun darkTextMeetsNormalTextContrast() = assertReadable(DarkColors)

    private fun assertReadable(scheme: ColorScheme) {
        val pairs = mapOf(
            "onBackground on background" to (scheme.onBackground to scheme.background),
            "onSurface on surface" to (scheme.onSurface to scheme.surface),
            "onSurfaceVariant on surface" to (scheme.onSurfaceVariant to scheme.surface),
            "onSurfaceVariant on surfaceVariant" to (scheme.onSurfaceVariant to scheme.surfaceVariant),
            "onPrimary on primary" to (scheme.onPrimary to scheme.primary),
            "onPrimaryContainer on primaryContainer" to (scheme.onPrimaryContainer to scheme.primaryContainer),
            "onSecondaryContainer on secondaryContainer" to (scheme.onSecondaryContainer to scheme.secondaryContainer),
            "primary on surface" to (scheme.primary to scheme.surface),
        )
        for ((name, colors) in pairs) {
            val ratio = contrast(colors.first, colors.second)
            assertTrue(ratio >= 4.5, "$name contrast is $ratio, below 4.5")
        }
    }

    private fun contrast(a: Color, b: Color): Float {
        val la = a.luminance()
        val lb = b.luminance()
        return (max(la, lb) + 0.05f) / (min(la, lb) + 0.05f)
    }
}
