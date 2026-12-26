package br.com.projetoia.app.data.ai.tools.local

import br.com.projetoia.app.BuildConfig
import br.com.projetoia.app.data.ai.ConnectionService
import br.com.projetoia.app.data.ai.ModelCheckStatus
import br.com.projetoia.app.data.ai.ProbePriority
import br.com.projetoia.app.data.ai.ProbeScheduler
import br.com.projetoia.app.data.ai.ProbeSkipReason
import br.com.projetoia.app.data.ai.ProbeTask
import br.com.projetoia.app.data.ai.catalogAllows
import br.com.projetoia.app.data.ai.catalogState
import br.com.projetoia.app.data.ai.hasChatConsent
import br.com.projetoia.app.data.ai.hasProbeConsent
import br.com.projetoia.app.data.ai.resolvedCredentials
import br.com.projetoia.app.data.ai.hasPassedModelCheck
import br.com.projetoia.app.data.ai.hasProviderRoutingAuthorization
import br.com.projetoia.app.data.ai.isConfirmedFreeProbe
import br.com.projetoia.app.data.ai.isCostPolicyAllowed
import br.com.projetoia.app.data.ai.isPollinationsAnonymousProvider
import br.com.projetoia.app.data.ai.mergeProviderCatalog
import br.com.projetoia.app.data.ai.modelCheck
import br.com.projetoia.app.data.ai.modelCheckFingerprint
import br.com.projetoia.app.data.ai.providerProbeCandidates
import br.com.projetoia.app.data.ai.recordCatalogFailure
import br.com.projetoia.app.data.datastore.DEFAULT_STARTER_MODEL_ID
import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.data.datastore.SettingsStore
import br.com.projetoia.app.data.datastore.findModelById
import br.com.projetoia.app.data.datastore.findProvider
import br.com.projetoia.app.data.repository.WorkspaceRepository
import br.com.projetoia.app.utils.UiState
import br.com.projetoia.app.utils.UpdateChecker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import java.util.Locale

const val VAULT_API_KEY_TOOL_NAME = "open_api_key_vault"
const val REN_LIST_PROVIDERS_TOOL_NAME = "ren_list_providers"
const val REN_REFRESH_PROVIDER_TOOL_NAME = "ren_refresh_provider_models"
const val REN_SELECT_MODEL_TOOL_NAME = "ren_select_active_model"
const val REN_MANAGE_PROJECTS_TOOL_NAME = "ren_manage_projects"
const val REN_CHECK_UPDATES_TOOL_NAME = "ren_check_app_updates"

internal fun resolveConnectionService(raw: String?): ConnectionService? {
    val query = raw?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return null
    val aliases = mapOf(
        "gemini" to ConnectionService.GOOGLE,
        "google" to ConnectionService.GOOGLE,
        "google ai" to ConnectionService.GOOGLE,
        "google ai studio" to ConnectionService.GOOGLE,
        "aistudio" to ConnectionService.GOOGLE,
        "nvidia" to ConnectionService.NVIDIA,
        "nvidia nim" to ConnectionService.NVIDIA,
        "nim" to ConnectionService.NVIDIA,
        "groq" to ConnectionService.GROQ,
        "openrouter" to ConnectionService.OPENROUTER,
        "open router" to ConnectionService.OPENROUTER,
        "deepseek" to ConnectionService.DEEPSEEK,
        "cerebras" to ConnectionService.CEREBRAS,
        "mistral" to ConnectionService.MISTRAL,
        "openai" to ConnectionService.OPENAI,
        "gpt" to ConnectionService.OPENAI,
        "anthropic" to ConnectionService.ANTHROPIC,
        "claude" to ConnectionService.ANTHROPIC,
        "huggingface" to ConnectionService.HUGGINGFACE,
        "hugging face" to ConnectionService.HUGGINGFACE,
        "hf" to ConnectionService.HUGGINGFACE,
        "cohere" to ConnectionService.COHERE,
        "ollama" to ConnectionService.OLLAMA,
        "siliconflow" to ConnectionService.SILICONFLOW,
    )
    aliases[query]?.let { return it }
    ConnectionService.entries.firstOrNull { it.name.equals(query, ignoreCase = true) }?.let { return it }
    ConnectionService.entries.firstOrNull { it.title.equals(query, ignoreCase = true) }?.let { return it }
    return ConnectionService.entries.firstOrNull {
        it.title.lowercase(Locale.ROOT).contains(query) || query.contains(it.name.lowercase(Locale.ROOT))
    }
}

internal fun Settings.findProviderByQuery(raw: String?): ProviderSetting? {
    val query = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
    providers.firstOrNull { it.id.toString().equals(query, ignoreCase = true) }?.let { return it }
    resolveConnectionService(query)?.let { service ->
        providers.firstOrNull { service.matches(it) }?.let { return it }
    }
    val lower = query.lowercase(Locale.ROOT)
    providers.firstOrNull { it.name.equals(query, ignoreCase = true) }?.let { return it }
    return providers.firstOrNull { it.name.lowercase(Locale.ROOT).contains(lower) }
}

internal fun buildOpenApiKeyVaultTool(): Tool = Tool(
    name = VAULT_API_KEY_TOOL_NAME,
    description = """
        Open Ren's encrypted Android Keystore vault card inside the chat so the user can securely enter or update an API key.
        NEVER ask the user to paste API keys or secrets as chat messages — ALWAYS call this tool instead.
        The key is saved directly by the app into encrypted storage, the provider's model catalog is discovered automatically,
        and ONLY a redacted status summary (never the secret key) is returned to the assistant.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("provider", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "Provider name or slug, e.g. 'nvidia', 'google', 'groq', 'openrouter', 'deepseek', 'cerebras', 'mistral', 'openai', 'anthropic', 'huggingface'."
                    )
                })
                put("reason", buildJsonObject {
                    put("type", "string")
                    put("description", "Short explanation shown to the user on the secure vault card.")
                })
            },
        )
    },
    needsApproval = { true },
    execute = {
        error("open_api_key_vault must be handled by the secure vault UI flow")
    }
)

internal fun buildListProvidersTool(settingsStore: SettingsStore): Tool = Tool(
    name = REN_LIST_PROVIDERS_TOOL_NAME,
    description = """
        Inspect Ren's configured AI API providers, active model, free-router status, and discovered/verified models.
        Never exposes API keys or secrets — only whether a key is stored in the encrypted vault.
    """.trimIndent().replace("\n", " "),
    parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
    execute = {
        val settings = settingsStore.awaitLoaded()
        val activeChatModel = settings.findModelById(settings.chatModelId)
        val activeChatProvider = activeChatModel?.findProvider(settings.providers)
        val activeFastModel = settings.findModelById(settings.fastModelId)
        val payload = buildJsonObject {
            put("free_router_enabled", settings.freeRouter.enabled)
            put("automatic_management", settings.freeRouter.automaticManagement)
            putJsonObject("active_chat_model") {
                put("model_id", activeChatModel?.modelId ?: "")
                put("display_name", activeChatModel?.displayName ?: "")
                put("provider", activeChatProvider?.name ?: "")
                put("is_keyless_starter", activeChatModel?.id == DEFAULT_STARTER_MODEL_ID)
            }
            putJsonObject("active_fast_model") {
                put("model_id", activeFastModel?.modelId ?: "")
                put("display_name", activeFastModel?.displayName ?: "")
            }
            putJsonArray("providers") {
                settings.providers.forEach { provider ->
                    val hasKeyInVault = when (provider) {
                        is ProviderSetting.ApiKey -> provider.apiKey.isNotBlank()
                        is ProviderSetting.Account -> provider.credential != null
                    }
                    val keylessStarter = isPollinationsAnonymousProvider(provider)
                    val catalog = settings.catalogState(provider)
                    val verifiedModels = provider.models.filter {
                        settings.hasPassedModelCheck(provider, it) && settings.catalogAllows(provider, it)
                    }
                    val sampleModels = (verifiedModels + provider.models).distinctBy { it.id }.take(15)
                    add(buildJsonObject {
                        put("id", provider.id.toString())
                        put("name", provider.name)
                        put("enabled", provider.enabled)
                        put("has_key_in_vault", hasKeyInVault)
                        put("is_keyless_starter", keylessStarter)
                        put("routing_authorized", provider.models.any { settings.hasChatConsent(provider, it) })
                        put("catalog_status", catalog?.status?.name ?: "NOT_CHECKED")
                        put("total_models", provider.models.size)
                        put("verified_models_count", verifiedModels.size)
                        putJsonArray("models") {
                            sampleModels.forEach { model ->
                                val check = settings.modelCheck(provider, model)
                                add(buildJsonObject {
                                    put("model_id", model.modelId)
                                    put("display_name", model.displayName.ifBlank { model.modelId })
                                    put("confirmed_free", settings.isConfirmedFreeProbe(provider, model))
                                    put("verified_status", check?.status?.name ?: "NOT_TESTED")
                                    put("tools_supported", ModelAbility.TOOL in model.abilities || check?.toolsVerified == true)
                                })
                            }
                        }
                    })
                }
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

internal fun buildRefreshProviderTool(
    settingsStore: SettingsStore,
    providerManager: ProviderManager,
    probeScheduler: ProbeScheduler? = null,
): Tool = Tool(
    name = REN_REFRESH_PROVIDER_TOOL_NAME,
    description = """
        Refresh the live /models catalog for a configured AI provider and optionally test confirmed-free or user-authorized models.
        Probes run only through the budgeted probe scheduler (queue, per-call budget, cooldown, quiet window) and may be deferred until after the current inference; check probes_deferred in the result.
        Never probes unauthorized paid/unknown-cost providers without explicit user authorization.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("provider", buildJsonObject {
                    put("type", "string")
                    put("description", "Provider name, alias (e.g. 'nvidia', 'groq', 'google', 'openrouter'), or UUID.")
                })
                put("probe_models", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Whether to run health probes on up to 4 confirmed-free or user-authorized models after refreshing the catalog. Default true.")
                })
            },
            required = listOf("provider"),
        )
    },
    execute = { args ->
        val params = args.jsonObject
        val providerQuery = params["provider"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val shouldProbe = params["probe_models"]?.jsonPrimitive?.booleanOrNull ?: true
        val initialSettings = settingsStore.awaitLoaded()
        val provider = initialSettings.findProviderByQuery(providerQuery)
        if (provider == null) {
            return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                put("ok", false)
                put("error", "PROVIDER_NOT_FOUND")
                put("message", "Provider '$providerQuery' was not found. Call open_api_key_vault to add its key first.")
            }.toString()))
        }
        val configured = when (provider) {
            is ProviderSetting.ApiKey -> provider.apiKey.isNotBlank() || isPollinationsAnonymousProvider(provider)
            is ProviderSetting.Account -> provider.credential != null
        }
        if (!configured) {
            return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                put("ok", false)
                put("error", "MISSING_KEY")
                put("provider", provider.name)
                put("message", "No API key stored in the vault for ${provider.name}. Call open_api_key_vault for '${provider.name}'.")
            }.toString()))
        }

        val listed: List<Model> = try {
            withTimeout(20_000) {
                providerManager.getProviderByType(provider).listModels(provider)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            settingsStore.update { it.recordCatalogFailure(provider, failure, System.currentTimeMillis()) }
            return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                put("ok", false)
                put("error", "CATALOG_FETCH_FAILED")
                put("provider", provider.name)
                put("failure_type", failure.javaClass.simpleName)
            }.toString()))
        }

        val now = System.currentTimeMillis()
        settingsStore.update { it.mergeProviderCatalog(provider, listed, now) }

        val refreshedSettings = settingsStore.awaitLoaded()
        val refreshedProvider = refreshedSettings.providers.firstOrNull { it.id == provider.id } ?: provider
        val probeResults = mutableListOf<Pair<Model, ModelCheckStatus>>()
        var needsAuthorization = false
        var probesDeferred = 0
        var probesSkipped = 0

        if (shouldProbe) {
            val candidates = refreshedSettings.providerProbeCandidates(
                provider = refreshedProvider,
                force = false,
                now = now,
                requireAutomaticManagement = false,
                limit = 4,
            )
            if (candidates.isEmpty() && refreshedProvider.models.any { !refreshedSettings.isConfirmedFreeProbe(refreshedProvider, it) && !refreshedSettings.hasProbeConsent(refreshedProvider, it) }) {
                needsAuthorization = true
            }
            val scheduler = probeScheduler
            if (scheduler == null) {
                // No probe ever runs outside the scheduler: without it the
                // catalog refresh stands and probing is skipped, not direct.
                probesSkipped += candidates.size
            } else {
                // Route through the single scheduler queue with the same
                // locks as every other probe: per-call budget, cooldown,
                // quota reserve, limiter and the post-inference quiet
                // window. This tool runs inside a real inference turn, so
                // tasks normally defer and execute after the quiet window
                // via scheduleDrain instead of probing mid-inference.
                // Consent/zero-price evidence belongs to one exact key, so
                // only consented/confirmed credentials are enqueued; the
                // scheduler rechecks again immediately before each call.
                val tasks = mutableListOf<ProbeTask>()
                for (model in candidates) {
                    for (credential in refreshedProvider.resolvedCredentials()) {
                        if (refreshedSettings.isConfirmedFreeProbe(credential.provider, model) ||
                            refreshedSettings.hasProbeConsent(credential.provider, model)
                        ) {
                            tasks += ProbeTask(
                                providerId = refreshedProvider.id,
                                credentialId = credential.credentialId,
                                modelId = model.id,
                                expectedFingerprint = modelCheckFingerprint(credential.provider, model),
                                priority = ProbePriority.ONBOARDING,
                                force = false,
                            )
                        } else {
                            needsAuthorization = true
                        }
                    }
                }
                val modelById = candidates.associateBy { it.id }
                // Enqueue dedups by key: a task may already be queued as
                // MANUAL (explicit user check). That task bypasses the
                // quiet window and must not execute inside this inference
                // turn, so it is excluded from the drain below and counted
                // as deferred instead of silently vanishing from the count.
                val queuedTasks = scheduler.enqueueAll(tasks)
                probesDeferred += queuedTasks.count {
                    it.priority == ProbePriority.MANUAL_EXPLICIT
                }
                val taskKeys = queuedTasks
                    .filter { it.priority != ProbePriority.MANUAL_EXPLICIT }
                    .mapTo(HashSet()) { Triple(it.providerId, it.credentialId, it.modelId) }
                // Drain only this tool's tasks, and never wait behind
                // another drain already in progress.
                val report = scheduler.drainOnce(
                    onItemFinished = { task, check, skipReason ->
                        if (Triple(task.providerId, task.credentialId, task.modelId) in taskKeys) {
                            when {
                                check != null -> modelById[task.modelId]?.let { probeResults += it to check.status }
                                skipReason == ProbeSkipReason.PAUSED ||
                                    skipReason == ProbeSkipReason.INFERENCE_ACTIVE_OR_QUIET -> probesDeferred++
                                else -> probesSkipped++
                            }
                        }
                    },
                    onlyTaskKeys = taskKeys,
                    tryLockOnly = true,
                )
                // Tasks the callback never saw (drain mutex busy, deduped
                // task already in flight in another drain) are deferred,
                // never silently zero: they run via scheduleDrain below.
                val accounted = probeResults.size + probesDeferred + probesSkipped
                if (accounted < tasks.size) {
                    probesDeferred += tasks.size - accounted
                } else if (report.deferredCount > probesDeferred) {
                    probesDeferred = report.deferredCount
                }
                if (probesDeferred > 0) {
                    scheduler.scheduleDrain()
                }
            }
        }

        val payload = buildJsonObject {
            put("ok", true)
            put("provider", refreshedProvider.name)
            put("models_discovered", refreshedProvider.models.size)
            put("needs_user_cost_authorization", needsAuthorization)
            put("probes_deferred", probesDeferred)
            put("probes_skipped", probesSkipped)
            putJsonArray("probed") {
                probeResults.forEach { (m, status) ->
                    add(buildJsonObject {
                        put("model_id", m.modelId)
                        put("status", status.name)
                    })
                }
            }
            putJsonArray("sample_models") {
                refreshedProvider.models.take(15).forEach { add(it.modelId) }
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

internal fun buildSelectActiveModelTool(settingsStore: SettingsStore): Tool = Tool(
    name = REN_SELECT_MODEL_TOOL_NAME,
    description = """
        Switch Ren's active default chat model and/or fast/manager model to a configured model on a provider.
        Requires user approval and strictly respects Ren's free/authorized cost policy.
    """.trimIndent().replace("\n", " "),
    needsApproval = { true },
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("provider", buildJsonObject {
                    put("type", "string")
                    put("description", "Provider name, alias, or UUID.")
                })
                put("model_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Model ID or partial name to select on that provider.")
                })
                put("target", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray { add("chat"); add("fast"); add("both") })
                    put("description", "Which slot to update: 'chat', 'fast', or 'both' (default 'both').")
                })
            },
            required = listOf("provider", "model_id"),
        )
    },
    execute = { args ->
        val params = args.jsonObject
        val providerQuery = params["provider"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val modelQuery = params["model_id"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
        val target = params["target"]?.jsonPrimitive?.contentOrNull?.lowercase(Locale.ROOT) ?: "both"

        val settings = settingsStore.awaitLoaded()
        val provider = settings.findProviderByQuery(providerQuery)
            ?: return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                put("ok", false)
                put("error", "PROVIDER_NOT_FOUND")
            }.toString()))
        val configured = when (provider) {
            is ProviderSetting.ApiKey -> provider.apiKey.isNotBlank() || isPollinationsAnonymousProvider(provider)
            is ProviderSetting.Account -> provider.credential != null
        }
        if (!configured) {
            return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                put("ok", false)
                put("error", "MISSING_KEY")
                put("provider", provider.name)
            }.toString()))
        }
        val lowerModel = modelQuery.lowercase(Locale.ROOT)
        val model = provider.models.firstOrNull { it.modelId.equals(modelQuery, ignoreCase = true) }
            ?: provider.models.firstOrNull { it.displayName.equals(modelQuery, ignoreCase = true) }
            ?: provider.models.firstOrNull {
                it.modelId.lowercase(Locale.ROOT).contains(lowerModel) ||
                    it.displayName.lowercase(Locale.ROOT).contains(lowerModel)
            }
            ?: return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                put("ok", false)
                put("error", "MODEL_NOT_FOUND")
                put("provider", provider.name)
                put("requested_model", modelQuery)
            }.toString()))

        if (settings.freeRouter.enabled && !settings.isCostPolicyAllowed(provider, model)) {
            return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                put("ok", false)
                put("error", "REQUIRES_COST_AUTHORIZATION")
                put("provider", provider.name)
                put("model_id", model.modelId)
                put("message", "Model is not confirmed-free or user-authorized under the active Free Router policy.")
            }.toString()))
        }

        settingsStore.update { current ->
            current.copy(
                chatModelId = if (target == "chat" || target == "both") model.id else current.chatModelId,
                fastModelId = if (target == "fast" || target == "both") model.id else current.fastModelId,
            )
        }
        listOf(UIMessagePart.Text(buildJsonObject {
            put("ok", true)
            put("provider", provider.name)
            put("model_id", model.modelId)
            put("display_name", model.displayName.ifBlank { model.modelId })
            put("target", target)
        }.toString()))
    }
)

internal fun buildManageProjectsTool(workspaceRepository: WorkspaceRepository): Tool = Tool(
    name = REN_MANAGE_PROJECTS_TOOL_NAME,
    description = """
        List existing Ren project folders (workspaces) or create a new isolated local project folder.
        Creating a project folder requires user approval; listing is read-only.
    """.trimIndent().replace("\n", " "),
    needsApproval = { args ->
        args.jsonObject["action"]?.jsonPrimitive?.contentOrNull?.lowercase(Locale.ROOT) == "create"
    },
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray { add("list"); add("create") })
                    put("description", "'list' existing project folders or 'create' a new one.")
                })
                put("name", buildJsonObject {
                    put("type", "string")
                    put("description", "Project folder name (required when action is 'create').")
                })
            },
            required = listOf("action"),
        )
    },
    execute = { args ->
        val params = args.jsonObject
        val action = params["action"]?.jsonPrimitive?.contentOrNull?.lowercase(Locale.ROOT) ?: "list"
        if (action == "create") {
            val name = params["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (name.isBlank()) {
                return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                    put("ok", false)
                    put("error", "MISSING_NAME")
                }.toString()))
            }
            val created = workspaceRepository.create(name)
            return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                put("ok", true)
                put("action", "create")
                put("project_id", created.id)
                put("name", created.name)
                put("shell_status", created.shellStatus)
            }.toString()))
        }
        val projects = workspaceRepository.listFlow().first()
        val payload = buildJsonObject {
            put("ok", true)
            put("count", projects.size)
            putJsonArray("projects") {
                projects.forEach { ws ->
                    add(buildJsonObject {
                        put("id", ws.id)
                        put("name", ws.name)
                        put("shell_status", ws.shellStatus)
                        put("is_ssh", ws.isSsh())
                    })
                }
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

internal fun buildCheckAppUpdatesTool(updateChecker: UpdateChecker): Tool = Tool(
    name = REN_CHECK_UPDATES_TOOL_NAME,
    description = "Check GitHub Releases for a newer Ren Android APK update.",
    parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
    execute = {
        updateChecker.checkForUpdates(force = true)
        val state = updateChecker.updateState.value
        val payload = buildJsonObject {
            put("installed_version", BuildConfig.VERSION_NAME)
            when (state) {
                is UiState.Success -> {
                    val info = state.data
                    put("update_available", info.version.isNotBlank())
                    put("latest_version", info.version)
                    put("release_url", info.releaseUrl)
                }
                is UiState.Error -> {
                    put("status", "ERROR")
                    put("message", state.error.message ?: "Update check failed")
                }
                else -> {
                    put("status", "CHECKING")
                    put("message", "Update check started in background; results appear in the drawer and Settings > About.")
                }
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)
