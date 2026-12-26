package br.com.projetoia.app.data.ai

import android.content.Context
import br.com.projetoia.app.R

internal fun Context.formatAutoSelectionReason(
    reason: AutoSelectionReason,
    predictedTtftP75Ms: Double? = null,
): String = when (reason) {
    AutoSelectionReason.FASTEST_MEASURED -> {
        val ms = predictedTtftP75Ms?.toLong()?.takeIf { it > 0L }
        if (ms != null) getString(R.string.ren_auto_reason_fastest_ttft, ms)
        else getString(R.string.ren_auto_reason_fastest)
    }
    AutoSelectionReason.BEST_FOR_COMPLEX -> getString(R.string.ren_auto_reason_complex)
    AutoSelectionReason.CONVERSATION_CONTINUITY -> getString(R.string.ren_auto_reason_continuity)
    AutoSelectionReason.USER_PREFERRED -> getString(R.string.ren_auto_reason_preferred)
    AutoSelectionReason.EXPLORATION -> getString(R.string.ren_auto_reason_exploration)
    AutoSelectionReason.FALLBACK_AFTER_FAILURE -> getString(R.string.ren_auto_reason_fallback)
    AutoSelectionReason.BEST_AVAILABLE -> getString(R.string.ren_auto_reason_best_available)
    AutoSelectionReason.UNKNOWN_CONTEXT_LAST_RESORT -> getString(R.string.ren_auto_reason_unknown_context)
}

internal fun Context.formatAutoRouteStatus(
    route: FreeRoute,
    reason: AutoSelectionReason,
): String {
    val modelName = route.model.displayName.ifBlank { route.model.modelId }
    val shortReason = formatAutoSelectionReason(reason, route.predictedTtftP75Ms)
    return getString(R.string.ren_auto_using_status, route.provider.name, modelName, shortReason)
}

internal fun Context.formatRouteBlockReason(reason: RouteBlockReason): String = getString(
    when (reason) {
        RouteBlockReason.PROVIDER_DISABLED -> R.string.ren_block_provider_disabled
        RouteBlockReason.MISSING_CREDENTIAL -> R.string.ren_block_missing_credential
        RouteBlockReason.UNSUPPORTED_CONVERSATION_MODEL -> R.string.ren_block_unsupported
        RouteBlockReason.UNOFFICIAL_OPENROUTER_ENDPOINT -> R.string.ren_block_unofficial_openrouter
        RouteBlockReason.PAID_OR_UNREADABLE_PRICE -> R.string.ren_block_paid_or_unreadable
        RouteBlockReason.NOT_PINNED_MODEL -> R.string.ren_block_not_pinned
        RouteBlockReason.EXCLUDED_BY_USER -> R.string.ren_block_excluded
        RouteBlockReason.NOT_APPROVED -> R.string.ren_block_not_approved
        RouteBlockReason.MISSING_CONSENT -> R.string.ren_block_missing_consent
        RouteBlockReason.NOT_VERIFIED_CHECK -> R.string.ren_block_not_verified
        RouteBlockReason.RETIRED_FROM_CATALOG -> R.string.ren_block_retired
        RouteBlockReason.PROVIDER_UNAVAILABLE -> R.string.ren_block_provider_unavailable
        RouteBlockReason.CREDENTIAL_IN_COOLDOWN -> R.string.ren_block_credential_cooldown
        RouteBlockReason.ROUTE_IN_COOLDOWN -> R.string.ren_block_route_cooldown
        RouteBlockReason.QUOTA_EXHAUSTED -> R.string.ren_block_quota_exhausted
        RouteBlockReason.MISSING_VISION_CAPABILITY -> R.string.ren_block_missing_vision
        RouteBlockReason.MISSING_TOOLS_CAPABILITY -> R.string.ren_block_missing_tools
        RouteBlockReason.UNKNOWN_CONTEXT_FOR_REQUIREMENT -> R.string.ren_block_unknown_context
        RouteBlockReason.INSUFFICIENT_CONTEXT -> R.string.ren_block_insufficient_context
        RouteBlockReason.INSUFFICIENT_OUTPUT_TOKENS -> R.string.ren_block_insufficient_output
        RouteBlockReason.UNKNOWN_OUTPUT_TOKENS -> R.string.ren_block_unknown_output
        RouteBlockReason.UNKNOWN_COST_NOT_AUTHORIZED -> R.string.ren_block_unknown_cost
        RouteBlockReason.INSUFFICIENT_TOOL_LEVEL -> R.string.ren_block_insufficient_tool_level
        RouteBlockReason.TOOL_VERIFICATION_EXPIRED -> R.string.ren_block_tool_verification_expired
        RouteBlockReason.BELOW_CODE_QUALITY_FLOOR -> R.string.ren_block_below_code_floor
        RouteBlockReason.POLLINATIONS_OR_OPAQUE_DISALLOWED -> R.string.ren_block_programming_disallowed
    },
)
