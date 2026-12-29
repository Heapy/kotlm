package io.heapy.kotlm.api

import io.heapy.kotlm.CODEX_IMAGE_MODEL
import io.heapy.kotlm.ClientConfig
import io.heapy.kotlm.DICTATION_MODEL
import io.heapy.kotlm.KotlmConfig
import io.heapy.kotlm.array
import io.heapy.kotlm.boolean
import io.heapy.kotlm.codex.CodexRequest
import io.heapy.kotlm.int
import io.heapy.kotlm.obj
import io.heapy.kotlm.string
import io.heapy.kotlm.with
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.cio.CIOMultipartDataBase
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readBuffer
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.io.readByteArray
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

// A project key grants inference only. Never pass arbitrary paths through to the shared Platform project.
internal enum class Endpoint(val path: String, val multipart: Boolean = false) {
    RESPONSES("responses"),
    CHAT("chat/completions"),
    COMPLETIONS("completions"),
    EMBEDDINGS("embeddings"),
    MODERATIONS("moderations"),
    SPEECH("audio/speech"),
    TRANSCRIPTIONS("audio/transcriptions", true),
    TRANSLATIONS("audio/translations", true),
    GENERATIONS("images/generations"),
    EDITS("images/edits", true),
    VARIATIONS("images/variations", true),
    COMPACT("responses/compact"),
    INPUT_TOKENS("responses/input_tokens");

    val label = name.lowercase()
}

internal data class InferenceRequest(
    val endpoint: Endpoint,
    val contentType: ContentType,
    val bytes: ByteArray,
    private val body: JsonObject?,
    val codex: CodexRequest?,
    val imageCount: Int = body?.int("n") ?: 1,
) {
    val stream = body?.boolean("stream") == true
    val hideUsage = stream && endpoint in listOf(Endpoint.CHAT, Endpoint.COMPLETIONS) &&
        body?.includeUsage() != true

    fun platformBytes(): ByteArray {
        var payload = body ?: return bytes
        if (endpoint == Endpoint.CHAT || endpoint == Endpoint.RESPONSES) {
            payload = payload.with("store" to JsonPrimitive(false))
        }
        if (hideUsage) {
            val options = payload.obj("stream_options") ?: buildJsonObject {}
            payload = payload.with("stream_options" to options.with("include_usage" to JsonPrimitive(true)))
        }
        return if (payload === body) bytes else payload.toString().encodeToByteArray()
    }
}

private fun JsonObject.includeUsage(): Boolean {
    val options = this["stream_options"]
    if (options == null || options is JsonNull) return false
    if (options !is JsonObject) throw RequestException("stream_options must be an object")
    return when (options["include_usage"]) {
        null, JsonNull, JsonPrimitive(false) -> false
        JsonPrimitive(true) -> true
        else -> throw RequestException("stream_options.include_usage must be a boolean")
    }
}

internal suspend fun ApplicationCall.inferenceRequest(
    config: KotlmConfig,
    client: ClientConfig,
    endpoint: Endpoint,
): InferenceRequest {
    val bytes = receiveBounded(config.maxRequestBytes)
    val type = request.contentType()
    val paid = config.platformKey(client) != null
    if (endpoint.multipart && type.match(ContentType.MultiPart.FormData)) {
        val form = parseForm(bytes, type)
        checkModel(config, form.fields["model"])
        return InferenceRequest(endpoint, type, bytes, null, form.codexRequest(endpoint),
            imageCount = form.fields["n"]?.toIntOrNull() ?: 1)
    }
    val body = parseJsonObject(bytes)
    val text = endpoint == Endpoint.CHAT || endpoint == Endpoint.RESPONSES
    val model = body.string("model")
    if (endpoint == Endpoint.RESPONSES && body.boolean("background") == true) {
        throw RequestException("Background responses require storage")
    }
    if (text && model.isNullOrBlank()) throw RequestException("model is required")
    val target = if (text && model != null) codexModel(model) else model
    // Codex can use only an allowed upgrade target. Platform can also serve the original pinned ID.
    val platformModel = if (config.allowedModels == null || model in config.allowedModels) model else target
    checkModel(config, platformModel)
    val codex = when {
        text && target !in config.codexModels && !paid -> throw RequestException(
            "Model $model is not available through Codex", "model_not_allowed",
        )
        text && target in config.codexModels -> {
            try {
                codexTextRequest(endpoint, body, config, client, paid)
            } catch (error: RequestException) {
                if (paid && error.code == "unsupported_parameter") null else throw error
            }
        }
        endpoint == Endpoint.GENERATIONS || endpoint == Endpoint.EDITS -> imageRequest(endpoint, body)
        else -> null
    }
    val platformBody = if (platformModel == model) body else body.with("model" to JsonPrimitive(platformModel))
    return InferenceRequest(endpoint, ContentType.Application.Json, bytes, platformBody, codex)
}

private fun checkModel(config: KotlmConfig, model: String?) {
    if (config.allowedModels != null && model !in config.allowedModels) {
        throw RequestException("An explicitly allowed model is required", "model_not_allowed")
    }
}

private val chatFields = setOf(
    "model", "messages", "n", "stream", "stream_options", "reasoning_effort", "response_format", "store",
    "max_tokens", "max_completion_tokens", "tools", "tool_choice", "functions", "function_call", "parallel_tool_calls",
)

private fun isChatDefault(key: String, value: JsonElement): Boolean {
    if (value is JsonNull) return true
    if (key == "modalities") return value is JsonArray && value.singleOrNull() == JsonPrimitive("text")
    if (key == "service_tier") return value == JsonPrimitive("auto")
    if (value !is JsonPrimitive || value.isString) return false
    return when (key) {
        "temperature", "top_p" -> value.doubleOrNull == 1.0
        "presence_penalty", "frequency_penalty" -> value.doubleOrNull == 0.0
        "logprobs" -> value == JsonPrimitive(false)
        else -> false
    }
}

private fun codexTextRequest(
    endpoint: Endpoint,
    body: JsonObject,
    config: KotlmConfig,
    client: ClientConfig,
    paid: Boolean,
): CodexRequest.Responses? {
    val payload = if (endpoint == Endpoint.CHAT) {
        if (body.array("messages").isNullOrEmpty()) throw RequestException("messages are required")
        val extraFields = body.any { (key, value) -> key !in chatFields && !isChatDefault(key, value) }
        if (paid && (extraFields || body.obj("response_format")?.string("type") == "json_object")) return null
        chatToResponsesPayload(body)
    } else {
        if (paid && body["prompt"] != null && body["prompt"] !is JsonNull) return null
        body
    }
    val normalized = normalizeResponsesPayload(payload, config.codexModels)
    return CodexRequest.Responses(normalized.with(
        "stream" to JsonPrimitive(true),
        "prompt_cache_key" to JsonPrimitive(client.promptCacheKey()),
    ))
}

private val imageFields = setOf("prompt", "model", "n", "quality", "size", "background", "output_format", "images")

private fun imageRequest(endpoint: Endpoint, body: JsonObject): CodexRequest.Images? {
    if (body.string("model") != CODEX_IMAGE_MODEL || body.boolean("stream") == true) return null
    val payload = JsonObject(body.filter { (name, value) -> name != "stream" && value !is JsonNull })
    if (payload.keys.any { it !in imageFields }) return null
    val edit = endpoint == Endpoint.EDITS
    if (edit && payload.array("images").isNullOrEmpty()) return null
    return CodexRequest.Images(edit, payload)
}

private data class Upload(val name: String, val type: String?, val bytes: ByteArray)

private fun PartData.FileItem.mediaType(): String? {
    val type = contentType?.withoutParameters()?.toString()?.lowercase()
    val format = if (type == null || type == "application/octet-stream") {
        originalFileName?.substringAfterLast('.', "")?.lowercase()
    } else type
    return when (format) {
        "audio/mp3", "mp3" -> "audio/mpeg"
        "audio/m4a", "audio/x-m4a", "audio/mp4a-latm", "video/mp4", "m4a", "mp4" -> "audio/mp4"
        "audio/x-wav", "audio/wave", "audio/vnd.wave", "wav" -> "audio/wav"
        "video/webm", "webm" -> "audio/webm"
        "ogg" -> "audio/ogg"
        "application/ogg" -> if (originalFileName?.endsWith(".ogg", ignoreCase = true) == true) "audio/ogg" else type
        "image/jpg", "jpg", "jpeg" -> "image/jpeg"
        "png", "webp" -> "image/$format"
        else -> type
    }
}

private class Form {
    val fields = mutableMapOf<String, String>()
    val uploads = mutableListOf<Upload>()

    fun codexRequest(endpoint: Endpoint): CodexRequest? {
        if (fields["stream"] == "false") fields.remove("stream")
        if (endpoint == Endpoint.TRANSCRIPTIONS && fields.keys.all { it == "model" || it == "response_format" } &&
            (fields["response_format"] ?: "json") == "json" && fields["model"] == DICTATION_MODEL
        ) {
            val file = uploads.singleOrNull()?.takeIf { it.name == "file" } ?: return null
            val extension = when (file.type) {
                "audio/mpeg" -> "mp3"
                "audio/mp4" -> "m4a"
                "audio/wav" -> "wav"
                "audio/webm" -> "webm"
                "audio/ogg" -> "ogg"
                else -> return null
            }
            return CodexRequest.Transcribe(MultiPartFormDataContent(formData {
                append("file", file.bytes, Headers.build {
                    append(HttpHeaders.ContentType, file.type)
                    append(HttpHeaders.ContentDisposition, "filename=audio.$extension")
                })
            }))
        }
        if (endpoint != Endpoint.EDITS || fields["model"] != CODEX_IMAGE_MODEL ||
            fields.keys.any { it !in imageFields } || uploads.isEmpty() ||
            uploads.any { it.name !in listOf("image", "image[]") || it.type !in listOf("image/png", "image/jpeg", "image/webp") }
        ) return null
        return imageRequest(endpoint, buildJsonObject {
            fields.forEach { (key, value) ->
                if (key == "n") put(key, value.toIntOrNull() ?: throw RequestException("n must be an integer"))
                else put(key, value)
            }
            put("images", JsonArray(uploads.map { file ->
                buildJsonObject { put("image_url", "data:${file.type};base64,${Base64.getEncoder().encodeToString(file.bytes)}") }
            }))
        })
    }
}

@OptIn(io.ktor.utils.io.InternalAPI::class)
private suspend fun parseForm(bytes: ByteArray, type: ContentType): Form = try {
    coroutineScope {
        val form = Form()
        val parts = CIOMultipartDataBase(coroutineContext, ByteReadChannel(bytes), type.toString(), bytes.size.toLong(), bytes.size.toLong())
        parts.forEachPart { part ->
            try {
                val name = part.name ?: throw RequestException("Missing multipart field name")
                when (part) {
                    // Array options are Platform-only. The original bytes retain all their values.
                    is PartData.FormItem -> if (form.fields.put(name, part.value) != null && !name.endsWith("[]")) {
                        throw RequestException("Duplicate multipart field")
                    }
                    is PartData.FileItem -> {
                        if (name == "model") throw RequestException("Expected a text model field")
                        form.uploads += Upload(name, part.mediaType(), part.provider().readBuffer().readByteArray())
                    }
                    else -> throw RequestException("Unsupported multipart field")
                }
            } finally {
                part.release()
            }
        }
        form
    }
} catch (error: CancellationException) {
    throw error
} catch (error: RequestException) {
    throw error
} catch (_: Exception) {
    throw RequestException("Invalid multipart request")
}
