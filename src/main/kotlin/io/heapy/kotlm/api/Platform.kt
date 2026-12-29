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
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.queryString
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.utils.io.readBuffer
import io.ktor.utils.io.readLine
import io.ktor.utils.io.writeStringUtf8
import java.io.IOException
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
            var usage: JsonObject? = null
            while (true) {
                val line = channel.readLine() ?: break
                var output = line
                if (line.startsWith("data:") && "usage" in line) {
                    val event = parseObject(line.substringAfter(':').trim())
                    val result = event?.obj("response") ?: event
                    if (result?.obj("usage") != null) usage = result
                    if (input.hideUsage && event != null && "usage" in event) {
                        if (event.array("choices")?.isEmpty() == true) continue
                        output = "data: ${event.without("usage")}"
                    }
                }
                writeStringUtf8(output + "\n")
                if (line.isEmpty()) flush()
            }
            usage?.let { recordUsage(module, client.name, it) }
        }
        module.countRequest(client.name, endpoint, "streamed")
    } else {
        val bytes = upstream.boundedBody()
        if (type.match(ContentType.Application.Json)) {
            parseObject(bytes.decodeToString())?.let { recordUsage(module, client.name, it) }
        }
        module.countRequest(client.name, endpoint, "ok")
        respondBytes(bytes, type, status)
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
    if (key != null && (model == null || model !in models)) {
        try {
            module.httpClient.prepareGet("$PLATFORM/models") { bearerAuth(key) }.execute { upstream ->
                if (!upstream.status.isSuccess()) throw UpstreamProtocolException("OpenAI model catalog unavailable")
                val data = parseObject(upstream.boundedBody().decodeToString())?.array("data")
                    ?: throw UpstreamProtocolException("Invalid OpenAI model catalog")
                for (entry in data.filterIsInstance<JsonObject>()) {
                    val id = entry.string("id") ?: continue
                    if (module.config.allowedModels?.contains(id) != false) models.putIfAbsent(id, entry)
                }
            }
        } catch (error: Exception) {
            if (error !is IOException && error !is UpstreamProtocolException || !subscription) throw error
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
