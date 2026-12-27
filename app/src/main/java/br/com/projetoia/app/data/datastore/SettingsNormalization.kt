package br.com.projetoia.app.data.datastore

import br.com.projetoia.app.data.ai.ConsentScope
import br.com.projetoia.app.data.ai.ProviderTrustSource
import br.com.projetoia.app.data.ai.hasUsableCredential
import br.com.projetoia.app.data.ai.isPollinationsAnonymousProvider
import br.com.projetoia.app.data.ai.withProviderTrustForCredentials
import br.com.projetoia.app.data.ai.legacyModelCheckFingerprint
import br.com.projetoia.app.data.ai.legacyProviderConnectionFingerprint
import br.com.projetoia.app.data.ai.migrateLegacyHealthToTelemetry
import br.com.projetoia.app.data.ai.modelCheckFingerprint
import br.com.projetoia.app.data.ai.providerConnectionFingerprint
import br.com.projetoia.app.data.ai.resolvedCredentials

/** 读盘后和每次修改后都要过一遍，保证内存里的设置始终是规整的。 */
internal fun Settings.normalized(): Settings =
    // Legacy consent and legacy health proof compare stored fingerprints against
    // the configuration exactly as loaded, before defaults/context migration rewrite it.
    withLegacyConsentsMigrated()
        .withProviderTrustMigration()
        .withLegacyHealthTelemetryMigrated()
        .withLegacyContextUnknown()
        .withBuiltInDefaults()
        .withoutInvalidReferences()
        .withValuesInRange()

/**
 * Legacy broad authorizations become scoped consents only when the stored
 * fingerprint proves the exact same configuration — and therefore the same
 * single credential — that the user authorized: PROBE + CHAT only, never
 * PROGRAMMING and never future models. A multi-key field is ambiguous (the
 * legacy grant cannot prove which key it covered), and a fingerprint
 * mismatch means the key/endpoint/model changed since authorization; in
 * both cases nothing is granted and the user re-authorizes explicitly.
 * Legacy fields are cleared either way so migration runs once and
 * revocation stays revoked.
 */
private fun Settings.withLegacyConsentsMigrated(): Settings {
    if (freeRouter.providerAuthorizations.isEmpty() && freeRouter.costAcknowledgements.isEmpty()) return this
    var migrated = this
    providers.forEach { provider ->
        val credentials = provider.resolvedCredentials()
        val singleCredential = credentials.singleOrNull() ?: return@forEach
        val broadProven = freeRouter.providerAuthorizations.any { authorization ->
            authorization.providerId == provider.id &&
                (authorization.fingerprint == legacyProviderConnectionFingerprint(provider) ||
                    authorization.fingerprint == providerConnectionFingerprint(provider))
        }
        if (broadProven) {
            migrated = migrated.withProviderTrustForCredentials(provider, setOf(singleCredential.credentialId), chat = true)
        }
        freeRouter.costAcknowledgements.filter { it.providerId == provider.id }.forEach { ack ->
            val model = provider.models.firstOrNull { it.id == ack.modelId } ?: return@forEach
            val proven = ack.fingerprint == legacyModelCheckFingerprint(provider, model) ||
                ack.fingerprint == modelCheckFingerprint(singleCredential.provider, model)
            if (proven) {
                migrated = migrated.withProviderTrustForCredentials(provider, setOf(singleCredential.credentialId), chat = true)
            }
        }
    }
    return migrated.copy(
        freeRouter = migrated.freeRouter.copy(
            providerAuthorizations = emptyList(),
            costAcknowledgements = emptyList(),
            costAcknowledgedModelIds = emptyList(),
        ),
    )
}

/**
 * Modelos v2 migration, once: providers the user already configured with a
 * key gain chat trust so automatic chat works on first open instead of
 * falling into an empty pool that demands per-model reconsent. A one-time
 * visible notice explains the change and where to revoke it. Programming
 * trust is only preserved for credentials that already held a PROGRAMMING
 * grant — sending code never gains trust silently. The done flag means a
 * later revocation is never re-granted by normalization, and providers
 * connected after the migration need their own confirmation at save time.
 */
private fun Settings.withProviderTrustMigration(now: Long = System.currentTimeMillis()): Settings {
    if (freeRouter.providerTrustMigrationDone) return this
    var migrated = this
    var grantedChat = false
    providers.forEach { provider ->
        if (!provider.enabled || !provider.hasUsableCredential()) return@forEach
        if (isPollinationsAnonymousProvider(provider)) return@forEach
        provider.resolvedCredentials().forEach { credential ->
            val hadProgramming = freeRouter.routeConsents.any { consent ->
                consent.providerId == provider.id &&
                    consent.credentialId == credential.credentialId &&
                    ConsentScope.PROGRAMMING in consent.scopes
            }
            migrated = migrated.withProviderTrustForCredentials(
                provider = provider,
                credentialIds = setOf(credential.credentialId),
                chat = true,
                programming = if (hadProgramming) true else null,
                source = ProviderTrustSource.MIGRATION,
                now = now,
            )
            grantedChat = true
        }
    }
    return migrated.copy(
        freeRouter = migrated.freeRouter.copy(
            providerTrustMigrationDone = true,
            providerTrustNoticePending =
                migrated.freeRouter.providerTrustNoticePending || grantedChat,
            // Automatic chat on from first open when trust was granted;
            // a pinned model stays pinned, the old preferred hybrid
            // becomes plain Automatic (manual model = visible fallback).
            enabled = migrated.freeRouter.enabled || grantedChat,
            automaticManagement = migrated.freeRouter.automaticManagement || grantedChat,
            selectionMode = if (
                grantedChat &&
                migrated.freeRouter.selectionMode == br.com.projetoia.app.data.ai.ModelSelectionMode.PREFERRED
            ) {
                br.com.projetoia.app.data.ai.ModelSelectionMode.AUTO
            } else {
                migrated.freeRouter.selectionMode
            },
            // Per-model consent records are converted/neutralized; do not
            // keep them as a second source of truth.
            routeConsents = emptyList(),
        ),
    )
}

/**
 * One-time migration of legacy [ModelRouteHealth] reliability counts into
 * low-weight [RouteTelemetryStats]. Legacy `responseMs` mixed TTFT and full
 * non-streaming latency and is NEVER migrated into TTFT.
 */
private fun Settings.withLegacyHealthTelemetryMigrated(): Settings {
    if (freeRouter.legacyHealthTelemetryMigrated) return this
    if (freeRouter.routeHealth.isEmpty()) {
        return copy(freeRouter = freeRouter.copy(legacyHealthTelemetryMigrated = true))
    }
    val existingKeys = freeRouter.routeTelemetry.mapTo(HashSet()) {
        listOf(it.providerId, it.credentialId, it.modelId, it.mode, it.inputBucket)
    }
    val migratedStats = mutableListOf<br.com.projetoia.app.data.ai.RouteTelemetryStats>()
    freeRouter.routeHealth.forEach { health ->
        val provider = providers.firstOrNull { it.id == health.providerId } ?: return@forEach
        val model = provider.models.firstOrNull { it.id == health.modelId } ?: return@forEach
        val credentials = provider.resolvedCredentials()
        val matched = when {
            health.credentialId.isNotEmpty() -> credentials.firstOrNull { credential ->
                credential.credentialId == health.credentialId &&
                    health.fingerprint == modelCheckFingerprint(credential.provider, model)
            }
            credentials.size == 1 && health.fingerprint == legacyModelCheckFingerprint(provider, model) ->
                credentials.single()
            else -> null
        } ?: return@forEach
        val currentFingerprint = modelCheckFingerprint(matched.provider, model)
        val migrated = migrateLegacyHealthToTelemetry(health, matched.credentialId, currentFingerprint)
            ?: return@forEach
        val key = listOf(migrated.providerId, migrated.credentialId, migrated.modelId, migrated.mode, migrated.inputBucket)
        if (existingKeys.add(key)) {
            migratedStats += migrated
        }
    }
    return copy(
        freeRouter = freeRouter.copy(
            routeTelemetry = freeRouter.routeTelemetry + migratedStats,
            legacyHealthTelemetryMigrated = true,
        ),
    )
}

// Earlier versions invented 1_000_000 for every model without a catalog limit.
// That exact legacy value becomes unknown again — once. The marker keeps a
// genuine 1M window confirmed later by catalog or manual edit from being
// erased by every subsequent normalization.
private fun Settings.withLegacyContextUnknown(): Settings {
    if (freeRouter.legacyContextMigrationDone) return this
    return copy(
        providers = providers.map { provider ->
            provider.copyProvider(models = provider.models.map { model ->
                if (model.contextLength == 1_000_000 && !model.contextLengthIsPrior) model.copy(contextLength = null) else model
            })
        },
        freeRouter = freeRouter.copy(legacyContextMigrationDone = true),
    )
}

// 补齐缺失的内置提供商/助手/TTS，内置提供商的描述信息始终以代码里的为准
internal fun Settings.withBuiltInDefaults(): Settings {
    var providers = this.providers.ifEmpty { DEFAULT_PROVIDERS }.toMutableList()
    DEFAULT_PROVIDERS.forEach { defaultProvider ->
        if (providers.none { it.id == defaultProvider.id }) {
            if (defaultProvider.id == DEFAULT_STARTER_PROVIDER_ID) {
                providers.add(0, defaultProvider.copyProvider())
            } else {
                providers.add(defaultProvider.copyProvider())
            }
        }
    }
    providers = providers.map { provider ->
        val defaultProvider = DEFAULT_PROVIDERS.find { it.id == provider.id }
        if (defaultProvider != null) {
            val models = if (
                provider.id == DEFAULT_STARTER_PROVIDER_ID &&
                provider.models.none { it.id == DEFAULT_STARTER_MODEL_ID }
            ) {
                val starterModel = defaultProvider.models.firstOrNull { it.id == DEFAULT_STARTER_MODEL_ID }
                if (starterModel != null) listOf(starterModel) + provider.models else provider.models
            } else {
                provider.models
            }
            provider.copyProvider(
                builtIn = defaultProvider.builtIn,
                description = defaultProvider.description,
                shortDescription = defaultProvider.shortDescription,
                models = models,
            )
        } else provider
    }.toMutableList()
    val starterReady = providers.any { provider ->
        provider.id == DEFAULT_STARTER_PROVIDER_ID &&
            provider.enabled &&
            provider.models.any { it.id == DEFAULT_STARTER_MODEL_ID }
    }
    val openRouterAutoUnconfigured = providers.firstOrNull { provider ->
        provider.models.any { it.id == DEFAULT_AUTO_MODEL_ID }
    }?.let { provider ->
        provider is me.rerere.ai.provider.ProviderSetting.ApiKey && provider.apiKey.isBlank()
    } == true
    fun promoteToStarterIfUnusable(modelId: kotlin.uuid.Uuid): kotlin.uuid.Uuid {
        if (!starterReady) return modelId
        if (providers.findModelById(modelId) == null) return DEFAULT_STARTER_MODEL_ID
        if (modelId == DEFAULT_AUTO_MODEL_ID && openRouterAutoUnconfigured) return DEFAULT_STARTER_MODEL_ID
        return modelId
    }
    val assistants = this.assistants.ifEmpty { DEFAULT_ASSISTANTS }.map { assistant ->
        var updated = if (assistant.id in DEFAULT_ASSISTANTS_IDS &&
            assistant.localTools == listOf(br.com.projetoia.app.data.ai.tools.local.LocalToolOption.TimeInfo)
        ) {
            assistant.copy(
                localTools = listOf(
                    br.com.projetoia.app.data.ai.tools.local.LocalToolOption.TimeInfo,
                    br.com.projetoia.app.data.ai.tools.local.LocalToolOption.RenManager,
                )
            )
        } else assistant
        if (starterReady && openRouterAutoUnconfigured && updated.chatModelId == DEFAULT_AUTO_MODEL_ID) {
            updated = updated.copy(chatModelId = null)
        }
        updated
    }.toMutableList()
    DEFAULT_ASSISTANTS.forEach { defaultAssistant ->
        if (assistants.none { it.id == defaultAssistant.id }) {
            assistants.add(defaultAssistant.copy())
        }
    }
    val ttsProviders = this.ttsProviders.ifEmpty { DEFAULT_TTS_PROVIDERS }.toMutableList()
    DEFAULT_TTS_PROVIDERS.forEach { defaultTTSProvider ->
        if (ttsProviders.none { provider -> provider.id == defaultTTSProvider.id }) {
            ttsProviders.add(defaultTTSProvider.copyProvider())
        }
    }
    val upgradedSearchServices = when {
        searchServices.isEmpty() -> listOf(me.rerere.search.SearchServiceOptions.DEFAULT)
        searchServices.size == 1 && searchServices.first() is me.rerere.search.SearchServiceOptions.BingLocalOptions ->
            listOf(me.rerere.search.SearchServiceOptions.DuckDuckGoOptions())
        else -> searchServices
    }
    return copy(
        providers = providers,
        assistants = assistants,
        ttsProviders = ttsProviders,
        searchServices = upgradedSearchServices,
        chatModelId = promoteToStarterIfUnusable(chatModelId),
        fastModelId = promoteToStarterIfUnusable(fastModelId),
        translateModeId = promoteToStarterIfUnusable(translateModeId),
    )
}

// 去重并清理无效引用
internal fun Settings.withoutInvalidReferences(): Settings {
    val settings = this
    val validMcpServerIds = settings.mcpServers.map { it.id }.toSet()
    val validModeInjectionIds = settings.modeInjections.map { it.id }.toSet()
    val validLorebookIds = settings.lorebooks.map { it.id }.toSet()
    val validQuickMessageIds = settings.quickMessages.map { it.id }.toSet()
    val validModelIds by lazy { settings.providers.flatMap { it.models }.mapTo(HashSet()) { it.id } }
    val asrProviders = settings.asrProviders.distinctBy { it.id }
    return settings.copy(
        providers = settings.providers.distinctBy { it.id }.map { provider ->
            provider.copyProvider(models = provider.models.distinctBy { model -> model.id })
        },
        assistants = settings.assistants.distinctBy { it.id }.map { assistant ->
            assistant.copy(
                // 过滤掉不存在的 MCP 服务器 ID
                mcpServers = assistant.mcpServers.filter { serverId ->
                    serverId in validMcpServerIds
                }.toSet(),
                // 过滤掉不存在的模式注入 ID
                modeInjectionIds = assistant.modeInjectionIds.filter { id ->
                    id in validModeInjectionIds
                }.toSet(),
                // 过滤掉不存在的 Lorebook ID
                lorebookIds = assistant.lorebookIds.filter { id ->
                    id in validLorebookIds
                }.toSet(),
                // 过滤掉不存在的快捷消息 ID
                quickMessageIds = assistant.quickMessageIds.filter { id ->
                    id in validQuickMessageIds
                }.toSet()
            )
        },
        ttsProviders = settings.ttsProviders.distinctBy { it.id },
        asrProviders = asrProviders,
        selectedASRProviderId = settings.selectedASRProviderId
            ?.takeIf { id -> asrProviders.any { provider -> provider.id == id } }
            ?: asrProviders.firstOrNull()?.id,
        favoriteModels = settings.favoriteModels.filter { it in validModelIds },
        freeRouter = settings.freeRouter.copy(
            excludedModelIds = settings.freeRouter.excludedModelIds.filter { it in validModelIds }.distinct(),
            catalogs = settings.freeRouter.catalogs.filter { item -> settings.providers.any { it.id == item.providerId } }.distinctBy { it.providerId },
            providerAuthorizations = settings.freeRouter.providerAuthorizations.filter { item -> settings.providers.any { it.id == item.providerId } }.distinctBy { it.providerId },
            routeHealth = settings.freeRouter.routeHealth.filter { item -> settings.providers.any { p -> p.id == item.providerId && p.models.any { it.id == item.modelId } } }.distinctBy { Triple(it.providerId, it.modelId, it.credentialId) },
            costAcknowledgedModelIds = settings.freeRouter.costAcknowledgedModelIds.filter { it in validModelIds }.distinct(),
            costAcknowledgements = settings.freeRouter.costAcknowledgements.filter { acknowledgement ->
                settings.providers.any { provider ->
                    provider.id == acknowledgement.providerId && provider.models.any { model -> model.id == acknowledgement.modelId }
                }
            }.distinctBy { Triple(it.providerId, it.modelId, it.fingerprint) },
            providerTrusts = settings.freeRouter.providerTrusts.filter { trust ->
                settings.providers.any { it.id == trust.providerId }
            }.distinctBy { it.providerId to it.credentialId },
            routeConsents = settings.freeRouter.routeConsents.filter { consent ->
                settings.providers.any { provider ->
                    provider.id == consent.providerId &&
                        (consent.modelId == null || provider.models.any { it.id == consent.modelId })
                }
            }.distinctBy { Triple(it.providerId, it.credentialId, it.modelId) },
            modelChecks = settings.freeRouter.modelChecks.filter { check ->
                settings.providers.any { provider -> provider.id == check.providerId && provider.models.any { it.id == check.modelId } }
            }.distinctBy { Triple(it.providerId, it.modelId, it.credentialId) }.map { check ->
                if (check.toolLevel == null) {
                    val migratedLevel = if (check.toolsVerified) {
                        br.com.projetoia.app.data.ai.ToolCapabilityLevel.BASIC
                    } else {
                        br.com.projetoia.app.data.ai.ToolCapabilityLevel.NONE
                    }
                    check.copy(
                        toolLevel = migratedLevel,
                        toolVerifiedAt = if (check.toolsVerified && check.toolVerifiedAt == 0L) check.checkedAt else check.toolVerifiedAt,
                    )
                } else {
                    check
                }
            },
            quotaStates = settings.freeRouter.quotaStates.filter { state ->
                settings.providers.any { provider ->
                    provider.id == state.providerId &&
                        (state.modelId == null || provider.models.any { it.id == state.modelId })
                }
            }.distinctBy { Triple(it.providerId, it.credentialId, it.modelId) },
            routeTelemetry = settings.freeRouter.routeTelemetry.filter { stats ->
                settings.providers.any { provider ->
                    provider.id == stats.providerId && provider.models.any { it.id == stats.modelId }
                }
            }.distinctBy { listOf(it.providerId, it.credentialId, it.modelId, it.mode, it.inputBucket) },
            probeBudget = settings.freeRouter.probeBudget.copy(
                records = settings.freeRouter.probeBudget.records.filter { record ->
                    settings.providers.any { it.id == record.providerId }
                },
            ),
            modelQualityOverrides = settings.freeRouter.modelQualityOverrides
                .filter { override -> override.modelId in validModelIds }
                .distinctBy { it.modelId }
                .map { override ->
                    override.copy(
                        chatQuality = override.chatQuality?.coerceIn(
                            br.com.projetoia.app.data.ai.QUALITY_SCORE_MIN,
                            br.com.projetoia.app.data.ai.QUALITY_SCORE_MAX,
                        ),
                        codingQuality = override.codingQuality?.coerceIn(
                            br.com.projetoia.app.data.ai.QUALITY_SCORE_MIN,
                            br.com.projetoia.app.data.ai.QUALITY_SCORE_MAX,
                        ),
                    )
                },
        ),
        modeInjections = settings.modeInjections.distinctBy { it.id },
        lorebooks = settings.lorebooks.distinctBy { it.id },
        quickMessages = settings.quickMessages.distinctBy { it.id },
    )
}

// 把取值收回合法范围，比如删掉搜索服务后选中的下标可能越界
private fun Settings.withValuesInRange(): Settings = copy(
    searchServiceSelected = searchServiceSelected.coerceIn(0, (searchServices.size - 1).coerceAtLeast(0)),
    defaultTTSPlaybackSpeed = defaultTTSPlaybackSpeed.coerceIn(0.5f, 2.0f),
)
