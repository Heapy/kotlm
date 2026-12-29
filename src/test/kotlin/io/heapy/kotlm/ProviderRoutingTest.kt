package io.heapy.kotlm

import com.sun.net.httpserver.HttpServer
import io.heapy.kotlm.codex.CodexCredentials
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
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readByteArray
import io.ktor.utils.io.readLine
import io.ktor.utils.io.writeStringUtf8
import java.io.IOException
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject

private const val KEY = "project-0123456789"
private const val PLATFORM_KEY = "server-paid-key"
private const val TEXT = """{"model":"gpt-6.2-sol","input":"Hello"}"""
private const val CHAT = """{"model":"gpt-6.2-sol","messages":[{"role":"user","content":"Hello"}]}"""
private val chatStream = CHAT.dropLast(1) + ""","stream":true}"""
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
        engine: MockEngine?,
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
    fun `only empty preambles allow a paid retry on subscription rejection`() = testApplication {
        var preamble = ""
        var code = ""
        val engine = MockEngine {
            if (it.url.host == "api.openai.com") respond(RESULT)
            else respond(preamble + """data: {"type":"response.failed","response":{"status":"failed","output":[],"error":{"code":"$code"}}}""" + "\n\n",
                headers = sseHeaders)
        }
        setup(engine)
        for ((type, reason) in listOf("codex.response.metadata" to "credit_balance_exhausted",
            "response.metadata" to "slow_down", "response.created" to "usage_not_included")) {
            preamble = """data: {"type":"$type"}""" + "\n\n"
            code = reason
            assertEquals(RESULT, send(body = STREAM).bodyAsText())
            assertEquals(listOf("codex.test", "api.openai.com"), engine.requestHistory.takeLast(2).map { it.url.host })
        }
        for (start in listOf(DELTA, """data: {"type":"response.in_progress","response":{"usage":{"input_tokens":2}}}""" + "\n\n",
            """data: {"type":"response.metadata","response":{"output":[{}]}}""" + "\n\n")) {
            preamble = start
            code = "credit_balance_exhausted"
            assertContains(send(body = STREAM).bodyAsText(), "response.failed")
        }
        assertEquals(9, engine.requestHistory.size)
    }

    @Test
    fun `explicit defaults and disabled legacy functions stay on the subscription`() {
        for (paid in listOf(true, false)) testApplication {
            val engine = MockEngine {
                val body = json.parseToJsonElement(it.body.toByteArray().decodeToString()) as JsonObject
                if (it.url.host == "api.openai.com") {
                    assertEquals(2, body.int("n"))
                    respond(RESULT)
                } else {
                    assertTrue(body.keys.none { key -> key in listOf("n", "functions", "function_call", "prompt") })
                    respond(sseResponse(), headers = sseHeaders)
                }
            }
            setup(engine) { copy(clients = listOf(ClientConfig("project", KEY, allowPaid = paid))) }
            assertEquals(200, send(body = TEXT.dropLast(1) + ""","prompt":null}""").status.value)
            val defaults = listOf(
                """"n":1""",
                """"function_call":"none","functions":[{"name":"lookup"}]""",
                """"temperature":1.0,"top_p":1,"presence_penalty":0,"frequency_penalty":0.0,"logprobs":false""",
                """"modalities":["text"],"service_tier":"auto"""",
            )
            for (extra in defaults) {
                assertEquals(200, send("chat/completions", CHAT.dropLast(1) + ",$extra}").status.value)
            }
            assertEquals(List(1 + defaults.size) { "codex.test" }, engine.requestHistory.map { it.url.host })
            assertEquals(if (paid) 200 else 400, send("chat/completions", CHAT.dropLast(1) + ""","n":2}""").status.value)
            assertEquals(defaults.size + if (paid) 2 else 1, engine.requestHistory.size)
        }
    }

    @Test
    fun `nondefault chat options reach Platform intact`() = testApplication {
        val engine = MockEngine { respond(RESULT) }
        setup(engine)
        val options = listOf(
            """"temperature":0.2""", """"top_p":0.5""", """"logprobs":true""", """"presence_penalty":1""",
            """"modalities":["text","audio"],"audio":{"voice":"alloy","format":"wav"}""",
        )
        for (option in options) {
            assertEquals(RESULT, send("chat/completions", CHAT.dropLast(1) + ",$option}").bodyAsText())
            val request = engine.requestHistory.last()
            assertEquals("api.openai.com", request.url.host)
            assertContains(request.body.toByteArray().decodeToString(), option)
        }
    }

    @Test
    fun `Platform preserves valid chat histories outside the Codex adapter`() = testApplication {
        val histories = listOf(
            """[{"role":"developer","content":"Introduce yourself"}]""",
            """[{"role":"assistant","content":null,"refusal":"No"},{"role":"user","content":"Why?"}]""",
            """[{"role":"assistant","tool_calls":[{"id":"a","type":"custom","custom":{"name":"run","input":"now"}}]},{"role":"tool","tool_call_id":"a","content":"ok"}]""",
        )
        val engine = MockEngine { respond(RESULT) }
        setup(engine)
        for (messages in histories) {
            val body = """{"model":"gpt-6.2-sol","messages":$messages}"""
            assertEquals(RESULT, send("chat/completions", body).bodyAsText())
            val request = engine.requestHistory.last()
            assertEquals("api.openai.com", request.url.host)
            assertContains(request.body.toByteArray().decodeToString(), messages)
        }
        assertEquals(400, send("chat/completions", """{"model":"gpt-6.2-sol","messages":[]}""").status.value)
        assertEquals(400, send("chat/completions", CHAT.dropLast(1) + ""","functions":{"name":"lookup"}}""").status.value)
        assertEquals(histories.size, engine.requestHistory.size)
    }

    @Test
    fun `malformed tool calls are rejected before converting or routing the message`() = testApplication {
        val engine = MockEngine { error("invalid tool history must not reach a provider") }
        setup(engine)
        val invalid = listOf(
            """{"role":"assistant","content":"Hi","tool_calls":{"id":"a"}}""",
            """{"role":"assistant","content":null,"refusal":"No","tool_calls":{}}""",
            """{"role":"assistant","content":null,"refusal":"No","tool_calls":[{"id":"a","type":"function","function":{"name":"lookup"}}]}""",
            """{"role":"assistant","audio":{"id":"a"},"tool_calls":[{"id":"b","type":"function","function":{"arguments":"{}"}}]}""",
            """{"role":"system","content":"Assist","tool_calls":{}}""",
            """{"role":"developer","content":"Assist","tool_calls":[{"id":"a"}]}""",
        )
        for (message in invalid) {
            val body = """{"model":"gpt-6.2-sol","messages":[$message,{"role":"user","content":"Hi"}]}"""
            assertEquals(400, send("chat/completions", body).status.value, message)
        }
        assertTrue(engine.requestHistory.isEmpty())
    }

    @Test
    fun `Codex validation errors retain bounded details and authentication errors stay private`() = testApplication {
        var validation = true
        val engine = MockEngine {
            if (validation) respond("""{"error":{"code":"context_length_exceeded","param":"input","message":"${"x".repeat(500)}"}}""",
                HttpStatusCode.BadRequest)
            else respond("""{"error":{"type":"authentication_error","message":"private"}}""", HttpStatusCode.UnprocessableEntity)
        }
        setup(engine)
        val response = send()
        assertEquals(400, response.status.value)
        val error = (json.parseToJsonElement(response.bodyAsText()) as JsonObject).obj("error")
        assertEquals("context_length_exceeded", error?.string("code"))
        assertEquals("input", error?.string("param"))
        assertEquals(300, error?.string("message")?.length)
        validation = false
        assertFalse("private" in send().bodyAsText())
        assertEquals(listOf("codex.test", "codex.test"), engine.requestHistory.map { it.url.host })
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

    private suspend fun ApplicationTestBuilder.streamSpeech(
        afterFirstBytes: suspend (ByteChannel, ByteReadChannel) -> Unit,
    ): ApplicationModule {
        val stream = ByteChannel(autoFlush = true)
        val headers = headersOf("Content-Type" to listOf("audio/mpeg"), "Content-Length" to listOf("8"))
        val app = setup(MockEngine { respond(stream, headers = headers) })
        stream.writeStringUtf8("head")
        withTimeout(5000) {
            client.preparePost("/v1/audio/speech") {
                header(HttpHeaders.Authorization, "Bearer $KEY")
                contentType(ContentType.Application.Json)
                setBody("""{"model":"gpt-4o-mini-tts","input":"hi","voice":"alloy"}""")
            }.execute {
                assertEquals("audio/mpeg", it.contentType().toString())
                val audio = it.bodyAsChannel()
                assertEquals("head", audio.readByteArray(4).decodeToString())
                afterFirstBytes(stream, audio)
            }
        }
        return app
    }

    @Test
    fun `binary speech reaches the client before the upstream finishes`() = testApplication {
        streamSpeech { stream, audio ->
            stream.writeStringUtf8("tail")
            stream.flushAndClose()
            assertEquals("tail", audio.readByteArray(4).decodeToString())
        }
    }

    @Test
    fun `interrupted binary speech aborts delivery and counts one provider failure`() = testApplication {
        val app = streamSpeech { stream, audio ->
            stream.cancel(IOException("connection reset"))
            assertFailsWith<IOException> { audio.readByteArray(4) }
        }
        assertStreamFailure(app)
    }

    @Test
    fun `declared oversized speech is rejected before sending audio`() = testApplication {
        val headers = headersOf("Content-Type" to listOf("audio/mpeg"), "Content-Length" to listOf("67108865"))
        val app = setup(MockEngine { respond("data", headers = headers) })
        val result = send("audio/speech")
        assertEquals(502, result.status.value)
        assertContains(result.bodyAsText(), "invalid_upstream_response")
        assertStreamFailure(app)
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
    fun `usage injection never overwrites malformed stream options`() = testApplication {
        val engine = MockEngine { error("malformed options must not be sent upstream") }
        setup(engine, subscription = false)
        for (options in listOf("\"verbose\"", """{"include_usage":"false"}""")) {
            val body = chatStream.dropLast(1) + ""","stream_options":$options}"""
            assertEquals(400, send("chat/completions", body).status.value)
        }
        assertTrue(engine.requestHistory.isEmpty())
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
        val png = upload("gpt-image-2", "image", "application/octet-stream").replace("filename=\"file\"", "filename=\"source.png\"")
        assertEquals(200, send("images/edits", png, multipart).status.value)
        assertContains(send("audio/transcriptions", upload("gpt-4o-transcribe"), multipart).bodyAsText(), "hello")
        assertEquals(200, send(body = """{"model":"gpt-6.2-sol","input":[{"role":"user","content":[{"type":"input_image","image_url":"data:image/png;base64,AAAA"}]}],"tools":[{"type":"function","name":"read"}]}""").status.value)
        assertEquals(5, engine.requestHistory.size)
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

    @Test
    fun `common recording types use Codex with a canonical media type`() {
        for (paid in listOf(true, false)) testApplication {
            val types = listOf(
                Triple("audio/x-wav", "WAV", "audio/wav"),
                Triple("application/octet-stream", "WAV", "audio/wav"),
                Triple("audio/vnd.wave", "wav", "audio/wav"),
                Triple("video/mp4", "mp4", "audio/mp4"),
                Triple("audio/m4a", "m4a", "audio/mp4"),
                Triple("audio/mp4a-latm", "m4a", "audio/mp4"),
                Triple("video/webm", "webm", "audio/webm"),
                Triple("application/ogg", "ogg", "audio/ogg"),
            )
            val expected = types.iterator()
            val engine = MockEngine {
                assertEquals("codex.test", it.url.host)
                val body = it.body.toByteArray().decodeToString()
                assertContains(body, expected.next().third)
                respond("""{"text":"ok"}""")
            }
            setup(engine) { copy(clients = listOf(ClientConfig("project", KEY, allowPaid = paid))) }
            for ((type, extension) in types) {
                val body = upload("gpt-4o-transcribe", mime = type).replace("filename=\"file\"", "filename=\"voice.$extension\"")
                assertEquals(200, send("audio/transcriptions", body, multipart).status.value)
            }
            assertEquals(types.size, engine.requestHistory.size)
        }
    }

    @Test
    fun `repeated multipart array options are preserved but duplicate models are rejected`() = testApplication {
        fun field(name: String, value: String) =
            "--TestBoundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n"
        val body = field("response_format", "verbose_json") + field("timestamp_granularities[]", "word") +
            field("timestamp_granularities[]", "segment") + upload("whisper-1")
        val engine = MockEngine {
            assertEquals("api.openai.com", it.url.host)
            assertEquals("TestBoundary", it.body.contentType?.parameter("boundary"))
            assertContentEquals(body.encodeToByteArray(), it.body.toByteArray())
            respond("""{"text":"ok"}""")
        }
        setup(engine) { copy(allowedModels = listOf("whisper-1")) }
        assertEquals(200, send("audio/transcriptions", body, multipart).status.value)
        assertEquals(400, send("audio/transcriptions", field("model", "blocked") + body, multipart).status.value)
        assertEquals(1, engine.requestHistory.size)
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
    fun `terminal Responses settle usage without waiting for a transport close`() {
        for (subscription in listOf(true, false)) testApplication {
            val streams = List(if (subscription) 3 else 2) { ByteChannel(autoFlush = true) }
            val upstream = streams.iterator()
            val engine = MockEngine { respond(upstream.next(), headers = sseHeaders) }
            val app = setup(engine, subscription = subscription)
            val completed = sseResponse().substringBefore("data: [DONE]")
            withTimeout(5000) {
                streams[0].writeStringUtf8(DELTA + completed)
                val response = send(body = STREAM).bodyAsText()
                assertContains(response, "response.completed")
                assertFalse("stream_failed" in response)
                assertEquals(18L, app.usage.consumed("project"))
                streams[1].writeStringUtf8(completed.replace("completed", "incomplete"))
                assertContains(send(body = STREAM).bodyAsText(), "response.incomplete")
                assertEquals(36L, app.usage.consumed("project"))
                if (subscription) {
                    streams[2].writeStringUtf8(DELTA + completed)
                    assertTrue(send("chat/completions", chatStream).bodyAsText().endsWith("data: [DONE]\n\n"))
                    assertEquals(54L, app.usage.consumed("project"))
                }
            }
            assertEquals(null, app.registry.find("kotlm.requests").tag("outcome", "upstream_error").counter())
        }
    }

    @Test
    fun `CIO request deadline interrupts a live stream even with upstream keepalives`() = testApplication {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/codex/responses") { exchange ->
            check(exchange.requestBody.readBytes().isNotEmpty())
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { stream ->
                stream.write(DELTA.encodeToByteArray())
                repeat(120) {
                    stream.write(": keepalive\n\n".encodeToByteArray())
                    stream.flush()
                    Thread.sleep(50)
                }
            }
        }
        server.start()
        val app = setup(null, subscription = false) { copy(openAiApiKey = null, upstreamTimeoutSeconds = 1) }
        try {
            app.tokenManager.store(CodexCredentials("local", "refresh", "http://127.0.0.1:${server.address.port}/codex"))
            val response = withTimeout(5000) { send(body = STREAM).bodyAsText() }
            assertTrue(response.startsWith(DELTA), response)
            assertContains(response, ": keepalive")
            assertEquals(1, response.lines().count { "stream_failed" in it })
            assertFalse("[DONE]" in response)
            assertStreamFailure(app)
        } finally {
            app.httpClient.close()
            server.stop(0)
        }
    }

    @Test
    fun `native completions finish and record usage at DONE even if upstream stays open`() = testApplication {
        val stream = ByteChannel(autoFlush = true)
        val app = setup(MockEngine { respond(stream, headers = sseHeaders) }, subscription = false)
        stream.writeStringUtf8("data: {\"choices\":[{}],\"usage\":null}\n\n" +
            "data: {\"choices\":[],\"usage\":{\"total_tokens\":5}}\n\ndata: [DONE]\n\n")
        val response = withTimeout(5000) { send("chat/completions", chatStream).bodyAsText() }
        assertTrue(response.endsWith("data: [DONE]\n\n"))
        assertFalse("usage" in response)
        assertEquals(5L, app.usage.consumed("project"))
        assertEquals(1.0, app.registry.get("kotlm.requests").tag("outcome", "streamed").counter().count())
    }

    @Test
    fun `speech SSE stops on a complete audio done event and rejects truncated events`() = testApplication {
        val stream = ByteChannel(autoFlush = true)
        val delta = "data: {\"type\":\"speech.audio.delta\",\"audio\":\"AAAA\"}\n\n"
        val done = "event: speech.audio.done\ndata: {\"type\":\"speech.audio.done\",\"usage\":{\"total_tokens\":8}}\n\n"
        val body = """{"model":"gpt-4o-mini-tts","input":"Hi","voice":"alloy","stream_format":"sse"}"""
        val partial = listOf(delta, delta + done.dropLast(1)).iterator()
        val app = setup(MockEngine {
            if (partial.hasNext()) respond(partial.next(), headers = sseHeaders)
            else respond(stream, headers = sseHeaders)
        }, subscription = false)
        repeat(2) {
            val text = send("audio/speech", body).bodyAsText()
            assertTrue(text.startsWith(delta))
            assertFalse("speech.audio.done" in text)
            assertEquals(1, text.lines().count { "stream_failed" in it })
        }
        assertStreamFailure(app, 2)
        assertEquals(0L, app.usage.consumed("project"))
        stream.writeStringUtf8(delta + done)
        assertEquals(delta + done, withTimeout(5000) { send("audio/speech", body).bodyAsText() })
        assertEquals(8L, app.usage.consumed("project"))
        assertEquals(1.0, app.registry.get("kotlm.requests").tag("outcome", "streamed").counter().count())
    }

    @Test
    fun `native media streams account for usage without a Chat terminator`() = testApplication {
        val transcript = ByteChannel(autoFlush = true)
        val done = "data: {\"type\":\"transcript.text.done\",\"text\":\"ok\",\"usage\":{\"input_tokens\":14,\"output_tokens\":45}}\n\n"
        val image = "data: {\"type\":\"image_generation.completed\",\"usage\":{\"total_tokens\":10}}\n\n"
        val app = setup(MockEngine {
            if (it.url.encodedPath.endsWith("transcriptions")) respond(transcript, headers = sseHeaders)
            else respond(image, headers = sseHeaders)
        }, subscription = false)
        val body = "--TestBoundary\r\nContent-Disposition: form-data; name=\"stream\"\r\n\r\ntrue\r\n" + upload("gpt-4o-transcribe")
        transcript.writeStringUtf8(done)
        assertEquals(done, withTimeout(5000) { send("audio/transcriptions", body, multipart).bodyAsText() })
        assertEquals(59L, app.usage.consumed("project"))
        assertEquals(image, send("images/generations", """{"model":"gpt-image-2","stream":true,"prompt":"cat"}""").bodyAsText())
        assertEquals(69L, app.usage.consumed("project"))
        assertEquals(null, app.registry.find("kotlm.requests").tag("outcome", "upstream_error").counter())
    }

    @Test
    fun `media streams signal an interrupted transcript or partial image`() = testApplication {
        val app = setup(MockEngine {
            val type = if (it.url.encodedPath.endsWith("transcriptions")) "transcript.text.delta" else "image_generation.partial_image"
            respond("data: {\"type\":\"$type\"}\n\ndata: {\"type\":\"$type\",\"cut\":\"", headers = sseHeaders)
        }, subscription = false)
        val body = "--TestBoundary\r\nContent-Disposition: form-data; name=\"stream\"\r\n\r\ntrue\r\n" + upload("gpt-4o-transcribe")
        val transcript = send("audio/transcriptions", body, multipart)
        val image = send("images/generations", """{"model":"gpt-image-2","stream":true,"prompt":"cat"}""")
        for (response in listOf(transcript, image)) {
            val text = response.bodyAsText()
            assertEquals(1, text.lines().count { "stream_failed" in it })
            assertFalse("\"cut\"" in text)
            assertFalse("[DONE]" in text)
        }
        assertEquals(2.0, app.registry.get("kotlm.upstream.errors").tag("code", "stream_failed").counter().count())
        assertEquals(null, app.registry.find("kotlm.requests").tag("outcome", "streamed").counter())
    }

    @Test
    fun `streaming image edits wait for all requested images and preserve usage for each`() = testApplication {
        val stream = ByteChannel(autoFlush = true)
        val app = setup(MockEngine { respond(stream, headers = sseHeaders) })
        fun field(name: String, value: String) =
            "--TestBoundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n"
        val body = field("n", "2") + field("stream", "true") + upload("gpt-image-2", "image", "image/png")
        val events = listOf(10, 12).joinToString("") {
            "data: {\"type\":\"image_edit.completed\",\"usage\":{\"total_tokens\":$it}}\n\n"
        }
        stream.writeStringUtf8(events)
        assertEquals(events, withTimeout(5000) { send("images/edits", body, multipart).bodyAsText() })
        assertEquals(22L, app.usage.consumed("project"))
        assertEquals(1.0, app.registry.get("kotlm.requests").tag("outcome", "streamed").counter().count())
    }

    @Test
    fun `native Chat and Completions distinguish truncation and provider failures from success`() {
        for (path in listOf("chat/completions", "completions")) testApplication {
            val delta = "data: {\"choices\":[{}]}\n\n"
            val error = "data: {\"error\":{\"code\":\"server_error\"}}\n\n"
            val endings = listOf("", "data: invalid\n\n", "data: {\"choices\":[],\"usage\":{\"total_tokens\":4}}\n\n",
                "data: [DONE]\n", error + "data: [DONE]\n\n").iterator()
            val engine = MockEngine {
                if (it.url.host == "codex.test") respond("", HttpStatusCode.TooManyRequests)
                else respond(delta + endings.next(), headers = sseHeaders)
            }
            val app = setup(engine)
            val request = if (path == "chat/completions") chatStream else """{"model":"davinci-002","prompt":"Hi","stream":true}"""
            repeat(4) {
                val result = send(path, request).bodyAsText()
                assertTrue(result.startsWith(delta))
                assertContains(result, "stream_failed")
                assertFalse("[DONE]" in result)
            }
            assertEquals(delta + error, send(path, request).bodyAsText())
            assertStreamFailure(app, 5)
            assertEquals(4L, app.usage.consumed("project"))
            assertEquals(5, engine.requestHistory.count { it.url.host == "api.openai.com" })
        }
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
    fun `failed JSON Responses preserve the result and count reported usage as an upstream failure`() {
        for (subscription in listOf(true, false)) testApplication {
            val app = setup(MockEngine {
                if (subscription) respond(failedSseResponse(), headers = sseHeaders)
                else respond("""{"status":"failed","usage":{"total_tokens":4}}""")
            }, subscription = subscription)
            val result = send()
            assertEquals(200, result.status.value)
            assertEquals("failed", (json.parseToJsonElement(result.bodyAsText()) as JsonObject).string("status"))
            assertEquals(4L, app.usage.consumed("project"))
            assertEquals(1.0, app.registry.get("kotlm.requests").tag("outcome", "upstream_error").counter().count())
            assertEquals(null, app.registry.find("kotlm.requests").tag("outcome", "ok").counter())
        }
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
    fun `readiness requires some allowed provider for every project`() = testApplication {
        setup(MockEngine { error("no inference expected") }) {
            copy(allowedModels = listOf("text-embedding-3-small"), clients = listOf(ClientConfig("project", KEY, allowPaid = false)))
        }
        assertEquals(503, client.get("/health").status.value)
    }

    @Test
    fun `a failed catalog can degrade a list but cannot establish a missing model`() = testApplication {
        setup(MockEngine { respond("", HttpStatusCode.ServiceUnavailable) })
        val list = client.get("/v1/models") { header("Authorization", "Bearer $KEY") }
        assertContains(list.bodyAsText(), "openai-codex")
        val model = client.get("/v1/models/gpt-4o") { header("Authorization", "Bearer $KEY") }
        assertEquals(502, model.status.value)
    }

    @Test
    fun `pinning only the original model allows Platform without authorizing the Codex upgrade`() = testApplication {
        val engine = MockEngine {
            assertEquals("api.openai.com", it.url.host)
            if (it.url.encodedPath == "/v1/models") respond("""{"data":[{"id":"gpt-5.4"},{"id":"gpt-6-sol"}]}""")
            else {
                assertContains(it.body.toByteArray().decodeToString(), "gpt-5.4")
                respond(RESULT)
            }
        }
        setup(engine) { copy(allowedModels = listOf("gpt-5.4")) }
        val list = client.get("/v1/models") { header("Authorization", "Bearer $KEY") }.bodyAsText()
        assertContains(list, "gpt-5.4")
        assertFalse("gpt-6-sol" in list)
        val model = client.get("/v1/models/gpt-5.4") { header("Authorization", "Bearer $KEY") }
        assertEquals(200, model.status.value)
        for (path in listOf("responses", "responses/input_tokens")) {
            assertEquals(RESULT, send(path, TEXT.replace("gpt-6.2-sol", "gpt-5.4")).bodyAsText())
        }
        assertEquals(400, send(body = TEXT.replace("gpt-6.2-sol", "gpt-6-sol")).status.value)
        assertEquals(4, engine.requestHistory.size)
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
