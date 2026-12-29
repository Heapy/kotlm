package io.heapy.kotlm.api

import io.heapy.kotlm.ApplicationModule
import io.heapy.kotlm.ClientConfig
import io.heapy.kotlm.array
import io.heapy.kotlm.codex.CodexAuthException
import io.heapy.kotlm.codex.CodexRequest
import io.heapy.kotlm.codex.SseCollector
import io.heapy.kotlm.codex.UpstreamProtocolException
import io.heapy.kotlm.json
import io.heapy.kotlm.long
import io.heapy.kotlm.obj
import io.heapy.kotlm.outputText
import io.heapy.kotlm.string
import io.heapy.kotlm.usageTokens
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.utils.io.readBuffer
import io.ktor.utils.io.readLine
import io.ktor.utils.io.writeStringUtf8
import java.io.IOException
import java.util.UUID
import kotlinx.io.readByteArray
import kotlinx.serialization.json.JsonObject

private const val MAX_STREAM_CHARACTERS = 8_000_000

internal suspend fun ApplicationCall.proxy(module: ApplicationModule, client: ClientConfig, input: InferenceRequest) {
    val key = module.config.platformKey(client)
    val requestId = request.headers["X-Request-Id"] ?: UUID.randomUUID().toString()
    val reason = if (input.codex == null) {
        "platform_only"
    } else {
        try {
            module.upstream.execute(input.codex, requestId) { upstream ->
                module.countProvider(client.name, input.endpoint.label, "codex", "primary")
                when {
                    !upstream.status.isSuccess() -> codexError(module, client, input, upstream, key != null)
                    input.codex is CodexRequest.Responses -> relayResponses(module, client, input, upstream, input.codex, key != null)
                    else -> {
                        relayNative(module, client, input, upstream)
                        null
                    }
                }
            }
        } catch (error: CodexAuthException) {
            if (key == null || (!error.reloginRequired && error.code != "codex_rate_limited")) throw error
            if (error.code == "codex_rate_limited") "quota" else "auth"
        }
    } ?: return

    if (key == null) {
        throw RequestException("This operation requires OpenAI API access", "unsupported_operation")
    }
    module.countProvider(client.name, input.endpoint.label, "openai", reason)
    platformRequest(module, client, input, key, requestId)
}

private fun rejection(error: JsonObject): String? = when (error.string("code") ?: error.string("type")) {
    "insufficient_quota", "usage_limit_reached", "rate_limit_exceeded", "quota_exceeded" -> "quota"
    "subscription_expired", "subscription_required", "subscription_inactive", "invalid_token" -> "auth"
    "model_not_found", "unsupported_model", "model_not_supported", "unsupported_parameter",
    "unsupported_endpoint", "model_not_available" -> "unsupported"
    else -> null
}

private suspend fun ApplicationCall.codexError(
    module: ApplicationModule,
    client: ClientConfig,
    input: InferenceRequest,
    upstream: HttpResponse,
    paid: Boolean,
): String? {
    val status = upstream.status.value
    module.countUpstreamError("http_$status")
    val bytes = upstream.bodyAsChannel().readBuffer(64 * 1024L).readByteArray()
    val body = runCatching { json.parseToJsonElement(bytes.decodeToString()) as JsonObject }.getOrNull()
    val error = body?.obj("error") ?: body?.obj("detail") ?: body
    val detail = body?.string("detail") ?: error?.string("message").orEmpty()
    val reason = when (status) {
        401, 402 -> "auth"
        429 -> "quota"
        404, 405 -> "unsupported"
        400, 403, 422 -> when {
            detail.contains("subscription has expired", ignoreCase = true) -> "auth"
            detail.startsWith("Unsupported parameter", ignoreCase = true) ||
                detail.contains("not supported when using Codex with a ChatGPT account", ignoreCase = true) -> "unsupported"
            else -> error?.let(::rejection)
        }
        else -> null
    }
    if (paid && reason != null) return reason
    module.countRequest(client.name, input.endpoint.label, "upstream_error")
    val code = if (status in setOf(400, 403, 404, 422, 429)) status else 502
    respondError(HttpStatusCode.fromValue(code), "upstream_error", "Codex returned HTTP $status",
        upstream.headers["Retry-After"]?.toIntOrNull())
    return null
}

internal suspend fun ApplicationCall.relayResponses(
    module: ApplicationModule,
    client: ClientConfig,
    input: InferenceRequest,
    upstream: HttpResponse,
    codex: CodexRequest.Responses? = null,
    allowFallback: Boolean = false,
): String? {
    val chat = input.endpoint == Endpoint.CHAT
    val forward = input.stream && !chat
    val model = codex?.body?.string("model").orEmpty()
    val created = System.currentTimeMillis() / 1000
    val chunks = if (input.stream && chat) ChatStream(model, created, !input.hideUsage) else null
    val pending = StringBuilder()
    // Platform has no further fallback, so its preamble can be forwarded immediately.
    var started = codex == null
    var declined: String? = null
    var forwardedFailure: JsonObject? = null
    var nextSequence = 0L
    val collector = SseCollector(collectOutput = !forward) { event ->
        nextSequence = (event.long("sequence_number") ?: nextSequence) + 1
        when (event.string("type")) {
            "response.created", "response.in_progress", "ping" -> Unit
            "error", "response.failed" -> {
                val result = event.obj("response") ?: event
                if (!started && allowFallback && result.array("output").isNullOrEmpty() && usageTokens(result) == (0L to 0L)) {
                    declined = rejection(result.obj("error") ?: result)
                }
                if (forward) forwardedFailure = result
                started = true
            }
            else -> started = true
        }
        if (chunks != null) pending.append(chunks.accept(event))
    }
    val channel = upstream.bodyAsChannel()
    var size = 0

    suspend fun readEvent(): Boolean {
        while (!collector.finished) {
            val line = try {
                channel.readLine() ?: return false
            } catch (error: IOException) {
                if (!started || !input.stream) throw error
                throw UpstreamProtocolException("Upstream stream interrupted")
            }
            size += line.length + 1
            if (size > MAX_STREAM_CHARACTERS) throw UpstreamProtocolException("Upstream response too large")
            if (forward) pending.appendLine(line)
            try {
                collector.feed(line)
            } catch (error: UpstreamProtocolException) {
                if (declined == null && forwardedFailure == null) throw error
            }
            if (line.isEmpty()) return true
        }
        return false
    }

    // Keep only the preamble until we know the provider accepted the request.
    while (readEvent()) {
        declined?.let { return it }
        if (input.stream && pending.isNotEmpty() && started) {
            respondBytesWriter(ContentType.Text.EventStream) {
                fun countFailure() {
                    module.countUpstreamError("stream_failed")
                    module.countRequest(client.name, input.endpoint.label, "upstream_error")
                }
                try {
                    do {
                        if (pending.isNotEmpty()) {
                            writeStringUtf8(pending.toString())
                            pending.clear()
                            flush()
                            // Bound each buffered Platform event, and the full response for Codex.
                            if (codex == null) size = 0
                        }
                        forwardedFailure?.let {
                            if (it.obj("usage") != null) recordUsage(module, client.name, it)
                            countFailure()
                            return@respondBytesWriter
                        }
                    } while (readEvent())
                    val result = collector.result()
                    recordUsage(module, client.name, result)
                    if (chunks != null) writeStringUtf8(chunks.finish(result))
                    module.countRequest(client.name, input.endpoint.label, "streamed")
                } catch (_: UpstreamProtocolException) {
                    // Headers and partial output are already committed. Signal failure in-band.
                    countFailure()
                    val data = if (chat) {
                        """{"error":{"message":"Generation interrupted","type":"api_error","code":"stream_failed"}}"""
                    } else {
                        """{"type":"error","code":"stream_failed","message":"Generation interrupted","param":null,"sequence_number":$nextSequence}"""
                    }
                    writeStringUtf8("data: $data\n\n")
                }
            }
            return null
        }
    }

    val result = collector.result()
    recordUsage(module, client.name, result)
    if (chat && result.string("status") == "failed") {
        module.countUpstreamError("response_failed")
        module.countRequest(client.name, input.endpoint.label, "upstream_error")
        respondError(HttpStatusCode.BadGateway, "upstream_response_failed",
            result.obj("error")?.string("message") ?: "Model provider failed to generate a response")
        return null
    }
    val content = when {
        chunks != null -> chunks.finish(result)
        chat -> responsesToChatCompletion(result, model, outputText(result), created).toString()
        else -> result.toString()
    }
    module.countRequest(client.name, input.endpoint.label, if (input.stream) "streamed" else "ok")
    respondText(content, if (input.stream) ContentType.Text.EventStream else ContentType.Application.Json)
    return null
}
