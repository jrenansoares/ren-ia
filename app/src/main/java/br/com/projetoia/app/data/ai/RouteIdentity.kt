package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.utils.SecretCipher
import java.math.BigDecimal
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.Serializable
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.util.splitApiKeys
import kotlin.uuid.Uuid

/** Separate consent scopes: testing, chatting and sending project code are different grants. */
@Serializable
enum class ConsentScope { PROBE, CHAT, PROGRAMMING }

/** Cost evidence state. A key, a "free" name or a successful probe never proves zero cost. */
@Serializable
enum class CostState {
    ZERO_PRICE_CONFIRMED,
    FREE_TIER_USER_AUTHORIZED,
    KEYLESS_LIMITED,
    UNKNOWN_USER_AUTHORIZED,
    PAID_OR_UNKNOWN_BLOCKED,
    PRICE_CHANGED_BLOCKED,
}

/** How the manually selected model interacts with automatic routing. */
@Serializable
enum class ModelSelectionMode {
    /** Automatic routing decides; the selected model gets no preference. */
    AUTO,

    /** Automatic routing with the selected model first when eligible. */
    PREFERRED,

    /** Only the selected model; never silently switched or replaced. */
    PINNED,
}

@Serializable
data class RouteConsent(
    val providerId: Uuid,
    val credentialId: String,
    /** Null only together with [includeFutureModels] as an explicit provider-wide grant. */
    val modelId: Uuid? = null,
    /**
     * Textual catalog id ([Model.modelId]) the consent was granted for.
     * Consent is bound to UUID *and* text: swapping the textual id under the
     * same UUID (a different model wearing the old entry) keeps no scope.
     * Legacy grants without it fail closed and must be re-granted.
     */
    val modelTextId: String? = null,
    val scopes: Set<ConsentScope>,
    val includeFutureModels: Boolean = false,
    /** User declared this account/key is on a free tier. Not a confirmation. */
    val freeTierDeclared: Boolean = false,
    val grantedAt: Long = 0,
)

/** One logical credential: a provider copy carrying exactly one key. */
internal data class ResolvedCredential(
    val provider: ProviderSetting,
    val credentialId: String,
)

internal fun ProviderSetting.withSingleApiKey(key: String): ProviderSetting = when (this) {
    is ProviderSetting.OpenAI -> copy(apiKey = key)
    is ProviderSetting.Google -> copy(apiKey = key)
    is ProviderSetting.Claude -> copy(apiKey = key)
    is ProviderSetting.Account -> this
}

/**
 * Expands a legacy multi-key field into separate logical credentials.
 * Each request uses one of these provider copies, so health, quota, consent
 * and cooldown belong to the exact credential that was used.
 */
internal fun ProviderSetting.resolvedCredentials(): List<ResolvedCredential> = when (this) {
    is ProviderSetting.ApiKey -> {
        val keys = splitApiKeys(apiKey)
        if (keys.isEmpty()) {
            listOf(ResolvedCredential(this, credentialIdFor(this, "")))
        } else {
            keys.map { key ->
                val single = withSingleApiKey(key)
                ResolvedCredential(single, credentialIdFor(single, key))
            }
        }
    }
    is ProviderSetting.Account -> listOf(
        ResolvedCredential(this, credentialIdFor(this, accountKeyMaterial(this))),
    )
}

/**
 * Stable account identity material. The access token rotates on every
 * refresh and must never anchor consent/health; the account id (or email,
 * or the longer-lived refresh token when nothing else exists) does.
 */
internal fun accountKeyMaterial(provider: ProviderSetting.Account): String {
    val credential = provider.credential ?: return ""
    return credential.accountId?.takeIf { it.isNotBlank() }
        ?: credential.email?.takeIf { it.isNotBlank() }
        ?: credential.refreshToken.orEmpty()
}

/**
 * Canonical route material. Display names and model metadata are excluded on
 * purpose: renaming a provider/model must not invalidate consent or health,
 * while changing endpoint, API mode, custom headers or the key must.
 */
internal fun canonicalProviderMaterial(provider: ProviderSetting, keyMaterial: String): String {
    val parts = mutableListOf<String>()
    when (provider) {
        is ProviderSetting.OpenAI -> {
            parts += "openai"
            parts += normalizeEndpoint(provider.baseUrl)
            parts += "responses=${provider.useResponseApi}"
            parts += "chatPath=${provider.chatCompletionsPath}"
            parts += "responsesPath=${provider.responsesPath}"
        }
        is ProviderSetting.Google -> {
            parts += "google"
            parts += normalizeEndpoint(provider.baseUrl)
            parts += "vertex=${provider.vertexAI}"
            parts += "serviceAccount=${provider.useServiceAccount}"
            parts += "interactions=${provider.useInteractionsApi}"
            if (provider.useServiceAccount) {
                parts += "project=${provider.projectId}"
                parts += "location=${provider.location}"
                parts += "serviceAccountEmail=${provider.serviceAccountEmail}"
                parts += "privateKey=${provider.privateKey}"
            }
        }
        is ProviderSetting.Claude -> {
            parts += "claude"
            parts += normalizeEndpoint(provider.baseUrl)
        }
        is ProviderSetting.Account -> {
            parts += provider::class.simpleName.orEmpty()
            parts += "account=${provider.credential?.accountId.orEmpty()}"
        }
    }
    provider.customHeaders.sortedBy { it.name.lowercase() }.forEach {
        parts += "header:${it.name.lowercase()}=${it.value}"
    }
    parts += "credential:$keyMaterial"
    return parts.joinToString("\n")
}

internal fun normalizeEndpoint(baseUrl: String): String {
    val trimmed = baseUrl.trim().trimEnd('/')
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return trimmed.lowercase()
    val scheme = uri.scheme?.lowercase() ?: return trimmed.lowercase()
    val host = uri.host?.lowercase() ?: return trimmed.lowercase()
    val port = when {
        uri.port == -1 -> ""
        scheme == "https" && uri.port == 443 -> ""
        scheme == "http" && uri.port == 80 -> ""
        else -> ":${uri.port}"
    }
    return "$scheme://$host$port${uri.path.orEmpty().trimEnd('/')}"
}

/**
 * Non-reversible credential identity: HMAC-SHA-256 with an app secret held in
 * the Android Keystore. A plain unsalted digest of a secret must never become
 * a permanent identity, so when the Keystore is unavailable (JVM unit tests,
 * or a Keystore failure on device) the identity is ephemeral: HMAC with a
 * random per-process key, prefixed so it can never be mistaken for (or
 * inherit consent/health from) a Keystore identity. It dies with the process
 * and fails closed instead of silently weakening.
 */
private object EphemeralIdentityKey {
    val key: ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }
    @Volatile var warned: Boolean = false
}

internal fun routeIdentityHex(material: String): String =
    runCatching { SecretCipher.hmacHex(material) }.getOrElse {
        if (!EphemeralIdentityKey.warned) {
            EphemeralIdentityKey.warned = true
            runCatching {
                android.util.Log.w(
                    "RouteIdentity",
                    "Keystore HMAC unavailable; route identities are ephemeral for this process",
                )
            }
        }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(EphemeralIdentityKey.key, "HmacSHA256"))
        "ephemeral:" + mac.doFinal(material.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

/**
 * Stable, non-secret catalog identity: provider id, endpoint/API mode and
 * credential *count* only — never key material, private keys or header
 * values. Catalog state (attempt time, missing models) must survive process
 * restarts even when the Keystore is unavailable and consent identities are
 * ephemeral; consent/health identities stay fail-closed and separate.
 * Rotating a key keeps the catalog identity; changing endpoint does not.
 */
internal fun providerCatalogFingerprint(provider: ProviderSetting): String {
    val parts = mutableListOf("ren-catalog-v1", provider.id.toString())
    when (provider) {
        is ProviderSetting.OpenAI -> {
            parts += "openai"
            parts += normalizeEndpoint(provider.baseUrl)
            parts += "responses=${provider.useResponseApi}"
            parts += "chatPath=${provider.chatCompletionsPath}"
            parts += "responsesPath=${provider.responsesPath}"
            parts += "credentials=${splitApiKeys(provider.apiKey).size}"
        }
        is ProviderSetting.Google -> {
            parts += "google"
            parts += normalizeEndpoint(provider.baseUrl)
            parts += "vertex=${provider.vertexAI}"
            parts += "serviceAccount=${provider.useServiceAccount}"
            parts += "interactions=${provider.useInteractionsApi}"
            if (provider.useServiceAccount) {
                parts += "project=${provider.projectId}"
                parts += "location=${provider.location}"
                parts += "serviceAccountEmail=${provider.serviceAccountEmail}"
            }
            parts += "credentials=${splitApiKeys(provider.apiKey).size}"
        }
        is ProviderSetting.Claude -> {
            parts += "claude"
            parts += normalizeEndpoint(provider.baseUrl)
            parts += "credentials=${splitApiKeys(provider.apiKey).size}"
        }
        is ProviderSetting.Account -> {
            parts += provider::class.simpleName.orEmpty()
            parts += "account=${provider.credential?.accountId.orEmpty()}"
            parts += "credentials=${if (provider.credential == null) 0 else 1}"
        }
    }
    provider.customHeaders.map { it.name.lowercase() }.sorted().forEach { parts += "header:$it" }
    return MessageDigest.getInstance("SHA-256")
        .digest(parts.joinToString("\n").toByteArray())
        .joinToString("") { "%02x".format(it) }
}

internal fun credentialIdFor(provider: ProviderSetting, keyMaterial: String): String =
    routeIdentityHex("ren-route-v1\n" + canonicalProviderMaterial(provider, keyMaterial))

/** Route fingerprint for checks/health: endpoint + credential + model id + request shaping. */
internal fun routeFingerprint(provider: ProviderSetting, model: Model): String {
    val keyMaterial = when (provider) {
        is ProviderSetting.ApiKey -> splitApiKeys(provider.apiKey).firstOrNull().orEmpty()
        is ProviderSetting.Account -> accountKeyMaterial(provider)
    }
    val material = buildString {
        append("ren-route-v1\n")
        append(canonicalProviderMaterial(provider, keyMaterial))
        append("\nmodel:").append(model.modelId)
        model.customHeaders.sortedBy { it.name.lowercase() }.forEach {
            append("\nmodelHeader:").append(it.name.lowercase()).append('=').append(it.value)
        }
        model.customBodies.sortedBy { it.key }.forEach {
            append("\nmodelBody:").append(it.key).append('=').append(it.value.toString())
        }
        append("\ntools:").append(model.tools.map { it.toString() }.sorted().joinToString(","))
    }
    return routeIdentityHex(material)
}

/**
 * Whether this consent covers [model]: provider-wide future-model grants
 * cover any model of the provider; model-specific grants require the same
 * UUID and the same textual catalog id they were granted for.
 */
internal fun RouteConsent.matchesModel(model: Model): Boolean =
    (includeFutureModels && modelId == null) ||
        (modelId == model.id && modelTextId != null && modelTextId == model.modelId)

/**
 * Consent lookup. Route builders pass a single-credential provider copy, so
 * the check is exact per credential. Provider-level UI/probe queries pass the
 * full multi-key provider and mean "some credential of this provider is
 * consented" — never just the first key in the field.
 */
internal fun Settings.hasConsent(provider: ProviderSetting, model: Model, scope: ConsentScope): Boolean {
    val credentialIds = provider.resolvedCredentials().map { it.credentialId }.toSet()
    if (credentialIds.isEmpty()) return false
    return freeRouter.routeConsents.any { consent ->
        consent.providerId == provider.id &&
            consent.credentialId in credentialIds &&
            scope in consent.scopes &&
            consent.matchesModel(model)
    }
}

/** Exact per-credential consent, for probe/route execution rechecks. */
internal fun Settings.hasConsentForCredential(
    provider: ProviderSetting,
    credentialId: String,
    model: Model,
    scope: ConsentScope,
): Boolean = freeRouter.routeConsents.any { consent ->
    consent.providerId == provider.id &&
        consent.credentialId == credentialId &&
        scope in consent.scopes &&
        consent.matchesModel(model)
}

internal fun Settings.hasProbeConsent(provider: ProviderSetting, model: Model): Boolean =
    hasConsent(provider, model, ConsentScope.PROBE)

internal fun Settings.hasChatConsent(provider: ProviderSetting, model: Model): Boolean =
    hasConsent(provider, model, ConsentScope.CHAT)

internal fun Settings.hasProgrammingConsent(provider: ProviderSetting, model: Model): Boolean =
    hasConsent(provider, model, ConsentScope.PROGRAMMING)

/** Grants [scopes] for every current credential of [provider] and the given models. */
internal fun Settings.grantConsent(
    provider: ProviderSetting,
    models: List<Model>,
    scopes: Set<ConsentScope>,
    freeTierDeclared: Boolean = false,
    now: Long = System.currentTimeMillis(),
): Settings = grantConsentToCredentials(
    provider,
    provider.resolvedCredentials().map { it.credentialId }.toSet(),
    models,
    scopes,
    freeTierDeclared,
    now,
)

/**
 * Grants [scopes] only to the named credentials. Legacy migration uses this:
 * an ambiguous legacy grant must never spread to every key in the field.
 */
internal fun Settings.grantConsentToCredentials(
    provider: ProviderSetting,
    credentialIds: Set<String>,
    models: List<Model>,
    scopes: Set<ConsentScope>,
    freeTierDeclared: Boolean = false,
    now: Long = System.currentTimeMillis(),
): Settings {
    val grants = provider.resolvedCredentials().filter { it.credentialId in credentialIds }.flatMap { credential ->
        models.map { model ->
            RouteConsent(
                providerId = provider.id,
                credentialId = credential.credentialId,
                modelId = model.id,
                modelTextId = model.modelId,
                scopes = scopes,
                freeTierDeclared = freeTierDeclared,
                grantedAt = now,
            )
        }
    }
    val merged = (freeRouter.routeConsents + grants)
        .groupBy { listOf(it.providerId.toString(), it.credentialId, it.modelId.toString(), it.modelTextId.orEmpty()) }
        .values.map { group ->
            group.first().copy(
                scopes = group.flatMap { it.scopes }.toSet(),
                includeFutureModels = group.any { it.includeFutureModels },
                freeTierDeclared = group.any { it.freeTierDeclared },
                grantedAt = group.maxOf { it.grantedAt },
            )
        }
    return copy(freeRouter = freeRouter.copy(routeConsents = merged))
}

/**
 * Revokes [scopes] for every model/credential of [provider]. Unchecking a
 * provider in automatic-management UI calls this with PROBE+CHAT; an explicit
 * PROGRAMMING grant is only removed when the caller names it.
 */
internal fun Settings.revokeProviderConsent(provider: ProviderSetting, scopes: Set<ConsentScope>): Settings =
    copy(freeRouter = freeRouter.copy(routeConsents = freeRouter.routeConsents.mapNotNull { consent ->
        if (consent.providerId == provider.id) {
            consent.copy(scopes = consent.scopes - scopes).takeIf { it.scopes.isNotEmpty() }
        } else {
            consent
        }
    }))

internal fun Settings.revokeConsent(provider: ProviderSetting, model: Model, scope: ConsentScope): Settings {
    val credentialIds = provider.resolvedCredentials().map { it.credentialId }.toSet()
    return copy(freeRouter = freeRouter.copy(routeConsents = freeRouter.routeConsents.mapNotNull { consent ->
        if (consent.providerId == provider.id && consent.credentialId in credentialIds && consent.modelId == model.id) {
            consent.copy(scopes = consent.scopes - scope).takeIf { it.scopes.isNotEmpty() }
        } else {
            consent
        }
    }))
}

/** Opaque aliases can switch the underlying model without changing identity. */
internal fun isOpaqueAlias(provider: ProviderSetting, model: Model): Boolean =
    isPollinationsAnonymousProvider(provider) ||
        model.modelId == "openrouter/free" ||
        model.modelId in setOf("openai-fast", "openai") && isPollinationsAnonymousProvider(provider)

private fun BigDecimal?.isZeroPrice(): Boolean = this != null && compareTo(BigDecimal.ZERO) == 0
private fun BigDecimal?.isPositivePrice(): Boolean = this != null && compareTo(BigDecimal.ZERO) > 0

/**
 * Cost evidence for one route. Positive catalog price blocks automatic use;
 * zero price only confirms on the exact official OpenRouter endpoint with
 * readable prompt+completion prices; everything else needs user consent.
 */
internal fun Settings.costState(provider: ProviderSetting, model: Model): CostState {
    if (isPollinationsAnonymousProvider(provider)) {
        return if (model.modelId in setOf("openai-fast", "openai")) {
            CostState.KEYLESS_LIMITED
        } else {
            CostState.PAID_OR_UNKNOWN_BLOCKED
        }
    }
    val pricing = model.pricing
    if (pricing != null) {
        val values = pricing.components().map { it.toBigDecimalOrNull() }
        if (values.any { it.isPositivePrice() }) return CostState.PAID_OR_UNKNOWN_BLOCKED
        // A reported component we cannot read as a decimal might be a
        // positive charge in another shape; it never confirms zero and
        // blocks automatic use until the catalog is readable again.
        if (values.any { it == null }) return CostState.PAID_OR_UNKNOWN_BLOCKED
        val prompt = pricing.prompt?.toBigDecimalOrNull()
        val completion = pricing.completion?.toBigDecimalOrNull()
        if (isOfficialOpenRouterEndpoint(provider) && prompt.isZeroPrice() && completion.isZeroPrice() &&
            values.all { it.isZeroPrice() }
        ) {
            return CostState.ZERO_PRICE_CONFIRMED
        }
    }
    val credentialIds = provider.resolvedCredentials().map { it.credentialId }.toSet()
    val consents = freeRouter.routeConsents.filter {
        it.providerId == provider.id && it.credentialId in credentialIds &&
            it.matchesModel(model)
    }
    if (consents.any { it.freeTierDeclared }) return CostState.FREE_TIER_USER_AUTHORIZED
    if (consents.isNotEmpty()) return CostState.UNKNOWN_USER_AUTHORIZED
    return CostState.PAID_OR_UNKNOWN_BLOCKED
}

internal fun isOfficialOpenRouterEndpoint(provider: ProviderSetting): Boolean {
    val api = provider as? ProviderSetting.OpenAI ?: return false
    val url = runCatching { URI(api.baseUrl) }.getOrNull() ?: return false
    return url.scheme == "https" && url.host == "openrouter.ai" &&
        url.port in listOf(-1, 443) && url.userInfo == null && url.rawQuery == null && url.rawFragment == null &&
        url.path.trimEnd('/') == "/api/v1" && !api.useResponseApi && api.chatCompletionsPath == "/chat/completions" &&
        api.customHeaders.isEmpty()
}
