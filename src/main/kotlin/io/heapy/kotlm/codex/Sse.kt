package io.heapy.kotlm.codex

import io.heapy.kotlm.json
import io.heapy.kotlm.obj
import io.heapy.kotlm.string
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

class UpstreamProtocolException(message: String) : RuntimeException(message)

/**
 * Codex returns only an event stream, so regular JSON responses must be assembled here.
 * Data lines are collected until an empty line and then parsed as one event.
 */
class SseCollector(
    private val collectOutput: Boolean = true,
    private val onEvent: (JsonObject) -> Unit = {},
) {
    private val dataParts = mutableListOf<String>()
    private val output = mutableListOf<JsonObject>()
    private var response: JsonObject? = null
    val finished: Boolean get() = response != null

    /** Returns true while the caller should continue reading the stream. */
    fun feed(rawLine: String): Boolean {
        if (finished) return false
        val line = rawLine.trimEnd('\r', '\n')
        if (line.isNotEmpty()) {
            if (line.startsWith("data:")) dataParts += line.removePrefix("data:").trimStart()
            return true
        }
        if (dataParts.isEmpty()) return true

        val value = dataParts.joinToString("\n")
        dataParts.clear()
        if (value == "[DONE]") throw UpstreamProtocolException("Stream ended without a final response")

        val event = runCatching { json.parseToJsonElement(value) as JsonObject }
            .getOrElse { throw UpstreamProtocolException("Upstream sent an event that is not JSON") }
        onEvent(event)

        when (event.string("type")) {
            "error" -> throw UpstreamProtocolException(event.string("message") ?: "Upstream stream failed")
            "response.output_item.done" -> if (collectOutput) event.obj("item")?.let { output += it }
            "response.completed", "response.incomplete", "response.failed" ->
                response = event.obj("response") ?: throw UpstreamProtocolException("Missing terminal response")
        }
        return !finished
    }

    fun result(): JsonObject {
        val completed = response ?: throw UpstreamProtocolException("Stream ended without a final response")
        val existing = completed["output"] as? JsonArray
        return if ((existing == null || existing.isEmpty()) && output.isNotEmpty()) {
            JsonObject(completed.toMutableMap().apply { put("output", JsonArray(output)) })
        } else {
            completed
        }
    }
}
