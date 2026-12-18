package si.ogrodje.metaos

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Test
import org.springframework.test.util.ReflectionTestUtils
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiscordEventsPreviewTest {
    private val channel = "123456789012345678"
    private val thread = "123456789012345679"
    private val monday = LocalDate.parse("2026-11-30")
    private val tplj = organiser("TPLJ")
    private val other = organiser("Other")

    private fun organiser(name: String) = Organisation(name).apply {
        ReflectionTestUtils.setField(this, "id", UUID.randomUUID())
    }

    private fun event(org: Organisation, title: String, date: String = "2026-12-02") =
        Event(org, MANUAL_SOURCE, null, title, OffsetDateTime.parse("${date}T15:00:00Z")).apply {
            url = "https://example.org/events/$title"
            locationName = "Shared venue"
        }

    private class Store : PreviewThreadStore {
        private val saved = mutableMapOf<Pair<String, UUID>, PreviewThread>()
        override fun find(channel: String, organiser: UUID) = saved[channel to organiser]
        override fun rememberStarter(channel: String, organiser: UUID, starter: String) =
            saved.getOrPut(channel to organiser) { PreviewThread(starter, null) }
        override fun rememberProgram(channel: String, organiser: UUID, starter: String, hash: String) {
            saved[channel to organiser] = PreviewThread(starter, hash)
        }
    }

    private class Discord(val parent: String, val thread: String, var refuseThreadPost: Boolean = false) : PreviewDiscord {
        val posts = mutableListOf<Pair<String, String>>()
        var created = 0
        private val threads = mutableSetOf<String>()
        override fun post(channel: String, content: String, key: String): String {
            if (channel == thread && refuseThreadPost) throw DiscordPreviewFailure("No thread access")
            assertTrue(channel == parent || channel == thread)
            assertTrue(content.length <= 2000)
            posts += channel to content
            return thread
        }
        override fun ensureThread(channel: String, starter: String, name: String) {
            assertEquals(parent, channel)
            assertEquals(thread, starter)
            assertEquals("TPLJ", name)
            if (threads.add(starter)) created++
        }
        fun content(channel: String) = posts.filter { it.first == channel }.joinToString("\n") { it.second }
    }

    @Test fun `groups only the opted in organiser and leaves other events at that venue inline`() {
        val events = List(3) { event(tplj, "session-$it") } +
            event(tplj, "friday-session", "2026-12-04") +
            List(5) { event(other, "other-$it") } +
            event(tplj, "hidden-session").apply { hiddenAt = OffsetDateTime.parse("2026-12-02T12:00:00Z") }
        val discord = Discord(channel, thread)
        publishGroupedPreview(monday, events, channel, setOf(tplj.id!!), 4, "first", Store(), discord)
        val parent = discord.content(channel)
        val programme = discord.content(thread)
        assertTrue("TPLJ · 3 dogodki v niti <#$thread>" in parent)
        assertTrue("TPLJ · 1 dogodek v niti <#$thread>" in parent)
        assertEquals(5, parent.lines().count { "[other-" in it })
        assertEquals(4, programme.lines().count { "](<https://example.org/events/" in it })
        assertFalse("session-" in parent)
        assertFalse("hidden-session" in programme)
        assertFalse("other-" in programme)
    }

    @Test fun `reuses the thread and posts only changed programmes across previews`() {
        val events = List(4) { event(tplj, "session-$it") }
        val store = Store()
        val discord = Discord(channel, thread)
        fun publish(data: List<Event>, run: String) =
            publishGroupedPreview(monday, data, channel, setOf(tplj.id!!), 4, run, store, discord)
        publish(events, "first")
        publish(events, "second")
        assertEquals(1, discord.posts.count { it.first == thread })
        publish(events + event(tplj, "added-session"), "third")
        assertEquals(2, discord.posts.count { it.first == thread })
        assertEquals(1, discord.created)
        assertEquals(1, discord.posts.count { it.second.startsWith("Program:") })
        assertTrue("added-session" in discord.content(thread))
    }

    @Test fun `keeps every event inline if the bot cannot post in the thread`() {
        val events = List(4) { event(tplj, "session-$it") }
        val store = Store()
        val discord = Discord(channel, thread, refuseThreadPost = true)
        publishGroupedPreview(monday, events, channel, setOf(tplj.id!!), 4, "first", store, discord)
        assertTrue(events.all { "[${it.title}]" in discord.content(channel) })
        assertFalse("<#$thread>" in discord.content(channel))
        assertEquals(null, store.find(channel, tplj.id!!)?.lastProgram)
    }

    @Test fun `keeps quiet organisers inline`() {
        val events = List(3) { event(tplj, "session-$it") }
        val discord = Discord(channel, thread)
        publishGroupedPreview(monday, events, channel, setOf(tplj.id!!), 4, "first", Store(), discord)
        assertEquals(0, discord.created)
        assertEquals(previewMessages(monday, events).single().content, discord.content(channel))
    }

    /** Iva's side, against a stand-in Discord: each answer by its method and path, or 404 */
    private fun iva(answers: Map<String, Pair<Int, String>>, test: (IvaPreviewDiscord, List<String>) -> Unit) {
        val json = JsonMapper.builder().build()
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                val call = "${it.requestMethod} ${it.requestURI.path}"
                calls += call + " " + it.requestBody.readAllBytes().decodeToString()
                val (status, body) = answers[call] ?: (404 to """{"message": "Unknown Channel", "code": 10003}""")
                val bytes = body.toByteArray()
                it.responseHeaders.add("Content-Type", "application/json")
                it.sendResponseHeaders(status, bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        server.start()
        try {
            val config = DiscordConfig(
                botToken = "token", publicKey = "", applicationId = "1", guildId = "1",
                apiUrl = "http://127.0.0.1:${server.address.port}", siteUrl = "http://localhost:5173", teamChannels = "",
                activityChannel = "", forumChannel = "", productionChannel = "", teamRole = "", gateway = false,
            )
            test(IvaPreviewDiscord(DiscordApi(config, json)), calls)
        } finally {
            server.stop(0)
        }
    }

    private fun threadOf(parent: String, locked: Boolean = false) =
        """{"id": "$thread", "type": 11, "parent_id": "$parent", "thread_metadata": {"locked": $locked}}"""

    @Test fun `Iva posts without mentions, once by its nonce, and says which message`() = iva(
        mapOf("POST /channels/$channel/messages" to (200 to """{"id": "$thread"}""")),
    ) { discord, calls ->
        assertEquals(thread, discord.post(channel, "Dogodki", "preview:run:0"))
        val body = JsonMapper.builder().build().readTree(calls.single().substringAfter("/messages "))
        assertEquals(0, body.path("allowed_mentions").path("parse").size())
        assertTrue(body.path("enforce_nonce").asBoolean())
        assertEquals(25, body.path("nonce").asString("").length)
    }

    @Test fun `Iva makes the thread from its starter once, and finds the one made already`() {
        iva(mapOf("POST /channels/$channel/messages/$thread/threads" to (201 to threadOf(channel)))) { discord, calls ->
            discord.ensureThread(channel, thread, "TPLJ")
            assertEquals(listOf("GET /channels/$thread", "POST /channels/$channel/messages/$thread/threads"), calls.map { it.substringBeforeLast(' ') })
        }
        iva(mapOf("GET /channels/$thread" to (200 to threadOf(channel)))) { discord, calls ->
            discord.ensureThread(channel, thread, "TPLJ")
            assertEquals(1, calls.size)
        }
    }

    @Test fun `what Discord refuses, or a thread that isn't the channel's or is locked, is no delivery`() {
        iva(mapOf("POST /channels/$channel/messages" to (403 to """{"message": "Missing Permissions", "code": 50013}"""))) { discord, _ ->
            assertFailsWith<DiscordPreviewFailure> { discord.post(channel, "Dogodki", "preview:run:0") }
        }
        iva(mapOf("GET /channels/$thread" to (200 to threadOf("223456789012345678")))) { discord, _ ->
            assertFailsWith<DiscordPreviewFailure> { discord.ensureThread(channel, thread, "TPLJ") }
        }
        iva(mapOf("GET /channels/$thread" to (200 to threadOf(channel, locked = true)))) { discord, _ ->
            assertFailsWith<DiscordPreviewFailure> { discord.ensureThread(channel, thread, "TPLJ") }
        }
        iva(mapOf("GET /channels/$thread" to (403 to """{"message": "Missing Access", "code": 50001}"""))) { discord, _ ->
            assertFailsWith<DiscordPreviewFailure> { discord.ensureThread(channel, thread, "TPLJ") }
        }
    }
}
