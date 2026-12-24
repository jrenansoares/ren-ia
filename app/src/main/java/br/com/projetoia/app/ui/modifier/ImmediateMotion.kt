package br.com.projetoia.app.ui.modifier

import androidx.compose.animation.AnimatedContent as MaterialAnimatedContent
import androidx.compose.animation.AnimatedContentScope
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.AnimatedVisibility as MaterialAnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState as materialAnimateColorAsState
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animateDpAsState as materialAnimateDpAsState
import androidx.compose.animation.core.animateFloatAsState as materialAnimateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp

@Composable
fun ImmediateVisibility(
    visible: Boolean,
    modifier: Modifier = Modifier,
    enter: EnterTransition = fadeIn() + expandVertically(),
    exit: ExitTransition = fadeOut() + shrinkVertically(),
    label: String = "AnimatedVisibility",
    content: @Composable AnimatedVisibilityScope.() -> Unit,
) {
    MaterialAnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = enter,
        exit = exit,
        label = label,
        content = content,
    )
}

@Composable
fun <S> ImmediateContent(
    targetState: S,
    modifier: Modifier = Modifier,
    transitionSpec: AnimatedContentTransitionScope<S>.() -> ContentTransform = {
        fadeIn() togetherWith fadeOut()
    },
    contentAlignment: Alignment = Alignment.TopStart,
    contentKey: (S) -> Any? = { it },
    label: String = "AnimatedContent",
    content: @Composable AnimatedContentScope.(targetState: S) -> Unit,
) {
    MaterialAnimatedContent(
        targetState = targetState,
        modifier = modifier,
        transitionSpec = transitionSpec,
        contentAlignment = contentAlignment,
        contentKey = contentKey,
        label = label,
        content = content,
    )
}

@Composable
fun ImmediateColorAsState(
    targetValue: Color,
    animationSpec: AnimationSpec<Color> = spring(dampingRatio = 0.78f, stiffness = 380f),
    label: String = "",
    finishedListener: ((Color) -> Unit)? = null,
): State<Color> = materialAnimateColorAsState(
    targetValue = targetValue,
    animationSpec = animationSpec,
    label = label,
    finishedListener = finishedListener,
)

@Composable
fun ImmediateDpAsState(
    targetValue: Dp,
    animationSpec: AnimationSpec<Dp> = spring(dampingRatio = 0.78f, stiffness = 380f),
    visibilityThreshold: Dp = Dp(0.1f),
    label: String = "",
    finishedListener: ((Dp) -> Unit)? = null,
): State<Dp> = materialAnimateDpAsState(
    targetValue = targetValue,
    animationSpec = animationSpec,
    label = label,
    finishedListener = finishedListener,
)

@Composable
fun ImmediateFloatAsState(
    targetValue: Float,
    animationSpec: AnimationSpec<Float> = spring(dampingRatio = 0.78f, stiffness = 380f),
    visibilityThreshold: Float = 0.01f,
    label: String = "",
    finishedListener: ((Float) -> Unit)? = null,
): State<Float> = materialAnimateFloatAsState(
    targetValue = targetValue,
    animationSpec = animationSpec,
    visibilityThreshold = visibilityThreshold,
    label = label,
    finishedListener = finishedListener,
)
