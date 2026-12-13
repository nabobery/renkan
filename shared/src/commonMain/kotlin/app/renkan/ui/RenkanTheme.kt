package app.renkan.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

internal object RenkanBrand {
    val Ink = Color(0xFF171920)
    val Paper = Color(0xFFFFF8E9)
    val Vermilion = Color(0xFFFF5033)
}

internal val LightColors: ColorScheme = lightColorScheme(
    primary = Color(0xFFB52D16),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFFFDAD2),
    onPrimaryContainer = Color(0xFF3D0700),
    inversePrimary = Color(0xFFFF8A73),
    secondary = Color(0xFF5B5A63),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE3E0EA),
    onSecondaryContainer = Color(0xFF1F1F27),
    tertiary = Color(0xFF5B5A63),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFE3E0EA),
    onTertiaryContainer = Color(0xFF1F1F27),
    background = RenkanBrand.Paper,
    onBackground = RenkanBrand.Ink,
    surface = RenkanBrand.Paper,
    onSurface = RenkanBrand.Ink,
    surfaceVariant = Color(0xFFF1E6D4),
    onSurfaceVariant = Color(0xFF4D483F),
    surfaceTint = Color(0xFFB52D16),
    inverseSurface = Color(0xFF2C2D34),
    inverseOnSurface = Color(0xFFF6F0E4),
    outline = Color(0xFF7F7769),
    outlineVariant = Color(0xFFD5CABA),
    surfaceBright = RenkanBrand.Paper,
    surfaceDim = Color(0xFFE2D9C9),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFCF3E3),
    surfaceContainer = Color(0xFFF6EDDD),
    surfaceContainerHigh = Color(0xFFF0E7D7),
    surfaceContainerHighest = Color(0xFFEAE1D1),
)

internal val DarkColors: ColorScheme = darkColorScheme(
    primary = RenkanBrand.Vermilion,
    onPrimary = RenkanBrand.Ink,
    primaryContainer = Color(0xFF8E2210),
    onPrimaryContainer = Color(0xFFFFDAD2),
    inversePrimary = Color(0xFFB52D16),
    secondary = Color(0xFFC7C5D0),
    onSecondary = Color(0xFF2F2F37),
    secondaryContainer = Color(0xFF45454E),
    onSecondaryContainer = Color(0xFFE3E0EA),
    tertiary = Color(0xFFC7C5D0),
    onTertiary = Color(0xFF2F2F37),
    tertiaryContainer = Color(0xFF45454E),
    onTertiaryContainer = Color(0xFFE3E0EA),
    background = RenkanBrand.Ink,
    onBackground = Color(0xFFF3EDE2),
    surface = RenkanBrand.Ink,
    onSurface = Color(0xFFF3EDE2),
    surfaceVariant = Color(0xFF3A3B44),
    onSurfaceVariant = Color(0xFFC8C3BA),
    surfaceTint = RenkanBrand.Vermilion,
    inverseSurface = Color(0xFFF3EDE2),
    inverseOnSurface = Color(0xFF2C2D34),
    outline = Color(0xFF928C83),
    outlineVariant = Color(0xFF45464F),
    surfaceBright = Color(0xFF3B3D45),
    surfaceDim = RenkanBrand.Ink,
    surfaceContainerLowest = Color(0xFF111318),
    surfaceContainerLow = Color(0xFF1F2128),
    surfaceContainer = Color(0xFF23252C),
    surfaceContainerHigh = Color(0xFF2D2F37),
    surfaceContainerHighest = Color(0xFF383A42),
)

@Composable
fun RenkanTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content,
    )
}
