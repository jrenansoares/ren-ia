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
/**
 * Bounded access-order cache: evicts the least recently used entry instead
 * of clearing everything at the cap (a clear() at 1024 routes / 128 owners
 * made every lookup after a big upgrade recompute Keystore HMACs and
 * fingerprints on the main thread at once).
 */
internal class BoundedLruCache<K, V>(private val maxEntries: Int) {
    private val map = object : LinkedHashMap<K, V>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>): Boolean =
            size > maxEntries
    }

    @Synchronized fun get(key: K): V? = map[key]

    @Synchronized fun put(key: K, value: V) {
        map[key] = value
    }

    @Synchronized fun size(): Int = map.size
}

/** [BoundedLruCache] keyed by object identity, never by equals/hashCode. */
internal class BoundedIdentityCache<K : Any, V>(private val maxEntries: Int) {
    // Weak owner references: owners are provider/settings snapshots
    // carrying key material and model lists, so a strong key would retain
    // up to maxEntries dead snapshots. A cleared owner is purged on the
    // next access; retention is bounded by live owners and the LRU cap.
    private class IdKey(owner: Any) {
        private val ref = java.lang.ref.WeakReference(owner)
        private val hash = System.identityHashCode(owner)

        fun owner(): Any? = ref.get()

        override fun hashCode(): Int = hash

        override fun equals(other: Any?): Boolean {
            if (other !is IdKey) return false
            val mine = ref.get() ?: return false
            return mine === other.ref.get()
        }
    }

    private val map = object : LinkedHashMap<IdKey, V>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<IdKey, V>): Boolean =
            size > maxEntries
    }

    private var accessesSincePurge = 0

    private fun purgeCleared() {
        // Scanning every owner on every lookup would tax the hot path this
        // cache exists to speed up; cleared entries are bounded by the LRU
        // cap anyway, so purge periodically instead.
        if (++accessesSincePurge < 128 && map.size < maxEntries) return
        accessesSincePurge = 0
        map.keys.removeAll { it.owner() == null }
    }

    @Synchronized fun get(key: K): V? {
        purgeCleared()
        return map[IdKey(key)]
    }

    @Synchronized fun put(key: K, value: V) {
        purgeCleared()
        map[IdKey(key)] = value
    }

    @Synchronized fun getOrPut(key: K, create: () -> V): V {
        purgeCleared()
        return map.getOrPut(IdKey(key), create)
    }

    @Synchronized fun size(): Int {
        purgeCleared()
        return map.size
    }
}

// Per-model main-thread lookups re-resolve credentials and fingerprints for
// the same provider instance thousands of times per recomposition. Memoize
// by object identity: a changed provider is a new instance, so nothing
// stale can survive an edit. LRU-bounded: owners are provider snapshots
// carrying apiKey material, so old snapshots must not be retained beyond
// the cap — the least recently used owner is evicted, not everything.
private const val IDENTITY_MEMO_MAX_ENTRIES_PER_OWNER = 512

private val identityMemoCache =
    BoundedIdentityCache<Any, LinkedHashMap<String, String>>(128)

internal fun identityMemo(owner: Any, key: String, compute: () -> String): String {
    // Per-owner LRU cap as well as the owner cap: one provider snapshot
    // with hundreds of models must not retain unbounded memo entries.
    val entries = identityMemoCache.getOrPut(owner) {
        object : LinkedHashMap<String, String>(16, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, String>,
            ): Boolean = size > IDENTITY_MEMO_MAX_ENTRIES_PER_OWNER
        }
    }
    synchronized(entries) {
        entries[key]?.let { cached ->
            // The ephemeral fallback is never served from any cache layer:
            // if the Keystore recovers, the next lookup recomputes the
            // real identity instead of inheriting the process-local one.
            if (!cached.startsWith("ephemeral:")) return cached
            entries.remove(key)
        }
    }
    val computed = compute()
    if (!computed.startsWith("ephemeral:")) {
        synchronized(entries) { entries[key] = computed }
    }
    return computed
}

private val resolvedCredentialsCache =
    BoundedIdentityCache<ProviderSetting, List<ResolvedCredential>>(128)

internal fun ProviderSetting.resolvedCredentials(): List<ResolvedCredential> {
    resolvedCredentialsCache.get(this)?.let { cached ->
        if (cached.none { it.credentialId.startsWith("ephemeral:") }) return cached
    }
    val resolved = resolveCredentialsUncached()
    // Ephemeral credential ids are never cached per instance either: the
    // software-HMAC fallback is cheap, and caching it would keep serving
    // the process-local identity after the Keystore recovers.
    if (resolved.none { it.credentialId.startsWith("ephemeral:") }) {
        resolvedCredentialsCache.put(this, resolved)
    }
    return resolved
}

private fun ProviderSetting.resolveCredentialsUncached(): List<ResolvedCredential> = when (this) {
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

private val HEX_DIGITS = "0123456789abcdef".toCharArray()

private fun ByteArray.toHex(): String {
    val out = CharArray(size * 2)
    forEachIndexed { i, byte ->
        val v = byte.toInt() and 0xFF
        out[i * 2] = HEX_DIGITS[v shr 4]
        out[i * 2 + 1] = HEX_DIGITS[v and 0x0F]
    }
    return String(out)
}

internal fun normalizeEndpoint(baseUrl: String): String {
    val trimmed = baseUrl.trim().trimEnd('/')
    // Fast path for the common shape (identity lookups run per model):
    // scheme://host[:port][/path] with no userinfo, query or fragment.
    // Anything else takes the URI path below, unchanged.
    val schemeEnd = trimmed.indexOf("://")
    if (schemeEnd > 0 && trimmed.none { it == '?' || it == '#' || it == '@' || it.isWhitespace() }) {
        val scheme = trimmed.substring(0, schemeEnd).lowercase()
        val rest = trimmed.substring(schemeEnd + 3)
        val pathStart = rest.indexOf('/')
        val authority = if (pathStart >= 0) rest.substring(0, pathStart) else rest
        val path = if (pathStart >= 0) rest.substring(pathStart).trimEnd('/') else ""
        val portSep = authority.lastIndexOf(':')
        val host = if (portSep > 0) authority.substring(0, portSep) else authority
        val port = if (portSep > 0) authority.substring(portSep + 1).toIntOrNull() else null
        if (host.isNotEmpty() && (portSep <= 0 || port != null) && !host.contains('[')) {
            val portPart = when {
                port == null -> ""
                scheme == "https" && port == 443 -> ""
                scheme == "http" && port == 80 -> ""
                else -> ":$port"
            }
            return "$scheme://${host.lowercase()}$portPart$path"
        }
    }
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

    // Last Keystore failure. While it is recent, identity computation
    // skips the Keystore attempt and the cache-key digest and computes
    // the ephemeral HMAC directly — the value is still recomputed on
    // every call and never cached; only the doomed Keystore round-trip
    // is skipped. After the window, the next lookup retries the Keystore,
    // so recovery is picked up without a restart.
    @Volatile var lastKeystoreFailureMs: Long = 0L

    fun keystoreRecentlyFailed(nowMs: Long): Boolean =
        lastKeystoreFailureMs > 0L && nowMs - lastKeystoreFailureMs < 60_000L
}

// Identity lookups run per model on the main thread (selector, Chaves,
// ranking): thousands of Keystore HMACs per recomposition ANR'd the app on
// a real upgrade with many providers/models. Cache by digest of the
// material — never the material itself, which contains key data.
private val routeIdentityCache = BoundedLruCache<String, String>(1024)

internal fun routeIdentityCacheSizeForTest(): Int = routeIdentityCache.size()

internal fun routeIdentityHex(material: String): String {
    if (EphemeralIdentityKey.keystoreRecentlyFailed(System.currentTimeMillis())) {
        return ephemeralIdentityHex(material)
    }
    val cacheKey = MessageDigest.getInstance("SHA-256")
        .digest(material.toByteArray(Charsets.UTF_8))
        .toHex()
    routeIdentityCache.get(cacheKey)?.let { return it }
    val computed = computeRouteIdentityHex(material)
    // The ephemeral fallback dies with the process and must never be
    // served from cache as if it were a stable Keystore identity; if the
    // Keystore recovers, the next lookup must recompute the real one.
    if (!computed.startsWith("ephemeral:")) {
        routeIdentityCache.put(cacheKey, computed)
    }
    return computed
}

private fun ephemeralIdentityHex(material: String): String {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(EphemeralIdentityKey.key, "HmacSHA256"))
    return "ephemeral:" + mac.doFinal(material.toByteArray(Charsets.UTF_8))
        .toHex()
}

private fun computeRouteIdentityHex(material: String): String =
    runCatching { SecretCipher.hmacHex(material) }.getOrElse {
        EphemeralIdentityKey.lastKeystoreFailureMs = System.currentTimeMillis()
        if (!EphemeralIdentityKey.warned) {
            EphemeralIdentityKey.warned = true
            runCatching {
                android.util.Log.w(
                    "RouteIdentity",
                    "Keystore HMAC unavailable; route identities are ephemeral for this process",
                )
            }
        }
        ephemeralIdentityHex(material)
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
        .toHex()
}

internal fun credentialIdFor(provider: ProviderSetting, keyMaterial: String): String =
    routeIdentityHex("ren-route-v1\n" + canonicalProviderMaterial(provider, keyMaterial))

/**
 * The model-side material [routeFingerprint] hashes. Memo keys must include
 * it: a Model copy keeping the same UUID but changing modelId/headers/
 * bodies/tools under the same provider instance is a different route and
 * must never be served the old fingerprint.
 */
internal fun modelRouteMaterial(model: Model): String = buildString {
    append("\nmodel:").append(model.modelId)
    model.customHeaders.sortedBy { it.name.lowercase() }.forEach {
        append("\nmodelHeader:").append(it.name.lowercase()).append('=').append(it.value)
    }
    model.customBodies.sortedBy { it.key }.forEach {
        append("\nmodelBody:").append(it.key).append('=').append(it.value.toString())
    }
    append("\ntools:").append(model.tools.map { it.toString() }.sorted().joinToString(","))
}

/** Route fingerprint for checks/health: endpoint + credential + model id + request shaping. */
internal fun routeFingerprint(provider: ProviderSetting, model: Model): String {
    val keyMaterial = when (provider) {
        is ProviderSetting.ApiKey -> splitApiKeys(provider.apiKey).firstOrNull().orEmpty()
        is ProviderSetting.Account -> accountKeyMaterial(provider)
    }
    val material = buildString {
        append("ren-route-v1\n")
        append(canonicalProviderMaterial(provider, keyMaterial))
        append(modelRouteMaterial(model))
    }
    return routeIdentityHex(material)
}

/** Opaque aliases can switch the underlying model without changing identity. */
internal fun isOpaqueAlias(provider: ProviderSetting, model: Model): Boolean =
    isKeylessAnonymousProvider(provider) ||
        model.modelId == "openrouter/free" ||
        model.modelId == "kilo-auto/free"

private fun BigDecimal?.isZeroPrice(): Boolean = this != null && compareTo(BigDecimal.ZERO) == 0
private fun BigDecimal?.isPositivePrice(): Boolean = this != null && compareTo(BigDecimal.ZERO) > 0

/**
 * Cost evidence for one route. Positive catalog price blocks automatic use;
 * zero price only confirms on the exact official OpenRouter endpoint with
 * readable prompt+completion prices; everything else needs user consent.
 */
internal fun Settings.costState(provider: ProviderSetting, model: Model): CostState {
    if (isKeylessAnonymousProvider(provider)) {
        return if (isKeylessStarterModel(provider, model)) {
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
    // Unknown catalog cost (pricing == null) is authorized only by trust
    // of user origin (or preserved Programming trust); a migration-granted
    // chat record never authorizes a price nobody has read.
    if (pricing == null) {
        return if (hasUserChatTrust(provider) || hasProgrammingTrust(provider)) {
            CostState.FREE_TIER_USER_AUTHORIZED
        } else {
            CostState.PAID_OR_UNKNOWN_BLOCKED
        }
    }
    // Readable non-positive price: the one provider-trust confirmation
    // (chat or programming) authorizes it; without it, manual-only.
    if (hasChatTrust(provider) || hasProgrammingTrust(provider)) {
        return CostState.FREE_TIER_USER_AUTHORIZED
    }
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
