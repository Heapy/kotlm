package io.heapy.kotlm.api

import io.heapy.kotlm.array
import io.heapy.kotlm.boolean
import io.heapy.kotlm.codex.UpstreamProtocolException
import io.heapy.kotlm.int
import io.heapy.kotlm.long
import io.heapy.kotlm.obj
import io.heapy.kotlm.string
import io.heapy.kotlm.with
import io.heapy.kotlm.without
import io.ktor.http.HttpStatusCode
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class RequestException(
    message: String,
    val code: String = "invalid_request_error",
    val status: HttpStatusCode = HttpStatusCode.BadRequest,
) : RuntimeException(message)

// Keep these explicit: model names alone do not establish equivalent capability or cost.
private val MODEL_UPGRADES = mapOf(
    "gpt-5.2" to "gpt-6.2-sol",
    "gpt-5.3-codex" to "gpt-6.2-sol",
    "gpt-5.3-codex-spark" to "gpt-6-luna",
    "gpt-5.4" to "gpt-6-sol",
    "gpt-5.4-mini" to "gpt-6-luna",
    "gpt-5.5" to "gpt-6.2-sol",
    "gpt-5.6-sol" to "gpt-6.2-sol",
    "gpt-5.6-terra" to "gpt-6.1-terra",
)

internal fun codexModel(model: String): String = MODEL_UPGRADES[model] ?: model

private val REJECTED_INPUT_TYPES = setOf(
    "input_audio", "audio", "input_file", "file", "input_image", "image",
    "computer_call_output", "computer_screenshot", "item_reference", "reasoning",
)

private val REJECTED_INPUT_KEYS = setOf(
    "audio_url", "encrypted_content", "file_id", "file_url", "image_url", "item_id",
)

private fun requireCodexInput(element: JsonElement) {
    when (element) {
        is JsonArray -> element.forEach(::requireCodexInput)
        is JsonObject -> {
            val type = element.string("type")
            if (type == "input_image" && element.string("image_url")?.startsWith("data:image/") == true) return
            if (type == "reasoning" && element.string("encrypted_content") != null) return
            if (type != null && type in REJECTED_INPUT_TYPES) {
                throw RequestException("Unsupported Codex input", "unsupported_parameter")
            }
            if (element.keys.any { it in REJECTED_INPUT_KEYS }) {
                throw RequestException("Unsupported Codex input", "unsupported_parameter")
            }
            element.values.forEach(::requireCodexInput)
        }
        else -> Unit
    }
}

fun normalizeResponsesPayload(
    payload: JsonObject,
    allowedModels: List<String>,
): JsonObject {
    val requestedModel = payload.string("model")
        ?: throw RequestException("model is required")
    val model = codexModel(requestedModel)
    if (allowedModels.isNotEmpty() && model !in allowedModels) {
        throw RequestException("Model $model is not allowed; allowed: ${allowedModels.joinToString()}", "model_not_allowed")
    }
    val input = payload["input"] ?: throw RequestException("input is required")
    if (payload.array("tools")?.any { (it as? JsonObject)?.string("type") !in setOf("function", "web_search") } == true) {
        throw RequestException("Unsupported Codex tool", "unsupported_parameter")
    }
    for (key in listOf("conversation", "previous_response_id", "prompt")) {
        if (payload[key] != null && payload[key] !is JsonNull) {
            throw RequestException("Remote provider context references are not supported", "unsupported_parameter")
        }
    }
    requireCodexInput(input)

    val requested = payload.int("max_output_tokens")
    if (requested != null && requested <= 0) throw RequestException("max_output_tokens must be a positive integer")

    val include = buildJsonArray {
        payload.array("include").orEmpty().forEach(::add)
        if (payload.array("include").orEmpty().none { it is JsonPrimitive && it.content == "reasoning.encrypted_content" }) {
            add(JsonPrimitive("reasoning.encrypted_content"))
        }
    }

    return payload
        // max_output_tokens is valid in the OpenAI contract, but the Codex subscription
        // responds with "Unsupported parameter", so it is not sent upstream.
        .without("stream", "max_output_tokens", "prompt", "conversation", "previous_response_id")
        .with(
            "model" to JsonPrimitive(model),
            "input" to normalizeInput(input),
            "store" to JsonPrimitive(false),
            "include" to include,
            "reasoning" to (
                payload.obj("reasoning") ?: buildJsonObject {
                    put("effort", "medium")
                    put("summary", "auto")
                }
                ),
        )
}

/**
 * OpenAI accepts a plain string in input, but Codex responds with "Input must be a list".
 * Wrap it here so clients do not need to know this provider-specific behavior.
 */
private fun normalizeInput(input: JsonElement): JsonElement = when (input) {
    is JsonPrimitive -> buildJsonArray {
        add(
            buildJsonObject {
                put("role", "user")
                put("content", input.content)
            },
        )
    }
    else -> input
}

/**
 * chat/completions supports clients with existing SDKs, such as kotbot and tgpt.
 * Messages are converted to Responses input and the result back to chat.completion.
 */
fun chatToResponsesPayload(body: JsonObject): JsonObject {
    val model = body.string("model") ?: throw RequestException("model is required")
    val messages = body.array("messages") ?: throw RequestException("messages are required")
    if (body["n"] != null && body["n"] !is JsonNull && body["n"] != JsonPrimitive(1)) unsupported("n")
    val instructions = mutableListOf<String>()
    val input = mutableListOf<JsonObject>()
    messages.forEach { element ->
        val message = element as? JsonObject ?: throw RequestException("Every message must be a JSON object")
        val role = message.string("role") ?: throw RequestException("Every message must have a role")
        val calls = message.chatToolCalls(role)
        if (message["function_call"] != null && message["function_call"] !is JsonNull) unsupported("function_call")
        if (role == "assistant" && (message.string("refusal") != null || message.obj("audio") != null)) unsupported("messages")
        when (role) {
            "system", "developer" -> instructions += chatTextContent(message)
            "user", "assistant" -> {
                if (calls.isEmpty() || (message["content"] != null && message["content"] !is JsonNull)) {
                    input += buildJsonObject {
                        put("role", role)
                        put("content", chatContent(message))
                    }
                }
                if (calls.isNotEmpty()) input += calls
            }
            "tool" -> input += buildJsonObject {
                put("type", "function_call_output")
                put("call_id", message.string("tool_call_id") ?: throw RequestException("Missing tool_call_id"))
                put("output", chatTextContent(message))
            }
            "function" -> unsupported("function")
            else -> throw RequestException("Unsupported message role: $role")
        }
    }
    if (messages.isEmpty()) throw RequestException("messages are required")
    if (input.isEmpty()) unsupported("messages")

    return buildJsonObject {
        put("model", model)
        put("instructions", instructions.joinToString("\n"))
        put("input", JsonArray(input))
        putChatTools(body)
        body.string("reasoning_effort")?.let {
            put("reasoning", buildJsonObject { put("effort", it); put("summary", "auto") })
        }
        val format = body.obj("response_format")
        if (format?.string("type") == "json_schema") {
            val schema = format.obj("json_schema") ?: throw RequestException("json_schema is required")
            put(
                "text",
                buildJsonObject {
                    put(
                        "format",
                        buildJsonObject {
                            put("type", "json_schema")
                            put("name", schema.string("name") ?: "response")
                            put("strict", true)
                            put("schema", schema["schema"] ?: throw RequestException("json_schema.schema is required"))
                        },
                    )
                },
            )
        }
    }
}

private fun unsupported(field: String): Nothing =
    throw RequestException("Unsupported Codex field: $field", "unsupported_parameter")

private fun JsonObject.optionalArray(key: String) = when (val value = this[key]) {
    null, JsonNull -> null
    is JsonArray -> value
    else -> throw RequestException("$key must be an array")
}

private fun JsonObject.chatToolCalls(role: String): List<JsonObject> =
    optionalArray("tool_calls")?.map { call ->
        if (role != "assistant") throw RequestException("Expected assistant tool calls")
        if (call !is JsonObject) throw RequestException("Every tool call must be a JSON object")
        val type = call.string("type") ?: throw RequestException("Missing tool call type")
        if (type != "function") unsupported("tool_calls")
        val function = call.obj("function") ?: throw RequestException("Missing tool function")
        buildJsonObject {
            put("type", "function_call")
            put("call_id", call.string("id") ?: throw RequestException("Missing tool call id"))
            put("name", function.string("name") ?: throw RequestException("Missing function name"))
            put("arguments", function.string("arguments") ?: throw RequestException("Missing function arguments"))
        }
    }.orEmpty()

private fun JsonObjectBuilder.putChatTools(body: JsonObject) {
    val functions = body.optionalArray("functions")
    val tools = body.optionalArray("tools")
    if (body.string("function_call") != "none" &&
        (!functions.isNullOrEmpty() || body["function_call"]?.let { it !is JsonNull } == true)
    ) {
        unsupported("functions")
    }
    if (body.string("tool_choice") == "none") return
    if (!tools.isNullOrEmpty()) {
        put("tools", JsonArray(tools.map { tool ->
            if (tool !is JsonObject || tool.string("type") != "function") unsupported("tools")
            val function = tool.obj("function") ?: throw RequestException("Missing tool function")
            if (function.string("name") == null) throw RequestException("Missing tool name")
            // Chat defaults to non-strict tools. Responses can infer strictness when this is omitted.
            val strict = function["strict"]?.takeUnless { it is JsonNull } ?: JsonPrimitive(false)
            function.with("type" to JsonPrimitive("function"), "strict" to strict)
        }))
    }
    when (val choice = body["tool_choice"]) {
        null, JsonNull -> Unit
        is JsonObject -> {
            if (choice.string("type") != "function") unsupported("tool_choice")
            put("tool_choice", buildJsonObject {
                put("type", "function")
                put("name", choice.obj("function")?.string("name") ?: throw RequestException("Missing tool choice name"))
            })
        }
        else -> put("tool_choice", choice)
    }
    body.boolean("parallel_tool_calls")?.let { put("parallel_tool_calls", it) }
}

private fun chatContent(message: JsonObject): JsonElement {
    val parts = message.array("content")
    if (parts == null || parts.none { (it as? JsonObject)?.string("type") == "image_url" }) {
        return JsonPrimitive(chatTextContent(message))
    }
    return JsonArray(parts.map { part ->
        if (part !is JsonObject) throw RequestException("Every message content part must be a JSON object")
        when (part.string("type")) {
            "text" -> part.with("type" to JsonPrimitive("input_text"))
            "image_url" -> {
                val image = part.obj("image_url") ?: throw RequestException("Missing image_url")
                val url = image.string("url") ?: throw RequestException("Missing image URL")
                if (!url.startsWith("data:image/")) unsupported("image_url")
                buildJsonObject {
                    put("type", "input_image")
                    put("image_url", url)
                    image.string("detail")?.let { put("detail", it) }
                }
            }
            else -> unsupported("content")
        }
    })
}

private fun chatTextContent(message: JsonObject): String = when (val content = message["content"]) {
    is JsonPrimitive -> {
        if (!content.isString) throw RequestException("Message content must be text")
        content.content
    }
    is JsonArray -> {
        if (content.isEmpty()) throw RequestException("Message content parts must not be empty")
        content.joinToString(separator = "") { element ->
            val part = element as? JsonObject
                ?: throw RequestException("Every message content part must be a JSON object")
            if (part.string("type") != "text") {
                throw RequestException("Only text message content parts are supported", code = "unsupported_parameter")
            }
            part.string("text") ?: throw RequestException("Text message content parts require text")
        }
    }
    else -> throw RequestException("Message content must be text or an array of text parts")
}

private fun chatUsage(response: JsonObject): JsonObject? {
    val usage = response.obj("usage") ?: return null
    val prompt = usage.long("input_tokens") ?: usage.long("prompt_tokens") ?: 0
    val completion = usage.long("output_tokens") ?: usage.long("completion_tokens") ?: 0
    return buildJsonObject {
        put("prompt_tokens", prompt)
        put("completion_tokens", completion)
        put("total_tokens", usage.long("total_tokens") ?: prompt + completion)
        (usage.obj("input_tokens_details") ?: usage.obj("prompt_tokens_details"))?.let {
            put("prompt_tokens_details", it)
        }
        (usage.obj("output_tokens_details") ?: usage.obj("completion_tokens_details"))?.let {
            put("completion_tokens_details", it)
        }
    }
}

private fun chatCall(index: Int?, arguments: String, item: JsonObject? = null): JsonObject = buildJsonObject {
    if (index != null) put("index", index)
    if (item != null) {
        put("id", item.string("call_id") ?: throw UpstreamProtocolException("Missing function call id"))
        put("type", "function")
    }
    put("function", buildJsonObject {
        if (item != null) put("name", item.string("name") ?: throw UpstreamProtocolException("Missing function name"))
        put("arguments", arguments)
    })
}

private fun chatCalls(response: JsonObject, streaming: Boolean): JsonArray = JsonArray(
    response.array("output").orEmpty().filterIsInstance<JsonObject>()
        .filter { it.string("type") == "function_call" }
        .mapIndexed { index, call ->
            chatCall(if (streaming) index else null, call.string("arguments") ?: "{}", call)
        },
)

private fun chatFinishReason(response: JsonObject, calls: JsonArray): String = when {
    response.string("status") == "incomplete" -> "length"
    calls.isNotEmpty() -> "tool_calls"
    else -> "stop"
}

private fun requireChatResponseSucceeded(response: JsonObject) {
    if (response.string("status") == "failed") {
        throw UpstreamProtocolException(
            response.obj("error")?.string("message") ?: "Model provider failed to generate a response",
        )
    }
}

private fun newChatId(): String = "chatcmpl-${UUID.randomUUID()}"

fun responsesToChatCompletion(response: JsonObject, requestedModel: String, text: String, created: Long): JsonObject {
    requireChatResponseSucceeded(response)
    val calls = chatCalls(response, streaming = false)
    return buildJsonObject {
        put("id", response.string("id") ?: newChatId())
        put("object", "chat.completion")
        put("created", created)
        put("model", response.string("model") ?: requestedModel)
        put(
            "choices",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("index", 0)
                        put(
                            "message",
                            buildJsonObject {
                                put("role", "assistant")
                                if (calls.isNotEmpty()) put("tool_calls", calls)
                                if (calls.isNotEmpty() && text.isEmpty()) put("content", JsonNull) else put("content", text)
                            },
                        )
                        put("finish_reason", chatFinishReason(response, calls))
                    },
                )
            },
        )
        chatUsage(response)?.let { put("usage", it) }
    }
}

/** Convert deltas as they arrive. Codex may also send only a final response with the entire text. */
internal class ChatStream(
    private val requestedModel: String,
    private val created: Long,
    private val includeUsage: Boolean,
) {
    private var id = newChatId()
    private var model = requestedModel
    private var sentText = false
    private var started = false
    // Responses indexes also count reasoning and messages. Chat indexes count only function calls.
    private class PartialCall(val index: Int, val id: String, val arguments: StringBuilder)
    private val partialCalls = mutableMapOf<String, PartialCall>()

    private fun chunk(delta: JsonObject, reason: String? = null): String {
        val chunk = buildJsonObject {
            put("id", id)
            put("object", "chat.completion.chunk")
            put("created", created)
            put("model", model)
            put("choices", buildJsonArray {
                add(buildJsonObject {
                    put("index", 0)
                    put("delta", delta)
                    put("finish_reason", reason)
                })
            })
            if (includeUsage) put("usage", JsonNull)
        }
        return "data: $chunk\n\n"
    }

    private fun start(): String {
        if (started) return ""
        started = true
        return chunk(buildJsonObject { put("role", "assistant") })
    }

    private fun toolChunk(call: JsonObject): String =
        chunk(buildJsonObject { put("tool_calls", buildJsonArray { add(call) }) })

    fun accept(event: JsonObject): String {
        if (!started) {
            event.obj("response")?.let {
                id = it.string("id") ?: id
                model = it.string("model") ?: model
            }
        }
        val field = when (event.string("type")) {
            "response.output_text.delta" -> "content"
            "response.refusal.delta" -> "refusal"
            "response.output_item.added" -> {
                val item = event.obj("item")?.takeIf { it.string("type") == "function_call" } ?: return ""
                val itemId = item.string("id") ?: return ""
                val callId = item.string("call_id") ?: return ""
                if (itemId in partialCalls || item.string("name") == null) return ""
                val arguments = item.string("arguments").orEmpty()
                val index = partialCalls.size
                partialCalls[itemId] = PartialCall(index, callId, StringBuilder(arguments))
                return start() + toolChunk(chatCall(index, arguments, item))
            }
            "response.function_call_arguments.delta" -> {
                val call = partialCalls[event.string("item_id")] ?: return ""
                val delta = event.string("delta") ?: return ""
                call.arguments.append(delta)
                return toolChunk(chatCall(call.index, delta))
            }
            else -> return ""
        }
        val value = event.string("delta") ?: return ""
        sentText = true
        return start() + chunk(buildJsonObject { put(field, value) })
    }

    fun finish(response: JsonObject): String = buildString {
        requireChatResponseSucceeded(response)
        if (!started) {
            id = response.string("id") ?: id
            model = response.string("model") ?: model
        }
        append(start())
        if (!sentText) {
            val text = io.heapy.kotlm.outputText(response)
            if (text.isNotEmpty()) append(chunk(buildJsonObject { put("content", text) }))
        }
        val calls = chatCalls(response, streaming = true)
        for (sent in partialCalls.values) {
            val call = calls.getOrNull(sent.index) as? JsonObject
            val arguments = call?.obj("function")?.string("arguments")
            if (call?.string("id") != sent.id || arguments == null || !arguments.startsWith(sent.arguments)) {
                throw UpstreamProtocolException("Inconsistent streamed function call")
            }
            val suffix = arguments.drop(sent.arguments.length)
            if (suffix.isNotEmpty()) append(toolChunk(chatCall(sent.index, suffix)))
        }
        if (calls.size > partialCalls.size) {
            append(chunk(buildJsonObject { put("tool_calls", JsonArray(calls.drop(partialCalls.size))) }))
        }
        append(chunk(buildJsonObject {}, chatFinishReason(response, calls)))
        if (includeUsage) {
            chatUsage(response)?.let { usage ->
                val summary = buildJsonObject {
                    put("id", id)
                    put("object", "chat.completion.chunk")
                    put("created", created)
                    put("model", model)
                    put("choices", buildJsonArray {})
                    put("usage", usage)
                }
                append("data: $summary\n\n")
            }
        }
        append("data: [DONE]\n\n")
    }
}
