package br.com.projetoia.app.data.ai

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.withRetry
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.limitContext
import br.com.projetoia.app.R
import br.com.projetoia.app.data.ai.prompts.buildMemoryPrompt
import br.com.projetoia.app.data.ai.tools.ChatToolFactory
import br.com.projetoia.app.data.ai.transformers.Base64ImageToLocalFileTransformer
import br.com.projetoia.app.data.ai.transformers.DocumentAsPromptTransformer
import br.com.projetoia.app.data.ai.transformers.InputMessageTransformer
import br.com.projetoia.app.data.ai.transformers.OcrTransformer
import br.com.projetoia.app.data.ai.transformers.collectInjections
import br.com.projetoia.app.data.ai.transformers.OutputMessageTransformer
import br.com.projetoia.app.data.ai.transformers.PlaceholderTransformer
import br.com.projetoia.app.data.ai.transformers.PromptInjectionTransformer
import br.com.projetoia.app.data.ai.transformers.RegexOutputTransformer
import br.com.projetoia.app.data.ai.transformers.TemplateTransformer
import br.com.projetoia.app.data.ai.transformers.ThinkTagTransformer
import br.com.projetoia.app.data.ai.transformers.TimeReminderTransformer
import br.com.projetoia.app.data.ai.transformers.WorkspaceReminderTransformer
import br.com.projetoia.app.data.ai.transformers.onGenerationFinish
import br.com.projetoia.app.data.ai.transformers.transformThinkTags
import br.com.projetoia.app.data.ai.transformers.transforms
import br.com.projetoia.app.data.ai.transformers.visualTransforms
import br.com.projetoia.app.data.datastore.DEFAULT_STARTER_MODEL_ID
import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.data.datastore.findModelById
import br.com.projetoia.app.data.datastore.findProvider
import br.com.projetoia.app.data.files.FileFolders
import br.com.projetoia.app.data.model.Assistant
import br.com.projetoia.app.data.model.Conversation
import br.com.projetoia.app.data.model.MemoryFile
import br.com.projetoia.app.data.model.getAssistantOf
import br.com.projetoia.app.data.model.getChatModelOf
import br.com.projetoia.app.data.repository.MemoryRepository
import br.com.projetoia.app.data.repository.WorkspaceRepository
import br.com.projetoia.app.data.repository.memoryId
import java.io.File
import kotlin.time.Clock
import kotlin.uuid.Uuid

private const val TAG = "ChatRequestFactory"

/**
 * 一轮对话的请求上下文，按会话固定的配置解析一次。
 *
 * 正常对话和压缩用同一份上下文组装请求，系统提示词、工具定义、参数和 sessionId 都相同，
 * 压缩请求的前缀才能和上一轮对话一致，命中提示词缓存。
 */
class ChatTurnContext(
    val settings: Settings,
    val assistant: Assistant,
    val model: Model,
    val providerSetting: ProviderSetting,
    val conversationId: Uuid,
    val conversationSystemPrompt: String?,
    val workspaceCwd: String?,
    val memories: List<MemoryFile>,
    val tools: List<Tool>,
    val programmingMode: Boolean = false,
    val programmingAutoApprove: Boolean = false,
    val openCode: Boolean = false,
    /** Proven minimum context window estimated for this turn (input with margin + reserved output). */
    val requiredContextTokens: Int = 0,
    val needsTools: Boolean = false,
    val needsVision: Boolean = false,
) {
    /** Ranked chat routes computed once for this turn (preserving exploration/hysteresis consistency). */
    internal var automaticChatRoutes: List<FreeRoute> = emptyList()

    /**
     * Why every automatic chat route was blocked this turn, when the pool
     * was empty. Kept so a failure (e.g. HTTP 429) can explain itself in
     * plain language instead of showing a raw provider error.
     */
    internal var automaticPoolBlockedReasons: List<RouteBlockReason> = emptyList()
    internal var automaticPoolWasEmpty: Boolean = false

    /**
     * The manually selected model as visible last attempt after the
     * automatic pool exhausts (chat only, never pinned/programming).
     */
    internal var manualFallbackRoute: FreeRoute? = null
}

/** 把会话变成发给模型的请求：系统提示词、上下文裁剪、输入输出转换都在这里 */
class ChatRequestFactory(
    private val context: Context,
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder,
    private val chatToolFactory: ChatToolFactory,
    private val memoryRepository: MemoryRepository,
    templateTransformer: TemplateTransformer,
    private val workspaceRepository: WorkspaceRepository,
    private val routingObserver: RoutingObserver,
    private val inferenceLimiter: InferenceActivityLimiter = InferenceActivityLimiter(),
) {
    private val inputTransformers: List<InputMessageTransformer> = listOf(
        TimeReminderTransformer,
        PromptInjectionTransformer,
        PlaceholderTransformer,
        DocumentAsPromptTransformer,
        OcrTransformer,
        templateTransformer,
        WorkspaceReminderTransformer(workspaceRepository),
    )

    private val outputTransformers: List<OutputMessageTransformer> = listOf(
        ThinkTagTransformer,
        Base64ImageToLocalFileTransformer,
        RegexOutputTransformer,
    )

    /** 解析本轮的助手、模型、记忆和工具；MCP 服务名不合法时抛出 InvalidMcpServerNamesException */
    /**
     * [manualApprovalOnly] is set for messages that came from voice mode: a misheard sentence must never run a
     * command or change a file without a tap on the approval card, even if the conversation auto-approves.
     */
    suspend fun createContext(
        settings: Settings,
        conversation: Conversation,
        manualApprovalOnly: Boolean = false,
    ): ChatTurnContext {
        // 模型、思考级别、搜索、工具等以会话上固定的配置为准
        val programming = conversation.config?.programmingMode == true
        val openCode = conversation.programmingOpenCodeEnabled
        val autoApprove = conversation.programmingAutoApprovalEnabled && !manualApprovalOnly
        val assistant = settings.getAssistantOf(conversation).let { if (programming) it.forProgramming() else it }
        if (programming) {
            val workspace = assistant.workspaceId?.let { workspaceRepository.getById(it.toString()) }
            check(workspace != null && !workspace.isSsh() && workspace.shellStatus == "READY") {
                context.getString(R.string.programming_environment_required)
            }
            check(me.rerere.workspace.ProgrammingEnvironment.isReady(workspaceRepository.executeCommand(
                workspace.id,
                me.rerere.workspace.ProgrammingEnvironment.checkCommand,
                timeoutMillis = 15_000L,
            ))) { context.getString(R.string.programming_environment_required) }
        }
        val task = conversation.currentMessages.lastOrNull {
            it.role == me.rerere.ai.core.MessageRole.USER
        }?.toText().orEmpty()
        val selectedModel = settings.getChatModelOf(conversation)
        val needsVision = !openCode && conversation.currentMessages.any { message ->
            message.parts.any { it is me.rerere.ai.ui.UIMessagePart.Image }
        }
        // Every source ChatToolFactory turns into declared tools counts:
        // memory, web search and skills included, not only workspace/MCP/local.
        val needsTools = chatTurnNeedsTools(
            enableMemory = assistant.enableMemory,
            enableWebSearch = assistant.enableWebSearch,
            localToolCount = assistant.localTools.size,
            enableRecentChatsReference = assistant.enableRecentChatsReference,
            hasWorkspace = assistant.workspaceId != null,
            enabledSkillCount = assistant.enabledSkills.size,
            mcpServerCount = assistant.mcpServers.size,
        )
        val memories = if (assistant.enableMemory) {
            memoryRepository.getFiles(assistant.memoryId)
        } else {
            emptyList()
        }
        // Estimated input for ranking: limited history (attachments included)
        // + effective system prompt + memory prompt + programming prompt +
        // tool-definition/injection allowances, chars/4 with safety margin,
        // plus the reserved output. Automatic ranking receives this as a
        // proven minimum: a known window that does not fit is blocked and an
        // unknown window never wins (Phase 0); pin/manual never ranks.
        val effectiveSystemPrompt =
            if (assistant.allowConversationSystemPrompt && !conversation.customSystemPrompt.isNullOrBlank()) {
                conversation.customSystemPrompt
            } else {
                assistant.systemPrompt
            }
        val systemChars = effectiveSystemPrompt.length +
            (if (assistant.enableMemory) buildMemoryPrompt(memories).length else 0) +
            (if (programming) programmingSystemPrompt(autoApprove).length else 0)
        // Measure the real lorebook/mode-injection content that will be
        // injected for this turn, not a flat per-injection allowance.
        val injectionContentChars = collectInjections(
            messages = conversation.currentMessages.limitContext(assistant.contextMessageLimit),
            assistant = assistant,
            modeInjections = settings.modeInjections,
            lorebooks = settings.lorebooks,
        ).sumOf { it.content.length.toLong() }
        val rawInputTokens = estimateMessageTokensRaw(
            conversation.currentMessages.limitContext(assistant.contextMessageLimit),
        ) + (systemChars + 3L) / 4L + estimatedToolAndInjectionAllowanceTokens(
            enableMemory = assistant.enableMemory,
            enableWebSearch = assistant.enableWebSearch,
            localToolCount = assistant.localTools.size,
            enableRecentChatsReference = assistant.enableRecentChatsReference,
            hasWorkspace = assistant.workspaceId != null,
            enabledSkillCount = assistant.enabledSkills.size,
            mcpServerCount = assistant.mcpServers.size,
            promptInjectionCount = assistant.modeInjectionIds.size + assistant.lorebookIds.size,
            promptInjectionContentChars = injectionContentChars,
        )
        val requiredContext = requiredContextTokens(
            rawInputTokens,
            assistant.maxTokens ?: DEFAULT_RESERVED_OUTPUT_TOKENS,
        )
        val selectionMode = settings.freeRouter.selectionMode
        val preferredModelId = when (selectionMode) {
            ModelSelectionMode.AUTO -> null
            ModelSelectionMode.PREFERRED, ModelSelectionMode.PINNED -> selectedModel?.id
        }
        val isNewConversation = conversation.currentMessages.none {
            it.role == me.rerere.ai.core.MessageRole.ASSISTANT
        }
        val lastConversationModelId = conversation.currentMessages.lastOrNull {
            it.role == me.rerere.ai.core.MessageRole.ASSISTANT
        }?.modelId
        val chatRanking = if (!programming && settings.freeRouter.enabled && selectionMode != ModelSelectionMode.PINNED) {
            settings.rankChatRoutes(
                ChatRankingRequest(
                    task = task,
                    messages = conversation.currentMessages,
                    preferredModelId = preferredModelId,
                    selectionMode = selectionMode,
                    lastConversationModelId = lastConversationModelId,
                    isNewConversation = isNewConversation,
                    requireVision = needsVision,
                    requireTools = needsTools,
                    minContextTokens = requiredContext,
                ),
            )
        } else {
            null
        }
        val rankedChatRoutes = chatRanking?.routes ?: emptyList()
        val automatic = if ((settings.freeRouter.enabled || programming) &&
            (programming || selectionMode != ModelSelectionMode.PINNED)
        ) {
            if (programming) {
                settings.programmingRoutes(task, preferredModelId, requiredContextTokens = requiredContext)
                    .filter { selectionMode != ModelSelectionMode.PINNED || it.model.id == selectedModel?.id }
                    .firstOrNull {
                        (!needsVision || me.rerere.ai.provider.Modality.IMAGE in it.model.inputModalities) &&
                            (!needsTools || me.rerere.ai.provider.ModelAbility.TOOL in it.model.abilities || it.toolsVerified)
                    }?.model
            } else {
                rankedChatRoutes.firstOrNull()?.model
            }
        } else {
            null
        }
        // Programming has no starter: an empty pool is a visible error.
        // Chat must reach the starter/selected fallback below instead of
        // dying here with a dry router-empty error.
        if (programming && automatic == null) {
            error(context.getString(R.string.programming_route_required))
        }
        val selectedProvider = selectedModel?.findProvider(settings.providers)
        val selectedUsable = selectedModel != null && selectedProvider != null && selectedProvider.enabled &&
            when (selectedProvider) {
                is ProviderSetting.ApiKey -> selectedProvider.apiKey.isNotBlank() || isKeylessAnonymousProvider(selectedProvider)
                is ProviderSetting.Account -> selectedProvider.credential != null
            }
        // A pinned model is never silently replaced by the starter or another route.
        // The keyless switch also closes this lane: with starters off, the
        // starter never re-enters Automatic through the fallback door.
        val starterFallback = if (!programming && !selectedUsable &&
            selectionMode != ModelSelectionMode.PINNED
        ) {
            settings.findModelById(DEFAULT_STARTER_MODEL_ID)
                ?.takeIf { starter ->
                    val starterProvider = starter.findProvider(settings.providers)
                    starterProvider?.enabled == true &&
                        settings.keylessStartersAllowed(starterProvider)
                }
        } else {
            null
        }
        val model = automatic ?: (if (selectedUsable) selectedModel else null) ?: starterFallback ?: selectedModel
            ?: throw IllegalStateException("No chat model selected")
        if (selectionMode == ModelSelectionMode.PINNED && !selectedUsable) {
            error(context.getString(R.string.projeto_router_empty))
        }
        // Clean install selects the keyless starter by default, which is not
        // an explicit pin: with the keyless switch off and no automatic
        // route, fail visibly instead of running the starter directly.
        if (!programming && settings.freeRouter.enabled &&
            selectionMode != ModelSelectionMode.PINNED && automatic == null &&
            !settings.keylessStartersAllowed(model.findProvider(settings.providers))
        ) {
            error(
                context.getString(
                    if (settings.keylessNoticePending()) {
                        R.string.ren_keyless_notice_pending_error
                    } else {
                        R.string.projeto_router_empty
                    },
                ),
            )
        }
        val fullProvider = model.findProvider(settings.providers) ?: error("Provider not found")
        // Manual/pinned execution uses one explicit credential copy, never
        // the multi-key field. A pinned (or router-off manual) chat model
        // is the user's explicit choice and runs even without provider
        // trust (unknown cost is warned at selection time); inside
        // Automatic the gate below stops an empty-pool turn instead.
        // Programming fails closed without Programming trust, and the
        // model is never silently swapped either way.
        val provider = settings.explicitProviderCopy(
            fullProvider,
            model,
            if (programming) ConsentScope.PROGRAMMING else ConsentScope.CHAT,
            requireConsent = programming,
        ) ?: error(context.getString(R.string.projeto_router_no_consent))
        // Visible manual fallback: in Automatic mode the manually selected
        // usable model is the last attempt after the pool exhausts — but
        // only when it is confirmed-free or covered by current trust
        // sufficient for its cost, and never when user-excluded. It is
        // automatic spending, so paid/unknown-untrusted cost does not ride
        // in on an old manual selection; revoking trust disarms it.
        // Pinned never swaps and Programming never falls back to manual.
        val manualFallbackRoute = if (
            !programming && settings.freeRouter.enabled &&
            selectionMode != ModelSelectionMode.PINNED
        ) {
            val manualModel = if (selectedUsable) selectedModel else starterFallback
            val manualFullProvider = manualModel?.findProvider(settings.providers)
            val contextFits = manualModel?.contextLength?.let { it >= requiredContext } ?: true
            // Keyless switch off: a keyless selected/starter model never
            // re-enters Automatic as the last attempt. Pin never reaches
            // here (excluded above) and keeps running explicitly.
            if (manualModel != null && manualFullProvider != null && contextFits &&
                settings.keylessStartersAllowed(manualFullProvider) &&
                rankedChatRoutes.none { it.model.id == manualModel.id }
            ) {
                settings.explicitProviderCopy(
                    manualFullProvider, manualModel, ConsentScope.CHAT, requireConsent = false,
                )?.takeIf { credentialCopy ->
                    settings.isManualFallbackAllowed(
                        manualFullProvider,
                        credentialCopy.resolvedCredentials().singleOrNull()?.credentialId.orEmpty(),
                        manualModel,
                    )
                }?.let { credentialCopy ->
                    FreeRoute(
                        provider = credentialCopy,
                        model = manualModel,
                        toolsVerified =
                            settings.modelCheck(credentialCopy, manualModel)?.toolsVerified == true,
                        credentialId = credentialCopy.resolvedCredentials()
                            .singleOrNull()?.credentialId.orEmpty(),
                        selectionReason = AutoSelectionReason.MANUAL_FALLBACK,
                        contextTier = 3,
                        isManualFallback = true,
                    )
                }
            } else {
                null
            }
        } else {
            null
        }
        // R1: Automatic with an empty pool and no allowed manual fallback
        // fails visibly here. The selected model (paid, unknown without
        // current trust, or user-excluded) never runs directly outside
        // the cost policy; an explicit pin above already proceeded.
        if (!programming && !settings.automaticChatTurnMayProceed(
                selectionMode = selectionMode,
                automaticPoolEmpty = automatic == null,
                manualFallbackAvailable = manualFallbackRoute != null,
            )
        ) {
            error(context.getString(R.string.projeto_router_empty))
        }
        return ChatTurnContext(
            settings = settings,
            assistant = assistant,
            model = model,
            providerSetting = provider,
            conversationId = conversation.id,
            conversationSystemPrompt = conversation.customSystemPrompt,
            workspaceCwd = conversation.workspaceCwd,
            memories = memories,
            tools = if (openCode) emptyList() else chatToolFactory.createTools(
                settings = settings,
                assistant = assistant,
                model = model,
                workspaceCwd = conversation.workspaceCwd,
                programmingMode = programming,
                programmingAutoApprove = autoApprove,
            ),
            programmingMode = programming,
            programmingAutoApprove = autoApprove,
            openCode = openCode,
            requiredContextTokens = requiredContext,
            needsTools = needsTools,
            needsVision = needsVision,
        ).apply {
            automaticChatRoutes = rankedChatRoutes
            automaticPoolWasEmpty = chatRanking != null && rankedChatRoutes.isEmpty()
            automaticPoolBlockedReasons = chatRanking?.blocked?.map { it.reason } ?: emptyList()
            this.manualFallbackRoute = manualFallbackRoute
        }
    }

    /**
     * 本轮交给 runAgent 的请求和钩子。[messages] 的最后一条是助手消息时从它继续，否则新建一条助手消息。
     * [processingStatus] 用来显示 OCR 这类输入转换的进度。
     */
    fun createAgent(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        processingStatus: MutableStateFlow<String?>,
    ): Pair<AgentRequest, AgentHooks> {
        val usageTag = UsageTag(UsageSource.CHAT, turn.assistant.id, turn.conversationId)
        val selectionMode = turn.settings.freeRouter.selectionMode
        val router = if ((turn.settings.freeRouter.enabled || turn.programmingMode) &&
            (turn.programmingMode || selectionMode != ModelSelectionMode.PINNED)
        ) {
            // Re-ranking here must keep the turn's proven context minimum
            // (grown by the actual messages/tool definitions when larger).
            val agentRequiredContext = maxOf(
                turn.requiredContextTokens,
                requiredContextTokens(
                    estimateMessageTokensRaw(messages) + estimateToolDefinitionTokensRaw(turn.tools) +
                        estimateToolSystemPromptTokensRaw(turn.tools, turn.model, messages),
                    turn.assistant.maxTokens ?: DEFAULT_RESERVED_OUTPUT_TOKENS,
                ),
            )
            val automaticCandidates = if (turn.programmingMode) {
                turn.settings.programmingRoutes(
                    messages.lastOrNull { it.role == me.rerere.ai.core.MessageRole.USER }?.toText().orEmpty(),
                    if (selectionMode == ModelSelectionMode.AUTO) null else turn.model.id,
                    requiredContextTokens = agentRequiredContext,
                )
            } else if (turn.automaticChatRoutes.isNotEmpty()) {
                // Normal path: real tool definitions/system prompts may have
                // grown the requirement past the ranking estimate, so the
                // ranked pool is re-filtered, never trusted as-is. If that
                // empties it, re-rank with the real requirement (which may
                // yield the labelled unknown last resort).
                filterChatRoutesForRequiredContext(turn.automaticChatRoutes, agentRequiredContext)
                    .ifEmpty {
                        turn.settings.automaticRoutes(
                            messages.lastOrNull { it.role == me.rerere.ai.core.MessageRole.USER }?.toText().orEmpty(),
                            if (selectionMode == ModelSelectionMode.AUTO) null else turn.model.id,
                            minContextTokens = agentRequiredContext,
                            requireTools = turn.needsTools,
                            requireVision = turn.needsVision,
                            messages = messages,
                        )
                    }
            } else {
                turn.settings.automaticRoutes(
                    messages.lastOrNull { it.role == me.rerere.ai.core.MessageRole.USER }?.toText().orEmpty(),
                    if (selectionMode == ModelSelectionMode.AUTO) null else turn.model.id,
                    minContextTokens = agentRequiredContext,
                    requireTools = turn.needsTools,
                    requireVision = turn.needsVision,
                    messages = messages,
                )
            }.filter { selectionMode != ModelSelectionMode.PINNED || it.model.id == turn.model.id }
            val manualFallback = turn.manualFallbackRoute?.takeIf { manual ->
                !turn.programmingMode && automaticCandidates.none { it.model.id == manual.model.id }
            }
            val candidates = if (manualFallback != null) {
                automaticCandidates + manualFallback
            } else {
                automaticCandidates
            }
            // R1: no direct-run lane inside Automatic. With a manual
            // fallback the router runs it as the visible last attempt;
            // with no candidate at all the empty router fails visibly
            // instead of running turn.providerSetting/model outside the
            // cost policy (createContext already errors on that turn).
            FreeRoutingProvider(
                { setting -> usageRecorder.wrap(providerManager.getProviderByType(setting), usageTag) },
                candidates,
                processingStatus,
                allowed = if (turn.programmingMode) ::isProgrammingRouteAllowed else ::isAutomaticRouteCandidate,
                observe = routingObserver::record,
                mode = if (turn.programmingMode) TelemetryMode.PROGRAMMING else TelemetryMode.CHAT,
                inferenceLimiter = inferenceLimiter,
                statusFormatter = { route, reason -> context.formatAutoRouteStatus(route, reason) },
                requiredContextTokens = agentRequiredContext,
            )
        } else {
            null
        }
        val request = AgentRequest(
            provider = router ?: InferenceTrackingProvider(
                usageRecorder.wrap(
                    providerManager.getProviderByType(turn.providerSetting),
                    usageTag,
                ),
                inferenceLimiter,
            ),
            providerSetting = turn.providerSetting,
            messages = messages,
            tools = turn.tools,
            stream = turn.assistant.streamOutput,
            retry = if (router != null) RetryPolicy.NONE else turn.settings.retryPolicy(),
            maxSteps = if (turn.programmingMode) 24 else 256,
        )
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>): StepRequest {
                Log.i(TAG, "prepareStep: ${turn.model.id}")
                return buildStep(turn, messages, processingStatus)
            }

            override suspend fun previewStep(message: UIMessage, newPartsFrom: Int) =
                message.copy(modelId = router?.activeModelId ?: message.modelId).transformNewParts(newPartsFrom) {
                    it.visualTransforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                }

            override suspend fun finishStep(message: UIMessage, newPartsFrom: Int) =
                message.copy(modelId = router?.activeModelId ?: message.modelId).transformNewParts(newPartsFrom) {
                    it.transforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                        .visualTransforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                        .onGenerationFinish(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                }
        }
        return request to hooks
    }

    /**
     * 生成压缩摘要。
     *
     * 请求按正常对话组装（系统提示词、工具定义、参数和 sessionId 都相同），只在末尾追加压缩指令，
     * 前缀与上一轮对话一致，可以命中提示词缓存，模型也能看到工具调用和结果。
     * 工具定义必须保留：它属于请求前缀，去掉或改动 tool_choice 都会让缓存失效。
     */
    suspend fun generateCompressionSummary(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        compressPrompt: String,
    ): String {
        val (requestMessages, params) = buildStep(turn, messages)
        // Rank with the real context to compress (system + history +
        // attachments + instruction + tool definitions), not as a
        // context-free SIMPLE request: routes that cannot fit the whole
        // request, or whose window is unknown, are blocked. A chat pin
        // stays explicit/manual below and never ranks; a programming pin
        // that does not fit fails visibly instead of swapping silently.
        val compressionRequiredContext = compressionRequiredContextTokens(
            requestMessages = requestMessages,
            compressPrompt = compressPrompt,
            tools = turn.tools,
        )
        val compressionNeedsVision = requestMessages.any { message ->
            message.parts.any { it is me.rerere.ai.ui.UIMessagePart.Image }
        }
        // 压缩指令不经过输入转换器，模板转换器会把其中的花括号当成模板语法
        val result = withRetry(
            policy = turn.settings.retryPolicy(),
            onRetry = { Log.w(TAG, "Compression request failed, retrying in ${it.delay}", it.cause) },
        ) {
            (if (turn.programmingMode || (turn.settings.freeRouter.enabled &&
                turn.settings.freeRouter.selectionMode != ModelSelectionMode.PINNED)
            ) {
                FreeRoutingProvider(
                    { setting ->
                        usageRecorder.wrap(
                            providerManager.getProviderByType(setting),
                            UsageTag(UsageSource.COMPRESSION, turn.assistant.id, turn.conversationId)
                        )
                    },
                    (if (turn.programmingMode) {
                        turn.settings.programmingRoutes(
                            preferredModelId = turn.model.id,
                            requiredContextTokens = compressionRequiredContext,
                        )
                    } else {
                        turn.settings.automaticRoutes(
                            task = "",
                            preferredModelId = turn.model.id,
                            minContextTokens = compressionRequiredContext,
                            requireTools = turn.tools.isNotEmpty(),
                            requireVision = compressionNeedsVision,
                            messages = requestMessages,
                            // Long history never goes to an unknown/small
                            // keyless window as a last resort.
                            allowUnknownContextLastResort = false,
                        )
                    }).filter {
                        turn.settings.freeRouter.selectionMode != ModelSelectionMode.PINNED ||
                            it.model.id == turn.model.id
                    },
                    MutableStateFlow(null),
                    allowed = if (turn.programmingMode) ::isProgrammingRouteAllowed else ::isAutomaticRouteCandidate,
                    observe = routingObserver::record,
                    mode = if (turn.programmingMode) TelemetryMode.PROGRAMMING else TelemetryMode.CHAT,
                    inferenceLimiter = inferenceLimiter,
                    requiredContextTokens = compressionRequiredContext,
                )
            } else {
                InferenceTrackingProvider(
                    usageRecorder.wrap(
                        providerManager.getProviderByType(turn.providerSetting),
                        UsageTag(UsageSource.COMPRESSION, turn.assistant.id, turn.conversationId),
                    ),
                    inferenceLimiter,
                )
            }).generateText(
                providerSetting = turn.providerSetting,
                messages = requestMessages + UIMessage.user(compressPrompt),
                // 助手的输出上限是给聊天回复定的，结构化摘要写不完会被截断；max_tokens 不属于请求前缀，改了不影响缓存
                params = params.copy(maxTokens = null),
            )
        }
        val summary = result.message.compressionSummaryOrNull()
            ?: error(context.getString(R.string.chat_page_compress_tool_call_response))
        return summary.ifBlank { error("Failed to generate compressed summary") }
    }

    /** 一步请求实际发出的消息和参数；正常对话和压缩共用，二者的请求前缀必须一致才能命中提示词缓存 */
    private suspend fun buildStep(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
    ): StepRequest {
        val assistant = turn.assistant
        val requestMessages = buildList {
            val system = buildString {
                val effectiveSystemPrompt =
                    if (assistant.allowConversationSystemPrompt && !turn.conversationSystemPrompt.isNullOrBlank()) {
                        turn.conversationSystemPrompt
                    } else {
                        assistant.systemPrompt
                    }
                if (effectiveSystemPrompt.isNotBlank()) {
                    append(effectiveSystemPrompt)
                }
                if (turn.programmingMode) {
                    appendLine()
                    append(if (turn.openCode) programmingSystemPrompt(turn.programmingAutoApprove)
                        .replace("Use as ferramentas workspace_*", "Use suas ferramentas nativas read, write, edit, bash, glob e grep")
                        else programmingSystemPrompt(turn.programmingAutoApprove))
                }

                // 记忆
                if (assistant.enableMemory) {
                    appendLine()
                    append(buildMemoryPrompt(turn.memories))
                }
                // 工具prompt
                turn.tools.forEach { tool ->
                    appendLine()
                    append(tool.systemPrompt(turn.model, messages))
                }
            }
            if (system.isNotBlank()) {
                add(UIMessage.system(prompt = system).copy(isSynthetic = true))
            }
            val limited = messages.limitContext(assistant.contextMessageLimit)
            val attachments = if (turn.programmingMode) {
                withContext(Dispatchers.IO) {
                    try {
                        programmingVideoAttachments(limited, File(context.filesDir, FileFolders.UPLOAD), enabled = true, shellToolName = if (turn.openCode) "bash" else "workspace_shell")
                    } catch (_: UnavailableProgrammingVideo) {
                        error(context.getString(R.string.chat_input_video_missing))
                    }
                }
            } else {
                limited
            }
            addAll(attachments)
        }.transforms(
            transformers = if (turn.programmingMode) inputTransformers.filterNot { it === OcrTransformer } else inputTransformers,
            context = context,
            model = turn.model,
            assistant = assistant,
            settings = turn.settings,
            processingStatus = processingStatus,
            workspaceCwd = turn.workspaceCwd,
        )
        val params = TextGenerationParams(
            model = turn.model,
            temperature = assistant.temperature,
            topP = assistant.topP,
            maxTokens = assistant.maxTokens,
            tools = turn.tools,
            reasoningLevel = assistant.reasoningLevel,
            customHeaders = buildList {
                addAll(assistant.customHeaders)
                addAll(turn.model.customHeaders)
            },
            customBody = buildList {
                addAll(assistant.customBodies)
                addAll(turn.model.customBodies)
            },
            sessionId = turn.conversationId.toString(),
        )
        return StepRequest(requestMessages, params)
    }

    /** History for an external agent (OpenCode): attachments as local paths, workspace tool names as native ones. */
    suspend fun prepareAgentHistory(turn: ChatTurnContext, history: List<UIMessage>, status: MutableStateFlow<String?>): List<UIMessage> {
        val upload = File(context.filesDir, FileFolders.UPLOAD).canonicalFile
        fun reference(url: String): UIMessagePart.Text {
            val file = runCatching { File(java.net.URI(url)).canonicalFile }.getOrNull()
            check(file != null && file.parentFile == upload && file.isFile && file.length() > 0) { "Anexo local indisponível" }
            return UIMessagePart.Text("Arquivo local disponível em ${kotlinx.serialization.json.Json.encodeToString("/upload/${file.name}")}. Inspecione com suas ferramentas nativas. Preserve o original e grave resultados em /workspace.")
        }
        return buildStep(turn, history, status).messages.map { message ->
            message.copy(parts = message.parts.map { part ->
                when (part) {
                    is UIMessagePart.Image -> reference(part.url)
                    is UIMessagePart.Audio -> reference(part.url)
                    is UIMessagePart.Video -> reference(part.url)
                    is UIMessagePart.Document -> reference(part.url)
                    is UIMessagePart.Text -> if (message.role == me.rerere.ai.core.MessageRole.SYSTEM) part.copy(text = part.text
                        .replace("workspace_read_file", "Read").replace("workspace_write_file", "Write")
                        .replace("workspace_edit_file", "Edit").replace("workspace_shell", "Bash")) else part
                    else -> part
                }
            })
        }
    }
}

/**
 * 取出压缩请求回复里的摘要正文。
 *
 * 指令要求不调用工具，模型仍可能发起调用。这时附带的文本只是"我先看看文件"之类的说明，
 * 当成摘要保存会让之后的请求丢掉全部历史，所以返回 null 交给调用方报错。
 * 压缩请求不经过输出转换器，正文开头的 <think> 思考内容也要在这里剥掉，否则会存进摘要。
 */
internal fun UIMessage.compressionSummaryOrNull(): String? {
    if (getTools().isNotEmpty()) return null
    return listOf(this)
        .transformThinkTags(now = Clock.System.now(), generationFinished = true)
        .single()
        .toText()
        .trim()
}

/**
 * 输出转换只处理这一步新生成的 part：之前步骤的内容已经处理过，再处理一遍会让正则这类改写叠加，
 * 也能让每一步开头的 <think> 都被识别出来。
 */
internal suspend fun UIMessage.transformNewParts(
    newPartsFrom: Int,
    transform: suspend (List<UIMessage>) -> List<UIMessage>,
): UIMessage {
    val transformed = transform(listOf(copy(parts = parts.drop(newPartsFrom)))).single()
    return transformed.copy(parts = parts.take(newPartsFrom) + transformed.parts)
}

/** 标题、建议、记忆整理这类后台请求的参数：只带模型自己的自定义请求头和请求体 */
internal fun backgroundTextGenerationParams(
    model: Model,
    sessionId: Uuid,
    reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
): TextGenerationParams = TextGenerationParams(
    model = model,
    reasoningLevel = reasoningLevel,
    customHeaders = model.customHeaders,
    customBody = model.customBodies,
    sessionId = sessionId.toString(),
)

internal fun Settings.retryPolicy() =
    if (networkSetting.enableAutoRetry) RetryPolicy.NETWORK else RetryPolicy.NONE
