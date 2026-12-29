package br.com.projetoia.app.data.datastore

import br.com.projetoia.app.data.ai.ConsentScope
import br.com.projetoia.app.data.ai.ProviderTrustSource
import br.com.projetoia.app.data.ai.hasUsableCredential
import br.com.projetoia.app.data.ai.hasUserChatTrustForCredential
import br.com.projetoia.app.data.ai.isKeylessAnonymousProvider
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
        .withKeylessNoticeMigration()
        .withProviderTrustMigration()
        .withLegacyHealthTelemetryMigrated()
        .withLegacyContextUnknown()
        .withBuiltInDefaults()
        .withoutInvalidReferences()
        .withValuesInRange()

/**
 * Legacy authorizations are preserved only when the stored fingerprint
 * proves the exact same configuration — and therefore the same single
 * credential — that the user authorized, and only as MIGRATION-source
 * chat trust, never USER trust and never PROGRAMMING. A single-model
 * cost acknowledgement in particular must not scale up into user trust
 * for the whole provider: unknown-price models stay out of Automatic
 * until the user confirms provider trust themselves (readable
 * non-positive prices carry their own cost evidence). A multi-key field
 * is ambiguous (the legacy grant cannot prove which key it covered),
 * and a fingerprint mismatch means the key/endpoint/model changed since
 * authorization; in both cases nothing is granted. Legacy fields are
 * cleared either way so migration runs once and revocation stays revoked.
 */
private fun Settings.withLegacyConsentsMigrated(): Settings {
    if (freeRouter.providerAuthorizations.isEmpty() && freeRouter.costAcknowledgements.isEmpty()) return this
    var migrated = this
    providers.forEach { provider ->
        val credentials = provider.resolvedCredentials()
        val singleCredential = credentials.singleOrNull() ?: return@forEach
        // Migration never downgrades trust the user already granted.
        if (migrated.hasUserChatTrustForCredential(provider, singleCredential.credentialId)) {
            return@forEach
        }
        val broadProven = freeRouter.providerAuthorizations.any { authorization ->
            authorization.providerId == provider.id &&
                (authorization.fingerprint == legacyProviderConnectionFingerprint(provider) ||
                    authorization.fingerprint == providerConnectionFingerprint(provider))
        }
        if (broadProven) {
            migrated = migrated.withProviderTrustForCredentials(
                provider, setOf(singleCredential.credentialId), chat = true,
                source = ProviderTrustSource.MIGRATION,
            )
        }
        freeRouter.costAcknowledgements.filter { it.providerId == provider.id }.forEach { ack ->
            val model = provider.models.firstOrNull { it.id == ack.modelId } ?: return@forEach
            val proven = ack.fingerprint == legacyModelCheckFingerprint(provider, model) ||
                ack.fingerprint == modelCheckFingerprint(singleCredential.provider, model)
            if (proven) {
                migrated = migrated.withProviderTrustForCredentials(
                    provider, setOf(singleCredential.credentialId), chat = true,
                    source = ProviderTrustSource.MIGRATION,
                )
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
 * First-use keyless notice, resolved once. A clean install (factory
 * defaults only: no configured credential, no trust/check/catalog/
 * telemetry history, trust migration not yet done) starts undismissed,
 * so the ChatPage notice shows and keyless contact waits for it. Any
 * evidence of prior use marks it dismissed: an upgrade is never blocked
 * retroactively for a notice that did not exist when they started.
 */
private fun Settings.withKeylessNoticeMigration(): Settings {
    if (freeRouter.keylessNoticeDismissed != null) return this
    val priorUse = freeRouter.providerTrustMigrationDone ||
        freeRouter.providerTrusts.isNotEmpty() ||
        freeRouter.modelChecks.isNotEmpty() ||
        freeRouter.catalogs.isNotEmpty() ||
        freeRouter.routeTelemetry.isNotEmpty() ||
        freeRouter.excludedModelIds.isNotEmpty() ||
        providers.any { !isKeylessAnonymousProvider(it) && it.hasUsableCredential() }
    return copy(freeRouter = freeRouter.copy(keylessNoticeDismissed = priorUse))
}

/**
 * Modelos v2 migration, once. It grants nothing on its own: chat trust is
 * the user's confirmation to give per provider, so a configured key never
 * becomes trusted for automatic chat by upgrading, and a router the user
 * turned off (enabled / automaticManagement / selectionMode) stays exactly
 * as stored. The only preservation is Programming trust for a credential
 * that already held an explicit provider-wide PROGRAMMING grant
 * (modelId == null && includeFutureModels); a single-model consent never
 * scales up to the whole provider. Configured providers get a one-time
 * visible notice asking the user to confirm trust themselves; background
 * probes wait for that notice. The done flag means migration runs once
 * and a later revocation is never re-granted by normalization.
 */
private fun Settings.withProviderTrustMigration(now: Long = System.currentTimeMillis()): Settings {
    if (freeRouter.providerTrustMigrationDone) return this
    var migrated = this
    var hasConfiguredProvider = false
    providers.forEach { provider ->
        if (!provider.enabled || !provider.hasUsableCredential()) return@forEach
        if (isKeylessAnonymousProvider(provider)) return@forEach
        hasConfiguredProvider = true
        provider.resolvedCredentials().forEach { credential ->
            val hadBroadProgramming = freeRouter.routeConsents.any { consent ->
                consent.providerId == provider.id &&
                    consent.credentialId == credential.credentialId &&
                    consent.modelId == null &&
                    consent.includeFutureModels &&
                    ConsentScope.PROGRAMMING in consent.scopes
            }
            if (hadBroadProgramming) {
                migrated = migrated.withProviderTrustForCredentials(
                    provider = provider,
                    credentialIds = setOf(credential.credentialId),
                    // chat = null: preserve whatever exists, grant nothing.
                    chat = null,
                    programming = true,
                    source = ProviderTrustSource.MIGRATION,
                    now = now,
                )
            }
        }
    }
    return migrated.copy(
        freeRouter = migrated.freeRouter.copy(
            providerTrustMigrationDone = true,
            providerTrustNoticePending =
                migrated.freeRouter.providerTrustNoticePending || hasConfiguredProvider,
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
    // Precomputed membership sets: filtering thousands of free-router
    // records with providers.any { models.any {} } per record is quadratic
    // and ran on every settings load after a big upgrade (20x300).
    val validProviderIds = settings.providers.mapTo(HashSet()) { it.id }
    val validProviderModelPairs = settings.providers.flatMapTo(HashSet()) { provider ->
        provider.models.map { model -> provider.id to model.id }
    }
    val validCredentialPairs by lazy {
        settings.providers.flatMapTo(HashSet()) { provider ->
            provider.resolvedCredentials().map { provider.id to it.credentialId }
        }
    }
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
            ?.takeIf { id -> id in asrProviders.mapTo(HashSet()) { it.id } }
            ?: asrProviders.firstOrNull()?.id,
        favoriteModels = settings.favoriteModels.filter { it in validModelIds },
        freeRouter = settings.freeRouter.copy(
            excludedModelIds = settings.freeRouter.excludedModelIds.filter { it in validModelIds }.distinct(),
            catalogs = settings.freeRouter.catalogs.filter { item -> item.providerId in validProviderIds }.distinctBy { it.providerId },
            providerAuthorizations = settings.freeRouter.providerAuthorizations.filter { item -> item.providerId in validProviderIds }.distinctBy { it.providerId },
            routeHealth = settings.freeRouter.routeHealth.filter { item -> (item.providerId to item.modelId) in validProviderModelPairs }.distinctBy { Triple(it.providerId, it.modelId, it.credentialId) },
            costAcknowledgedModelIds = settings.freeRouter.costAcknowledgedModelIds.filter { it in validModelIds }.distinct(),
            costAcknowledgements = settings.freeRouter.costAcknowledgements.filter { acknowledgement ->
                (acknowledgement.providerId to acknowledgement.modelId) in validProviderModelPairs
            }.distinctBy { Triple(it.providerId, it.modelId, it.fingerprint) },
            // Trust belongs to one exact credential: a record whose
            // credential the provider no longer carries (key rotated or
            // removed) is orphaned and dropped, so re-adding the old key
            // later cannot resurrect trust without a fresh choice.
            providerTrusts = settings.freeRouter.providerTrusts.filter { trust ->
                (trust.providerId to trust.credentialId) in validCredentialPairs
            }.distinctBy { it.providerId to it.credentialId },
            routeConsents = settings.freeRouter.routeConsents.filter { consent ->
                consent.providerId in validProviderIds &&
                    (consent.modelId == null || (consent.providerId to consent.modelId) in validProviderModelPairs)
            }.distinctBy { Triple(it.providerId, it.credentialId, it.modelId) },
            modelChecks = settings.freeRouter.modelChecks.filter { check ->
                (check.providerId to check.modelId) in validProviderModelPairs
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
                state.providerId in validProviderIds &&
                    (state.modelId == null || (state.providerId to state.modelId) in validProviderModelPairs)
            }.distinctBy { Triple(it.providerId, it.credentialId, it.modelId) },
            routeTelemetry = settings.freeRouter.routeTelemetry.filter { stats ->
                (stats.providerId to stats.modelId) in validProviderModelPairs
            }.distinctBy { listOf(it.providerId, it.credentialId, it.modelId, it.mode, it.inputBucket) },
            probeBudget = settings.freeRouter.probeBudget.copy(
                records = settings.freeRouter.probeBudget.records.filter { record ->
                    record.providerId in validProviderIds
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
