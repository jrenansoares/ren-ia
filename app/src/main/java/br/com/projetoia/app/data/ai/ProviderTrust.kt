package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.Settings
import kotlinx.serialization.Serializable
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import kotlin.uuid.Uuid

/**
 * Provider trust (modelos v2): one confirmation per provider credential
 * replaces per-model consent/test/cost authorization as the normal path.
 *
 * - [chat] authorizes automatic chat (health probes included) with the
 *   provider's models that carry no paid catalog price. The confirmation
 *   text tells the user this may consume free quota/credits and can be
 *   charged if their plan charges; a readable positive (or unreadable)
 *   catalog price never enters automatic routing, trust or not.
 * - [programming] is a separate confirmation to send project code to this
 *   provider. Chat trust never implies it.
 *
 * Trust is bound to the exact credential identity (HMAC, never the key):
 * saving a different key is a new connection and needs its own
 * confirmation instead of silently inheriting trust from another account.
 * Confirmed-free routes (readable zero price on the official endpoint, or
 * the keyless starter) need no trust for chat; Programming always needs
 * [programming] trust because code leaves the device.
 */
@Serializable
enum class ProviderTrustSource { USER, MIGRATION }

@Serializable
data class ProviderTrust(
    val providerId: Uuid,
    val credentialId: String,
    val chat: Boolean = false,
    val programming: Boolean = false,
    val source: ProviderTrustSource = ProviderTrustSource.USER,
    val grantedAt: Long = 0L,
)

/** Whether any credential of [provider] is trusted for automatic chat. */
/** The one Automatic choice: router on, AUTO mode; manual model stays as visible fallback. */
internal fun Settings.withAutomaticChatMode(): Settings = copy(
    freeRouter = freeRouter.copy(
        enabled = true,
        automaticManagement = true,
        selectionMode = ModelSelectionMode.AUTO,
    ),
)

internal fun Settings.hasChatTrust(provider: ProviderSetting): Boolean =
    provider.resolvedCredentials().any { hasChatTrustForCredential(provider, it.credentialId) }

/** Whether any credential of [provider] is trusted to receive project code. */
internal fun Settings.hasProgrammingTrust(provider: ProviderSetting): Boolean =
    provider.resolvedCredentials().any { hasProgrammingTrustForCredential(provider, it.credentialId) }

internal fun Settings.hasChatTrustForCredential(provider: ProviderSetting, credentialId: String): Boolean =
    freeRouter.providerTrusts.any {
        it.providerId == provider.id && it.credentialId == credentialId && it.chat
    }

internal fun Settings.hasProgrammingTrustForCredential(
    provider: ProviderSetting,
    credentialId: String,
): Boolean = freeRouter.providerTrusts.any {
    it.providerId == provider.id && it.credentialId == credentialId && it.programming
}

/** Chat trust the user granted themselves, never one a migration created. */
internal fun Settings.hasUserChatTrustForCredential(
    provider: ProviderSetting,
    credentialId: String,
): Boolean = freeRouter.providerTrusts.any {
    it.providerId == provider.id && it.credentialId == credentialId && it.chat &&
        it.source == ProviderTrustSource.USER
}

internal fun Settings.hasUserChatTrust(provider: ProviderSetting): Boolean =
    provider.resolvedCredentials().any { hasUserChatTrustForCredential(provider, it.credentialId) }

/**
 * Whether current chat trust authorizes [model] in automatic routing.
 * Unknown catalog cost (pricing == null) is only ever authorized by trust
 * of user origin: a migration-granted record (older installs) never
 * authorizes spending on a model whose price nobody has read. A readable
 * non-positive price carries its own cost evidence, so any current trust
 * suffices there; confirmed-free routes need no trust at all.
 */
internal fun Settings.isChatTrustSufficientForModel(
    provider: ProviderSetting,
    credentialId: String,
    model: Model,
): Boolean = if (model.pricing == null) {
    hasUserChatTrustForCredential(provider, credentialId)
} else {
    hasChatTrustForCredential(provider, credentialId)
}

/**
 * The visible manual fallback inside Automatic is still automatic
 * spending: it requires confirmed-free cost or current trust sufficient
 * for the model, and a user-excluded model never comes back through it.
 * Revoking trust therefore disarms the fallback on the next turn.
 */
internal fun Settings.isManualFallbackAllowed(
    provider: ProviderSetting,
    credentialId: String,
    model: Model,
): Boolean = model.id !in freeRouter.excludedModelIds &&
    isAutomaticRouteCandidate(provider, model) &&
    (isConfirmedFreeProbe(provider, model) ||
        isChatTrustSufficientForModel(provider, credentialId, model))

/**
 * Whether an Automatic chat turn may proceed at all. An empty automatic
 * pool may only run the allowed manual fallback (confirmed-free or
 * covered by current trust sufficient for its cost, never user-excluded);
 * with no such fallback the turn fails visibly instead of running the
 * selected model directly outside the cost policy. An explicit pin and
 * router-off manual mode are the user's own choice and always proceed.
 */
internal fun Settings.automaticChatTurnMayProceed(
    selectionMode: ModelSelectionMode,
    automaticPoolEmpty: Boolean,
    manualFallbackAvailable: Boolean,
): Boolean = !freeRouter.enabled ||
    selectionMode == ModelSelectionMode.PINNED ||
    !automaticPoolEmpty ||
    manualFallbackAvailable

/** Honest cost label for diagnostics: trust never relabels a paid price. */
internal enum class ModelCostLabel { CONFIRMED_FREE, PROVIDER_TRUSTED, PAID, UNKNOWN }

/**
 * The label a model earns in the diagnostic/check screens. A readable
 * positive (or unreadable) price is PAID even on a trusted provider;
 * unknown cost is PROVIDER_TRUSTED only when current trust actually
 * authorizes it for automatic chat (user-origin trust for pricing ==
 * null, so a migration-only record stays UNKNOWN).
 */
internal fun Settings.modelCostLabel(provider: ProviderSetting, model: Model): ModelCostLabel = when {
    isConfirmedFreeProbe(provider, model) -> ModelCostLabel.CONFIRMED_FREE
    model.pricing != null && !hasNonPositiveReadablePricing(model) -> ModelCostLabel.PAID
    provider.resolvedCredentials().any {
        isChatTrustSufficientForModel(provider, it.credentialId, model)
    } -> ModelCostLabel.PROVIDER_TRUSTED
    else -> ModelCostLabel.UNKNOWN
}

/**
 * Whether picking [model] as the manual/pinned model needs the cost
 * warning: paid and unknown-without-sufficient-trust warn; confirmed-free
 * and trust-authorized unknown cost do not.
 */
internal fun Settings.needsManualCostWarning(provider: ProviderSetting, model: Model): Boolean =
    modelCostLabel(provider, model) in setOf(ModelCostLabel.PAID, ModelCostLabel.UNKNOWN)

/** Picking a specific model in the selector pins it; Automatic is its own explicit choice. */
internal fun Settings.withPinnedModelSelection(): Settings = copy(
    freeRouter = freeRouter.copy(selectionMode = ModelSelectionMode.PINNED),
)

/** What the selector shows: "Automatic" only while automatic routing actually decides. */
internal fun Settings.isAutomaticModeSelected(): Boolean =
    freeRouter.enabled && freeRouter.selectionMode != ModelSelectionMode.PINNED

/** The three choices the model selector offers, exactly one highlighted. */
enum class ChatSelectorMode { AUTOMATIC, PINNED, PROGRAMMING }

/**
 * Which selector choice is active. A programming conversation is its own
 * mode regardless of the chat selection; with the router off the selected
 * model is what runs, so that reads as pinned, never as automatic.
 */
internal fun Settings.chatSelectorMode(programmingConversation: Boolean): ChatSelectorMode = when {
    programmingConversation -> ChatSelectorMode.PROGRAMMING
    isAutomaticModeSelected() -> ChatSelectorMode.AUTOMATIC
    else -> ChatSelectorMode.PINNED
}

/**
 * Saving a key without the trust checkbox is allowed, but never silently:
 * warn once, before the save, that the provider stays out of Automatic.
 */
internal fun needsUntrustedSaveWarning(trustChecked: Boolean, warningShown: Boolean): Boolean =
    !trustChecked && !warningShown

/**
 * Drops trust records for credentials [provider] no longer carries (key
 * rotated or removed). Without this, re-adding an old key later would
 * silently resurrect trust granted to it before the rotation.
 */
internal fun Settings.withoutOrphanProviderTrusts(provider: ProviderSetting): Settings {
    val currentIds = provider.resolvedCredentials().map { it.credentialId }.toSet()
    val kept = freeRouter.providerTrusts.filterNot {
        it.providerId == provider.id && it.credentialId !in currentIds
    }
    return if (kept.size == freeRouter.providerTrusts.size) {
        this
    } else {
        copy(freeRouter = freeRouter.copy(providerTrusts = kept))
    }
}

/**
 * Sets trust scopes for every current credential of [provider]. A null
 * scope keeps its current value; clearing both scopes removes the record.
 */
internal fun Settings.withProviderTrust(
    provider: ProviderSetting,
    chat: Boolean? = null,
    programming: Boolean? = null,
    source: ProviderTrustSource = ProviderTrustSource.USER,
    now: Long = System.currentTimeMillis(),
): Settings = withProviderTrustForCredentials(
    provider = provider,
    credentialIds = provider.resolvedCredentials().map { it.credentialId }.toSet(),
    chat = chat,
    programming = programming,
    source = source,
    now = now,
)

internal fun Settings.withProviderTrustForCredentials(
    provider: ProviderSetting,
    credentialIds: Set<String>,
    chat: Boolean? = null,
    programming: Boolean? = null,
    source: ProviderTrustSource = ProviderTrustSource.USER,
    now: Long = System.currentTimeMillis(),
): Settings {
    if (credentialIds.isEmpty() || (chat == null && programming == null)) return this
    var trusts = freeRouter.providerTrusts
    credentialIds.forEach { credentialId ->
        val existing = trusts.firstOrNull {
            it.providerId == provider.id && it.credentialId == credentialId
        }
        val next = ProviderTrust(
            providerId = provider.id,
            credentialId = credentialId,
            chat = chat ?: existing?.chat ?: false,
            programming = programming ?: existing?.programming ?: false,
            source = source,
            grantedAt = now,
        )
        trusts = trusts.filterNot {
            it.providerId == provider.id && it.credentialId == credentialId
        }
        if (next.chat || next.programming) trusts = trusts + next
    }
    return copy(freeRouter = freeRouter.copy(providerTrusts = trusts))
}

/** Revokes trust scopes provider-wide; a null scope keeps its current value. */
internal fun Settings.revokeProviderTrust(
    provider: ProviderSetting,
    chat: Boolean = false,
    programming: Boolean = false,
): Settings {
    if (!chat && !programming) return this
    val trusts = freeRouter.providerTrusts.mapNotNull { trust ->
        if (trust.providerId != provider.id) {
            trust
        } else {
            trust.copy(
                chat = trust.chat && !chat,
                programming = trust.programming && !programming,
            ).takeIf { it.chat || it.programming }
        }
    }
    return copy(freeRouter = freeRouter.copy(providerTrusts = trusts))
}

/**
 * Chat-trust checkbox state after the key text changes: current trust only
 * shows while the typed key is exactly the saved one. A different key
 * starts unchecked and needs its own confirmation; typing the saved key
 * back restores its current state instead of revoking it silently on save.
 */
internal fun trustCheckboxOnKeyChange(
    savedKey: String?,
    typedKey: String,
    currentlyTrusted: Boolean,
): Boolean = currentlyTrusted && typedKey.isNotEmpty() && typedKey == savedKey

/**
 * Applies the save-time chat-trust choice to the just-saved [provider].
 * Checked grants trust to the saved credential (an unchanged, already
 * trusted key is a no-op, so re-saving never flips the selection mode).
 * Unchecked clears chat trust from the saved credential only — never
 * provider-wide — so saving cannot silently revoke another credential,
 * and a key saved unchecked never resurrects trust granted to it earlier.
 */
internal fun Settings.applyChatTrustChoice(
    provider: ProviderSetting,
    savedKey: String?,
    typedKey: String,
    currentlyTrusted: Boolean,
    trustChecked: Boolean,
): Settings {
    // Saving is where a rotation lands: trust of credentials the provider
    // no longer carries is orphaned and removed, so the old key coming
    // back later needs a fresh choice instead of resurrecting trust.
    val pruned = withoutOrphanProviderTrusts(provider)
    return when {
        trustChecked && currentlyTrusted && typedKey == savedKey -> pruned
        trustChecked -> pruned.enableChatTrust(provider)
        else -> pruned.withProviderTrust(provider, chat = false)
    }
}

/** Whether this provider currently carries a usable credential. */
internal fun ProviderSetting.hasUsableCredential(): Boolean = when (this) {
    is ProviderSetting.ApiKey -> apiKey.isNotBlank()
    is ProviderSetting.Account -> credential != null
}

/**
 * The chat-trust confirmation as the UI applies it: trust this provider
 * and turn Automatic mode on (a pinned model stays pinned).
 */
internal fun Settings.enableChatTrust(provider: ProviderSetting): Settings {
    val trusted = withProviderTrust(provider, chat = true)
    return trusted.copy(
        freeRouter = trusted.freeRouter.copy(
            enabled = true,
            automaticManagement = true,
            selectionMode = if (trusted.freeRouter.selectionMode == ModelSelectionMode.PINNED) {
                ModelSelectionMode.PINNED
            } else {
                ModelSelectionMode.AUTO
            },
        ),
    )
}
