package br.com.projetoia.app.data.datastore

/** 读盘后和每次修改后都要过一遍，保证内存里的设置始终是规整的。 */
internal fun Settings.normalized(): Settings =
    withBuiltInDefaults().withoutInvalidReferences().withValuesInRange()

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
            routeHealth = settings.freeRouter.routeHealth.filter { item -> settings.providers.any { p -> p.id == item.providerId && p.models.any { it.id == item.modelId } } }.distinctBy { it.providerId to it.modelId },
            approvedModelIds = settings.freeRouter.approvedModelIds.filter { it in validModelIds }.distinct(),
            costAcknowledgedModelIds = settings.freeRouter.costAcknowledgedModelIds.filter { it in validModelIds }.distinct(),
            costAcknowledgements = settings.freeRouter.costAcknowledgements.filter { acknowledgement ->
                settings.providers.any { provider ->
                    provider.id == acknowledgement.providerId && provider.models.any { model -> model.id == acknowledgement.modelId }
                }
            }.distinctBy { Triple(it.providerId, it.modelId, it.fingerprint) },
            modelChecks = settings.freeRouter.modelChecks.filter { check ->
                settings.providers.any { provider -> provider.id == check.providerId && provider.models.any { it.id == check.modelId } }
            }.distinctBy { it.providerId to it.modelId },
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
