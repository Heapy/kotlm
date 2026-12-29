package io.heapy.kotlm.api

import io.heapy.kotlm.ApplicationModule
import io.heapy.kotlm.ClientConfig
import io.heapy.kotlm.array
import io.heapy.kotlm.codex.UpstreamProtocolException
import io.heapy.kotlm.json
import io.heapy.kotlm.obj
import io.heapy.kotlm.string
import io.heapy.kotlm.without
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentLength
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.queryString
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.availableForRead
import io.ktor.utils.io.readBuffer
import io.ktor.utils.io.writeBuffer
import io.ktor.utils.io.writeStringUtf8
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.readByteArray
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val PLATFORM = "https://api.openai.com/v1"
private const val MAX_RESPONSE_BYTES = 64 * 1024 * 1024

internal suspend fun ApplicationCall.platformRequest(
    module: ApplicationModule,
    client: ClientConfig,
    input: InferenceRequest,
    key: String,
    requestId: String,
) {
    val query = request.queryString()
    val url = "$PLATFORM/${input.endpoint.path}" + if (query.isEmpty()) "" else "?$query"
    val caller = request.headers
    module.httpClient.preparePost(url) {
        bearerAuth(key)
        header("X-Client-Request-Id", requestId)
        for (name in listOf("Accept", "OpenAI-Beta", "Idempotency-Key")) {
            caller[name]?.let { header(name, it) }
        }
        contentType(input.contentType)
        setBody(input.platformBytes())
    }.execute { upstream ->
        relayNative(module, client, input, upstream)
    }
}

private suspend fun HttpResponse.boundedBody(): ByteArray {
    val bytes = bodyAsChannel().readBuffer(MAX_RESPONSE_BYTES + 1L).readByteArray()
    if (bytes.size > MAX_RESPONSE_BYTES) throw UpstreamProtocolException("OpenAI response too large")
    return bytes
}

private fun parseObject(text: String): JsonObject? =
    runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()

internal suspend fun ApplicationCall.relayNative(
    module: ApplicationModule,
    client: ClientConfig,
    input: InferenceRequest,
    upstream: HttpResponse,
) {
    val status = upstream.status
    val endpoint = input.endpoint.label
    val type = upstream.contentType() ?: ContentType.Application.Json
    for (name in listOf("x-request-id", "retry-after", "openai-processing-ms")) {
        upstream.headers[name]?.let { response.headers.append(name, it) }
    }
    if (!status.isSuccess()) {
        module.countUpstreamError("http_${status.value}")
        module.countRequest(client.name, endpoint, "upstream_error")
        // Provider authentication errors can include the server's API key.
        if (status.value in 300..399 || status.value == 401 || status.value == 403) {
            respondError(HttpStatusCode.BadGateway, "upstream_error", "OpenAI returned HTTP ${status.value}")
        } else {
            respondBytes(upstream.boundedBody(), type, status)
        }
        return
    }

    if (type.match(ContentType.Text.EventStream)) {
        if (input.endpoint == Endpoint.RESPONSES && input.stream) {
            relayResponses(module, client, input, upstream)
            return
        }
        val channel = upstream.bodyAsChannel()
        respondBytesWriter(type, status) {
            relayNativeEvents(module, client, input, channel)
        }
    } else if (input.endpoint == Endpoint.SPEECH && !type.match(ContentType.Application.Json)) {
        val length = upstream.contentLength()
        val limit = MAX_RESPONSE_BYTES.toLong()
        if (length != null && length > limit) {
            module.countStreamFailure(client, input)
            throw UpstreamProtocolException("OpenAI response too large")
        }
        val channel = upstream.bodyAsChannel()
        respondBytesWriter(type, status, length) {
            try {
                // copyTo cancels both channels on a client disconnect, making it look like a provider failure.
                var copied = 0L
                while (channel.awaitContent()) {
                    if (copied == limit) throw UpstreamProtocolException("OpenAI response too large")
                    val chunk = channel.readBuffer(minOf(channel.availableForRead.toLong(), limit - copied))
                    copied += chunk.size
                    writeBuffer(chunk)
                    flush()
                }
                channel.closedCause?.let { throw it }
                if (length != null && copied != length) throw UpstreamProtocolException("Incomplete audio response")
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (error is UpstreamProtocolException || channel.closedCause != null) module.countStreamFailure(client, input)
                throw error
            }
            module.countRequest(client.name, endpoint, "streamed")
        }
    } else {
        val bytes = upstream.boundedBody()
        val result = if (type.match(ContentType.Application.Json)) parseObject(bytes.decodeToString()) else null
        if (result != null) recordUsage(module, client.name, result)
        if (input.endpoint == Endpoint.RESPONSES && result?.string("status") == "failed") {
            module.countUpstreamError("response_failed")
            module.countRequest(client.name, endpoint, "upstream_error")
        } else {
            module.countRequest(client.name, endpoint, "ok")
        }
        respondBytes(bytes, type, status)
    }
}

// An SSE event is complete only after its blank line. Never supply a missing separator on EOF.
private suspend fun ByteReadChannel.readNativeEvent(): List<String>? {
    val lines = mutableListOf<String>()
    var remaining = MAX_RESPONSE_BYTES.toLong()
    while (remaining > 0) {
        val line = readStreamLine(remaining) ?: return null
        if (line.isEmpty()) return lines
        lines += line
        remaining -= line.length + 1
    }
    return null
}

private suspend fun ByteWriteChannel.relayNativeEvents(
    module: ApplicationModule,
    client: ClientConfig,
    input: InferenceRequest,
    channel: ByteReadChannel,
) {
    val completions = input.endpoint == Endpoint.CHAT || input.endpoint == Endpoint.COMPLETIONS
    val terminalType = when (input.endpoint) {
        Endpoint.SPEECH -> "speech.audio.done"
        Endpoint.TRANSCRIPTIONS -> "transcript.text.done"
        Endpoint.GENERATIONS -> "image_generation.completed"
        Endpoint.EDITS -> "image_edit.completed"
        else -> null
    }
    var remaining = if (input.endpoint == Endpoint.GENERATIONS || input.endpoint == Endpoint.EDITS) input.imageCount else 1
    var usageRecorded = false
    while (true) {
        val lines = channel.readNativeEvent() ?: break
        val data = lines.filter { it.startsWith("data:") }
        // Avoid parsing large media deltas just to forward them.
        val inspect = completions || data.any { "usage" in it || "error" in it || (terminalType != null && terminalType in it) }
        val payload = when {
            !inspect || data.isEmpty() -> null
            data.size == 1 -> data.single().substringAfter(':').trim()
            else -> data.joinToString("\n") { it.substringAfter(':').removePrefix(" ") }.trim()
        }
        val done = completions && payload == "[DONE]"
        val event = if (done || payload == null) null else parseObject(payload) ?: break
        val result = event?.obj("response") ?: event
        if (!usageRecorded && result?.obj("usage") != null) {
            recordUsage(module, client.name, result)
            usageRecorded = true
        }
        val failed = event?.obj("error") != null || event?.string("type") == "error"
        if (terminalType != null && event?.string("type") == terminalType) {
            remaining--
            usageRecorded = false
        }
        val finished = failed || done || remaining == 0
        if (failed) module.countStreamFailure(client, input)
        else if (finished) module.countRequest(client.name, input.endpoint.label, "streamed")
        if (!finished && input.hideUsage && event != null && "usage" in event) {
            if (event.array("choices")?.isEmpty() == true) continue
            for (line in lines) if (!line.startsWith("data:")) writeStringUtf8("$line\n")
            writeStringUtf8("data: ${event.without("usage")}\n")
        } else {
            for (line in lines) writeStringUtf8("$line\n")
        }
        writeStringUtf8("\n")
        if (finished) return
        flush()
    }
    if (!completions && terminalType == null && channel.closedCause == null) {
        module.countRequest(client.name, input.endpoint.label, "streamed")
    } else {
        module.countStreamFailure(client, input)
        writeStringUtf8("data: $STREAM_ERROR\n\n")
    }
}

internal suspend fun ApplicationCall.listModels(module: ApplicationModule, client: ClientConfig, model: String? = null) {
    val key = module.config.platformKey(client)
    val subscription = module.tokenManager.status().authenticated
    val models = mutableMapOf<String, JsonObject>()
    if (subscription) {
        module.config.subscriptionModels.forEach { model ->
            models[model] = buildJsonObject {
                put("id", model)
                put("object", "model")
                put("created", 0)
                put("owned_by", "openai-codex")
            }
        }
    }
    fun allowed(id: String) = module.config.allowedModels?.contains(id) != false
    if (key != null && (model == null || (model !in models && allowed(model)))) {
        try {
            module.httpClient.prepareGet("$PLATFORM/models") { bearerAuth(key) }.execute { upstream ->
                if (!upstream.status.isSuccess()) throw UpstreamProtocolException("OpenAI model catalog unavailable")
                val data = parseObject(upstream.boundedBody().decodeToString())?.array("data")
                    ?: throw UpstreamProtocolException("Invalid OpenAI model catalog")
                for (entry in data.filterIsInstance<JsonObject>()) {
                    val id = entry.string("id") ?: continue
                    if (allowed(id)) models.putIfAbsent(id, entry)
                }
            }
        } catch (error: Exception) {
            if (model != null || models.isEmpty() || (error !is IOException && error !is UpstreamProtocolException)) throw error
            module.countUpstreamError("model_catalog")
        }
    }
    if (model != null) {
        val entry = models[model] ?: throw RequestException("Model not found", "model_not_found", HttpStatusCode.NotFound)
        return respondText(entry.toString(), ContentType.Application.Json)
    }
    respondText(buildJsonObject {
        put("object", "list")
        put("data", JsonArray(models.values.toList()))
    }.toString(), ContentType.Application.Json)
}
