package br.com.projetoia.app.data.ai.opencode

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.provider.TextGenerationResult
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * One ephemeral OpenAI-compatible endpoint on loopback per OpenCode turn, authenticated by a random token.
 * Provider keys never leave the app: [complete] runs the app's routing, cost policy and provider adapters.
 */
internal class OpenAiCompatGateway(
    owner: CoroutineScope,
    private val complete: suspend (OpenAiBridgeRequest) -> TextGenerationResult,
) {
    private val requests = CoroutineScope(owner.coroutineContext + SupervisorJob(owner.coroutineContext[Job]))
    val token: String = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
        routing {
            post("/v1/chat/completions") { handle() }
        }
    }

    /** Returns the base URL OpenCode must use, ending in /v1. */
    suspend fun start(): String {
        server.start(wait = false)
        val port = server.engine.resolvedConnectors().single().port
        return "http://127.0.0.1:$port/v1"
    }

    fun close() {
        requests.cancel()
        server.stop(0, 500)
    }

    private suspend fun RoutingContext.handle() {
        val provided = call.request.headers[HttpHeaders.Authorization]?.removePrefix("Bearer ")
            ?: call.request.headers["x-api-key"]
        if (provided == null || !MessageDigest.isEqual(provided.toByteArray(), token.toByteArray())) {
            call.respondText(error("Invalid gateway credential"), ContentType.Application.Json, HttpStatusCode.Unauthorized)
            return
        }
        val length = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (length == null || length !in 1..MAX_BODY_BYTES) {
            call.respondText(error("A bounded Content-Length is required"), ContentType.Application.Json, HttpStatusCode.PayloadTooLarge)
            return
        }
        try {
            val request = OpenAiBridgeCodec.decode(Json.parseToJsonElement(call.receiveText()).jsonObject)
            val result = requests.async { complete(request) }.await()
            call.response.headers.append(HttpHeaders.CacheControl, "no-store")
            if (request.stream) {
                call.respondText(OpenAiBridgeCodec.sse(result, request.model), ContentType.Text.EventStream)
            } else {
                call.respondText(OpenAiBridgeCodec.completion(result, request.model).toString(), ContentType.Application.Json)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            call.respondText(error("Unsupported gateway request"), ContentType.Application.Json, HttpStatusCode.BadRequest)
        } catch (e: Exception) {
            // Provider exceptions may carry request bodies or credentials: never pass them to Linux.
            call.respondText(
                error("Nenhuma IA gratuita compatível respondeu. Os arquivos foram preservados."),
                ContentType.Application.Json,
                HttpStatusCode.BadGateway,
            )
        }
    }

    private fun error(message: String) = buildJsonObject {
        put("error", buildJsonObject {
            put("message", message)
            put("type", "gateway_error")
        })
    }.toString()

    companion object {
        private const val MAX_BODY_BYTES = 16L * 1024 * 1024
    }
}
