package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.Settings
import java.math.BigDecimal
import java.net.URI
import java.util.Locale
import kotlinx.serialization.Serializable
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.supportsConversation
import kotlin.uuid.Uuid

internal const val QUALITY_SCORE_MIN = 0
internal const val QUALITY_SCORE_MAX = 100
private const val UNKNOWN_QUOTA_RESET_GRACE_MS = 60_000L

/**
 * Versioned metadata for the local quality-prior catalog.
 * Updated explicitly when the prior table is revised — never tuned silently at runtime.
 */
data class QualityPriorCatalogMetadata(
    val version: String,
    val updatedDate: String,
    val source: String,
)

internal val QUALITY_PRIOR_CATALOG_METADATA = QualityPriorCatalogMetadata(
    version = "2026.12.26-v2",
    updatedDate = "2026-12-26",
    source = "Ren local model-family prior catalog (public model tiers, offline static table; " +
        "v2: unevidenced name patterns qwen*coder, gemini-3*, distill demoted below quality floors)",
)

/**
 * User override for a model's chat and/or coding quality score (0..100).
 * Stores only model UUID, numeric overrides and timestamp — never secrets or prompts.
 */
@Serializable
data class ModelQualityOverride(
    val modelId: Uuid,
    val chatQuality: Int? = null,
    val codingQuality: Int? = null,
    val updatedAt: Long = 0L,
)

internal data class QualityPrior(
    val chatScore: Int,
    val codingScore: Int,
    val catalogVersion: String,
    val updatedDate: String,
    val source: String,
    val matchedFamily: String,
    val isUserOverride: Boolean = false,
)

/** Structured, human-explainable hard-filter block reason for automatic routing. */
@Serializable
enum class RouteBlockReason {
    PROVIDER_DISABLED,
    MISSING_CREDENTIAL,
    UNSUPPORTED_CONVERSATION_MODEL,
    UNOFFICIAL_OPENROUTER_ENDPOINT,
    PAID_OR_UNREADABLE_PRICE,
    NOT_PINNED_MODEL,
    EXCLUDED_BY_USER,
    MISSING_CONSENT,
    RETIRED_FROM_CATALOG,
    PROVIDER_UNAVAILABLE,
    CREDENTIAL_IN_COOLDOWN,
    ROUTE_IN_COOLDOWN,
    QUOTA_EXHAUSTED,
    MISSING_VISION_CAPABILITY,
    MISSING_TOOLS_CAPABILITY,
    UNKNOWN_CONTEXT_FOR_REQUIREMENT,
    INSUFFICIENT_CONTEXT,
    INSUFFICIENT_OUTPUT_TOKENS,
    UNKNOWN_OUTPUT_TOKENS,
    UNKNOWN_COST_NOT_AUTHORIZED,
    INSUFFICIENT_TOOL_LEVEL,
    TOOL_VERIFICATION_EXPIRED,
    BELOW_CODE_QUALITY_FLOOR,
    POLLINATIONS_OR_OPAQUE_DISALLOWED,
}

internal fun RouteBlockReason.readableFallbackDescription(): String = when (this) {
    RouteBlockReason.PROVIDER_DISABLED -> "Provider disabled"
    RouteBlockReason.MISSING_CREDENTIAL -> "Missing API key or credential"
    RouteBlockReason.UNSUPPORTED_CONVERSATION_MODEL -> "Model is not conversational"
    RouteBlockReason.UNOFFICIAL_OPENROUTER_ENDPOINT -> "Unofficial OpenRouter endpoint"
    RouteBlockReason.PAID_OR_UNREADABLE_PRICE -> "Positive or unreadable catalog price"
    RouteBlockReason.NOT_PINNED_MODEL -> "Different from pinned model"
    RouteBlockReason.EXCLUDED_BY_USER -> "Excluded from automatic routing"
    RouteBlockReason.MISSING_CONSENT -> "Provider not trusted to receive project code"
    RouteBlockReason.RETIRED_FROM_CATALOG -> "Unavailable in provider catalog"
    RouteBlockReason.PROVIDER_UNAVAILABLE -> "Provider temporarily unavailable"
    RouteBlockReason.CREDENTIAL_IN_COOLDOWN -> "Credential in cooldown"
    RouteBlockReason.ROUTE_IN_COOLDOWN -> "Route in cooldown"
    RouteBlockReason.QUOTA_EXHAUSTED -> "Known quota exhausted"
    RouteBlockReason.MISSING_VISION_CAPABILITY -> "Model does not support images"
    RouteBlockReason.MISSING_TOOLS_CAPABILITY -> "Model does not support tools"
    RouteBlockReason.UNKNOWN_CONTEXT_FOR_REQUIREMENT -> "Unknown context window for requirement"
    RouteBlockReason.INSUFFICIENT_CONTEXT -> "Context window smaller than required"
    RouteBlockReason.INSUFFICIENT_OUTPUT_TOKENS -> "Max output tokens smaller than required"
    RouteBlockReason.UNKNOWN_OUTPUT_TOKENS -> "Max output tokens unknown"
    RouteBlockReason.UNKNOWN_COST_NOT_AUTHORIZED -> "Unknown cost and provider not trusted"
    RouteBlockReason.INSUFFICIENT_TOOL_LEVEL -> "Agent tool verification required"
    RouteBlockReason.TOOL_VERIFICATION_EXPIRED -> "Tool verification expired or invalidated"
    RouteBlockReason.BELOW_CODE_QUALITY_FLOOR -> "Code quality below Programming floor"
    RouteBlockReason.POLLINATIONS_OR_OPAQUE_DISALLOWED -> "Disallowed in Programming mode"
}

internal data class BlockedRoute(
    val provider: ProviderSetting,
    val model: Model,
    val credentialId: String,
    val reason: RouteBlockReason,
) {
    val readableReason: String get() = reason.readableFallbackDescription()
}

internal data class RouteHardFilterSpec(
    val scope: ConsentScope = ConsentScope.CHAT,
    val requireVision: Boolean = false,
    val requireTools: Boolean = false,
    val minContextTokens: Int? = null,
    val pinnedModelId: Uuid? = null,
    val now: Long = System.currentTimeMillis(),
)

internal data class RouteEligibilityReport(
    val eligible: List<FreeRoute>,
    val blocked: List<BlockedRoute>,
)

internal fun hasNonPositiveReadablePricing(model: Model): Boolean {
    val pricing = model.pricing ?: return true
    return pricing.components().all { component ->
        component.toBigDecimalOrNull()?.let { it <= BigDecimal.ZERO } == true
    }
}

internal fun Settings.isKnownQuotaExhausted(
    provider: ProviderSetting,
    model: Model,
    now: Long = System.currentTimeMillis(),
): Boolean {
    val states = listOfNotNull(routeQuotaState(provider, model), credentialQuotaState(provider))
    return states.any { state ->
        val reqWindowActive = state.resetRequestsAtMs?.let { it > now }
            ?: (state.updatedAt > 0L && now - state.updatedAt < UNKNOWN_QUOTA_RESET_GRACE_MS)
        val tokWindowActive = state.resetTokensAtMs?.let { it > now }
            ?: (state.updatedAt > 0L && now - state.updatedAt < UNKNOWN_QUOTA_RESET_GRACE_MS)
        (state.remainingRequests != null && state.remainingRequests <= 0L && reqWindowActive) ||
            (state.remainingTokens != null && state.remainingTokens <= 0L && tokWindowActive)
    }
}

/**
 * Evaluates all hard filters for a single logical credential + model pair.
 * Returns null when the route is eligible, or the first blocking [RouteBlockReason].
 *
 * Modelos v2: no per-model approval, consent or response-check gate.
 * Confirmed-free catalog routes enter on their own; unknown-cost routes
 * enter only under the one provider-trust confirmation; a readable paid
 * or unreadable price never enters automatic routing. Health is cooldown
 * and ranking, not a pre-test the user must run.
 */
internal fun Settings.evaluateRouteBlockReason(
    fullProvider: ProviderSetting,
    credential: ResolvedCredential,
    model: Model,
    spec: RouteHardFilterSpec = RouteHardFilterSpec(),
): RouteBlockReason? {
    val credProvider = credential.provider
    if (!fullProvider.enabled) return RouteBlockReason.PROVIDER_DISABLED
    val hasCredential = when (credProvider) {
        is ProviderSetting.ApiKey -> credProvider.apiKey.isNotBlank() || isKeylessAnonymousProvider(credProvider)
        is ProviderSetting.Account -> credProvider.credential != null
    }
    if (!hasCredential) return RouteBlockReason.MISSING_CREDENTIAL
    if (!model.supportsConversation()) return RouteBlockReason.UNSUPPORTED_CONVERSATION_MODEL
    val host = (credProvider as? ProviderSetting.ApiKey)?.let {
        runCatching { URI(it.baseUrl).host?.lowercase(Locale.ROOT) }.getOrNull()
    }
    if (host == "openrouter.ai" && !isOfficialOpenRouterEndpoint(credProvider)) {
        return RouteBlockReason.UNOFFICIAL_OPENROUTER_ENDPOINT
    }
    if (!hasNonPositiveReadablePricing(model)) return RouteBlockReason.PAID_OR_UNREADABLE_PRICE
    // The keyless starter is the only Pollinations route that may run
    // automatically; other models there have no confirmed cost.
    if (isKeylessAnonymousProvider(credProvider) && !isKeylessStarterModel(credProvider, model)) {
        return RouteBlockReason.PAID_OR_UNREADABLE_PRICE
    }
    // The user's one keyless switch (and the undismissed first-use
    // notice): off/pending keeps every starter lane out of the pool.
    if (isKeylessAnonymousProvider(credProvider) && !keylessStartersAllowed(credProvider)) {
        return RouteBlockReason.EXCLUDED_BY_USER
    }
    if (spec.pinnedModelId != null && model.id != spec.pinnedModelId) return RouteBlockReason.NOT_PINNED_MODEL
    if (model.id in freeRouter.excludedModelIds) return RouteBlockReason.EXCLUDED_BY_USER
    when (spec.scope) {
        ConsentScope.PROGRAMMING -> {
            // Code only leaves the device under the provider's Programming trust.
            if (!hasProgrammingTrustForCredential(fullProvider, credential.credentialId)) {
                return RouteBlockReason.MISSING_CONSENT
            }
        }
        ConsentScope.CHAT, ConsentScope.PROBE -> {
            if (!isConfirmedFreeProbe(credProvider, model) &&
                !isChatTrustSufficientForModel(fullProvider, credential.credentialId, model)
            ) {
                return RouteBlockReason.UNKNOWN_COST_NOT_AUTHORIZED
            }
        }
    }
    if (!catalogAllows(fullProvider, model)) return RouteBlockReason.RETIRED_FROM_CATALOG
    if (!providerReady(fullProvider, spec.now)) return RouteBlockReason.PROVIDER_UNAVAILABLE
    if (isCredentialInCooldown(credProvider, spec.now)) return RouteBlockReason.CREDENTIAL_IN_COOLDOWN
    if (effectiveRouteCooldownUntil(credProvider, model) > spec.now) return RouteBlockReason.ROUTE_IN_COOLDOWN
    if (isKnownQuotaExhausted(credProvider, model, spec.now)) return RouteBlockReason.QUOTA_EXHAUSTED
    if (spec.requireVision && Modality.IMAGE !in model.inputModalities) {
        return RouteBlockReason.MISSING_VISION_CAPABILITY
    }
    val toolsVerified = modelCheck(credProvider, model)?.toolsVerified == true
    if (spec.requireTools && ModelAbility.TOOL !in model.abilities && !toolsVerified) {
        return RouteBlockReason.MISSING_TOOLS_CAPABILITY
    }
    if (spec.minContextTokens != null) {
        val required = spec.minContextTokens
        val ctx = model.contextLength
        // Small chat request: unknown/prior-only window is eligible but
        // tier-ranked below every catalog-known route that fits (see
        // contextEvidenceTier). Programming (32k catalog proof) and any
        // request above the small floor keep unknown blocked.
        val smallChatRequest = spec.scope == ConsentScope.CHAT &&
            required <= UNKNOWN_CONTEXT_SMALL_REQUEST_MAX_TOKENS
        if (ctx == null || (model.contextLengthIsPrior && spec.scope == ConsentScope.PROGRAMMING)) {
            if (!smallChatRequest) return RouteBlockReason.UNKNOWN_CONTEXT_FOR_REQUIREMENT
        } else if (ctx < required) {
            // A prior below the requirement may understate this endpoint;
            // for a small chat request it degrades to the unknown tier
            // instead of a hard block. Catalog-known too small always blocks.
            if (!(smallChatRequest && model.contextLengthIsPrior)) {
                return RouteBlockReason.INSUFFICIENT_CONTEXT
            }
        }
    }
    return null
}

/**
 * Context-evidence tier for ranking: 0 = catalog-known window that fits,
 * 1 = models.dev prior that fits, 2 = unknown/prior-only admitted only by
 * the small-request floor, 3 = unknown last resort (pool empty only for
 * unknown context; assigned by chat ranking, never here). Lower ranks first,
 * so an unknown route never beats a known route that fits.
 */
internal fun contextEvidenceTier(model: Model, minContextTokens: Int?): Int {
    val ctx = model.contextLength ?: return 2
    if (model.contextLengthIsPrior) {
        return if (minContextTokens == null || ctx >= minContextTokens) 1 else 2
    }
    return 0
}

/**
 * Evaluates every configured (provider, credential, model) pair against [spec],
 * returning both the eligible routes and every blocked route with its readable reason.
 */
internal fun Settings.evaluateAutomaticRoutes(
    spec: RouteHardFilterSpec = RouteHardFilterSpec(),
): RouteEligibilityReport {
    val eligible = mutableListOf<FreeRoute>()
    val blocked = mutableListOf<BlockedRoute>()
    providers.forEach { fullProvider ->
        val credentials = fullProvider.resolvedCredentials()
        credentials.forEach { credential ->
            fullProvider.models.forEach { model ->
                val blockReason = evaluateRouteBlockReason(fullProvider, credential, model, spec)
                if (blockReason == null) {
                    val level = effectiveToolLevel(credential.provider, model, spec.now)
                    eligible += FreeRoute(
                        provider = credential.provider,
                        model = model,
                        toolsVerified = level != ToolCapabilityLevel.NONE,
                        credentialId = credential.credentialId,
                        toolLevel = level,
                        contextTier = contextEvidenceTier(model, spec.minContextTokens),
                    )
                } else {
                    blocked += BlockedRoute(
                        provider = credential.provider,
                        model = model,
                        credentialId = credential.credentialId,
                        reason = blockReason,
                    )
                }
            }
        }
    }
    return RouteEligibilityReport(eligible = eligible, blocked = blocked)
}

private data class FamilyPriorRule(
    val family: String,
    val chatScore: Int,
    val codingScore: Int,
    val matches: (normalizedName: String) -> Boolean,
)

private val FAMILY_PRIOR_RULES: List<FamilyPriorRule> = listOf(
    // Small / distilled / tiny variants MUST match before their larger parent families.
    FamilyPriorRule("tiny-1b-4b", chatScore = 38, codingScore = 26) { name ->
        Regex("(^|[^a-z0-9])(0\\.5b|1b|1\\.5b|2b|3b|4b|nano|micro|tiny)([^a-z0-9]|$)").containsMatchIn(name)
    },
    FamilyPriorRule("compact-7b-9b", chatScore = 50, codingScore = 44) { name ->
        Regex("(^|[^a-z0-9])(7b|8b|9b)([^a-z0-9]|$)").containsMatchIn(name)
    },
    FamilyPriorRule("flash-lite", chatScore = 54, codingScore = 48) { name ->
        "flash-lite" in name || "flash lite" in name
    },
    FamilyPriorRule("instant-or-mini-small", chatScore = 56, codingScore = 50) { name ->
        "8b-instant" in name || "gpt-4o-mini" in name || "gpt-4.1-mini" in name || "gpt-5-mini" in name ||
            "o1-mini" in name || "o3-mini" in name
    },
    // Unknown small-variant suffix (mini/lite/nano/micro/tiny/small/air):
    // a variant name must never inherit the flagship family prior by
    // substring (qwen3-coder-mini, gemini-3-pro-mini, claude-sonnet-lite).
    // Evidenced small models matched above keep their catalog scores; this
    // weak prior stays below the moderate/complex/programming floors.
    FamilyPriorRule("unknown-small-variant", chatScore = 54, codingScore = 52) { name ->
        Regex("(^|[^a-z0-9])(mini|lite|nano|micro|tiny|small|air)([^a-z0-9]|$)").containsMatchIn(name)
    },
    // Name-pattern guesses without tier/size evidence stay weak priors below
    // the moderate/complex/programming floors: a wildcard name must never
    // clear a quality floor on its own. Evidenced families below keep their
    // versioned catalog scores.
    FamilyPriorRule("distill-generic", chatScore = 54, codingScore = 52) { name ->
        "distill" in name
    },
    FamilyPriorRule("gemini-3-generic", chatScore = 54, codingScore = 52) { name ->
        // Includes gemini-3-flash: not an evidenced tier in this catalog, so
        // it stays a weak prior instead of clearing complex/programming.
        ("gemini-3" in name || "gemini 3" in name) && "pro" !in name
    },
    FamilyPriorRule("qwen-coder-generic", chatScore = 54, codingScore = 56) { name ->
        "qwen" in name && "coder" in name &&
            "qwen3-coder" !in name && "qwen3 coder" !in name &&
            listOf("30b", "32b", "72b", "235b", "480b", "a35b").none { it in name }
    },
    // Frontier / flagship coding & reasoning models.
    FamilyPriorRule("claude-opus-sonnet", chatScore = 90, codingScore = 92) { name ->
        "claude" in name && ("opus" in name || "sonnet" in name)
    },
    FamilyPriorRule("gpt-5-flagship", chatScore = 90, codingScore = 92) { name ->
        Regex("(^|[^a-z0-9])gpt-?5([^a-z0-9]|$)").containsMatchIn(name)
    },
    FamilyPriorRule("gpt-4.1-flagship", chatScore = 85, codingScore = 86) { name ->
        "gpt-4.1" in name
    },
    FamilyPriorRule("openai-o3-o4", chatScore = 86, codingScore = 88) { name ->
        Regex("(^|[^a-z0-9])(o3|o4)([^a-z0-9]|$)").containsMatchIn(name)
    },
    FamilyPriorRule("gemini-pro-flagship", chatScore = 88, codingScore = 88) { name ->
        "gemini" in name && ("2.5-pro" in name || "2.5 pro" in name ||
            (("gemini-3" in name || "gemini 3" in name) && "pro" in name))
    },
    FamilyPriorRule("deepseek-r1-v3", chatScore = 85, codingScore = 86) { name ->
        "deepseek" in name && ("r1" in name || "v3" in name || "reasoner" in name || "chat" in name)
    },
    FamilyPriorRule("qwen-coder-large", chatScore = 82, codingScore = 86) { name ->
        "qwen" in name && "coder" in name
    },
    FamilyPriorRule("codestral-devstral", chatScore = 78, codingScore = 84) { name ->
        "devstral" in name || "codestral" in name
    },
    FamilyPriorRule("kimi-k2-glm-minimax", chatScore = 83, codingScore = 84) { name ->
        "kimi-k2" in name || "kimi k2" in name || "glm-4.5" in name || "glm-5" in name || "minimax-m1" in name
    },
    FamilyPriorRule("qwen3-large-qwq", chatScore = 82, codingScore = 82) { name ->
        ("qwen3" in name && ("235b" in name || "32b" in name || "30b" in name || "72b" in name)) ||
            "qwq-32b" in name || "qwen-2.5-72b" in name || "qwen2.5-72b" in name
    },
    FamilyPriorRule("gpt-oss-120b", chatScore = 80, codingScore = 78) { name ->
        "gpt-oss-120b" in name
    },
    FamilyPriorRule("llama-4-maverick", chatScore = 78, codingScore = 76) { name ->
        "llama-4" in name && "maverick" in name
    },
    // Mid-tier strong general models.
    FamilyPriorRule("llama-70b", chatScore = 75, codingScore = 72) { name ->
        "llama" in name && "70b" in name
    },
    FamilyPriorRule("gemini-flash", chatScore = 73, codingScore = 68) { name ->
        // Only the evidenced flash generations; an unknown flash variant
        // (gemini-3-flash, gemini-flash-latest) stays a weak/unknown prior.
        "gemini" in name && ("2.5-flash" in name || "2.5 flash" in name ||
            "2.0-flash" in name || "2.0 flash" in name)
    },
    FamilyPriorRule("claude-haiku-gpt4o", chatScore = 74, codingScore = 72) { name ->
        ("claude" in name && "haiku" in name) || "gpt-4o" in name
    },
    FamilyPriorRule("mistral-large-command-r-plus", chatScore = 74, codingScore = 70) { name ->
        "mistral-large" in name || "command-r-plus" in name
    },
    FamilyPriorRule("llama-4-scout-gpt-oss-20b", chatScore = 68, codingScore = 64) { name ->
        ("llama-4" in name && "scout" in name) || "gpt-oss-20b" in name
    },
    FamilyPriorRule("gemma-27b-mistral-medium", chatScore = 66, codingScore = 62) { name ->
        ("gemma" in name && "27b" in name) || "mistral-medium" in name
    },
    // Lighter mid/compact models.
    FamilyPriorRule("compact-12b-14b-small", chatScore = 58, codingScore = 54) { name ->
        "mistral-small" in name || "12b" in name || "14b" in name || "phi-4" in name || "gemma" in name
    },
    FamilyPriorRule("fast-or-lite-generic", chatScore = 52, codingScore = 44) { name ->
        Regex("(^|[^a-z0-9])(fast|lite|instant|mini)([^a-z0-9]|$)").containsMatchIn(name)
    },
)

/**
 * Deterministic base quality prior from the versioned local catalog.
 * Unknown models receive a conservative neutral prior (below complex/coding floors).
 */
internal fun baseQualityPrior(provider: ProviderSetting, model: Model): QualityPrior {
    val meta = QUALITY_PRIOR_CATALOG_METADATA
    if (isKeylessAnonymousProvider(provider) && isKeylessStarterModel(provider, model)) {
        return QualityPrior(
            chatScore = 44,
            codingScore = 30,
            catalogVersion = meta.version,
            updatedDate = meta.updatedDate,
            source = meta.source,
            matchedFamily = "keyless-starter",
            isUserOverride = false,
        )
    }
    val normalized = "${model.modelId} ${model.displayName}".lowercase(Locale.ROOT)
    val matched = FAMILY_PRIOR_RULES.firstOrNull { it.matches(normalized) }
    if (matched != null) {
        return QualityPrior(
            chatScore = matched.chatScore.coerceIn(QUALITY_SCORE_MIN, QUALITY_SCORE_MAX),
            codingScore = matched.codingScore.coerceIn(QUALITY_SCORE_MIN, QUALITY_SCORE_MAX),
            catalogVersion = meta.version,
            updatedDate = meta.updatedDate,
            source = meta.source,
            matchedFamily = matched.family,
            isUserOverride = false,
        )
    }
    val reasoningBonus = if (ModelAbility.REASONING in model.abilities) 4 else 0
    return QualityPrior(
        chatScore = (52 + reasoningBonus).coerceIn(QUALITY_SCORE_MIN, QUALITY_SCORE_MAX),
        codingScore = (48 + reasoningBonus).coerceIn(QUALITY_SCORE_MIN, QUALITY_SCORE_MAX),
        catalogVersion = meta.version,
        updatedDate = meta.updatedDate,
        source = meta.source,
        matchedFamily = "unknown-default",
        isUserOverride = false,
    )
}

/** Resolves effective quality prior for [model], applying any persisted user override. */
internal fun Settings.effectiveQualityPrior(provider: ProviderSetting, model: Model): QualityPrior {
    val base = baseQualityPrior(provider, model)
    val override = freeRouter.modelQualityOverrides.lastOrNull { it.modelId == model.id } ?: return base
    val chat = override.chatQuality?.coerceIn(QUALITY_SCORE_MIN, QUALITY_SCORE_MAX) ?: base.chatScore
    val coding = override.codingQuality?.coerceIn(QUALITY_SCORE_MIN, QUALITY_SCORE_MAX) ?: base.codingScore
    return base.copy(
        chatScore = chat,
        codingScore = coding,
        source = "User override (base: ${base.catalogVersion})",
        isUserOverride = true,
    )
}

internal fun Settings.withModelQualityOverride(
    modelId: Uuid,
    chatQuality: Int? = null,
    codingQuality: Int? = null,
    now: Long = System.currentTimeMillis(),
): Settings {
    val cleanedChat = chatQuality?.coerceIn(QUALITY_SCORE_MIN, QUALITY_SCORE_MAX)
    val cleanedCoding = codingQuality?.coerceIn(QUALITY_SCORE_MIN, QUALITY_SCORE_MAX)
    val without = freeRouter.modelQualityOverrides.filterNot { it.modelId == modelId }
    if (cleanedChat == null && cleanedCoding == null) {
        return copy(freeRouter = freeRouter.copy(modelQualityOverrides = without))
    }
    return copy(
        freeRouter = freeRouter.copy(
            modelQualityOverrides = without + ModelQualityOverride(
                modelId = modelId,
                chatQuality = cleanedChat,
                codingQuality = cleanedCoding,
                updatedAt = now,
            ),
        ),
    )
}

internal fun Settings.clearModelQualityOverride(modelId: Uuid): Settings =
    copy(freeRouter = freeRouter.copy(modelQualityOverrides = freeRouter.modelQualityOverrides.filterNot { it.modelId == modelId }))
