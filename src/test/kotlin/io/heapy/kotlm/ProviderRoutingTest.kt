package io.heapy.kotlm

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.readLine
import io.ktor.utils.io.writeStringUtf8
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject

private const val KEY = "project-0123456789"
private const val PLATFORM_KEY = "server-paid-key"
private const val TEXT = """{"model":"gpt-6.2-sol","input":"Hello"}"""
private const val CHAT = """{"model":"gpt-6.2-sol","messages":[{"role":"user","content":"Hello"}]}"""
private const val RESULT = """{"id":"paid","usage":{"input_tokens":3,"output_tokens":5}}"""
private const val STREAM = """{"model":"gpt-6.2-sol","input":"Hello","stream":true}"""
private const val DELTA = "data: {\"type\":\"response.output_text.delta\",\"delta\":\"first\",\"sequence_number\":7}\n\n"
private val sseHeaders = headersOf("Content-Type", "text/event-stream")
private val multipart = ContentType.parse("multipart/form-data; boundary=TestBoundary")

private fun upload(model: String, field: String = "file", mime: String = "audio/wav") =
    ("--TestBoundary\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\n$model\r\n" +
        "--TestBoundary\r\nContent-Disposition: form-data; name=\"$field\"; filename=\"file\"\r\n" +
        "Content-Type: $mime\r\n\r\nhello\u0000world\r\n--TestBoundary--\r\n")

class ProviderRoutingTest {
    private fun ApplicationTestBuilder.setup(
        engine: MockEngine,
        subscription: Boolean = true,
        config: KotlmConfig.() -> KotlmConfig = { this },
    ): ApplicationModule {
        val dir = tempDirectory()
        if (subscription) writeAuthFile(dir)
        val app = ApplicationModule(
            testConfig(dir, listOf(ClientConfig("project", KEY))).copy(openAiApiKey = PLATFORM_KEY).config(),
            engine,
        )
        application { module(app) }
        return app
    }

    private suspend fun ApplicationTestBuilder.send(
        path: String = "responses",
        body: String = TEXT,
        type: ContentType = ContentType.Application.Json,
    ) = client.post("/v1/$path") {
        header(HttpHeaders.Authorization, "Bearer $KEY")
        header("OpenAI-Project", "untrusted")
        header("ChatGPT-Account-ID", "untrusted")
        contentType(type)
        setBody(body.encodeToByteArray())
    }

    @Test
    fun `prefers subscription and charges once after quota then returns to subscription`() = testApplication {
        val calls = mutableListOf<String>()
        val app = setup(MockEngine { request ->
            calls += request.url.host
            if (request.url.host == "codex.test") {
                assertEquals("acc-1", request.headers["ChatGPT-Account-ID"])
                if (calls.size == 2) respond("", HttpStatusCode.TooManyRequests)
                else respond(sseResponse(), headers = sseHeaders)
            } else {
                assertEquals("Bearer $PLATFORM_KEY", request.headers["Authorization"])
                assertEquals(null, request.headers["ChatGPT-Account-ID"])
                assertEquals(null, request.headers["OpenAI-Project"])
                assertEquals(null, request.headers["originator"])
                assertEquals("/v1/chat/completions", request.url.encodedPath)
                val body = json.parseToJsonElement(request.body.toByteArray().decodeToString()) as JsonObject
                assertTrue("messages" in body && "input" !in body && "prompt_cache_key" !in body)
                assertEquals(false, body.boolean("store"))
                assertEquals(80, body.int("max_completion_tokens"))
                respond(RESULT, headers = headersOf("Content-Type", "application/json"))
            }
        })
        assertEquals(HttpStatusCode.OK, send().status)
        val response = send("chat/completions", CHAT.dropLast(1) + ""","max_completion_tokens":80}""")
        assertEquals(RESULT, response.bodyAsText())
        assertEquals(HttpStatusCode.OK, send().status)
        assertEquals(listOf("codex.test", "codex.test", "api.openai.com", "codex.test"), calls)
        assertEquals(44, app.usage.consumed("project"))
        assertContains(app.registry.scrape(), "reason=\"quota\"")
    }

    @Test
    fun `platform alone provides readiness and supports native requests and budgets`() = testApplication {
        val engine = MockEngine { request ->
            assertEquals("https://api.openai.com/v1/responses", request.url.toString())
            val body = json.parseToJsonElement(request.body.toByteArray().decodeToString()) as JsonObject
            assertEquals("Hello", body.string("input"))
            assertEquals(null, body["reasoning"])
            assertEquals(false, body.boolean("store"))
            assertEquals(10, body.int("max_output_tokens"))
            respond(RESULT)
        }
        setup(engine, subscription = false) { copy(clients = listOf(ClientConfig("project", KEY, dailyTokens = 8))) }
        val health = client.get("/health")
        assertEquals(HttpStatusCode.OK, health.status)
        assertFalse(health.bodyAsText().contains(PLATFORM_KEY))
        assertEquals(RESULT, send(body = TEXT.dropLast(1) + ""","max_output_tokens":10}""").bodyAsText())
        assertEquals(HttpStatusCode.TooManyRequests, send().status)
        assertEquals(1, engine.requestHistory.size)
    }

    @Test
    fun `refreshes once before fallback on rejected credentials`() = testApplication {
        val engine = MockEngine {
            if (it.url.host == "api.openai.com") respond(RESULT) else respond("", HttpStatusCode.Unauthorized)
        }
        setup(engine)
        assertEquals(RESULT, send().bodyAsText())
        assertEquals(listOf("codex.test", "auth.openai.com", "api.openai.com"), engine.requestHistory.map { it.url.host })
    }

    @Test
    fun `does not pay on transport or validation errors incomplete stream or partial generation`() = testApplication {
        var count = 0
        setup(MockEngine {
            assertEquals("codex.test", it.url.host)
            when (++count) {
                1 -> respond("bad input", HttpStatusCode.BadRequest)
                2 -> respond("down", HttpStatusCode.ServiceUnavailable)
                3 -> respond("data: {\"type\":\"response.created\"}\n\n", headers = sseHeaders)
                4 -> respond("data: {\"type\":\"response.output_text.delta\",\"delta\":\"X\"}\n\n" +
                    "data: {\"type\":\"error\",\"code\":\"usage_limit_reached\"}\n\n", headers = sseHeaders)
                5 -> throw IOException("connection reset")
                else -> error("unexpected retry")
            }
        })
        assertEquals(400, send(body = "{}").status.value)
        assertEquals(400, send().status.value)
        assertEquals(502, send().status.value)
        assertEquals(502, send().status.value)
        assertEquals(502, send().status.value)
        assertEquals(503, send().status.value)
        assertEquals(5, count)
    }

    @Test
    fun `recognizes quota SSE before output and explicit model rejection`() = testApplication {
        var count = 0
        setup(MockEngine {
            if (it.url.host == "api.openai.com") respond(RESULT) else when (++count) {
                1 -> respond("data: {\"type\":\"error\",\"code\":\"usage_limit_reached\"}\n\n", headers = sseHeaders)
                2 -> respond("data: {\"type\":\"response.failed\",\"response\":{\"error\":{\"code\":\"insufficient_quota\"}}}\n\n", headers = sseHeaders)
                else -> respond("""{"error":{"code":"model_not_found"}}""", HttpStatusCode.BadRequest)
            }
        })
        repeat(3) { assertEquals(RESULT, send().bodyAsText()) }
        assertEquals(3, count)
    }

    @Test
    fun `native embeddings and unsupported features go directly to Platform`() = testApplication {
        val app = setup(MockEngine {
            assertEquals("api.openai.com", it.url.host)
            when (it.url.encodedPath) {
                "/v1/embeddings" -> {
                    assertEquals("value", it.url.parameters["extra"])
                    respond("""{"data":[],"usage":{"prompt_tokens":4,"total_tokens":4}}""")
                }
                "/v1/chat/completions" -> respond(RESULT)
                "/v1/responses" -> respond(RESULT)
                else -> error("unexpected endpoint")
            }
        })
        assertEquals(200, send("embeddings?extra=value", """{"model":"text-embedding-3-small","input":"a"}""").status.value)
        assertEquals(200, send("chat/completions", CHAT.replace("gpt-6.2-sol", "gpt-4o")).status.value)
        assertEquals(200, send(body = TEXT.dropLast(1) + ""","tools":[{"type":"file_search"}]}""").status.value)
        assertEquals(20, app.usage.consumed("project"))
    }

    @Test
    fun `preserves platform errors and binary audio without exposing credentials`() = testApplication {
        val audio = byteArrayOf(0, -1, 0, 1, 127)
        setup(MockEngine {
            when (it.url.encodedPath) {
                "/v1/audio/speech" -> respond(audio, headers = headersOf("Content-Type", "audio/mpeg"))
                "/v1/moderations" -> respond(PLATFORM_KEY, HttpStatusCode.Unauthorized)
                else -> respond("""{"error":{"code":"insufficient_quota"}}""", HttpStatusCode.TooManyRequests,
                    headersOf("Retry-After", "30"))
            }
        })
        val response = send("audio/speech")
        assertContentEquals(audio, response.bodyAsBytes())
        assertEquals("audio/mpeg", response.contentType().toString())
        assertFalse(send("moderations").bodyAsText().contains(PLATFORM_KEY))
        val quota = send("embeddings")
        assertEquals(429, quota.status.value)
        assertEquals("30", quota.headers["Retry-After"])
        assertContains(quota.bodyAsText(), "insufficient_quota")
    }

    @Test
    fun `platform streams count final usage without injecting it into default chat chunks`() = testApplication {
        val app = setup(MockEngine {
            assertContains(it.body.toByteArray().decodeToString(), "\"include_usage\":true")
            respond("data: {\"choices\":[{}],\"usage\":null}\n\ndata: {\"choices\":[],\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":1}}\n\ndata: [DONE]\n\n",
                headers = sseHeaders)
        }, subscription = false)
        val body = CHAT.dropLast(1) + ""","stream":true}"""
        val plain = send("chat/completions", body).bodyAsText()
        assertContains(plain, "[DONE]")
        assertFalse("usage" in plain)
        val usage = send("chat/completions", body.dropLast(1) + ""","stream_options":{"include_usage":true}}""")
        assertContains(usage.bodyAsText(), "completion_tokens")
        assertEquals(8, app.usage.consumed("project"))
    }

    @Test
    fun `paid access can be disabled per project and routes require authentication`() = testApplication {
        val engine = MockEngine { respond("", HttpStatusCode.TooManyRequests) }
        setup(engine) { copy(clients = listOf(ClientConfig("project", KEY, allowPaid = false))) }
        assertEquals(401, client.post("/v1/embeddings").status.value)
        assertEquals(400, send("embeddings").status.value)
        assertEquals(404, send("files").status.value)
        assertEquals(429, send().status.value)
        assertEquals("codex.test", engine.requestHistory.single().url.host)
    }

    @Test
    fun `model filters apply before billing to JSON and multipart`() = testApplication {
        setup(MockEngine { error("must not reach either provider") }) { copy(allowedModels = listOf("gpt-6.2-sol")) }
        assertEquals(400, send("embeddings", """{"model":"blocked"}""").status.value)
        assertEquals(400, send("audio/transcriptions", upload("whisper-1"), multipart).status.value)
        assertEquals(400, send("images/generations", "{}").status.value)
    }

    @Test
    fun `subscription handles image generation edits transcription and inline vision`() = testApplication {
        val engine = MockEngine {
            assertEquals("codex.test", it.url.host)
            when (it.url.encodedPath) {
                "/backend-api/codex/images/generations" -> respond("""{"data":[]}""")
                "/backend-api/codex/images/edits" -> {
                    assertContains(it.body.toByteArray().decodeToString(), "data:image/png;base64,")
                    respond("""{"data":[]}""")
                }
                "/backend-api/transcribe" -> {
                    val audio = it.body.toByteArray().decodeToString()
                    assertContains(audio, "hello\u0000world")
                    assertFalse("gpt-4o-transcribe" in audio)
                    respond("""{"text":"hello"}""")
                }
                "/backend-api/codex/responses" -> respond(sseResponse(), headers = sseHeaders)
                else -> error("bad route")
            }
        }
        setup(engine)
        assertEquals(200, send("images/generations", """{"model":"gpt-image-2","prompt":"cat"}""").status.value)
        assertEquals(200, send("images/edits", upload("gpt-image-2", "image[]", "image/png"), multipart).status.value)
        assertContains(send("audio/transcriptions", upload("gpt-4o-transcribe"), multipart).bodyAsText(), "hello")
        assertEquals(200, send(body = """{"model":"gpt-6.2-sol","input":[{"role":"user","content":[{"type":"input_image","image_url":"data:image/png;base64,AAAA"}]}],"tools":[{"type":"function","name":"read"}]}""").status.value)
        assertEquals(4, engine.requestHistory.size)
    }

    @Test
    fun `replays original multipart and boundary after quota`() = testApplication {
        val original = upload("gpt-4o-transcribe")
        setup(MockEngine {
            if (it.url.host == "codex.test") respond("", HttpStatusCode.TooManyRequests)
            else {
                assertContentEquals(original.encodeToByteArray(), it.body.toByteArray())
                assertEquals("TestBoundary", it.body.contentType?.parameter("boundary"))
                respond("""{"text":"done"}""")
            }
        })
        assertContains(send("audio/transcriptions", original, multipart).bodyAsText(), "done")
    }

    private fun assertStreamFailure(app: ApplicationModule, count: Int = 1) {
        val requests = app.registry.find("kotlm.requests")
        assertEquals(count.toDouble(), requests.tag("outcome", "upstream_error").counter()?.count())
        assertEquals(null, app.registry.find("kotlm.requests").tag("outcome", "streamed").counter())
        assertEquals(count.toDouble(), app.registry.get("kotlm.upstream.errors").tag("code", "stream_failed").counter().count())
    }

    @Test
    fun `interrupted Responses stream signals failure after partial output on either provider`() {
        for (subscription in listOf(true, false)) testApplication {
            val endings = listOf("", "data: [DONE]\n\n", "data: invalid\n\n", "data: unfinished")
            val pending = endings.iterator()
            val engine = MockEngine { respond(DELTA + pending.next(), headers = sseHeaders) }
            val app = setup(engine, subscription = subscription)
            for (ending in endings) {
                val response = send(body = STREAM)
                assertEquals(200, response.status.value)
                val text = response.bodyAsText()
                assertTrue(text.startsWith(DELTA), text)
                val error = text.removePrefix(DELTA).lines().single { it.startsWith("data: ") }
                val event = json.parseToJsonElement(error.removePrefix("data: ")) as JsonObject
                assertEquals("error", event.string("type"))
                assertEquals("stream_failed", event.string("code"))
                assertEquals(8, event.int("sequence_number"))
                assertFalse("[DONE]" in text)
            }
            assertStreamFailure(app, endings.size)
            assertEquals(0L, app.usage.consumed("project"))
            assertEquals(List(endings.size) { if (subscription) "codex.test" else "api.openai.com" },
                engine.requestHistory.map { it.url.host })
        }
    }

    @Test
    fun `Responses reports a read failure after the client receives a delta`() = testApplication {
        val stream = ByteChannel(autoFlush = true)
        val engine = MockEngine { respond(stream, headers = sseHeaders) }
        val app = setup(engine)
        stream.writeStringUtf8(DELTA)
        withTimeout(5000) {
            client.preparePost("/v1/responses") {
                header(HttpHeaders.Authorization, "Bearer $KEY")
                contentType(ContentType.Application.Json)
                setBody(STREAM)
            }.execute {
                val channel = it.bodyAsChannel()
                assertEquals(DELTA.trimEnd(), channel.readLine())
                assertEquals("", channel.readLine())
                stream.cancel(IOException("connection reset"))
                assertContains(channel.readLine().orEmpty(), "stream_failed")
                assertEquals("", channel.readLine())
                assertEquals(null, channel.readLine())
            }
        }
        assertStreamFailure(app)
        assertEquals("codex.test", engine.requestHistory.single().url.host)
    }

    @Test
    fun `Platform Responses accepts a terminal event without DONE and records usage once`() = testApplication {
        val body = sseResponse().substringBefore("data: [DONE]")
        val app = setup(MockEngine { respond(body, headers = sseHeaders) }, subscription = false)
        assertEquals(body, send(body = STREAM).bodyAsText())
        assertEquals(18L, app.usage.consumed("project"))
        assertEquals(1.0, app.registry.get("kotlm.requests").tag("outcome", "streamed").counter().count())
    }

    @Test
    fun `Responses forwards provider failures once and records reported usage without replay`() = testApplication {
        val quota = "data: {\"type\":\"error\",\"code\":\"usage_limit_reached\"}\n\n"
        val failures = listOf(quota, failedSseResponse()).iterator()
        val engine = MockEngine { respond(DELTA + failures.next(), headers = sseHeaders) }
        val app = setup(engine)
        assertEquals(DELTA + quota, send(body = STREAM).bodyAsText())
        assertEquals(DELTA + failedSseResponse().substringBefore("data: [DONE]"), send(body = STREAM).bodyAsText())
        assertEquals(4L, app.usage.consumed("project"))
        assertStreamFailure(app, 2)
        assertEquals(listOf("codex.test", "codex.test"), engine.requestHistory.map { it.url.host })
    }

    @Test
    fun `late quota error ends chat stream in band without paying for a second answer`() = testApplication {
        val engine = MockEngine {
            respond("data: {\"type\":\"response.output_text.delta\",\"delta\":\"first\"}\n\n" +
                "data: {\"type\":\"error\",\"code\":\"usage_limit_reached\"}\n\n", headers = sseHeaders)
        }
        val app = setup(engine)
        val result = send("chat/completions", CHAT.dropLast(1) + ""","stream":true}""").bodyAsText()
        assertContains(result, "first")
        assertContains(result, "stream_failed")
        assertFalse("[DONE]" in result)
        assertStreamFailure(app)
        assertEquals("codex.test", engine.requestHistory.single().url.host)
    }

    @Test
    fun `first chat delta is delivered before Codex finishes`() = testApplication {
        val stream = ByteChannel(autoFlush = true)
        val app = setup(MockEngine { respond(stream, headers = sseHeaders) })
        stream.writeStringUtf8("data: {\"type\":\"response.output_text.delta\",\"delta\":\"first\"}\n\n")
        withTimeout(5000) {
            client.preparePost("/v1/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $KEY")
                contentType(ContentType.Application.Json)
                setBody(CHAT.dropLast(1) + ""","stream":true}""")
            }.execute {
                val channel = it.bodyAsChannel()
                assertContains(channel.readLine().orEmpty(), "assistant")
                assertEquals("", channel.readLine())
                assertContains(channel.readLine().orEmpty(), "first")
                stream.writeStringUtf8(sseResponse())
                stream.flushAndClose()
                var done = false
                while (true) {
                    val line = channel.readLine() ?: break
                    if (line == "data: [DONE]") done = true
                }
                assertTrue(done)
            }
        }
        assertEquals(18, app.usage.consumed("project"))
    }

    @Test
    fun `pinned model catalog hides unlisted Platform models and preserves subscription ownership`() = testApplication {
        val engine = MockEngine {
            respond("""{"data":[{"id":"text-embedding-3-small"},{"id":"not-allowed"}]}""")
        }
        setup(engine) { copy(allowedModels = listOf("gpt-6.2-sol", "text-embedding-3-small")) }
        suspend fun model(id: String) = client.get("/v1/models/$id") { header("Authorization", "Bearer $KEY") }
        assertContains(model("gpt-6.2-sol").bodyAsText(), "openai-codex")
        assertTrue(engine.requestHistory.isEmpty())
        assertEquals(404, model("not-allowed").status.value)
        assertEquals(200, model("text-embedding-3-small").status.value)
    }

    @Test
    fun `paid fallback keeps aliases and rejects policy failures without a paid replay`() = testApplication {
        var requests = 0
        setup(MockEngine {
            when (++requests) {
                1 -> respond("""{"error":{"code":"subscription_expired"}}""", HttpStatusCode.Forbidden)
                2 -> {
                    assertEquals("api.openai.com", it.url.host)
                    assertContains(it.body.toByteArray().decodeToString(), "gpt-5.4")
                    respond(RESULT)
                }
                3 -> respond("""{"error":{"code":"content_policy_violation"}}""", HttpStatusCode.Forbidden)
                else -> error("unexpected retry")
            }
        })
        assertEquals(RESULT, send(body = TEXT.replace("gpt-6.2-sol", "gpt-5.4")).bodyAsText())
        assertEquals(403, send().status.value)
        assertEquals(3, requests)
    }

    @Test
    fun `web search and chat with inline image and functions stay on Codex`() = testApplication {
        val engine = MockEngine {
            assertEquals("codex.test", it.url.host)
            val payload = it.body.toByteArray().decodeToString()
            if ("web_search" !in payload) {
                assertContains(payload, "input_image")
                assertContains(payload, "lookup")
            }
            respond(sseResponse(), headers = sseHeaders)
        }
        setup(engine)
        assertEquals(200, send(body = TEXT.dropLast(1) + ""","tools":[{"type":"web_search"}]}""").status.value)
        val chat = """{"model":"gpt-6.2-sol","messages":[{"role":"user","content":[
            {"type":"image_url","image_url":{"url":"data:image/png;base64,AAAA"}}
        ]}],"tools":[{"type":"function","function":{"name":"lookup"}}]}"""
        assertEquals(200, send("chat/completions", chat).status.value)
        assertEquals(2, engine.requestHistory.size)
    }

    @Test
    fun `merges provider catalogs by model id`() = testApplication {
        setup(MockEngine {
            assertEquals("/v1/models", it.url.encodedPath)
            respond("""{"data":[{"id":"text-embedding-3-large"},{"id":"gpt-6.2-sol"}]}""")
        })
        val result = client.get("/v1/models") { header("Authorization", "Bearer $KEY") }
        val data = (json.parseToJsonElement(result.bodyAsText()) as JsonObject).array("data").orEmpty()
        assertEquals(DEFAULT_ALLOWED_MODELS + listOf("gpt-image-2", "gpt-4o-transcribe", "text-embedding-3-large"), data.map { (it as JsonObject).string("id") })
    }
}
