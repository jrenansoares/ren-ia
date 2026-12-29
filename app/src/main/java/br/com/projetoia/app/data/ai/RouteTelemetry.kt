package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.Settings
import kotlinx.serialization.Serializable
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.uuid.Uuid

internal const val CHAT_TELEMETRY_HALF_LIFE_MS = 7L * 24L * 60L * 60L * 1_000L
internal const val PROGRAMMING_TELEMETRY_HALF_LIFE_MS = 14L * 24L * 60L * 60L * 1_000L

internal const val LEGACY_HEALTH_WEIGHT_FACTOR = 0.25
internal const val LEGACY_HEALTH_MAX_MIGRATED_WEIGHT = 1.5

private const val Z_SCORE_P75 = 0.6744897501960817
private const val SHORT_BUCKET_MAX_TOKENS = 1_500
private const val MEDIUM_BUCKET_MAX_TOKENS = 8_000
private const val MAX_REASONABLE_TPS = 10_000.0

/**
 * Output speed only when the window can mean something: a short reply
 * delivered in one buffered burst is not 1600 tok/s. Below a sustained
 * second or 32 output tokens there is no measurement, on screen or in
 * telemetry.
 */
internal fun measuredTps(completionTokens: Int?, windowMs: Long): Double? {
    if (completionTokens == null || completionTokens < 32 || windowMs < 1_000L) return null
    return (completionTokens * 1_000.0) / windowMs
}

/** Telemetry mode: normal chat and programming decay at different half-lives. */
@Serializable
enum class TelemetryMode {
    CHAT,
    PROGRAMMING,
}

/** Coarse input-size bucket for passive telemetry (stores bucket enum only, never content). */
@Serializable
enum class InputSizeBucket {
    SHORT,
    MEDIUM,
    LONG,
}

internal fun TelemetryMode.halfLifeMs(): Long = when (this) {
    TelemetryMode.CHAT -> CHAT_TELEMETRY_HALF_LIFE_MS
    TelemetryMode.PROGRAMMING -> PROGRAMMING_TELEMETRY_HALF_LIFE_MS
}

internal fun decayFactor(elapsedMs: Long, halfLifeMs: Long): Double {
    if (elapsedMs <= 0L || halfLifeMs <= 0L) return 1.0
    return 2.0.pow(-elapsedMs.toDouble() / halfLifeMs.toDouble())
}

/** Numeric input size estimate used only for bucketing; never stores or logs message content. */
internal fun estimateInputTokens(messages: List<UIMessage>, toolCount: Int = 0): Int {
    var chars = 0L
    var mediaTokens = 0L
    messages.forEach { message ->
        message.parts.forEach { part ->
            when (part) {
                is UIMessagePart.Text -> chars += part.text.length
                is UIMessagePart.Reasoning -> chars += part.reasoning.length
                is UIMessagePart.Tool -> {
                    chars += part.toolName.length + part.input.length
                    part.output.forEach { out ->
                        if (out is UIMessagePart.Text) chars += out.text.length
                        else mediaTokens += 256L
                    }
                }
                is UIMessagePart.Image,
                is UIMessagePart.Audio,
                is UIMessagePart.Video,
                is UIMessagePart.Document -> mediaTokens += 512L
                is UIMessagePart.ServerTool -> chars += part.toolName.length + 128L
                else -> Unit
            }
        }
    }
    val textTokens = (chars + 3L) / 4L
    val toolTokens = toolCount.coerceAtLeast(0).toLong() * 120L
    return (textTokens + mediaTokens + toolTokens).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

internal fun inputSizeBucketForTokens(estimatedTokens: Int): InputSizeBucket = when {
    estimatedTokens < SHORT_BUCKET_MAX_TOKENS -> InputSizeBucket.SHORT
    estimatedTokens < MEDIUM_BUCKET_MAX_TOKENS -> InputSizeBucket.MEDIUM
    else -> InputSizeBucket.LONG
}

internal fun inputSizeBucketForMessages(messages: List<UIMessage>, toolCount: Int = 0): InputSizeBucket =
    inputSizeBucketForTokens(estimateInputTokens(messages, toolCount))

/** Chunks that carry metadata or framing only and must never count as meaningful TTFT. */
internal fun StreamChunk.isMetadataOrFramingChunk(): Boolean = when (this) {
    is StreamChunk.ResponseMetadata,
    is StreamChunk.Usage,
    is StreamChunk.Annotations,
    is StreamChunk.TextStart,
    is StreamChunk.TextEnd,
    is StreamChunk.ReasoningStart,
    is StreamChunk.ReasoningEnd,
    is StreamChunk.ToolCallEnd,
    is StreamChunk.ToolCallOutput,
    is StreamChunk.ServerToolInputEnd,
    is StreamChunk.ServerToolEnd,
    is StreamChunk.ImageStart,
    is StreamChunk.ImageEnd,
    is StreamChunk.Finish -> true
    else -> false
}

/** Non-whitespace reasoning delta: tracked separately from meaningful output TTFT. */
internal fun StreamChunk.isReasoningContentChunk(): Boolean =
    this is StreamChunk.ReasoningDelta && text.any { !it.isWhitespace() }

/**
 * First meaningful user-visible or actionable output token.
 * Excludes metadata, framing, reasoning deltas, and whitespace-only text deltas.
 */
internal fun StreamChunk.isMeaningfulOutputChunk(): Boolean = when (this) {
    is StreamChunk.TextDelta -> text.any { !it.isWhitespace() }
    is StreamChunk.ToolCallStart -> toolName.isNotBlank()
    is StreamChunk.ToolCallDelta -> toolNameDelta.isNotBlank() || inputDelta.isNotBlank()
    is StreamChunk.ServerToolStart -> toolName.isNotBlank()
    is StreamChunk.ServerToolInputDelta -> inputDelta.isNotBlank()
    is StreamChunk.ImageDelta -> data.isNotBlank()
    is StreamChunk.ImageSnapshot -> data.isNotBlank()
    else -> false
}

/** Whether a complete assistant message contains meaningful output (reasoning alone is not output). */
internal fun UIMessage.hasMeaningfulOutput(): Boolean = parts.any { part ->
    when (part) {
        is UIMessagePart.Text -> part.text.any { !it.isWhitespace() }
        is UIMessagePart.Tool -> part.toolName.isNotBlank()
        is UIMessagePart.ServerTool -> part.toolName.isNotBlank()
        is UIMessagePart.Image -> part.url.isNotBlank()
        is UIMessagePart.Audio -> part.url.isNotBlank()
        is UIMessagePart.Video -> part.url.isNotBlank()
        is UIMessagePart.Document -> part.url.isNotBlank()
        is UIMessagePart.Reasoning -> false
        else -> false
    }
}

/**
 * Exponentially-decayed telemetry per (provider, credential, model, mode, inputBucket).
 * Stores only aggregated timings and numeric weights — never prompts, replies or secrets.
 */
@Serializable
data class RouteTelemetryStats(
    val providerId: Uuid,
    val credentialId: String,
    val modelId: Uuid,
    val fingerprint: String,
    val mode: TelemetryMode,
    val inputBucket: InputSizeBucket,
    val decayedSuccesses: Double = 0.0,
    val decayedFailures: Double = 0.0,
    val decayedEmptyFailures: Double = 0.0,
    val decayedToolFailures: Double = 0.0,
    val sampleCount: Long = 0L,
    /** Meaningful output TTFT (excludes metadata chunks and reasoning deltas). */
    val ttftWeight: Double = 0.0,
    val ttftMeanMs: Double = 0.0,
    val ttftVarianceMs2: Double = 0.0,
    /** Reasoning-only time-to-first-token, tracked separately from meaningful TTFT. */
    val reasoningTtftWeight: Double = 0.0,
    val reasoningTtftMeanMs: Double = 0.0,
    /** Total request latency in ms. */
    val totalLatencyWeight: Double = 0.0,
    val totalLatencyMeanMs: Double = 0.0,
    /** Output generation speed in tokens/sec. */
    val outputSpeedWeight: Double = 0.0,
    val outputSpeedMeanTps: Double = 0.0,
    val updatedAt: Long = 0L,
    val migratedFromLegacy: Boolean = false,
) {
    fun decayedAt(now: Long): RouteTelemetryStats {
        if (updatedAt <= 0L || now <= updatedAt) return this
        val factor = decayFactor(now - updatedAt, mode.halfLifeMs())
        return copy(
            decayedSuccesses = decayedSuccesses * factor,
            decayedFailures = decayedFailures * factor,
            decayedEmptyFailures = decayedEmptyFailures * factor,
            decayedToolFailures = decayedToolFailures * factor,
            ttftWeight = ttftWeight * factor,
            reasoningTtftWeight = reasoningTtftWeight * factor,
            totalLatencyWeight = totalLatencyWeight * factor,
            outputSpeedWeight = outputSpeedWeight * factor,
            updatedAt = now,
        )
    }

    fun estimatedTtftP75Ms(now: Long = updatedAt): Double? {
        val current = decayedAt(now)
        if (current.ttftWeight < 1e-6 || current.ttftMeanMs <= 0.0) return null
        val stdDev = sqrt(current.ttftVarianceMs2.coerceAtLeast(0.0))
        return (current.ttftMeanMs + Z_SCORE_P75 * stdDev).coerceAtLeast(1.0)
    }

    fun reliabilityAt(
        now: Long = updatedAt,
        priorSuccesses: Double = 2.0,
        priorTotal: Double = 3.0,
    ): Double {
        val current = decayedAt(now)
        return (current.decayedSuccesses + priorSuccesses) /
            (current.decayedSuccesses + current.decayedFailures + priorTotal)
    }

    internal fun withObservation(observation: RouteObservation, now: Long): RouteTelemetryStats {
        val base = decayedAt(now)
        val weight = observation.observationWeight.coerceIn(0.05, 5.0)
        val isEmptyFailure = observation.emptyOutput || observation.failureClass == FailureClass.EMPTY_OUTPUT
        val isToolFailure = observation.failureClass == FailureClass.INVALID_TOOL_CALL
        val effectiveSucceeded = observation.succeeded && !isEmptyFailure && !isToolFailure

        var nextTtftWeight = base.ttftWeight
        var nextTtftMean = base.ttftMeanMs
        var nextTtftVar = base.ttftVarianceMs2
        val timeoutSampleMs = if (!effectiveSucceeded &&
            observation.failureClass == FailureClass.TIMEOUT
        ) {
            maxOf(observation.durationMs, 6_000L)
        } else {
            null
        }
        if ((effectiveSucceeded && observation.meaningfulTtftMs != null && observation.meaningfulTtftMs > 0L) ||
            timeoutSampleMs != null
        ) {
            val sample = (timeoutSampleMs ?: observation.meaningfulTtftMs!!).toDouble()
            val wPrev = nextTtftWeight
            val wNew = wPrev + weight
            if (wPrev <= 1e-9) {
                nextTtftMean = sample
                nextTtftVar = 0.0
            } else {
                val delta = sample - nextTtftMean
                nextTtftMean += (weight / wNew) * delta
                nextTtftVar = (wPrev * (nextTtftVar + (weight / wNew) * delta * delta)) / wNew
            }
            nextTtftWeight = wNew
        }

        var nextReasoningWeight = base.reasoningTtftWeight
        var nextReasoningMean = base.reasoningTtftMeanMs
        if (observation.reasoningTtftMs != null && observation.reasoningTtftMs > 0L) {
            val sample = observation.reasoningTtftMs.toDouble()
            val wPrev = nextReasoningWeight
            val wNew = wPrev + weight
            nextReasoningMean = if (wPrev <= 1e-9) sample else nextReasoningMean + (weight / wNew) * (sample - nextReasoningMean)
            nextReasoningWeight = wNew
        }

        var nextTotalWeight = base.totalLatencyWeight
        var nextTotalMean = base.totalLatencyMeanMs
        if (effectiveSucceeded && observation.totalLatencyMs != null && observation.totalLatencyMs > 0L) {
            val sample = observation.totalLatencyMs.toDouble()
            val wPrev = nextTotalWeight
            val wNew = wPrev + weight
            nextTotalMean = if (wPrev <= 1e-9) sample else nextTotalMean + (weight / wNew) * (sample - nextTotalMean)
            nextTotalWeight = wNew
        }

        var nextSpeedWeight = base.outputSpeedWeight
        var nextSpeedMean = base.outputSpeedMeanTps
        val observedTps = observation.outputTokensPerSecond
        if (effectiveSucceeded && observedTps != null && observedTps.isFinite() && observedTps > 0.0) {
            val bounded = observedTps.coerceIn(0.1, MAX_REASONABLE_TPS)
            val wPrev = nextSpeedWeight
            val wNew = wPrev + weight
            nextSpeedMean = if (wPrev <= 1e-9) bounded else nextSpeedMean + (weight / wNew) * (bounded - nextSpeedMean)
            nextSpeedWeight = wNew
        }

        return base.copy(
            decayedSuccesses = base.decayedSuccesses + if (effectiveSucceeded) weight else 0.0,
            decayedFailures = base.decayedFailures + if (effectiveSucceeded) 0.0 else weight,
            decayedEmptyFailures = base.decayedEmptyFailures + if (isEmptyFailure) weight else 0.0,
            decayedToolFailures = base.decayedToolFailures + if (isToolFailure) weight else 0.0,
            sampleCount = (base.sampleCount + 1L).coerceAtMost(Long.MAX_VALUE - 1L),
            ttftWeight = nextTtftWeight,
            ttftMeanMs = nextTtftMean,
            ttftVarianceMs2 = nextTtftVar,
            reasoningTtftWeight = nextReasoningWeight,
            reasoningTtftMeanMs = nextReasoningMean,
            totalLatencyWeight = nextTotalWeight,
            totalLatencyMeanMs = nextTotalMean,
            outputSpeedWeight = nextSpeedWeight,
            outputSpeedMeanTps = nextSpeedMean,
            updatedAt = now,
        )
    }
}

/**
 * Migrates legacy [ModelRouteHealth] into low-weight reliability telemetry only.
 * Legacy `responseMs` mixed streaming TTFT and non-streaming totals, so it NEVER becomes TTFT.
 */
internal fun migrateLegacyHealthToTelemetry(
    health: ModelRouteHealth,
    credentialId: String,
    fingerprint: String,
): RouteTelemetryStats? {
    val total = health.successes + health.failures
    if (total <= 0) return null
    val scale = minOf(LEGACY_HEALTH_WEIGHT_FACTOR, LEGACY_HEALTH_MAX_MIGRATED_WEIGHT / total.toDouble())
    return RouteTelemetryStats(
        providerId = health.providerId,
        credentialId = credentialId,
        modelId = health.modelId,
        fingerprint = fingerprint,
        mode = TelemetryMode.CHAT,
        inputBucket = InputSizeBucket.SHORT,
        decayedSuccesses = health.successes * scale,
        decayedFailures = health.failures * scale,
        sampleCount = 0L,
        ttftWeight = 0.0,
        ttftMeanMs = 0.0,
        ttftVarianceMs2 = 0.0,
        reasoningTtftWeight = 0.0,
        reasoningTtftMeanMs = 0.0,
        totalLatencyWeight = 0.0,
        totalLatencyMeanMs = 0.0,
        outputSpeedWeight = 0.0,
        outputSpeedMeanTps = 0.0,
        updatedAt = health.updatedAt,
        migratedFromLegacy = true,
    )
}

// Telemetry lookups run per model during ranking; scanning every stats
// record per model is quadratic on a big upgrade. Same per-instance index
// as checks/health (see routeRecordIndex); only the few candidates for
// this provider+model are fingerprint-checked. Order/last-wins preserved.
private fun Settings.telemetryCandidates(
    provider: ProviderSetting,
    model: Model,
): List<RouteTelemetryStats> =
    routeRecordIndex(
        freeRouter.routeTelemetry, "telemetry", freeRouter.routeTelemetry, { it.providerId }, { it.modelId },
    )[provider.id to model.id].orEmpty()

// Fingerprint per credential, computed once per lookup: recomputing it
// per candidate record multiplies identity work by the candidate count
// (and ephemeral identities are deliberately never memoised).
private fun ProviderSetting.fingerprintsByCredential(model: Model): Map<String, String> =
    resolvedCredentials().associate { credential ->
        credential.credentialId to modelCheckFingerprint(credential.provider, model)
    }

internal fun Settings.routeTelemetry(
    provider: ProviderSetting,
    model: Model,
    mode: TelemetryMode,
    inputBucket: InputSizeBucket,
): RouteTelemetryStats? {
    val fingerprints = provider.fingerprintsByCredential(model)
    return telemetryCandidates(provider, model).lastOrNull { stats ->
        stats.mode == mode &&
            stats.inputBucket == inputBucket &&
            fingerprints[stats.credentialId] == stats.fingerprint
    }
}

internal fun Settings.routeTelemetryForMode(
    provider: ProviderSetting,
    model: Model,
    mode: TelemetryMode,
): List<RouteTelemetryStats> {
    val fingerprints = provider.fingerprintsByCredential(model)
    return telemetryCandidates(provider, model).filter { stats ->
        stats.mode == mode &&
            fingerprints[stats.credentialId] == stats.fingerprint
    }
}
