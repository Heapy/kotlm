package io.heapy.kotlm

import io.heapy.kotlm.api.RequestException
import io.heapy.kotlm.api.chatToResponsesPayload
import io.heapy.kotlm.api.normalizeResponsesPayload
import io.heapy.kotlm.api.responsesToChatCompletion
import io.heapy.kotlm.api.ChatStream
import io.heapy.kotlm.codex.UpstreamProtocolException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PayloadsTest {
    private fun payload(body: String): JsonObject = json.parseToJsonElement(body) as JsonObject

    private fun normalize(body: String) =
        normalizeResponsesPayload(payload(body), listOf("gpt-6.2-sol"))

    @Test
    fun `forces store false and removes output ceiling`() {
        val result = normalize("""{"model":"gpt-6.2-sol","input":"hello","store":true,"max_output_tokens":100000}""")

        assertEquals(false, result.boolean("store"))
        // The Codex subscription responds to max_output_tokens with "Unsupported parameter".
        assertEquals(null, result["max_output_tokens"])
        assertTrue(result.array("include").orEmpty().any { it.toString().contains("reasoning.encrypted_content") })
    }

    @Test
    fun `converts input string to list accepted by Codex`() {
        val result = normalize("""{"model":"gpt-6.2-sol","input":"hello"}""")

        val input = result.array("input").orEmpty().filterIsInstance<JsonObject>()
        assertEquals(1, input.size)
        assertEquals("user", input.single().string("role"))
        assertEquals("hello", input.single().string("content"))
    }

    @Test
    fun `leaves existing input list unchanged`() {
        val result = normalize("""{"model":"gpt-6.2-sol","input":[{"role":"user","content":[{"type":"input_text","text":"hello"}]}]}""")

        val content = result.array("input").orEmpty().filterIsInstance<JsonObject>().single().array("content")
        assertEquals("input_text", content.orEmpty().filterIsInstance<JsonObject>().single().string("type"))
    }

    @Test
    fun `still rejects a meaningless output ceiling`() {
        assertFailsWith<RequestException> { normalize("""{"model":"gpt-6.2-sol","input":"x","max_output_tokens":0}""") }
    }

    @Test
    fun `rejects a model outside the allowed list`() {
        val error = assertFailsWith<RequestException> {
            normalize("""{"model":"gpt-4o","input":"hello"}""")
        }
        assertEquals("model_not_allowed", error.code)
    }

    @Test
    fun `upgrades known older models to their current tiers`() {
        val upgrades = mapOf(
            "gpt-5.2" to "gpt-6.2-sol",
            "gpt-5.3-codex" to "gpt-6.2-sol",
            "gpt-5.3-codex-spark" to "gpt-6-luna",
            "gpt-5.4" to "gpt-6-sol",
            "gpt-5.4-mini" to "gpt-6-luna",
            "gpt-5.5" to "gpt-6.2-sol",
            "gpt-5.6-sol" to "gpt-6.2-sol",
            "gpt-5.6-terra" to "gpt-6.1-terra",
        )
        for ((requested, target) in upgrades) {
            val body = payload(
                """{"model":"$requested","input":"hello","reasoning":{"effort":"low"},
                    "text":{"format":{"type":"json_schema","name":"answer","strict":true,"schema":{"type":"object"}}}}""",
            )
            val result = normalizeResponsesPayload(body, DEFAULT_ALLOWED_MODELS)

            assertEquals(target, result.string("model"), requested)
            assertEquals(body["reasoning"], result["reasoning"])
            assertEquals(body["text"], result["text"])
            assertEquals("hello", result.array("input")?.filterIsInstance<JsonObject>()?.single()?.string("content"))
            assertEquals(requested, body.string("model"))
        }
    }

    @Test
    fun `passes current models through unchanged`() {
        for (model in DEFAULT_ALLOWED_MODELS) {
            val result = normalizeResponsesPayload(payload("""{"model":"$model","input":"hello"}"""), DEFAULT_ALLOWED_MODELS)

            assertEquals(model, result.string("model"))
        }
    }

    @Test
    fun `requires the upgrade target to be allowed even when the old model is allowed`() {
        for (allowed in listOf(listOf("gpt-5.4"), listOf("gpt-6.1-terra"), listOf("gpt-6-astra"))) {
            val error = assertFailsWith<RequestException> {
                normalizeResponsesPayload(payload("""{"model":"gpt-5.4","input":"hello"}"""), allowed)
            }

            assertEquals("model_not_allowed", error.code)
        }
    }

    @Test
    fun `does not guess upgrades for unknown names or dated variants`() {
        for (model in listOf("gpt-5.4-typo", "gpt-5.4-2026-03-05")) {
            val body = payload("""{"model":"$model","input":"hello"}""")
            val error = assertFailsWith<RequestException> { normalizeResponsesPayload(body, DEFAULT_ALLOWED_MODELS) }

            assertEquals("model_not_allowed", error.code)
            assertEquals(model, normalizeResponsesPayload(body, listOf(model)).string("model"))
        }
    }

    @Test
    fun `routes file search remote images and stored context away from Codex`() {
        assertFailsWith<RequestException> {
            normalize("""{"model":"gpt-6.2-sol","input":"x","tools":[{"type":"file_search"}]}""")
        }
        assertFailsWith<RequestException> {
            normalize("""{"model":"gpt-6.2-sol","input":[{"role":"user","content":[{"type":"input_image","image_url":"http://x"}]}]}""")
        }
        assertFailsWith<RequestException> {
            normalize("""{"model":"gpt-6.2-sol","input":"x","previous_response_id":"resp_1"}""")
        }
    }

    @Test
    fun `preserves the client strict JSON schema`() {
        val result = normalize(
            """{"model":"gpt-6.2-sol","input":"x","text":{"format":{"type":"json_schema","name":"review","strict":true,"schema":{"type":"object"}}}}""",
        )
        assertEquals("review", result.obj("text")?.obj("format")?.string("name"))
        assertEquals(true, result.obj("text")?.obj("format")?.boolean("strict"))
    }

    @Test
    fun `converts chat messages to Responses input`() {
        val result = chatToResponsesPayload(
            payload(
                """{"model":"gpt-6.2-sol","messages":[
                    {"role":"system","content":"you are an assistant"},
                    {"role":"user","content":"hello"}
                ],"max_tokens":500,"reasoning_effort":"low"}""",
            ),
        )

        assertEquals("you are an assistant", result.string("instructions"))
        assertEquals("low", result.obj("reasoning")?.string("effort"))
        val input = result.array("input").orEmpty().filterIsInstance<JsonObject>()
        assertEquals(1, input.size)
        assertEquals("user", input.single().string("role"))
        assertEquals("hello", input.single().string("content"))
    }

    @Test
    fun `extracts text content parts without serializing their JSON`() {
        val result = chatToResponsesPayload(
            payload(
                """{"model":"gpt-6.2-sol","messages":[{"role":"user","content":[
                    {"type":"text","text":"hello "},{"type":"text","text":"world"}
                ]}]}""",
            ),
        )

        val message = result.array("input").orEmpty().filterIsInstance<JsonObject>().single()
        assertEquals("hello world", message.string("content"))
        assertFailsWith<RequestException> {
            chatToResponsesPayload(
                payload(
                    """{"model":"gpt-6.2-sol","messages":[{"role":"user","content":[
                        {"type":"image_url","image_url":{"url":"https://example.test/image.png"}}
                    ]}]}""",
                ),
            )
        }
    }

    @Test
    fun `maps function tools choices and history and respects disabled tools`() {
        val tools = """[{"type":"function","function":{"name":"lookup","parameters":{"type":"object"}}}]"""
        val result = chatToResponsesPayload(payload(
            """{"model":"gpt-6.2-sol","messages":[
                {"role":"user","content":"x"},
                {"role":"assistant","content":null,"tool_calls":[
                    {"id":"id1","type":"function","function":{"name":"lookup","arguments":"{}"}}
                ]},
                {"role":"tool","tool_call_id":"id1","content":"found"}
            ],"tools":$tools,"tool_choice":{"type":"function","function":{"name":"lookup"}}}""",
        ))
        val function = result.array("tools")!!.single() as JsonObject
        assertEquals("lookup", function.string("name"))
        assertEquals(false, function.boolean("strict"))
        assertEquals("lookup", result.obj("tool_choice")?.string("name"))
        val input = result.array("input").orEmpty().filterIsInstance<JsonObject>()
        assertEquals("function_call", input[1].string("type"))
        assertEquals("id1", input[1].string("call_id"))
        assertEquals("function_call_output", input[2].string("type"))
        assertEquals("found", input[2].string("output"))
        val disabled = chatToResponsesPayload(payload(
            """{"model":"gpt-6.2-sol","messages":[{"role":"user","content":"x"}],"tools":$tools,"tool_choice":"none"}""",
        ))
        assertEquals(null, disabled["tools"])
    }

    @Test
    fun `Chat tool strictness preserves explicit values and defaults null to false`() {
        val result = chatToResponsesPayload(payload(
            """{"model":"gpt-6.2-sol","messages":[{"role":"user","content":"Hi"}],"tools":[
                {"type":"function","function":{"name":"first","strict":true}},
                {"type":"function","function":{"name":"second","strict":false}},
                {"type":"function","function":{"name":"third","strict":null}}
            ]}""",
        ))
        assertEquals(listOf(true, false, false), result.array("tools")!!.map { (it as JsonObject).boolean("strict") })
    }

    @Test
    fun `maps function call results to Chat JSON and stream deltas`() {
        val response = payload("""{"output":[{"type":"function_call","call_id":"c","name":"lookup","arguments":"{}"}]}""")
        val chat = responsesToChatCompletion(response, "model", "", 1)
        val choice = chat.array("choices")!!.single() as JsonObject
        assertEquals("tool_calls", choice.string("finish_reason"))
        assertEquals(JsonNull, choice.obj("message")?.get("content"))
        val tool = choice.obj("message")!!.array("tool_calls")!!.single() as JsonObject
        assertEquals("c", tool.string("id"))
        assertEquals("lookup", tool.obj("function")?.string("name"))
        val stream = ChatStream("model", 1, false).finish(response)
        val chunks = stream.lines().filter { it.startsWith("data: {") }.map {
            payload(it.removePrefix("data: ")).array("choices")!!.single() as JsonObject
        }
        assertEquals("tool_calls", chunks.last().string("finish_reason"))
        val delta = chunks[1].obj("delta")!!.array("tool_calls")!!.single() as JsonObject
        assertEquals(0, delta.int("index"))
        assertEquals(tool, delta.without("index"))
    }

    @Test
    fun `interleaved function deltas stream before completion without repeating final arguments`() {
        val encoder = ChatStream("model", 1, false)
        fun added(id: String) = encoder.accept(payload(
            """{"type":"response.output_item.added","item":{"type":"function_call","id":"$id","call_id":"c$id","name":"read","arguments":""}}""",
        ))
        fun delta(id: String, text: String) = encoder.accept(payload(
            """{"type":"response.function_call_arguments.delta","item_id":"$id","delta":"$text"}""",
        ))
        val first = added("a") + added("b") + delta("b", "{") + delta("a", "{}")
        assertContains(first, """"index":1,"function":{"arguments":"{"}""")
        val end = encoder.finish(payload(
            """{"status":"completed","output":[
                {"type":"reasoning"},
                {"type":"function_call","call_id":"ca","name":"read","arguments":"{}"},
                {"type":"function_call","call_id":"cb","name":"read","arguments":"{}"}
            ]}""",
        ))
        val calls = (first + end).lines().filter { it.startsWith("data: {") }.flatMap { line ->
            val choice = payload(line.removePrefix("data: ")).array("choices")!!.single() as JsonObject
            choice.obj("delta")!!.array("tool_calls").orEmpty().filterIsInstance<JsonObject>()
        }
        assertEquals(listOf("ca", "cb"), calls.mapNotNull { it.string("id") })
        for (index in 0..1) {
            val arguments = calls.filter { it.int("index") == index }.joinToString("") { it.obj("function")!!.string("arguments")!! }
            assertEquals("{}", arguments)
        }
        assertContains(end, """"finish_reason":"tool_calls"""")
    }

    @Test
    fun `converts response_format json_schema to strict Responses format`() {
        val result = chatToResponsesPayload(
            payload(
                """{"model":"gpt-6.2-sol","messages":[{"role":"user","content":"x"}],
                    "response_format":{"type":"json_schema","json_schema":{"name":"verdict","schema":{"type":"object"}}}}""",
            ),
        )
        assertEquals("verdict", result.obj("text")?.obj("format")?.string("name"))
    }

    @Test
    fun `converts provider response to chat completion`() {
        val response = json.parseToJsonElement(
            """{"id":"resp_9","model":"gpt-6.2-sol","status":"completed","usage":{
                "input_tokens":3,"output_tokens":4,"total_tokens":7,
                "input_tokens_details":{"cached_tokens":2},"output_tokens_details":{"reasoning_tokens":1}
            }}""",
        ) as JsonObject

        val completion = responsesToChatCompletion(response, "gpt-6.2-sol", "answer", created = 1_700_000_000)
        assertEquals("chat.completion", completion.string("object"))
        assertEquals("resp_9", completion.string("id"))
        val choice = completion.array("choices").orEmpty().filterIsInstance<JsonObject>().single()
        assertEquals("answer", choice.obj("message")?.string("content"))
        assertEquals("stop", choice.string("finish_reason"))
        val usage = completion.obj("usage")
        assertEquals(3, usage?.long("prompt_tokens"))
        assertEquals(4, usage?.long("completion_tokens"))
        assertEquals(7, usage?.long("total_tokens"))
        assertEquals(2, usage?.obj("prompt_tokens_details")?.long("cached_tokens"))
        assertEquals(1, usage?.obj("completion_tokens_details")?.long("reasoning_tokens"))
    }

    @Test
    fun `chat stream reports stop for completed responses`() {
        assertStreamFinishReason("completed", "stop")
    }

    @Test
    fun `chat stream reports length for incomplete responses`() {
        assertStreamFinishReason("incomplete", "length")
    }

    @Test
    fun `Chat IDs stay stable within each stream and unique across streams before provider metadata`() {
        val ids = List(2) { index ->
            val encoder = ChatStream("gpt-6.2-sol", 1, true)
            val delta = encoder.accept(payload("""{"type":"response.output_text.delta","delta":"Hi"}"""))
            val end = encoder.finish(payload("""{"id":"resp_$index","status":"completed","usage":{"total_tokens":1}}"""))
            (delta + end).lineSequence().filter { it.startsWith("data: {") }
                .map { payload(it.removePrefix("data: ")).string("id") }.distinct().single()
        }
        assertTrue(ids.all { !it.isNullOrBlank() })
        assertEquals(2, ids.distinct().size)
    }

    private fun assertStreamFinishReason(status: String, expected: String) {
        val response = payload(
            """{"id":"resp_stream","status":"$status","usage":{"input_tokens":3,"output_tokens":4}}""",
        )
        for (includeUsage in listOf(false, true)) {
            val encoder = ChatStream("gpt-6.2-sol", 1, includeUsage)
            val delta = payload("""{"type":"response.output_text.delta","delta":"hello"}""")
            val stream = encoder.accept(delta) + encoder.finish(response)
            val data = stream.lineSequence().filter { it.startsWith("data: ") }
                .map { it.removePrefix("data: ") }.toList()
            assertEquals("[DONE]", data.last())
            val chunks = data.dropLast(1).map(::payload)
            assertEquals(if (includeUsage) 4 else 3, chunks.size)
            val choices = chunks.flatMap { it.array("choices").orEmpty().filterIsInstance<JsonObject>() }
            assertEquals(3, choices.size)
            assertEquals("assistant", choices.first().obj("delta")?.string("role"))
            assertEquals("hello", choices[1].obj("delta")?.string("content"))
            choices.dropLast(1).forEach { assertEquals(JsonNull, it["finish_reason"]) }
            assertEquals(expected, choices.last().string("finish_reason"), "includeUsage=$includeUsage")
            assertEquals(payload("{}"), choices.last().obj("delta"))
            if (includeUsage) {
                assertEquals(0, chunks.last().array("choices")?.size)
                assertEquals(7, chunks.last().obj("usage")?.long("total_tokens"))
            }
        }
    }

    @Test
    fun `does not turn a failed Responses result into a Chat success`() {
        val response = payload(
            """{"id":"resp_failed","status":"failed","error":{"message":"generation failed"}}""",
        )

        assertFailsWith<UpstreamProtocolException> {
            responsesToChatCompletion(response, "gpt-6.2-sol", "partial", created = 1)
        }
        assertFailsWith<UpstreamProtocolException> {
            ChatStream("gpt-6.2-sol", 1, false).finish(response)
        }
    }

    @Test
    fun `rejects a request without messages`() {
        assertFailsWith<RequestException> { chatToResponsesPayload(payload("""{"model":"gpt-6.2-sol","messages":[]}""")) }
    }
}
