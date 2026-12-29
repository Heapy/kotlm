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
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readBuffer
import io.ktor.utils.io.readLine
import io.ktor.utils.io.readLineStrict
import io.ktor.utils.io.writeStringUtf8
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.readByteArray
import kotlinx.serialization.json.JsonObject

private const val MAX_STREAM_CHARACTERS = 8_000_000
internal const val STREAM_ERROR = """{"error":{"message":"Generation interrupted","type":"api_error","code":"stream_failed"}}"""

// On a committed stream, both I/O failure and EOF before the terminal event mean truncation.
internal suspend fun ByteReadChannel.readStreamLine(limit: Long = Long.MAX_VALUE): String? = try {
    // Discard an unterminated JSON line before writing the in-band error.
    readLineStrict(limit)
} catch (error: Exception) {
    // CIO wraps its deadline in cancellation exceptions. Propagate actual downstream cancellation.
    currentCoroutineContext().ensureActive()
    val cause = generateSequence<Throwable>(error) { (it as? CancellationException)?.cause }.last()
    if (cause !is IOException) throw error
    null
}

internal fun ApplicationModule.countStreamFailure(client: ClientConfig, input: InferenceRequest) {
    countUpstreamError("stream_failed")
    countRequest(client.name, input.endpoint.label, "upstream_error")
}

internal suspend fun ApplicationCall.proxy(module: ApplicationModule, client: ClientConfig, input: InferenceRequest) {
    val key = module.config.platformKey(client)
    val requestId = request.headers["X-Request-Id"] ?: UUID.randomUUID().toString()
    val reason = if (input.codex == null) {
        "platform_only"
    } else {
        try {
            module.upstream.execute(input.codex, requestId, onAttempt = {
                module.countProvider(client.name, input.endpoint.label, "codex", "primary")
            }) { upstream ->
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
    "insufficient_quota", "usage_limit_reached", "rate_limit_exceeded", "quota_exceeded",
    "credit_balance_exhausted", "slow_down" -> "quota"
    "subscription_expired", "subscription_required", "subscription_inactive", "invalid_token" -> "auth"
    "model_not_found", "unsupported_model", "model_not_supported", "unsupported_parameter",
    "unsupported_endpoint", "model_not_available", "usage_not_included" -> "unsupported"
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
    val validation = error?.takeIf {
        (status == 400 || status == 422) && reason != "auth" &&
            it.string("type") != "authentication_error" && it.string("code") != "invalid_api_key"
    }
    respondError(
        HttpStatusCode.fromValue(code),
        code = validation?.string("code")?.take(100) ?: "upstream_error",
        message = if (validation != null && detail.isNotBlank()) detail.take(300) else "Codex returned HTTP $status",
        retryAfterSeconds = upstream.headers["Retry-After"]?.toIntOrNull(),
        param = validation?.string("param")?.take(100),
    )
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
        val result = event.obj("response") ?: event
        when (event.string("type")) {
            "response.created", "response.in_progress", "codex.response.metadata", "response.metadata", "ping" ->
                if (result.hasGeneration()) started = true
            "error", "response.failed" -> {
                if (!started && allowFallback && !result.hasGeneration()) {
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

    suspend fun readEvent(committed: Boolean = false): Boolean {
        while (!collector.finished) {
            val line = (if (committed) channel.readStreamLine() else channel.readLine()) ?: return false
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
                try {
                    do {
                        forwardedFailure?.let {
                            if (it.obj("usage") != null) recordUsage(module, client.name, it)
                            module.countStreamFailure(client, input)
                            writeStringUtf8(pending.toString())
                            return@respondBytesWriter
                        }
                        if (collector.finished) {
                            val result = collector.result()
                            recordUsage(module, client.name, result)
                            if (chunks != null) pending.append(chunks.finish(result))
                            else if (codex != null) pending.append("data: [DONE]\n\n")
                            module.countRequest(client.name, input.endpoint.label, "streamed")
                            writeStringUtf8(pending.toString())
                            return@respondBytesWriter
                        }
                        if (pending.isNotEmpty()) {
                            writeStringUtf8(pending.toString())
                            pending.clear()
                            flush()
                            // Bound each buffered Platform event, and the full response for Codex.
                            if (codex == null) size = 0
                        }
                    } while (readEvent(committed = true))
                    throw UpstreamProtocolException("Stream ended without a final response")
                } catch (_: UpstreamProtocolException) {
                    // Headers and partial output are already committed. Signal failure in-band.
                    module.countStreamFailure(client, input)
                    val data = if (chat) {
                        STREAM_ERROR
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
    if (result.string("status") == "failed") {
        module.countUpstreamError("response_failed")
        module.countRequest(client.name, input.endpoint.label, "upstream_error")
        if (chat) {
            respondError(HttpStatusCode.BadGateway, "upstream_response_failed",
                result.obj("error")?.string("message") ?: "Model provider failed to generate a response")
        } else {
            respondText(result.toString(), ContentType.Application.Json)
        }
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

private fun JsonObject.hasGeneration(): Boolean =
    !array("output").isNullOrEmpty() || usageTokens(this) != (0L to 0L) || (obj("usage")?.long("total_tokens") ?: 0) > 0
