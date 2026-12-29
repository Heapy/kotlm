package io.heapy.kotlm

import io.heapy.kotlm.api.promptCacheKey
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ConfigTest {
    @Test
    fun `request bodies default to 64 MiB and support limits from 1 KiB through 128 MiB`() {
        assertEquals(67_108_864, readMaxRequestBytes(null))
        assertEquals(1024, readMaxRequestBytes("1024"))
        assertEquals(134_217_728, readMaxRequestBytes("134217728"))
        assertFailsWith<ConfigurationException> { readMaxRequestBytes("1023") }
        assertFailsWith<ConfigurationException> { readMaxRequestBytes("134217729") }
    }

    @Test
    fun `platform billing is optional and a mounted secret wins over an inline key`() {
        val secret = tempDirectory().resolve("openai_api_key")
        assertEquals(null, readPlatformKey(null, null))
        assertEquals("inline", readPlatformKey(null, "inline"))
        assertFailsWith<ConfigurationException> { readPlatformKey(secret.toString(), "inline") }
        secret.writeText(" file-key\n")
        assertEquals("file-key", readPlatformKey(secret.toString(), "inline"))
        secret.writeText("first\nsecond")
        assertFailsWith<ConfigurationException> { readPlatformKey(secret.toString(), null) }
        val project = parseClients("""[{"name":"free","key":"client-key-0123456789","allowPaid":false}]""").single()
        assertEquals(false, project.allowPaid)
    }

    @Test
    fun `normalizes unique client names`() {
        val clients = parseClients(
            """[{"name":" project-a ","key":"client-key-0123456789"}]""",
        )

        assertEquals("project-a", clients.single().name)
    }

    @Test
    fun `rejects duplicate client names after normalization`() {
        assertFailsWith<ConfigurationException> {
            parseClients(
                """[
                    {"name":"project-a","key":"client-key-0123456789"},
                    {"name":" project-a ","key":"client-key-9876543210"}
                ]""".trimIndent(),
            )
        }
    }

    @Test
    fun `rejects blank and reserved client names`() {
        for (name in listOf("   ", "unknown")) {
            assertFailsWith<ConfigurationException> {
                parseClients("""[{"name":"$name","key":"client-key-0123456789"}]""")
            }
        }
    }

    @Test
    fun `derives a stable opaque prompt cache key from the client key`() {
        val client = ClientConfig(name = "project-a", key = "client-key-0123456789")

        assertEquals(client.promptCacheKey(), client.promptCacheKey())
        assertEquals(64, client.promptCacheKey().length)
        assertEquals(false, client.promptCacheKey().contains(client.key))
        assertEquals(
            false,
            client.promptCacheKey() == ClientConfig("project-a", "another-key-0123456789").promptCacheKey(),
        )
    }
}
