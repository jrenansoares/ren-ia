package br.com.projetoia.app.ui.pages.projeto

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Checkbox
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import br.com.projetoia.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import br.com.projetoia.app.data.ai.ChatRankingRequest
import br.com.projetoia.app.data.ai.QUALITY_PRIOR_CATALOG_METADATA
import br.com.projetoia.app.data.ai.RouteBlockReason
import br.com.projetoia.app.data.ai.formatAutoSelectionReason
import br.com.projetoia.app.data.ai.formatRouteBlockReason
import br.com.projetoia.app.data.ai.isAutomaticRouteCandidate
import br.com.projetoia.app.data.ai.isConfirmedFreeProbe
import br.com.projetoia.app.data.ai.ConsentScope
import br.com.projetoia.app.data.ai.ModelSelectionMode
import br.com.projetoia.app.data.ai.grantConsent
import br.com.projetoia.app.data.ai.hasChatConsent
import br.com.projetoia.app.data.ai.hasProgrammingConsent
import br.com.projetoia.app.data.ai.isProgrammingRouteAllowed
import br.com.projetoia.app.data.ai.UNKNOWN_CONTEXT_SMALL_REQUEST_MAX_TOKENS
import br.com.projetoia.app.data.ai.rankChatRoutes
import br.com.projetoia.app.data.ai.revokeConsent
import br.com.projetoia.app.data.ai.hasPassedModelCheck
import br.com.projetoia.app.data.ai.providerFallbackPriority
import br.com.projetoia.app.data.ai.routeScore
import br.com.projetoia.app.data.datastore.SettingsStore
import br.com.projetoia.app.Screen
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.Model
import br.com.projetoia.app.ui.components.nav.BackButton
import br.com.projetoia.app.ui.components.ui.CardGroup
import br.com.projetoia.app.ui.context.LocalNavController
import br.com.projetoia.app.ui.theme.CustomColors
import br.com.projetoia.app.utils.plus
import org.koin.compose.koinInject
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

@Composable
fun FreeRouterPage() {
    val store = koinInject<SettingsStore>()
    val settings by store.settingsFlow.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val nav = LocalNavController.current
    var pendingCostAuthorization by remember { mutableStateOf<Pair<ProviderSetting, Model>?>(null) }
    val chatDecision = remember(settings) {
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
        )
    }
    val blockReasonsByRoute = remember(chatDecision) {
        chatDecision.blocked.groupBy { it.provider.id to it.model.id }
            .mapValues { (_, entries) -> entries.first().reason }
    }
    val available = settings.providers.flatMap { provider ->
        provider.models.filter { isAutomaticRouteCandidate(provider, it) }.map { provider to it }
    }.sortedWith(compareBy<Pair<ProviderSetting, Model>> { providerFallbackPriority(it.first) }.thenBy { routeScore(it.second, "programação código") })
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
            item { GuidedReleaseBanner(settings = settings) }
            item {
                Text(
                    stringResource(R.string.projeto_router_intro),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            chatDecision.selected?.let { pick ->
                item {
                    val modelName = pick.route.model.displayName.ifBlank { pick.route.model.modelId }
                    val shortReason = context.formatAutoSelectionReason(
                        pick.reason,
                        pick.breakdown.predictedTtftP75Ms.takeIf { pick.breakdown.ttftMeasured },
                    )
                    CardGroup {
                        item(
                            headlineContent = {
                                Text(stringResource(R.string.ren_auto_current_chat, pick.route.provider.name, modelName, shortReason) + if (pick.route.contextTier >= 2) " · " + stringResource(R.string.ren_auto_context_unknown) else "")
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
                TextButton(onClick = { nav.navigate(Screen.ModelChecks) }) {
                    Text(stringResource(R.string.projeto_model_checks_open))
                }
            }
            val approvedAndVerified = available.any { (provider, model) ->
                model.id in settings.freeRouter.approvedModelIds && settings.hasPassedModelCheck(provider, model) &&
                    (settings.isConfirmedFreeProbe(provider, model) || settings.hasChatConsent(provider, model))
            }
            item {
                CardGroup {
                    item(
                        headlineContent = { Text(stringResource(R.string.projeto_router_enable)) },
                        supportingContent = { Text(stringResource(R.string.projeto_router_enable_desc)) },
                        trailingContent = {
                            Switch(
                                checked = settings.freeRouter.enabled,
                                enabled = settings.freeRouter.enabled || approvedAndVerified,
                                onCheckedChange = { enabled ->
                                    if (!enabled || approvedAndVerified) {
                                        scope.launch { store.update { latest ->
                                            latest.copy(freeRouter = latest.freeRouter.copy(enabled = enabled))
                                        } }
                                    }
                                },
                            )
                        },
                    )
                }
            }
            item {
                CardGroup {
                    item(
                        headlineContent = { Text(stringResource(R.string.projeto_router_selection_mode)) },
                        supportingContent = {
                            Text(stringResource(when (settings.freeRouter.selectionMode) {
                                ModelSelectionMode.AUTO -> R.string.projeto_router_mode_auto_desc
                                ModelSelectionMode.PREFERRED -> R.string.projeto_router_mode_preferred_desc
                                ModelSelectionMode.PINNED -> R.string.projeto_router_mode_pinned_desc
                            }))
                        },
                    )
                    ModelSelectionMode.entries.forEach { mode ->
                        item(
                            onClick = {
                                scope.launch { store.update { latest ->
                                    latest.copy(freeRouter = latest.freeRouter.copy(selectionMode = mode))
                                } }
                            },
                            headlineContent = {
                                Text(stringResource(when (mode) {
                                    ModelSelectionMode.AUTO -> R.string.projeto_router_mode_auto
                                    ModelSelectionMode.PREFERRED -> R.string.projeto_router_mode_preferred
                                    ModelSelectionMode.PINNED -> R.string.projeto_router_mode_pinned
                                }))
                            },
                            trailingContent = {
                                Checkbox(
                                    checked = settings.freeRouter.selectionMode == mode,
                                    onCheckedChange = {
                                        scope.launch { store.update { latest ->
                                            latest.copy(freeRouter = latest.freeRouter.copy(selectionMode = mode))
                                        } }
                                    },
                                )
                            },
                        )
                    }
                }
            }
            item {
                Text(stringResource(R.string.projeto_router_terms), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (available.isEmpty()) item {
                Text(stringResource(R.string.projeto_router_empty))
            }
            if (available.isNotEmpty()) item {
                val selectable = available.filter { (provider, model) ->
                    settings.hasPassedModelCheck(provider, model) &&
                        (settings.isConfirmedFreeProbe(provider, model) || settings.hasChatConsent(provider, model))
                }
                val allSelected = selectable.isNotEmpty() && selectable.all { (_, model) -> model.id in settings.freeRouter.approvedModelIds }
                TextButton(onClick = {
                    scope.launch { store.update { latest ->
                        val verifiedIds = latest.providers.flatMap { provider ->
                            provider.models.filter {
                                isAutomaticRouteCandidate(provider, it) && latest.hasPassedModelCheck(provider, it) &&
                                    (latest.isConfirmedFreeProbe(provider, it) || latest.hasChatConsent(provider, it))
                            }.map { it.id }
                        }
                        val clear = verifiedIds.isNotEmpty() && verifiedIds.all { it in latest.freeRouter.approvedModelIds }
                        latest.copy(freeRouter = latest.freeRouter.copy(
                            approvedModelIds = if (clear) latest.freeRouter.approvedModelIds - verifiedIds.toSet() else (latest.freeRouter.approvedModelIds + verifiedIds).distinct(),
                            excludedModelIds = if (clear) (latest.freeRouter.excludedModelIds + verifiedIds).distinct() else latest.freeRouter.excludedModelIds - verifiedIds.toSet(),
                        ))
                    } }
                }, enabled = selectable.isNotEmpty()) {
                    Text(stringResource(if (allSelected) R.string.projeto_router_clear else R.string.projeto_router_select_all))
                }
            }
            items(available, key = { (provider, model) -> "${provider.id}:${model.id}" }) { (provider, model) ->
                val checked = model.id in settings.freeRouter.approvedModelIds
                val verified = settings.hasPassedModelCheck(provider, model)
                val confirmedFree = settings.isConfirmedFreeProbe(provider, model)
                val costAcknowledged = settings.hasChatConsent(provider, model)
                val routeReady = verified && (confirmedFree || costAcknowledged)
                val blockReason = blockReasonsByRoute[provider.id to model.id]?.takeIf { reason ->
                    checked && reason !in setOf(RouteBlockReason.NOT_APPROVED, RouteBlockReason.NOT_VERIFIED_CHECK)
                }
                fun toggle() {
                    if (!routeReady) {
                        if (verified && !confirmedFree && !costAcknowledged) pendingCostAuthorization = provider to model
                        return
                    }
                    scope.launch {
                        store.update {
                            val ids = it.freeRouter.approvedModelIds
                            it.copy(freeRouter = it.freeRouter.copy(approvedModelIds = if (model.id in ids) ids - model.id else ids + model.id,
                                excludedModelIds = if (model.id in ids) (it.freeRouter.excludedModelIds + model.id).distinct() else it.freeRouter.excludedModelIds - model.id))
                        }
                    }
                }
                CardGroup(modifier = Modifier.fillMaxWidth()) {
                    item(
                        onClick = { toggle() },
                        headlineContent = { Text(model.displayName.ifBlank { model.modelId }) },
                        supportingContent = {
                            val base = "${provider.name} · ${if (verified) stringResource(R.string.projeto_model_check_ok) else stringResource(R.string.projeto_model_check_not_tested)} · ${stringResource(if (confirmedFree) R.string.projeto_router_price_free else if (costAcknowledged) R.string.projeto_router_price_confirmed else R.string.projeto_router_price_unknown)}"
                            val contextMarker = when {
                                model.contextLength == null ->
                                    " · " + stringResource(R.string.ren_auto_context_unknown)
                                model.contextLengthIsPrior ->
                                    " · " + stringResource(R.string.ren_auto_context_prior)
                                else -> ""
                            }
                            val withReason = (if (blockReason != null) "$base · ${context.formatRouteBlockReason(blockReason)}" else base) + contextMarker
                            Text(withReason)
                        },
                        trailingContent = { Checkbox(checked = checked, enabled = routeReady || (verified && !confirmedFree), onCheckedChange = { toggle() }) },
                    )
                    if (isProgrammingRouteAllowed(provider, model)) {
                        val programmingConsented = settings.hasProgrammingConsent(provider, model)
                        item(
                            onClick = {
                                scope.launch { store.update { latest ->
                                    val currentProvider = latest.providers.firstOrNull { it.id == provider.id } ?: return@update latest
                                    val currentModel = currentProvider.models.firstOrNull { it.id == model.id } ?: return@update latest
                                    if (latest.hasProgrammingConsent(currentProvider, currentModel)) {
                                        latest.revokeConsent(currentProvider, currentModel, ConsentScope.PROGRAMMING)
                                    } else {
                                        latest.grantConsent(currentProvider, listOf(currentModel), setOf(ConsentScope.PROGRAMMING))
                                    }
                                } }
                            },
                            headlineContent = { Text(stringResource(R.string.projeto_router_programming_consent)) },
                            supportingContent = { Text(stringResource(R.string.projeto_router_programming_consent_desc)) },
                            trailingContent = { Checkbox(checked = programmingConsented, onCheckedChange = null) },
                        )
                    }
                }
            }
            item {
                Text(stringResource(R.string.projeto_router_resume), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    pendingCostAuthorization?.let { (provider, model) ->
        AlertDialog(
            onDismissRequest = { pendingCostAuthorization = null },
            title = { Text(stringResource(R.string.projeto_router_cost_title)) },
            text = { Text(stringResource(R.string.projeto_router_cost_body, provider.name, model.displayName.ifBlank { model.modelId })) },
            confirmButton = {
                TextButton(onClick = {
                    pendingCostAuthorization = null
                    scope.launch { store.update { latest ->
                        val currentProvider = latest.providers.firstOrNull { it.id == provider.id } ?: return@update latest
                        val currentModel = currentProvider.models.firstOrNull { it.id == model.id } ?: return@update latest
                        if (!latest.hasPassedModelCheck(currentProvider, currentModel)) return@update latest
                        latest.grantConsent(
                            currentProvider,
                            listOf(currentModel),
                            setOf(ConsentScope.PROBE, ConsentScope.CHAT),
                        ).let { granted ->
                            granted.copy(freeRouter = granted.freeRouter.copy(
                                approvedModelIds = (granted.freeRouter.approvedModelIds + currentModel.id).distinct(),
                                excludedModelIds = granted.freeRouter.excludedModelIds - currentModel.id,
                            ))
                        }
                    } }
                }) { Text(stringResource(R.string.projeto_router_cost_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingCostAuthorization = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}
