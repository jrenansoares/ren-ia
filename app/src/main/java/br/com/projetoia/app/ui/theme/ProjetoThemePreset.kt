package br.com.projetoia.app.ui.theme

import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

/** Shared luminous gradient accents for the Muse-inspired Ren voice/presence orb. */
object RenOrbColors {
    val Sky = Color(0xFF60A5FA)
    val Cyan = Color(0xFF38BDF8)
    val Ice = Color(0xFF7DD3FC)
    val Indigo = Color(0xFF6366F1)
    val Lavender = Color(0xFFA78BFA)
    val Violet = Color(0xFFC084FC)
}

val ProjetoThemePreset = PresetTheme(
    id = "projeto",
    name = { Text("Ren") },
    standardLight = lightColorScheme(
        primary = Color(0xFF0043AF),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFDCE9FF),
        onPrimaryContainer = Color(0xFF0B2559),
        inversePrimary = Color(0xFFB3C5FF),
        secondary = Color(0xFF395F94),
        onSecondary = Color(0xFFFFFFFF),
        secondaryContainer = Color(0xFFEBF2FF),
        onSecondaryContainer = Color(0xFF1E3A5F),
        tertiary = Color(0xFF4F34AE),
        onTertiary = Color(0xFFFFFFFF),
        tertiaryContainer = Color(0xFFEDE9FE),
        onTertiaryContainer = Color(0xFF2E1065),
        error = Color(0xFFBA1A1A),
        onError = Color(0xFFFFFFFF),
        errorContainer = Color(0xFFFFDAD5),
        onErrorContainer = Color(0xFF930009),
        background = Color(0xFFF9FBFF),
        onBackground = Color(0xFF0B1C30),
        surface = Color(0xFFFFFFFF),
        onSurface = Color(0xFF0F172A),
        surfaceVariant = Color(0xFFE2E8F0),
        onSurfaceVariant = Color(0xFF475569),
        surfaceTint = Color(0xFF0043AF),
        inverseSurface = Color(0xFF1E293B),
        inverseOnSurface = Color(0xFFF1F5F9),
        outline = Color(0xFF64748B),
        outlineVariant = Color(0xFFCBD5E1),
        scrim = Color(0xFF0F172A),
        surfaceDim = Color(0xFFE8EFFA),
        surfaceBright = Color(0xFFFFFFFF),
        surfaceContainerLowest = Color(0xFFFFFFFF),
        surfaceContainerLow = Color(0xFFF4F7FC),
        surfaceContainer = Color(0xFFEAF1FF),
        surfaceContainerHigh = Color(0xFFE0EAFF),
        surfaceContainerHighest = Color(0xFFD5E3FF),
    ),
    standardDark = darkColorScheme(
        primary = Color(0xFFB3C5FF),
        onPrimary = Color(0xFF002B75),
        primaryContainer = Color(0xFF1E2A44),
        onPrimaryContainer = Color(0xFFDCE6FF),
        inversePrimary = Color(0xFF1D5BD6),
        secondary = Color(0xFFA7C8FF),
        onSecondary = Color(0xFF003060),
        secondaryContainer = Color(0xFF1E2736),
        onSecondaryContainer = Color(0xFFCBD5E1),
        tertiary = Color(0xFFCBBEFF),
        onTertiary = Color(0xFF320A93),
        tertiaryContainer = Color(0xFF2E2559),
        onTertiaryContainer = Color(0xFFEDE9FE),
        error = Color(0xFFFFB4AB),
        onError = Color(0xFF690004),
        errorContainer = Color(0xFF930009),
        onErrorContainer = Color(0xFFFFDAD5),
        background = Color(0xFF0E1117),
        onBackground = Color(0xFFE2E8F0),
        surface = Color(0xFF0E1117),
        onSurface = Color(0xFFE6ECF5),
        surfaceVariant = Color(0xFF283142),
        onSurfaceVariant = Color(0xFF94A3B8),
        surfaceTint = Color(0xFFB3C5FF),
        inverseSurface = Color(0xFFE2E8F0),
        inverseOnSurface = Color(0xFF0F172A),
        outline = Color(0xFF64748B),
        outlineVariant = Color(0xFF2D3748),
        scrim = Color(0xFF000000),
        surfaceDim = Color(0xFF090C10),
        surfaceBright = Color(0xFF262E3D),
        surfaceContainerLowest = Color(0xFF090C10),
        surfaceContainerLow = Color(0xFF141923),
        surfaceContainer = Color(0xFF1B2230),
        surfaceContainerHigh = Color(0xFF222B3B),
        surfaceContainerHighest = Color(0xFF2A3548),
    ),
)
