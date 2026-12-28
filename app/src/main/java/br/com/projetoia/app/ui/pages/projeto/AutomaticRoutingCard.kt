package br.com.projetoia.app.ui.pages.projeto

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import br.com.projetoia.app.R
import br.com.projetoia.app.data.ai.ChatRankingRequest
import br.com.projetoia.app.data.ai.ModelSelectionMode
import br.com.projetoia.app.data.ai.ProviderCatalogManager
import br.com.projetoia.app.data.ai.UNKNOWN_CONTEXT_SMALL_REQUEST_MAX_TOKENS
import br.com.projetoia.app.data.ai.formatAutoSelectionReason
import br.com.projetoia.app.data.ai.rankChatRoutes
import br.com.projetoia.app.data.datastore.SettingsStore
import br.com.projetoia.app.ui.components.ui.CardGroup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

/**
 * Status card only (modelos v2): trust is confirmed once per provider when
 * connecting and managed in the diagnostic; catalog/health refresh runs in
 * the background within its budget. Nothing here authorizes model by model.
 */
@Composable
internal fun AutomaticRoutingCard() {
    val store = koinInject<SettingsStore>()
    val manager = koinInject<ProviderCatalogManager>()
    val settings by store.settingsFlow.collectAsStateWithLifecycle()
    val progress by manager.progress.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Ranking over every provider/model is heavy on real data; never on main.
    var currentChatPick by remember {
        mutableStateOf<br.com.projetoia.app.data.ai.RankedChatRoute?>(null)
    }
    LaunchedEffect(settings) {
        currentChatPick = withContext(Dispatchers.Default) {
            settings.rankChatRoutes(
            ChatRankingRequest(
                selectionMode = settings.freeRouter.selectionMode,
                preferredModelId = if (settings.freeRouter.selectionMode == ModelSelectionMode.AUTO) {
                    null
                } else {
                    settings.chatModelId
                },
                isNewConversation = false,
                minContextTokens = UNKNOWN_CONTEXT_SMALL_REQUEST_MAX_TOKENS,
                explorationRoll = 1.0,
            ),
            ).selected
        }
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
                        stringResource(
                            R.string.ren_auto_current_chat,
                            pick.route.provider.name, modelName, shortReason,
                        ) + if (pick.route.contextTier >= 2) {
                            " · " + stringResource(R.string.ren_auto_context_unknown)
                        } else {
                            ""
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                if (progress.running) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(
                        stringResource(
                            R.string.ren_auto_progress,
                            progress.completed, progress.total, progress.tested,
                        ),
                    )
                    settings.providers.filter { it.id in progress.activeProviders }
                        .forEach { Text(it.name, color = MaterialTheme.colorScheme.primary) }
                    TextButton(onClick = manager::cancel) { Text(stringResource(R.string.cancel)) }
                } else {
                    Button(
                        onClick = { manager.start(force = true) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.ren_auto_start))
                    }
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
                if (progress.failedToSave) {
                    Text(
                        stringResource(R.string.projeto_model_checks_save_error),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}
