package br.com.projetoia.app.ui.pages.projeto

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import br.com.projetoia.app.R
import br.com.projetoia.app.data.ai.ChatRankingRequest
import br.com.projetoia.app.data.ai.ModelSelectionMode
import br.com.projetoia.app.data.ai.ProviderCatalogManager
import br.com.projetoia.app.data.ai.QUALITY_PRIOR_CATALOG_METADATA
import br.com.projetoia.app.data.ai.UNKNOWN_CONTEXT_SMALL_REQUEST_MAX_TOKENS
import br.com.projetoia.app.data.ai.enableChatTrust
import br.com.projetoia.app.data.ai.evaluateAutomaticRoutes
import br.com.projetoia.app.data.ai.formatAutoSelectionReason
import br.com.projetoia.app.data.ai.formatRouteBlockReason
import br.com.projetoia.app.data.ai.hasChatTrust
import br.com.projetoia.app.data.ai.hasProgrammingTrust
import br.com.projetoia.app.data.ai.hasUsableCredential
import br.com.projetoia.app.data.ai.ModelCostLabel
import br.com.projetoia.app.data.ai.isKeylessAnonymousProvider
import br.com.projetoia.app.data.ai.modelCheck
import br.com.projetoia.app.data.ai.modelCostLabel
import br.com.projetoia.app.data.ai.rankChatRoutes
import br.com.projetoia.app.data.ai.revokeProviderTrust
import br.com.projetoia.app.data.ai.routeHealth
import br.com.projetoia.app.data.ai.withProviderTrust
import br.com.projetoia.app.data.datastore.SettingsStore
import br.com.projetoia.app.ui.components.nav.BackButton
import br.com.projetoia.app.ui.components.ui.CardGroup
import br.com.projetoia.app.ui.theme.CustomColors
import br.com.projetoia.app.utils.plus
import kotlinx.coroutines.launch
import me.rerere.ai.provider.ProviderSetting
import org.koin.compose.koinInject

/**
 * Diagnostic, not a gate (modelos v2): chat modes, one trust confirmation
 * per provider (chat and Programming separately), and the automatic pool
 * with health/block reasons. Confirmed-free models enter on their own;
 * nothing here approves or tests model by model.
 */
@Composable
fun FreeRouterPage() {
    val store = koinInject<SettingsStore>()
    val catalogManager = koinInject<ProviderCatalogManager>()
    val catalogProgress by catalogManager.progress.collectAsStateWithLifecycle()
    val settings by store.settingsFlow.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pendingTrust by remember { mutableStateOf<Pair<ProviderSetting, Boolean>?>(null) }

    var chatDecision by remember {
        mutableStateOf<br.com.projetoia.app.data.ai.ChatRankingDecision?>(null)
    }
    var pool by remember {
        mutableStateOf<br.com.projetoia.app.data.ai.RouteEligibilityReport?>(null)
    }
    LaunchedEffect(settings) {
        // Ranking + pool over real data is heavy; never on main.
        val computed = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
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
            ) to settings.evaluateAutomaticRoutes(
                br.com.projetoia.app.data.ai.RouteHardFilterSpec(
                    minContextTokens = UNKNOWN_CONTEXT_SMALL_REQUEST_MAX_TOKENS,
                ),
            )
        }
        chatDecision = computed.first
        pool = computed.second
    }
    val inPool = remember(pool) { pool?.eligible.orEmpty().mapTo(HashSet()) { it.provider.id to it.model.id } }
    val blockReasons = remember(pool) {
        pool?.blocked.orEmpty().groupBy { it.provider.id to it.model.id }
            .mapValues { (_, entries) -> entries.first().reason }
    }
    val configuredProviders = settings.providers.filter {
        it.enabled && (it.hasUsableCredential() || isKeylessAnonymousProvider(it))
    }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.projeto_router)) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                Text(
                    stringResource(R.string.projeto_router_intro),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            chatDecision?.selected?.let { pick ->
                item {
                    val modelName = pick.route.model.displayName.ifBlank { pick.route.model.modelId }
                    val shortReason = context.formatAutoSelectionReason(
                        pick.reason,
                        pick.breakdown.predictedTtftP75Ms.takeIf { pick.breakdown.ttftMeasured },
                    )
                    CardGroup {
                        item(
                            headlineContent = {
                                Text(
                                    stringResource(
                                        R.string.ren_auto_current_chat,
                                        pick.route.provider.name, modelName, shortReason,
                                    ) + if (pick.route.contextTier >= 2) {
                                        " · " + stringResource(R.string.ren_auto_context_unknown)
                                    } else {
                                        ""
                                    },
                                )
                            },
                            supportingContent = {
                                Text(
                                    stringResource(
                                        R.string.ren_auto_prior_info,
                                        QUALITY_PRIOR_CATALOG_METADATA.version,
                                        QUALITY_PRIOR_CATALOG_METADATA.updatedDate,
                                    ),
                                )
                            },
                        )
                    }
                }
            }
            item {
                CardGroup {
                    item(
                        headlineContent = { Text(stringResource(R.string.ren_mode_title)) },
                        supportingContent = { Text(stringResource(R.string.ren_diag_pool, pool?.eligible?.size ?: 0)) },
                    )
                    item(
                        onClick = {
                            scope.launch {
                                store.update { latest ->
                                    latest.copy(
                                        freeRouter = latest.freeRouter.copy(
                                            enabled = true,
                                            automaticManagement = true,
                                            selectionMode = ModelSelectionMode.AUTO,
                                        ),
                                    )
                                }
                            }
                        },
                        headlineContent = { Text(stringResource(R.string.ren_mode_automatic)) },
                        supportingContent = { Text(stringResource(R.string.ren_mode_automatic_desc)) },
                        trailingContent = {
                            Checkbox(
                                checked = settings.freeRouter.enabled &&
                                    settings.freeRouter.selectionMode != ModelSelectionMode.PINNED,
                                onCheckedChange = null,
                            )
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.ren_keyless_starters)) },
                        supportingContent = { Text(stringResource(R.string.ren_keyless_starters_desc)) },
                        trailingContent = {
                            Switch(
                                checked = settings.freeRouter.keylessStartersEnabled,
                                onCheckedChange = { checked ->
                                    scope.launch {
                                        store.update { latest ->
                                            latest.copy(
                                                freeRouter = latest.freeRouter.copy(
                                                    keylessStartersEnabled = checked,
                                                ),
                                            )
                                        }
                                    }
                                },
                            )
                        },
                    )
                    item(
                        onClick = {
                            scope.launch {
                                store.update { latest ->
                                    latest.copy(
                                        freeRouter = latest.freeRouter.copy(
                                            selectionMode = ModelSelectionMode.PINNED,
                                        ),
                                    )
                                }
                            }
                        },
                        headlineContent = { Text(stringResource(R.string.ren_mode_pinned)) },
                        supportingContent = { Text(stringResource(R.string.ren_mode_pinned_desc)) },
                        trailingContent = {
                            Checkbox(
                                checked = settings.freeRouter.selectionMode == ModelSelectionMode.PINNED,
                                onCheckedChange = null,
                            )
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.ren_mode_programming)) },
                        supportingContent = { Text(stringResource(R.string.ren_mode_programming_desc)) },
                    )
                }
            }
            item {
                Text(
                    stringResource(R.string.projeto_router_terms),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            items(configuredProviders.filterNot { isKeylessAnonymousProvider(it) }, key = { it.id.toString() }) { provider ->
                val chatTrusted = settings.hasChatTrust(provider)
                val programmingTrusted = settings.hasProgrammingTrust(provider)
                CardGroup(modifier = Modifier.fillMaxWidth()) {
                    item(
                        headlineContent = { Text(provider.name) },
                        supportingContent = {
                            Text(
                                stringResource(
                                    if (chatTrusted) R.string.ren_trust_on else R.string.ren_trust_off,
                                ) + " · " + stringResource(
                                    if (programmingTrusted) R.string.ren_trust_on else R.string.ren_trust_off,
                                ),
                            )
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.ren_trust_chat_state)) },
                        trailingContent = {
                            Switch(
                                checked = chatTrusted,
                                onCheckedChange = { checked ->
                                    if (checked) {
                                        pendingTrust = provider to false
                                    } else {
                                        scope.launch {
                                            store.update { latest ->
                                                val current = latest.providers
                                                    .firstOrNull { it.id == provider.id }
                                                    ?: return@update latest
                                                latest.revokeProviderTrust(current, chat = true)
                                            }
                                        }
                                    }
                                },
                            )
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.ren_trust_programming_state)) },
                        trailingContent = {
                            Switch(
                                checked = programmingTrusted,
                                onCheckedChange = { checked ->
                                    if (checked) {
                                        pendingTrust = provider to true
                                    } else {
                                        scope.launch {
                                            store.update { latest ->
                                                val current = latest.providers
                                                    .firstOrNull { it.id == provider.id }
                                                    ?: return@update latest
                                                latest.revokeProviderTrust(current, programming = true)
                                            }
                                        }
                                    }
                                },
                            )
                        },
                    )
                }
            }
            item {
                Text(
                    stringResource(R.string.ren_diag_title),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            item {
                // Diagnostic controls (ex-AutomaticRoutingCard): catalog/health
                // refresh and probe pause live here, in Avançado, not on the
                // providers screen. Nothing here authorizes model by model.
                CardGroup(modifier = Modifier.fillMaxWidth()) {
                    formItem {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                stringResource(R.string.ren_auto_description),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            chatDecision?.selected?.let { pick ->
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
                            if (catalogProgress.running) {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                Text(
                                    stringResource(
                                        R.string.ren_auto_progress,
                                        catalogProgress.completed,
                                        catalogProgress.total,
                                        catalogProgress.tested,
                                    ),
                                )
                                settings.providers.filter { it.id in catalogProgress.activeProviders }
                                    .forEach { Text(it.name, color = MaterialTheme.colorScheme.primary) }
                                TextButton(onClick = catalogManager::cancel) {
                                    Text(stringResource(R.string.cancel))
                                }
                            } else {
                                Button(
                                    onClick = { catalogManager.start(force = true) },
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
                                            catalogManager.resumeReevaluation()
                                            catalogManager.start(force = false)
                                        }
                                    }) { Text(stringResource(R.string.ren_auto_resume)) }
                                } else {
                                    TextButton(onClick = {
                                        scope.launch { catalogManager.pauseReevaluation() }
                                    }) { Text(stringResource(R.string.ren_auto_pause)) }
                                }
                            }
                            if (catalogProgress.failedToSave) {
                                Text(
                                    stringResource(R.string.projeto_model_checks_save_error),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
            }
            val allModels = configuredProviders.flatMap { provider ->
                provider.models.map { provider to it }
            }
            if (allModels.isEmpty()) {
                item { Text(stringResource(R.string.projeto_router_empty)) }
            }
            items(allModels, key = { (provider, model) -> "${provider.id}:${model.id}" }) { (provider, model) ->
                val excluded = model.id in settings.freeRouter.excludedModelIds
                val reason = blockReasons[provider.id to model.id]
                val check = settings.modelCheck(provider, model)
                val health = settings.routeHealth(provider, model)
                CardGroup(modifier = Modifier.fillMaxWidth()) {
                    item(
                        headlineContent = { Text(model.displayName.ifBlank { model.modelId }) },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                val price = stringResource(
                                    when (settings.modelCostLabel(provider, model)) {
                                        ModelCostLabel.CONFIRMED_FREE ->
                                            R.string.projeto_router_price_free
                                        ModelCostLabel.PROVIDER_TRUSTED ->
                                            R.string.projeto_router_price_confirmed
                                        ModelCostLabel.PAID ->
                                            R.string.projeto_router_price_paid
                                        ModelCostLabel.UNKNOWN ->
                                            R.string.projeto_router_price_unknown
                                    },
                                )
                                val poolState = if ((provider.id to model.id) in inPool) {
                                    stringResource(R.string.ren_diag_in_pool)
                                } else if (reason != null) {
                                    stringResource(
                                        R.string.ren_diag_out_pool,
                                        context.formatRouteBlockReason(reason),
                                    )
                                } else {
                                    stringResource(R.string.ren_diag_out_pool, price)
                                }
                                Text("${provider.name} · $price · $poolState")
                                if (check != null) {
                                    Text(
                                        stringResource(
                                            R.string.ren_model_history,
                                            health?.successes ?: 0,
                                            health?.failures ?: 0,
                                            health?.responseMs ?: 0,
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                        },
                        trailingContent = {
                            TextButton(onClick = {
                                scope.launch {
                                    store.update { latest ->
                                        val ids = latest.freeRouter.excludedModelIds
                                        latest.copy(
                                            freeRouter = latest.freeRouter.copy(
                                                excludedModelIds = if (model.id in ids) {
                                                    ids - model.id
                                                } else {
                                                    (ids + model.id).distinct()
                                                },
                                            ),
                                        )
                                    }
                                }
                            }) {
                                Text(
                                    stringResource(
                                        if (excluded) R.string.ren_diag_include else R.string.ren_diag_exclude,
                                    ),
                                )
                            }
                        },
                    )
                }
            }
            item {
                Text(stringResource(R.string.projeto_router_resume), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    pendingTrust?.let { (provider, programming) ->
        AlertDialog(
            onDismissRequest = { pendingTrust = null },
            title = {
                Text(
                    stringResource(
                        if (programming) R.string.ren_trust_programming_title else R.string.ren_trust_chat_title,
                        provider.name,
                    ),
                )
            },
            text = {
                Text(
                    stringResource(
                        if (programming) R.string.ren_trust_programming_body else R.string.ren_trust_chat_body,
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingTrust = null
                    scope.launch {
                        store.update { latest ->
                            val current = latest.providers.firstOrNull { it.id == provider.id }
                                ?: return@update latest
                            if (programming) {
                                latest.withProviderTrust(current, programming = true)
                            } else {
                                latest.enableChatTrust(current)
                            }
                        }
                    }
                }) { Text(stringResource(R.string.ren_trust_on)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingTrust = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}
