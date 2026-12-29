package io.heapy.kotlm

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.readText

/**
 * A project allowed to use the proxy. Project keys are separate from the subscription,
 * so one project can be revoked without affecting the others or requiring another login.
 */
@Serializable
data class ClientConfig(
    val name: String,
    val key: String,
    @SerialName("requestsPerMinute")
    val requestsPerMinute: Int = 60,
    /** Daily token ceiling; 0 means unlimited. */
    @SerialName("dailyTokens")
    val dailyTokens: Long = 0,
    val allowPaid: Boolean = true,
)

@Serializable
private data class ClientsDocument(val clients: List<ClientConfig> = emptyList())

data class KotlmConfig(
    val host: String,
    val port: Int,
    /** Secret file containing Codex tokens, used only for initial bootstrapping. */
    val authFile: Path,
    /** Writable state that receives the rotated refresh token. */
    val stateFile: Path,
    val usageFile: Path,
    val clients: List<ClientConfig>,
    val adminKey: String?,
    val allowedModels: List<String>?,
    val upstreamTimeoutSeconds: Long,
    val maxRequestBytes: Int,
    val openAiApiKey: String? = null,
) {
    val codexModels = DEFAULT_ALLOWED_MODELS.filter { allowedModels == null || it in allowedModels }
    val subscriptionModels = (codexModels + listOf(CODEX_IMAGE_MODEL, DICTATION_MODEL))
        .filter { allowedModels == null || it in allowedModels }

    fun platformKey(client: ClientConfig): String? = openAiApiKey?.takeIf { client.allowPaid }
}

class ConfigurationException(message: String) : RuntimeException(message)

private fun env(name: String): String? = System.getenv(name)?.trim()?.takeIf(String::isNotEmpty)

internal const val CODEX_IMAGE_MODEL = "gpt-image-2"
internal const val DICTATION_MODEL = "gpt-4o-transcribe"

internal val DEFAULT_ALLOWED_MODELS = listOf(
    "gpt-6.3-astra",
    "gpt-6.2-astra",
    "gpt-6.2-sol",
    "gpt-6.1-terra",
    "gpt-6.1-sol",
    "gpt-6-astra",
    "gpt-6-sol",
    "gpt-6-luna",
    "gpt-5.6-luna",
)

private fun readAllowedModels(): List<String>? =
    env("KOTLM_ALLOWED_MODELS")
        ?.split(",")
        ?.map(String::trim)
        ?.filter(String::isNotEmpty)
        ?.ifEmpty { throw ConfigurationException("KOTLM_ALLOWED_MODELS must contain a model") }

internal fun readPlatformKey(
    file: String? = env("KOTLM_OPENAI_API_KEY_FILE"),
    inline: String? = env("KOTLM_OPENAI_API_KEY"),
): String? {
    val key = if (file == null) inline ?: return null else try {
        Path(file).readText().trim()
    } catch (_: java.io.IOException) {
        throw ConfigurationException("KOTLM_OPENAI_API_KEY_FILE is not readable")
    }
    if (key.isEmpty() || key.any { it.code !in 33..126 }) {
        throw ConfigurationException("Expected a single non-empty OpenAI API key")
    }
    return key
}

internal fun readMaxRequestBytes(raw: String? = env("KOTLM_MAX_REQUEST_BYTES")): Int =
    intEnv("KOTLM_MAX_REQUEST_BYTES", 64 * 1024 * 1024, 1024, 128 * 1024 * 1024, raw)

private fun intEnv(name: String, fallback: Int, minimum: Int, maximum: Int, raw: String? = env(name)): Int {
    if (raw == null) return fallback
    val value = raw.toIntOrNull()
        ?: throw ConfigurationException("$name must be an integer, got \"$raw\"")
    if (value < minimum || value > maximum) {
        throw ConfigurationException("$name must be between $minimum and $maximum, got $value")
    }
    return value
}

internal fun parseClients(document: String): List<ClientConfig> {
    val clients = try {
        json.decodeFromString<ClientsDocument>(document).clients
    } catch (_: Exception) {
        try {
            json.decodeFromString<List<ClientConfig>>(document)
        } catch (error: Exception) {
            throw ConfigurationException("Client configuration is not valid JSON: ${error.message}")
        }
    }

    if (clients.isEmpty()) throw ConfigurationException("Client configuration lists no clients")
    val normalized = clients.map { it.copy(name = it.name.trim()) }
    normalized.groupBy(ClientConfig::name).forEach { (name, duplicates) ->
        if (name.isEmpty()) throw ConfigurationException("Client name must not be blank")
        if (name == "unknown") throw ConfigurationException("Client name unknown is reserved")
        if (duplicates.size > 1) throw ConfigurationException("Two clients share one name: $name")
    }
    normalized.groupBy(ClientConfig::key).forEach { (key, duplicates) ->
        if (duplicates.size > 1) {
            throw ConfigurationException("Two clients share one key: ${duplicates.joinToString { it.name }}")
        }
        if (key.length < 16) {
            throw ConfigurationException("Key of client ${duplicates.first().name} is shorter than 16 characters")
        }
    }
    return normalized
}

private fun readClients(): List<ClientConfig> {
    val document = env("KOTLM_CLIENTS_FILE")?.let { path ->
        val file = Path(path)
        if (!Files.isReadable(file)) throw ConfigurationException("KOTLM_CLIENTS_FILE is not readable: $path")
        file.readText()
    } ?: env("KOTLM_CLIENTS")

    if (document == null) {
        throw ConfigurationException(
            "No client keys configured: set KOTLM_CLIENTS_FILE or KOTLM_CLIENTS. " +
                "A proxy without keys would hand the subscription to anyone who can reach the port.",
        )
    }

    return parseClients(document)
}

fun loadConfig(): KotlmConfig {
    val stateDirectory = Path(env("KOTLM_STATE_DIR") ?: "/var/lib/kotlm")
    return KotlmConfig(
        host = env("KOTLM_HOST") ?: "0.0.0.0",
        port = intEnv("KOTLM_PORT", 8080, 1, 65_535),
        authFile = Path(env("KOTLM_AUTH_FILE") ?: "/run/secrets/codex_auth"),
        stateFile = env("KOTLM_STATE_FILE")?.let(::Path) ?: stateDirectory.resolve("auth.json"),
        usageFile = env("KOTLM_USAGE_FILE")?.let(::Path) ?: stateDirectory.resolve("usage.json"),
        clients = readClients(),
        adminKey = env("KOTLM_ADMIN_KEY"),
        allowedModels = readAllowedModels(),
        openAiApiKey = readPlatformKey(),
        upstreamTimeoutSeconds = intEnv("KOTLM_UPSTREAM_TIMEOUT_SECONDS", 180, 5, 900).toLong(),
        maxRequestBytes = readMaxRequestBytes(),
    )
}
