package io.heapy.kotlm.codex

import io.ktor.client.HttpClient
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.headers
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.serialization.json.JsonObject

private object UnauthorizedUpstream : RuntimeException(null, null, false, false)

sealed interface CodexRequest {
    data class Responses(val body: JsonObject) : CodexRequest
    data class Images(val edit: Boolean, val body: JsonObject) : CodexRequest
    data class Transcribe(val audio: MultiPartFormDataContent) : CodexRequest
}

class CodexUpstream(
    private val httpClient: HttpClient,
    private val tokenManager: TokenManager,
) {
    suspend fun <T> execute(
        request: CodexRequest,
        requestId: String,
        onAttempt: () -> Unit,
        consumer: suspend (HttpResponse) -> T,
    ): T = try {
        attempt(request, requestId, forceRefresh = false, onAttempt, consumer)
    } catch (_: UnauthorizedUpstream) {
        attempt(request, requestId, forceRefresh = true, onAttempt, consumer)
    }

    private suspend fun <T> attempt(
        request: CodexRequest,
        requestId: String,
        forceRefresh: Boolean,
        onAttempt: () -> Unit,
        consumer: suspend (HttpResponse) -> T,
    ): T {
        val credentials = tokenManager.credentials(forceRefresh = forceRefresh)
        val base = credentials.baseUrl
        val url = when (request) {
            is CodexRequest.Responses -> "$base/responses"
            is CodexRequest.Images -> if (request.edit) "$base/images/edits" else "$base/images/generations"
            is CodexRequest.Transcribe -> "${base.removeSuffix("/codex")}/transcribe"
        }

        onAttempt()
        return httpClient.preparePost(url) {
            headers {
                append("Authorization", "Bearer ${credentials.accessToken}")
                append("Accept", if (request is CodexRequest.Responses) "text/event-stream" else "application/json")
                append("User-Agent", "codex_cli_rs/0.0.0 (Heapy kotlm)")
                append("originator", "codex_cli_rs")
                credentials.accountId?.let { append("ChatGPT-Account-ID", it) }
                append("session_id", requestId)
                append("x-client-request-id", requestId)
            }
            if (request is CodexRequest.Transcribe) {
                setBody(request.audio)
            } else {
                contentType(ContentType.Application.Json)
                setBody(when (request) {
                    is CodexRequest.Responses -> request.body.toString()
                    is CodexRequest.Images -> request.body.toString()
                })
            }
        }.execute { response ->
            if (response.status.value == 401 && !forceRefresh) throw UnauthorizedUpstream
            consumer(response)
        }
    }
}
