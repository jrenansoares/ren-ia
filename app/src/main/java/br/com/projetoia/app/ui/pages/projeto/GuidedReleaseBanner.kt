package br.com.projetoia.app.ui.pages.projeto

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import br.com.projetoia.app.R
import br.com.projetoia.app.data.ai.ModelCheckManager
import br.com.projetoia.app.data.ai.applyBatchRelease
import br.com.projetoia.app.data.ai.batchReleasePlan
import br.com.projetoia.app.data.ai.formatRouteBlockReason
import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.data.datastore.SettingsStore
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

/**
 * Guided batch release, shown in chat and in Automatic AI routing whenever
 * the automatic pool is empty but releasable models exist. One tap opens a
 * single confirmation listing exactly what will be authorized and tested;
 * unknown-cost providers are a separate, unchecked acknowledgement.
 * With any eligible route this renders nothing.
 */
@Composable
internal fun GuidedReleaseBanner(settings: Settings, modifier: Modifier = Modifier) {
    val store = koinInject<SettingsStore>()
    val manager = koinInject<ModelCheckManager>()
    val progress by manager.progress.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var confirmOpen by remember { mutableStateOf(false) }
    val plan = remember(settings) { settings.batchReleasePlan() }
    if (!plan.showBanner && !progress.running) return

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(stringResource(R.string.ren_batch_title), style = MaterialTheme.typography.titleSmall)
            if (progress.running) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(
                    stringResource(R.string.ren_batch_progress, progress.completed, progress.total, progress.passed),
                    style = MaterialTheme.typography.bodySmall,
                )
                TextButton(onClick = manager::cancel) { Text(stringResource(R.string.cancel)) }
            } else {
                val reasons = plan.blockReasonCounts.take(2).joinToString(", ") { (reason, count) ->
                    "${context.formatRouteBlockReason(reason)}: $count"
                }
                Text(
                    stringResource(R.string.ren_batch_banner, plan.blockedModelCount, reasons),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (progress.completed > 0) {
                    Text(
                        stringResource(R.string.ren_batch_result, progress.completed, progress.passed),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Button(onClick = { confirmOpen = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.ren_batch_open))
                }
            }
        }
    }

    if (confirmOpen) {
        var acknowledged by remember { mutableStateOf<Set<Uuid>>(emptySet()) }
        AlertDialog(
            onDismissRequest = { confirmOpen = false },
            title = { Text(stringResource(R.string.ren_batch_confirm_title)) },
            text = {
                Column(
                    modifier = Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(stringResource(R.string.ren_batch_confirm_body, plan.probeCount))
                    if (plan.confirmedFree.isNotEmpty()) {
                        Text(stringResource(R.string.ren_batch_confirmed_free), style = MaterialTheme.typography.titleSmall)
                        plan.confirmedFree.groupBy { it.provider.id }.values.forEach { candidates ->
                            Text(
                                "${candidates.first().provider.name}: " +
                                    candidates.joinToString(", ") { it.model.displayName.ifBlank { it.model.modelId } },
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    if (plan.unknownCost.isNotEmpty()) {
                        Text(stringResource(R.string.ren_batch_unknown_title), style = MaterialTheme.typography.titleSmall)
                        Text(stringResource(R.string.ren_batch_unknown_body), style = MaterialTheme.typography.bodySmall)
                        plan.unknownCost.groupBy { it.provider.id }.values.forEach { candidates ->
                            val provider = candidates.first().provider
                            Row {
                                Checkbox(
                                    checked = provider.id in acknowledged,
                                    onCheckedChange = { checked ->
                                        acknowledged = if (checked) acknowledged + provider.id else acknowledged - provider.id
                                    },
                                )
                                Text(
                                    "${provider.name}: " +
                                        candidates.joinToString(", ") { it.model.displayName.ifBlank { it.model.modelId } },
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                    if (plan.excludedPaidCount > 0) {
                        Text(
                            stringResource(R.string.ren_batch_paid_excluded, plan.excludedPaidCount),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = plan.confirmedFree.isNotEmpty() || acknowledged.isNotEmpty(),
                    onClick = {
                        confirmOpen = false
                        scope.launch {
                            // Recompute the plan on the latest settings inside
                            // the update, so consent is granted only for what
                            // still qualifies at confirmation time.
                            store.update { latest ->
                                latest.applyBatchRelease(latest.batchReleasePlan(), acknowledged)
                            }
                            manager.start(confirmedFreeOnly = true, includeAuthorized = true)
                        }
                    },
                ) { Text(stringResource(R.string.ren_batch_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmOpen = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}
