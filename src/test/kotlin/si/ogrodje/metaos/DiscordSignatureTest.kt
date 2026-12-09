package si.ogrodje.metaos

import org.junit.jupiter.api.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.time.Instant
import tools.jackson.databind.json.JsonMapper
import java.util.HexFormat
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What Discord signs (DiscordSignature), and the rest of what Iva sends it (DiscordApi, DiscordUi) */
class DiscordSignatureTest {

    private val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val signature = DiscordSignature(HexFormat.of().formatHex(keys.public.encoded.takeLast(32).toByteArray()))
    private val now = Instant.parse("2026-12-08T10:00:00Z")

    private fun sign(timestamp: String, body: String) = Signature.getInstance("Ed25519").run {
        initSign(keys.private)
        update(timestamp.toByteArray())
        update(body.toByteArray())
        HexFormat.of().formatHex(sign())
    }

    @Test
    fun `takes what Discord signed, and nothing changed, replayed or unsigned`() {
        val timestamp = now.epochSecond.toString()
        val body = """{"type":1}"""
        assertTrue(signature.verify(sign(timestamp, body), timestamp, body.toByteArray(), now))
        assertFalse(signature.verify(sign(timestamp, body), timestamp, """{"type":2}""".toByteArray(), now))
        assertFalse(signature.verify(sign(timestamp, body), (now.epochSecond + 1).toString(), body.toByteArray(), now))
        assertFalse(signature.verify(sign(timestamp, body), timestamp, body.toByteArray(), now.plusSeconds(600)))
        assertFalse(signature.verify(null, timestamp, body.toByteArray(), now))
        assertFalse(signature.verify("zz", timestamp, body.toByteArray(), now))
        assertFalse(signature.verify(sign(timestamp, body), "yesterday", body.toByteArray(), now))
    }

    @Test
    fun `routes share Discord's rate limits by their major IDs only`() {
        assertEquals("POST /channels/123456789012345678/messages", DiscordApi.routeOf("POST", "/channels/123456789012345678/messages"))
        assertEquals("PATCH /channels/123456789012345678/messages/:id", DiscordApi.routeOf("PATCH", "/channels/123456789012345678/messages/223456789012345678"))
        assertEquals("PATCH /webhooks/app/:token/messages/@original", DiscordApi.routeOf("PATCH", "/webhooks/app/secret-token/messages/@original"))
    }

    @Test
    fun `escapes what Discord would take for Markdown, mentions or links`() {
        // A link's brackets are enough for it not to be one
        assertEquals("""\@everyone \[x\](y) \*b\* \_i\_""", DiscordUi.escaped("@everyone [x](y) *b* _i_"))
        assertEquals("Kratko", DiscordUi.cut("Kratko", 10))
        assertEquals("Dolga…", DiscordUi.cut("Dolga beseda", 8))
    }

    @Test
    fun `keeps a message's text within Discord's 4000 characters`() {
        val message = DiscordUi.message(DiscordUi.container(listOf(DiscordUi.text("a".repeat(3000)), DiscordUi.text("b ".repeat(1500)))))
        fun texts(node: Any?): List<String> = when (node) {
            is Map<*, *> -> (if (node["type"] == 10) listOf(node["content"] as String) else emptyList()) + node.values.flatMap(::texts)
            is List<*> -> node.flatMap(::texts)
            else -> emptyList()
        }
        assertTrue(texts(message).sumOf { it.length } <= DiscordUi.MAX_TEXT)
    }

    @Test
    fun `says which of a body's fields Discord refused, and sends no field as null`() {
        val errors = JsonMapper.builder().build().readTree(
            """{"message":{"components":{"0":{"components":{"6":{"components":{"0":{"emoji":{"name":{"_errors":[
              {"code":"BUTTON_COMPONENT_INVALID_EMOJI","message":"Invalid emoji"}]}}}}}}}}}}""",
        )
        assertEquals(
            "message.components.0.components.6.components.0.emoji.name: Invalid emoji (BUTTON_COMPONENT_INVALID_EMOJI)",
            DiscordApi.fieldErrors(errors),
        )
        assertNull(DiscordApi.fieldErrors(JsonMapper.builder().build().readTree("{}")))

        assertFalse("emoji" in DiscordUi.button("Komentiraj", "iva:comment:1"))
        assertFalse("description" in DiscordUi.thumbnail("https://media.ogrodje.si/a.jpg"))
        assertFalse("accent_color" in DiscordUi.container(emptyList(), accent = null))
    }
}
