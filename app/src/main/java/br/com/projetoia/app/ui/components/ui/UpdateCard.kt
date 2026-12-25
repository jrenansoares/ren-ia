package br.com.projetoia.app.ui.components.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Download01
import me.rerere.hugeicons.stroke.Sparkles
import br.com.projetoia.app.BuildConfig
import br.com.projetoia.app.R
import br.com.projetoia.app.ui.components.richtext.MarkdownBlock
import br.com.projetoia.app.ui.pages.chat.ChatVM
import br.com.projetoia.app.utils.REN_RELEASES_WEB_URL
import br.com.projetoia.app.utils.UpdateChecker
import br.com.projetoia.app.utils.UpdateInfo
import br.com.projetoia.app.utils.UpdateInstallState
import br.com.projetoia.app.utils.Version
import br.com.projetoia.app.utils.formatByteSize
import br.com.projetoia.app.utils.onSuccess
import br.com.projetoia.app.utils.openUrl
import br.com.projetoia.app.utils.toLocalDateTime
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import kotlin.time.toJavaInstant

@Composable
fun UpdateCard(
    vm: ChatVM,
    modifier: Modifier = Modifier,
) {
    if (BuildConfig.IS_PLAY_STORE) return
    val state by vm.updateState.collectAsStateWithLifecycle()

    state.onSuccess { info ->
        var showDetail by remember { mutableStateOf(false) }
        var dismissed by remember { mutableStateOf(false) }
        val current = remember { Version(BuildConfig.VERSION_NAME) }
        val latest = remember(info.version) { Version(info.version) }
        if (latest > current && !dismissed) {
            Surface(
                onClick = { showDetail = true },
                modifier = modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 6.dp),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.Sparkles,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.update_card_new_version_found, info.version),
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = stringResource(R.string.update_card_tap_to_install),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(
                        onClick = { dismissed = true },
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = stringResource(R.string.update_card_close),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
        if (showDetail) {
            UpdateDetailSheet(
                info = info,
                updateChecker = vm.updateChecker,
                onDismiss = { showDetail = false },
            )
        }
    }
}

@OptIn(ExperimentalTime::class)
@Composable
fun UpdateDetailSheet(
    info: UpdateInfo,
    updateChecker: UpdateChecker,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val installState by updateChecker.installState.collectAsStateWithLifecycle()
    val primaryDownload = info.downloads.firstOrNull()
    val formattedDate = remember(info.publishedAt) {
        runCatching {
            Instant.parse(info.publishedAt).toJavaInstant().toLocalDateTime()
        }.getOrNull()
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
        tonalElevation = 0.dp,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = stringResource(R.string.update_sheet_title, info.version),
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                formattedDate?.let { dateText ->
                    Text(
                        text = dateText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (info.changelog.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    MarkdownBlock(
                        content = info.changelog,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 260.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(12.dp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }

            when (val progress = installState) {
                is UpdateInstallState.Downloading -> {
                    val total = progress.totalBytes
                    val fraction = if (total != null && total > 0L) {
                        (progress.bytesRead.toDouble() / total).toFloat().coerceIn(0f, 1f)
                    } else null
                    if (fraction != null) {
                        LinearProgressIndicator(
                            progress = { fraction },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            text = stringResource(
                                R.string.update_progress_downloading,
                                formatByteSize(progress.bytesRead),
                                formatByteSize(total ?: 0L),
                                (fraction * 100).toInt(),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(
                            text = stringResource(R.string.update_card_downloading),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedButton(
                        onClick = updateChecker::cancelDownload,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.cancel))
                    }
                }

                is UpdateInstallState.Verifying -> {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(
                        text = stringResource(R.string.update_progress_verifying),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                is UpdateInstallState.PermissionRequired -> {
                    Text(
                        text = stringResource(R.string.update_permission_needed),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        onClick = { updateChecker.installCachedUpdate(context) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.update_install_now))
                    }
                }

                is UpdateInstallState.ReadyToInstall -> {
                    Text(
                        text = stringResource(R.string.update_ready_verified),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Button(
                        onClick = { updateChecker.installCachedUpdate(context) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(HugeIcons.Download01, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.update_install_now))
                    }
                }

                is UpdateInstallState.Error -> {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = progress.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (primaryDownload != null) {
                            Button(
                                onClick = { updateChecker.downloadUpdate(context, primaryDownload) },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(stringResource(R.string.update_retry))
                            }
                        }
                        OutlinedButton(
                            onClick = { context.openUrl(progress.fallbackUrl ?: info.releaseUrl) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.update_open_github))
                        }
                    }
                }

                UpdateInstallState.Idle -> {
                    if (primaryDownload != null) {
                        Button(
                            onClick = { updateChecker.downloadUpdate(context, primaryDownload) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(HugeIcons.Download01, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = if (primaryDownload.size.isNotBlank()) {
                                    stringResource(R.string.update_download_and_install_size, primaryDownload.size)
                                } else {
                                    stringResource(R.string.update_download_and_install)
                                },
                            )
                        }
                    }
                    TextButton(
                        onClick = { context.openUrl(info.releaseUrl.ifBlank { REN_RELEASES_WEB_URL }) },
                        modifier = Modifier.align(Alignment.CenterHorizontally),
                    ) {
                        Text(stringResource(R.string.update_open_github))
                    }
                }
            }
        }
    }
}
