package br.com.projetoia.app.data.datastore

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.ProviderSetting
import me.rerere.asr.ASRProviderSetting
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import br.com.projetoia.app.data.ai.mcp.McpServerConfig
import br.com.projetoia.app.data.ai.prompts.DEFAULT_OCR_PROMPT
import br.com.projetoia.app.data.ai.prompts.DEFAULT_SUGGESTION_PROMPT
import br.com.projetoia.app.data.ai.prompts.DEFAULT_TITLE_PROMPT
import br.com.projetoia.app.data.ai.prompts.DEFAULT_TRANSLATION_PROMPT
import br.com.projetoia.app.data.model.Assistant
import br.com.projetoia.app.data.model.Avatar
import br.com.projetoia.app.data.model.Lorebook
import br.com.projetoia.app.data.model.PromptInjection
import br.com.projetoia.app.data.model.QuickMessage
import br.com.projetoia.app.data.model.Tag
import br.com.projetoia.app.data.sync.s3.S3Config
import br.com.projetoia.app.ui.theme.CustomTheme
import br.com.projetoia.app.ui.theme.PresetThemes
import me.rerere.search.SearchCommonOptions
import me.rerere.search.SearchServiceOptions
import me.rerere.tts.provider.TTSProviderSetting
import kotlin.uuid.Uuid

@Serializable
data class Settings(
    @Transient
    val init: Boolean = false,
    val dynamicColor: Boolean = false,
    val themeId: String = "projeto",
    val customThemes: List<CustomTheme> = emptyList(),
    val developerMode: Boolean = false,
    val displaySetting: DisplaySetting = DisplaySetting(),
    val networkSetting: NetworkSetting = NetworkSetting(),
    val favoriteModels: List<Uuid> = emptyList(),
    val chatModelId: Uuid = Uuid.random(),
    val fastModelId: Uuid = Uuid.random(),
    val fastModelReasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
    // 记忆整理用的模型，没设置时用快速模型
    val memoryModelId: Uuid? = null,
    val memoryModelReasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
    val imageGenerationModelId: Uuid = Uuid.random(),
    val enableAutoTitle: Boolean = false,
    val titlePrompt: String = DEFAULT_TITLE_PROMPT,
    val translateModeId: Uuid = Uuid.random(),
    val translatePrompt: String = DEFAULT_TRANSLATION_PROMPT,
    val translateThinkingBudget: Int = 0,
    // 翻译页的目标语言，存 BCP 47 语言标签
    val translateTargetLanguage: String = "pt-BR",
    val enableSuggestion: Boolean = false,
    val suggestionPrompt: String = DEFAULT_SUGGESTION_PROMPT,
    val ocrModelId: Uuid = Uuid.random(),
    val ocrPrompt: String = DEFAULT_OCR_PROMPT,
    val assistantId: Uuid = DEFAULT_ASSISTANT_ID,
    val providers: List<ProviderSetting> = DEFAULT_PROVIDERS,
    val freeRouter: FreeRouterSettings = FreeRouterSettings(),
    val assistants: List<Assistant> = DEFAULT_ASSISTANTS,
    val assistantTags: List<Tag> = emptyList(),
    val searchServices: List<SearchServiceOptions> = listOf(SearchServiceOptions.DEFAULT),
    val searchCommonOptions: SearchCommonOptions = SearchCommonOptions(),
    val searchServiceSelected: Int = 0,
    val mcpServers: List<McpServerConfig> = emptyList(),
    val webDavConfig: WebDavConfig = WebDavConfig(),
    val s3Config: S3Config = S3Config(),
    // RemoteFileStore 上传临时素材用的桶，和备份的 s3Config 互不影响；items 字段在这里不使用
    val uploadS3Config: S3Config = S3Config(),
    val mediaGenerationProviders: List<MediaGenerationProviderSetting> = emptyList(),
    val ttsProviders: List<TTSProviderSetting> = DEFAULT_TTS_PROVIDERS,
    val selectedTTSProviderId: Uuid = DEFAULT_SYSTEM_TTS_ID,
    val defaultTTSPlaybackSpeed: Float = 1.0f,
    val asrProviders: List<ASRProviderSetting> = emptyList(),
    val selectedASRProviderId: Uuid? = null,
    val modeInjections: List<PromptInjection.ModeInjection> = DEFAULT_MODE_INJECTIONS,
    val lorebooks: List<Lorebook> = emptyList(),
    val quickMessages: List<QuickMessage> = emptyList(),
    val webServerEnabled: Boolean = false,
    val webServerPort: Int = 8080,
    val webServerJwtEnabled: Boolean = true,
    val webServerAccessPassword: String = "",
    val webServerLocalhostOnly: Boolean = true,
    val backupReminderConfig: BackupReminderConfig = BackupReminderConfig(),
) {
    companion object {
        // 构造一个用于初始化的settings, 但它不能用于保存，防止使用初始值存储
        fun dummy() = Settings(init = true)
    }
}

@Serializable
data class NetworkSetting(
    val userAgent: String = "",
    val proxyUrl: String = "",
    val proxyUsername: String = "",
    val proxyPassword: String = "",
    val enableAutoRetry: Boolean = true,
)

@Serializable
enum class ChatFontFamily {
    @SerialName("default")
    DEFAULT,

    @SerialName("serif")
    SERIF,

    @SerialName("monospace")
    MONOSPACE,

    @SerialName("custom")
    CUSTOM,
}

@Serializable
enum class BackgroundEffectType {
    @SerialName("blur")
    BLUR,

    @SerialName("glass")
    GLASS,
}

@Serializable
enum class ConversationSortOrder {
    @SerialName("update_time")
    UPDATE_TIME,

    @SerialName("create_time")
    CREATE_TIME,
}

@Serializable
data class DisplaySetting(
    val userAvatar: Avatar = Avatar.Dummy,
    val userNickname: String = "",
    val showUserAvatar: Boolean = false,
    val showAssistantBubble: Boolean = false,
    val bubbleOpacity: Float = 1.0f,
    val showModelIcon: Boolean = false,
    val showModelName: Boolean = false,
    val showDateTimeInMessage: Boolean = false,
    val showTokenUsage: Boolean = true,
    val showThinkingContent: Boolean = true,
    val autoCloseThinking: Boolean = true,
    val updateCheckDisabledUntilEpochMillis: Long = 0L,
    val showMessageJumper: Boolean = true,
    val messageJumperOnLeft: Boolean = false,
    val fontSizeRatio: Float = 1.0f,
    val enableMessageGenerationHapticEffect: Boolean = false,
    val skipCropImage: Boolean = true,
    val enableNotificationOnMessageGeneration: Boolean = false,
    val enableLiveUpdateNotification: Boolean = false,
    val enableFloatingChatWindow: Boolean = false,
    val codeBlockAutoWrap: Boolean = false,
    val codeBlockAutoCollapse: Boolean = false,
    val showLineNumbers: Boolean = false,
    val ttsOnlyReadQuoted: Boolean = false,
    val ttsOnlyReadOutsideBrackets: Boolean = false,
    val autoPlayTTSAfterGeneration: Boolean = false,
    val voiceModeListenWhileReplying: Boolean = true,
    val pasteLongTextAsFile: Boolean = false,
    val pasteLongTextThreshold: Int = 1000,
    val sendOnEnter: Boolean = false,
    val enableAutoScroll: Boolean = true,
    val enableLatexRendering: Boolean = true,
    val enableQuoteHighlight: Boolean = false,
    val enableBlurEffect: Boolean = false,
    val backgroundEffectType: BackgroundEffectType = BackgroundEffectType.BLUR,
    val chatFontFamily: ChatFontFamily = ChatFontFamily.DEFAULT,
    val chatCustomFontPath: String = "",
    val chatCustomFontName: String = "",
    val enableVolumeKeyScroll: Boolean = false,
    val volumeKeyScrollRatio: Float = 1.0f,
    val conversationSortOrder: ConversationSortOrder = ConversationSortOrder.UPDATE_TIME,
)

@Serializable
data class WebDavConfig(
    val url: String = "",
    val username: String = "",
    val password: String = "",
    val path: String = "projetoia_backups",
    val items: List<BackupItem> = listOf(
        BackupItem.DATABASE,
        BackupItem.FILES
    ),
) {
    @Serializable
    enum class BackupItem {
        DATABASE,
        FILES,
    }
}

@Serializable
data class BackupReminderConfig(
    val enabled: Boolean = false,
    val intervalDays: Int = 7,
    val lastBackupTime: Long = 0L,
)

@Serializable
data class FreeRouterSettings(
    // Fatia 1 (auditoria 27/12/2026): Automatic is the factory default so a
    // clean install opens on the pool; a stored false (user turned it off)
    // still decodes as false and is preserved.
    val enabled: Boolean = true,
    // approvedModelIds was removed in modelos v2: nothing gated on it,
    // and the settings decoder ignores unknown keys, so old saves decode.
    // Kept to decode earlier alpha settings. New routing requires a config-specific acknowledgement below.
    val costAcknowledgedModelIds: List<Uuid> = emptyList(),
    val costAcknowledgements: List<br.com.projetoia.app.data.ai.ModelCostAcknowledgement> = emptyList(),
    val modelChecks: List<br.com.projetoia.app.data.ai.ModelCheck> = emptyList(),
    val automaticManagement: Boolean = true,
    val excludedModelIds: List<Uuid> = emptyList(),
    val catalogs: List<br.com.projetoia.app.data.ai.ProviderCatalogState> = emptyList(),
    val providerAuthorizations: List<br.com.projetoia.app.data.ai.ProviderRoutingAuthorization> = emptyList(),
    val routeHealth: List<br.com.projetoia.app.data.ai.ModelRouteHealth> = emptyList(),
    // Fase 0: consent separated by scope (PROBE/CHAT/PROGRAMMING), per credential and model.
    val routeConsents: List<br.com.projetoia.app.data.ai.RouteConsent> = emptyList(),
    val selectionMode: br.com.projetoia.app.data.ai.ModelSelectionMode =
        br.com.projetoia.app.data.ai.ModelSelectionMode.AUTO,
    // One switch for every keyless starter lane: off keeps them out of the
    // automatic pool and catalog refresh never resurrects them into it.
    val keylessStartersEnabled: Boolean = true,
    // One-time marker: the invented legacy 1_000_000 context is nulled only
    // once, so a genuine 1M window confirmed later by catalog/manual edit
    // is never erased again by normalization.
    val legacyContextMigrationDone: Boolean = false,
    // Fase 1.1: structured quota and scoped cooldown metadata (never secrets or raw bodies).
    val quotaStates: List<br.com.projetoia.app.data.ai.RouteQuotaState> = emptyList(),
    // Fase 1.2: exponentially-decayed telemetry per route, mode and input bucket.
    val routeTelemetry: List<br.com.projetoia.app.data.ai.RouteTelemetryStats> = emptyList(),
    val legacyHealthTelemetryMigrated: Boolean = false,
    // Fase 1.4: pause/resume state and rolling 24h probe budget (provider UUID + timestamp only).
    val probesPaused: Boolean = false,
    val probeBudget: br.com.projetoia.app.data.ai.ProbeBudgetState = br.com.projetoia.app.data.ai.ProbeBudgetState(),
    // Fase 2.1: optional user quality overrides (0..100) per model UUID.
    val modelQualityOverrides: List<br.com.projetoia.app.data.ai.ModelQualityOverride> = emptyList(),
    // Modelos v2: one trust confirmation per provider credential replaces
    // per-model consent/test/cost authorization. Legacy fields above stay
    // decodable but no longer gate routing.
    val providerTrusts: List<br.com.projetoia.app.data.ai.ProviderTrust> = emptyList(),
    val providerTrustMigrationDone: Boolean = false,
    /** One-time visible notice after the migration granted chat trust. */
    val providerTrustNoticePending: Boolean = false,
    /**
     * First-use keyless notice (Fatia B): null = undecided (pre-notice
     * save or clean install not yet normalized); normalization resolves
     * it once — false only on a clean install, true for anyone who
     * already used the app, so upgrades are never blocked retroactively.
     * While false, no keyless provider is contacted automatically.
     */
    val keylessNoticeDismissed: Boolean? = null,
)
