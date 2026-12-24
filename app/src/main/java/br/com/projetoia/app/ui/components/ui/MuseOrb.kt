package br.com.projetoia.app.ui.components.ui

import androidx.compose.animation.core.EaseInOutSine
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import br.com.projetoia.app.ui.theme.LocalDarkMode
import br.com.projetoia.app.ui.theme.RenOrbColors

/**
 * Luminous floating orb inspired by ChatGPT Voice + Meta Muse.
 * Displays calm breathing when idle and livelier luminosity when listening, speaking, or generating.
 */
@Composable
fun MuseOrb(
    modifier: Modifier = Modifier,
    size: Dp = 54.dp,
    active: Boolean = false,
    contentDescription: String? = null,
    onClick: (() -> Unit)? = null,
) {
    val isDark = LocalDarkMode.current
    val transition = rememberInfiniteTransition(label = "MuseOrbTransition")
    val pulseDuration = if (active) 1600 else 3600
    val pulse by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = pulseDuration, easing = EaseInOutSine),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "MuseOrbPulse",
    )

    val scale = if (active) 1f + (pulse * 0.08f) else 1f + (pulse * 0.035f)
    val haloAlpha = when {
        active && isDark -> 0.48f + pulse * 0.18f
        active -> 0.36f + pulse * 0.16f
        isDark -> 0.30f + pulse * 0.10f
        else -> 0.24f + pulse * 0.08f
    }

    val interactiveModifier = if (onClick != null) {
        Modifier
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
    } else {
        Modifier
    }

    val semanticsModifier = if (contentDescription != null) {
        Modifier.semantics { this.contentDescription = contentDescription }
    } else {
        Modifier
    }

    // Outer container gives generous space for the diffused Muse halo without clipping.
    Box(
        modifier = modifier
            .size(size * 1.45f)
            .then(semanticsModifier)
            .then(interactiveModifier),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }
        ) {
            val center = Offset(this.size.width / 2f, this.size.height / 2f)
            val coreRadius = (size.toPx() / 2f)
            val haloRadius = this.size.minDimension / 2f

            // 1. Diffused atmospheric Muse halo
            drawCircle(
                brush = Brush.radialGradient(
                    colorStops = arrayOf(
                        0.0f to RenOrbColors.Sky.copy(alpha = haloAlpha),
                        0.55f to RenOrbColors.Lavender.copy(alpha = haloAlpha * 0.55f),
                        1.0f to Color.Transparent,
                    ),
                    center = center,
                    radius = haloRadius,
                ),
                radius = haloRadius,
                center = center,
            )

            // 2. Main luminous sphere body
            val drift = (pulse - 0.5f) * coreRadius * 0.22f
            drawCircle(
                brush = Brush.linearGradient(
                    colors = listOf(
                        RenOrbColors.Ice,
                        RenOrbColors.Sky,
                        RenOrbColors.Indigo,
                        RenOrbColors.Lavender,
                    ),
                    start = Offset(center.x - coreRadius + drift, center.y - coreRadius),
                    end = Offset(center.x + coreRadius - drift, center.y + coreRadius),
                ),
                radius = coreRadius,
                center = center,
            )

            // 3. Soft diagonal cloud / wave band across lower half (ChatGPT + Muse feel)
            drawCircle(
                brush = Brush.radialGradient(
                    colorStops = arrayOf(
                        0.0f to Color.White.copy(alpha = if (isDark) 0.30f else 0.48f),
                        0.45f to RenOrbColors.Cyan.copy(alpha = 0.22f),
                        1.0f to Color.Transparent,
                    ),
                    center = Offset(center.x - coreRadius * 0.28f, center.y - coreRadius * 0.30f),
                    radius = coreRadius * 0.95f,
                ),
                radius = coreRadius,
                center = center,
            )

            // 4. Lower-right violet luminescence
            drawCircle(
                brush = Brush.radialGradient(
                    colorStops = arrayOf(
                        0.0f to RenOrbColors.Violet.copy(alpha = if (active) 0.50f else 0.34f),
                        0.65f to Color.Transparent,
                    ),
                    center = Offset(center.x + coreRadius * 0.34f, center.y + coreRadius * 0.34f),
                    radius = coreRadius * 0.85f,
                ),
                radius = coreRadius,
                center = center,
            )

            // 5. Crisp upper-left specular glint
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color.White.copy(alpha = 0.72f),
                        Color.White.copy(alpha = 0.0f),
                    ),
                    center = Offset(center.x - coreRadius * 0.34f, center.y - coreRadius * 0.36f),
                    radius = coreRadius * 0.42f,
                ),
                radius = coreRadius * 0.42f,
                center = Offset(center.x - coreRadius * 0.34f, center.y - coreRadius * 0.36f),
            )
        }
    }
}
