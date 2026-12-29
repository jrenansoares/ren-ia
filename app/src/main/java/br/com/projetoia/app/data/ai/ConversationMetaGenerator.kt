package br.com.projetoia.app.data.ai

import android.content.Context
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import br.com.projetoia.app.R
import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.data.datastore.findModelById
import br.com.projetoia.app.data.datastore.findProvider
import br.com.projetoia.app.data.model.Conversation
import br.com.projetoia.app.utils.applyPlaceholders
import java.util.Locale

/** 用快速模型生成会话的标题和聊天建议，只负责请求模型，写回会话由调用方处理 */
class ConversationMetaGenerator(
    private val context: Context,
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder,
    private val inferenceLimiter: InferenceActivityLimiter? = null,
) {
    /** 快速模型或它的提供商找不到时抛出异常，提示用户检查设置 */
    suspend fun generateTitle(settings: Settings, conversation: Conversation): String {
        // Central Programming guard (not only ChatService): a code
        // conversation's title is derived locally, its content never
        // leaves to a provider without Programming trust — or keyless.
        if (conversation.config?.programmingMode == true) {
            return conversation.currentMessages.firstOrNull { it.role == MessageRole.USER }
                ?.toText()?.replace(Regex("\\s+"), " ")?.trim()?.take(60)
                ?.ifBlank { null } ?: context.getString(R.string.programming_title)
        }
        val enforceFree = settings.freeRouter.enabled
        val (provider, model) = settings.resolveAuxiliaryRoute(
            settings.fastModelId,
            enforceFreePolicy = enforceFree,
            // Title input: prompt + up to 4 messages summarized at 500 chars.
            minContextTokens = requiredContextTokens(
                (settings.titlePrompt.length + 4L * 500L + 3L) / 4L, 512,
            ),
        )
            ?: throw IllegalStateException(
                if (enforceFree) context.getString(R.string.projeto_router_empty)
                else context.getString(R.string.error_fast_model_not_found)
            )
        return generate(
            settings,
            model,
            provider,
            conversation,
            settings.titlePrompt,
            recentMessages = 4,
            UsageSource.TITLE
        )
            .trim()
    }

    /** 没有配置快速模型时返回 null */
    suspend fun generateSuggestions(settings: Settings, conversation: Conversation): List<String>? {
        // Central Programming guard: no suggestions for code conversations.
        if (conversation.config?.programmingMode == true) return null
        val enforceFree = settings.freeRouter.enabled
        val (provider, model) = settings.resolveAuxiliaryRoute(
            settings.fastModelId,
            enforceFreePolicy = enforceFree,
            // Suggestion input: prompt + up to 8 messages summarized at 500 chars.
            minContextTokens = requiredContextTokens(
                (settings.suggestionPrompt.length + 8L * 500L + 3L) / 4L, 512,
            ),
        )
            ?: return null
        return generate(
            settings,
            model,
            provider,
            conversation,
            settings.suggestionPrompt,
            recentMessages = 8,
            UsageSource.SUGGESTION,
        )
            .split("\n")
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .take(10)
    }

    private suspend fun generate(
        settings: Settings,
        model: Model,
        provider: ProviderSetting,
        conversation: Conversation,
        prompt: String,
        recentMessages: Int,
        source: UsageSource,
    ): String {
        // Auxiliary inference holds the shared lease so background probes
        // never run during it nor inside its quiet window.
        val trackedProvider = usageRecorder.wrap(
            providerManager.getProviderByType(provider),
            UsageTag(source, conversation.assistantId, conversation.id),
        ).let { wrapped ->
            inferenceLimiter?.let { InferenceTrackingProvider(wrapped, it) } ?: wrapped
        }
        val result = trackedProvider.generateText(
            providerSetting = provider,
            messages = listOf(
                UIMessage.user(
                    prompt.applyPlaceholders(
                        "locale" to Locale.getDefault().displayName,
                        "content" to conversation.currentMessages
                            .takeLast(recentMessages).joinToString("\n\n") { it.summaryAsText(maxLength = 500) },
                    )
                ),
            ),
            params = backgroundTextGenerationParams(model, conversation.id, settings.fastModelReasoningLevel),
        )
        return result.message.toText()
    }
}
