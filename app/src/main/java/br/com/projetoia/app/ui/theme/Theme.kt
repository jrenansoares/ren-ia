package br.com.projetoia.app.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.data.datastore.SettingsStore
import br.com.projetoia.app.ui.hooks.rememberAmoledDarkMode
import br.com.projetoia.app.ui.hooks.rememberCurrentColorMode
import br.com.projetoia.app.utils.getActivity
import kotlinx.serialization.Serializable
import org.koin.core.context.GlobalContext

private val RenShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp),
    largeIncreased = RoundedCornerShape(24.dp),
    extraLargeIncreased = RoundedCornerShape(32.dp),
    extraExtraLarge = RoundedCornerShape(36.dp),
)

val LocalExtendColors = compositionLocalOf { lightExtendColors() }
val LocalDarkMode = compositionLocalOf { false }

@Serializable
enum class ColorMode {
    SYSTEM,
    LIGHT,
    DARK
}

@Composable
fun ProjetoIATheme(
    colorMode: ColorMode = rememberCurrentColorMode(),
    content: @Composable () -> Unit,
) {
    val isInspection = LocalInspectionMode.current
    val settingsStore = remember(isInspection) {
        if (isInspection) null else GlobalContext.getOrNull()?.getOrNull<SettingsStore>()
    }
    val settings = settingsStore?.settingsFlow?.collectAsStateWithLifecycle()?.value ?: Settings()
    val amoledDark by rememberAmoledDarkMode()

    val darkTheme = when (colorMode) {
        ColorMode.SYSTEM -> isSystemInDarkTheme()
        ColorMode.LIGHT -> false
        ColorMode.DARK -> true
    }

    val context = LocalContext.current
    val baseScheme: ColorScheme = if (settings.dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    } else {
        val preset = findThemeById(settings.themeId, settings.customThemes) ?: ProjetoThemePreset
        preset.getColorScheme(darkTheme)
    }

    val colorScheme = if (darkTheme && amoledDark) {
        baseScheme.copy(
            background = Color(0xFF000000),
            surface = Color(0xFF000000),
            surfaceDim = Color(0xFF000000),
            surfaceContainerLowest = Color(0xFF000000),
            surfaceContainerLow = Color(0xFF0B0E14),
            surfaceContainer = Color(0xFF121721),
            surfaceContainerHigh = Color(0xFF1A2130),
            surfaceContainerHighest = Color(0xFF222B3D),
        )
    } else {
        baseScheme
    }

    val extendColors = if (darkTheme) darkExtendColors() else lightExtendColors()
    val view = LocalView.current
    val activity = view.context.getActivity()

    if (!view.isInEditMode && activity != null) {
        SideEffect {
            val window = activity.window
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !darkTheme
            controller.isAppearanceLightNavigationBars = !darkTheme
            @Suppress("DEPRECATION")
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            @Suppress("DEPRECATION")
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
        }
    }

    CustomColors.black = darkTheme && amoledDark

    CompositionLocalProvider(
        LocalDarkMode provides darkTheme,
        LocalExtendColors provides extendColors,
    ) {
        MaterialExpressiveTheme(
            colorScheme = colorScheme,
            typography = Typography,
            shapes = RenShapes,
            motionScheme = MotionScheme.expressive(),
            content = content,
        )
    }
}

val MaterialTheme.extendColors
    @Composable
    @ReadOnlyComposable
    get() = LocalExtendColors.current
