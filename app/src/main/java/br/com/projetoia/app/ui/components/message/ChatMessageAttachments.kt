package br.com.projetoia.app.ui.components.message

import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.core.content.FileProvider
import androidx.core.net.toFile
import androidx.core.net.toUri
import br.com.projetoia.app.ui.modifier.ImmediateFloatAsState as animateFloatAsState
import kotlinx.coroutines.delay
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Pause
import me.rerere.hugeicons.stroke.Play
import me.rerere.hugeicons.stroke.Share08
import java.util.Locale

private val WaveformHeights = listOf(6, 12, 9, 16, 11, 18, 13, 8, 15, 19, 12, 7, 14, 17, 10, 13, 9, 15, 11, 7)

/**
 * 按压进度：按下趋向 1，松开回到 0，用来让容器的圆角在按下时收紧。
 * 回弹时可能略微超出 0..1
 */
@Composable
internal fun animatePressProgress(interactionSource: InteractionSource): State<Float> {
    val pressed by interactionSource.collectIsPressedAsState()
    return animateFloatAsState(
        targetValue = if (pressed) 1f else 0f,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "PressProgress",
    )
}

internal fun Context.openLocalFile(url: String) {
    val intent = Intent(Intent.ACTION_VIEW)
    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    intent.data = FileProvider.getUriForFile(this, "$packageName.fileprovider", url.toUri().toFile())
    startActivity(Intent.createChooser(intent, null))
}

// 视频、音频附件：和图片缩略图等高的色块
@Composable
internal fun ChatMessageMediaTile(
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressProgress by animatePressProgress(interactionSource)
    val corner = lerp(18.dp, 12.dp, pressProgress.coerceIn(0f, 1f))
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(corner),
        color = MaterialTheme.colorScheme.secondaryContainer,
        interactionSource = interactionSource,
    ) {
        Box(modifier = Modifier.size(72.dp), contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(28.dp),
            )
        }
    }
}

// 文件胶囊：文档附件、工作区里改过的文件
@Composable
internal fun ChatMessageFileChip(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.secondaryContainer,
    icon: (@Composable () -> Unit)? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressProgress by animatePressProgress(interactionSource)
    val corner = lerp(18.dp, 12.dp, pressProgress.coerceIn(0f, 1f))
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(corner),
        color = color,
        interactionSource = interactionSource,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            icon?.invoke()
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 200.dp),
            )
        }
    }
}

private fun formatAudioMillis(ms: Int): String {
    val totalSec = (ms / 1000).coerceAtLeast(0)
    return String.format(Locale.ROOT, "%d:%02d", totalSec / 60, totalSec % 60)
}

/** Inline Muse-styled audio player card for chat attachments and audio generated by OpenCode. */
@Composable
internal fun ChatMessageAudioPlayer(
    url: String,
    onOpenExternal: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var playing by remember(url) { mutableStateOf(false) }
    var player by remember(url) { mutableStateOf<MediaPlayer?>(null) }
    var durationMs by remember(url) { mutableIntStateOf(0) }
    var positionMs by remember(url) { mutableIntStateOf(0) }
    val displayName = remember(url) {
        val raw = runCatching { url.toUri().lastPathSegment }.getOrNull().orEmpty().substringAfterLast('/')
        raw.replaceFirst(Regex("^opencode_[0-9a-fA-F-]+_"), "").ifBlank { "audio" }
    }

    LaunchedEffect(playing, player) {
        while (playing && player != null) {
            positionMs = runCatching { player?.currentPosition ?: 0 }.getOrDefault(0)
            delay(200)
        }
    }

    DisposableEffect(url) {
        onDispose {
            runCatching {
                player?.stop()
                player?.release()
            }
            player = null
            playing = false
        }
    }

    fun togglePlayback() {
        val current = player
        if (current != null && playing) {
            runCatching { current.pause() }
            playing = false
            return
        }
        if (current != null) {
            runCatching {
                current.start()
                playing = true
            }.onFailure {
                runCatching { current.release() }
                player = null
                playing = false
            }
            return
        }
        val created = runCatching {
            MediaPlayer().apply {
                setDataSource(context, url.toUri())
                setOnCompletionListener {
                    playing = false
                    positionMs = 0
                    runCatching { seekTo(0) }
                }
                setOnErrorListener { mp, _, _ ->
                    playing = false
                    runCatching { mp.release() }
                    player = null
                    true
                }
                prepare()
                durationMs = duration.coerceAtLeast(0)
                start()
            }
        }.getOrNull()
        if (created != null) {
            player = created
            playing = true
        } else {
            onOpenExternal()
        }
    }

    val progress = if (durationMs > 0) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f

    Surface(
        modifier = modifier.widthIn(min = 240.dp, max = 330.dp),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Surface(
                onClick = ::togglePlayback,
                modifier = Modifier.size(40.dp),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (playing) HugeIcons.Pause else HugeIcons.Play,
                        contentDescription = if (playing) "Pausar áudio" else "Reproduzir áudio",
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = displayName,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (durationMs > 0) {
                        Text(
                            text = "${formatAudioMillis(positionMs)} / ${formatAudioMillis(durationMs)}",
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 6.dp),
                        )
                    }
                }
                Row(
                    modifier = Modifier.height(20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    WaveformHeights.forEachIndexed { index, heightDp ->
                        val fraction = (index + 1).toFloat() / WaveformHeights.size.toFloat()
                        val filled = playing && fraction <= progress || (playing && index == 0)
                        Box(
                            modifier = Modifier
                                .width(3.dp)
                                .height(heightDp.dp)
                                .clip(CircleShape)
                                .background(
                                    if (filled) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)
                                )
                        )
                    }
                }
            }
            IconButton(
                onClick = onOpenExternal,
                modifier = Modifier.size(36.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Share08,
                    contentDescription = "Abrir áudio",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(17.dp),
                )
            }
        }
    }
}
