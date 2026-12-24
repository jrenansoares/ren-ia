package br.com.projetoia.app.ui.pages.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import coil3.compose.AsyncImage
import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.data.datastore.getCurrentAssistant
import br.com.projetoia.app.ui.theme.LocalDarkMode
import br.com.projetoia.app.ui.theme.RenOrbColors

@Composable
fun AssistantBackground(setting: Settings, modifier: Modifier) {
    val assistant = setting.getCurrentAssistant()
    val isDark = LocalDarkMode.current
    if (assistant.background == null) {
        // Subtle Muse-inspired top atmospheric glow over a clean readable canvas.
        val baseColor = MaterialTheme.colorScheme.background
        val tintSky = RenOrbColors.Sky.copy(alpha = if (isDark) 0.08f else 0.08f)
        val tintLavender = RenOrbColors.Lavender.copy(alpha = if (isDark) 0.07f else 0.09f)
        Box(
            modifier = modifier
                .fillMaxSize()
                .background(baseColor)
                .drawBehind {
                    val topCenter = Offset(size.width * 0.5f, -size.height * 0.05f)
                    val radius = size.maxDimension * 0.55f
                    drawCircle(
                        brush = Brush.radialGradient(
                            colorStops = arrayOf(
                                0.0f to tintLavender,
                                0.45f to tintSky,
                                1.0f to Color.Transparent,
                            ),
                            center = topCenter,
                            radius = radius,
                        ),
                        radius = radius,
                        center = topCenter,
                    )
                }
        )
        return
    }
    val backgroundColor = MaterialTheme.colorScheme.background
    val backgroundOpacity = assistant.backgroundOpacity.coerceIn(0f, 1f)
    Box(modifier = modifier.fillMaxSize()) {
        AsyncImage(
            model = assistant.background,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .fillMaxSize()
                .alpha(backgroundOpacity)
        )

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            backgroundColor.copy(alpha = 0.2f),
                            backgroundColor.copy(alpha = 0.5f)
                        )
                    )
                )
        )
    }
}
