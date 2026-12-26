package br.com.projetoia.app.ui.pages.projeto

import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import br.com.projetoia.app.R
import br.com.projetoia.app.data.ai.*
import br.com.projetoia.app.data.datastore.SettingsStore
import br.com.projetoia.app.ui.components.ui.CardGroup
import kotlinx.coroutines.launch
import me.rerere.ai.provider.ProviderSetting
import org.koin.compose.koinInject

@Composable
internal fun AutomaticRoutingCard() {
    val store = koinInject<SettingsStore>()
    val manager = koinInject<ProviderCatalogManager>()
    val settings by store.settingsFlow.collectAsStateWithLifecycle()
    val progress by manager.progress.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf(false) }
    val configured = settings.providers.filter { p ->
        p.enabled && p is ProviderSetting.ApiKey && (p.apiKey.isNotBlank() || isPollinationsAnonymousProvider(p))
    }
    val currentChatPick = remember(settings) {
        settings.rankChatRoutes(
            ChatRankingRequest(
                selectionMode = settings.freeRouter.selectionMode,
                preferredModelId = if (settings.freeRouter.selectionMode == ModelSelectionMode.AUTO) null else settings.chatModelId,
                isNewConversation = false,
                // Preview a small chat request: unknown-context routes are
                // eligible only under this floor and ranked below known
                // routes, exactly as chat would treat them.
                minContextTokens = UNKNOWN_CONTEXT_SMALL_REQUEST_MAX_TOKENS,
                explorationRoll = 1.0,
            ),
        ).selected
    }
    CardGroup(modifier = Modifier.fillMaxWidth()) {
        formItem {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.ren_auto_title), style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(R.string.ren_auto_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                currentChatPick?.let { pick ->
                    val modelName = pick.route.model.displayName.ifBlank { pick.route.model.modelId }
                    val shortReason = context.formatAutoSelectionReason(
                        pick.reason,
                        pick.breakdown.predictedTtftP75Ms.takeIf { pick.breakdown.ttftMeasured },
                    )
                    Text(
                        stringResource(R.string.ren_auto_current_chat, pick.route.provider.name, modelName, shortReason) + if (pick.route.contextTier >= 2) " · " + stringResource(R.string.ren_auto_context_unknown) else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                if (progress.running) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(stringResource(R.string.ren_auto_progress, progress.completed, progress.total, progress.tested))
                    settings.providers.filter { it.id in progress.activeProviders }.forEach { Text(it.name, color = MaterialTheme.colorScheme.primary) }
                    TextButton(onClick = manager::cancel) { Text(stringResource(R.string.cancel)) }
                } else {
                    Button(
                        onClick = { confirm = true },
                        enabled = configured.isNotEmpty(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.ren_auto_start))
                    }
                    if (settings.freeRouter.automaticManagement) {
                        if (settings.freeRouter.probesPaused) {
                            Text(
                                stringResource(R.string.ren_auto_paused_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            TextButton(onClick = {
                                scope.launch {
                                    manager.resumeReevaluation()
                                    manager.start(force = false)
                                }
                            }) { Text(stringResource(R.string.ren_auto_resume)) }
                        } else {
                            TextButton(onClick = {
                                scope.launch { manager.pauseReevaluation() }
                            }) { Text(stringResource(R.string.ren_auto_pause)) }
                        }
                    }
                }
                if (progress.failedToSave) Text(stringResource(R.string.projeto_model_checks_save_error), color = MaterialTheme.colorScheme.error)
            }
        }
    }
    if (confirm) {
        var selected by remember { mutableStateOf(configured.filter { settings.hasProviderRoutingAuthorization(it) }.map { it.id }.toSet()) }
        AlertDialog(onDismissRequest = { confirm = false },
            title = { Text(stringResource(R.string.ren_auto_title)) },
            text = { Column(modifier = Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.ren_auto_consent))
                configured.forEach { provider ->
                    when {
                        ConnectionService.OPENROUTER.matches(provider) -> Text(stringResource(R.string.ren_auto_openrouter_free))
                        isPollinationsAnonymousProvider(provider) -> Text(stringResource(R.string.ren_auto_starter_free))
                        else -> Row {
                            Checkbox(checked = provider.id in selected, onCheckedChange = { checked -> selected = if (checked) selected + provider.id else selected - provider.id })
                            Text(provider.name)
                        }
                    }
                }
            } },
            confirmButton = { TextButton(onClick = {
                confirm = false
                scope.launch {
                    store.update { latest ->
                        var next = latest.copy(freeRouter = latest.freeRouter.copy(automaticManagement = true, probesPaused = false,
                            providerAuthorizations = latest.freeRouter.providerAuthorizations.filterNot { a -> configured.any { it.id == a.providerId } }))
                        latest.providers.filter { p -> p.id in selected && configured.any { old -> old.id == p.id && providerConnectionFingerprint(old) == providerConnectionFingerprint(p) } }
                            .forEach { next = next.authorizeProviderRouting(it) }
                        // Unchecking a provider revokes the automatic PROBE+CHAT
                        // consent this dialog controls. An explicit PROGRAMMING
                        // grant is separate and stays until revoked there.
                        latest.providers.filter { p -> p.id !in selected && configured.any { it.id == p.id } }
                            .forEach { next = next.revokeProviderConsent(it, setOf(ConsentScope.PROBE, ConsentScope.CHAT)) }
                        next
                    }
                    manager.resumeReevaluation()
                    manager.start(force = true)
                }
            }) { Text(stringResource(R.string.ren_auto_confirm)) } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.cancel)) } })
    }
}
