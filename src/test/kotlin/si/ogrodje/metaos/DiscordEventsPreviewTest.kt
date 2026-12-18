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
import kotlin.test.assertNull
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

    private fun event(org: Organisation, title: String, date: String = "2026-12-02", at: String = "15:00") =
        Event(org, MANUAL_SOURCE, null, title, OffsetDateTime.parse("${date}T$at:00Z")).apply {
            url = "https://example.org/events/$title"
            locationName = "Shared venue"
            hasEndTime = false
        }

    private class Store : PreviewThreadStore {
        val saved = mutableMapOf<Pair<String, UUID>, PreviewThread>()
        override fun find(channel: String, organiser: UUID) = saved[channel to organiser]
        override fun rememberStarter(channel: String, organiser: UUID, starter: String) =
            saved.getOrPut(channel to organiser) { PreviewThread(starter) }
        override fun rememberProgramme(
            channel: String, organiser: UUID, starter: String, week: LocalDate, messages: List<String>, hash: String?,
        ) {
            if (saved[channel to organiser]?.starter == starter) saved[channel to organiser] = PreviewThread(starter, week, messages, hash)
        }
        override fun forget(channel: String, organiser: UUID, starter: String) {
            if (saved[channel to organiser]?.starter == starter) saved.remove(channel to organiser)
        }
    }

    /** Discord as far as the preview asks it: the channel, its one thread, and what's in them, in order */
    private class Discord(
        val parent: String, val thread: String, var refuseThreadPost: Boolean = false, val hidden: Boolean = true,
    ) : PreviewDiscord {
        val messages = linkedMapOf<String, Pair<String, String>>()
        val posted = mutableListOf<Pair<String, String>>()
        val edits = mutableListOf<String>()
        val deletes = mutableListOf<String>()
        val goneStarters = mutableSetOf<String>()
        var created = 0
        private var next = 900000000000000000L
        private val threads = mutableSetOf<String>()

        override fun post(channel: String, content: String, key: String): String {
            if (channel == thread && refuseThreadPost) throw DiscordPreviewFailure("No thread access")
            assertTrue(channel == parent || channel == thread)
            assertTrue(content.length <= 2000)
            val id = if (channel == parent && content.startsWith("**Program:")) thread else (next++).toString()
            messages[id] = channel to content
            posted += channel to content
            return id
        }
        override fun edit(channel: String, message: String, content: String): Boolean {
            assertEquals(thread, channel)
            assertTrue(content.length <= 2000)
            if (messages[message]?.first != channel) return false
            messages[message] = channel to content
            edits += message
            return true
        }
        override fun delete(channel: String, message: String) {
            assertEquals(thread, channel)
            messages.remove(message)
            deletes += message
        }
        override fun ensureThread(channel: String, starter: String, name: String) {
            assertEquals(parent, channel)
            if (starter in goneStarters) throw PreviewStarterGone("Unknown Message")
            assertEquals(thread, starter)
            if (threads.add(starter)) {
                assertEquals("TPLJ", name, "a thread is named after its organiser")
                created++
            }
        }
        override fun isPrivate(channel: String): Boolean {
            assertEquals(parent, channel)
            return hidden
        }
        /** Someone deletes a message in Discord */
        fun deleted(message: String) = messages.remove(message)
        fun inThread() = messages.filterValues { it.first == thread }
        fun content(channel: String) = messages.values.filter { it.first == channel }.joinToString("\n") { it.second }
        fun postedSince(mark: Int, channel: String) = posted.drop(mark).filter { it.first == channel }.joinToString("\n") { it.second }
    }

    private fun publish(events: List<Event>, discord: Discord, store: PreviewThreadStore, run: String, week: LocalDate = monday) =
        publishGroupedPreview(week, events, channel, setOf(tplj.id!!), 4, run, store, discord)

    @Test fun `groups only the opted in organiser and leaves other events at that venue inline`() {
        val events = List(3) { event(tplj, "session-$it") } +
            event(tplj, "friday-session", "2026-12-04") +
            List(5) { event(other, "other-$it") } +
            event(tplj, "hidden-session").apply { hiddenAt = OffsetDateTime.parse("2026-12-02T12:00:00Z") }
        val discord = Discord(channel, thread)
        publish(events, discord, Store(), "first")
        val parent = discord.content(channel)
        val programme = discord.content(thread)
        assertTrue("Kraj ni naveden · 16:00 **3 dogodki** v niti <#$thread>" in parent, parent)
        assertTrue("Kraj ni naveden · 16:00 **1 dogodek** v niti <#$thread>" in parent, parent)
        assertEquals(5, parent.lines().count { "[other-" in it })
        assertEquals(4, programme.lines().count { it.startsWith("- [") })
        assertFalse("session-" in parent)
        assertFalse("hidden-session" in programme)
        assertFalse("other-" in programme)
        assertFalse("TPLJ" in programme, "the thread is the organiser's; its lines needn't say so")
    }

    @Test fun `a programme reads by day, then by when and where, each slot once`() {
        val events = List(3) { event(tplj, "session-$it") } +
            event(tplj, "late", at = "17:00").apply { endsAt = OffsetDateTime.parse("2026-12-02T19:00:00Z"); hasEndTime = true } +
            event(tplj, "online", "2026-12-03").apply { locationName = "Zoom"; promotedAt = OffsetDateTime.parse("2026-11-20T10:00:00Z") }
        assertEquals(
            listOf(
                """
                **Teden 30.11.–6.12.** · 5 dogodkov

                ## Sreda 2.12.
                **16:00** · Shared venue
                - [session-0](<https://example.org/events/session-0>)
                - [session-1](<https://example.org/events/session-1>)
                - [session-2](<https://example.org/events/session-2>)
                **18:00–20:00** · Shared venue
                - [late](<https://example.org/events/late>)

                ## Četrtek 3.12.
                **16:00** · Na spletu
                - 🌟 [online](<https://example.org/events/online>)
                """.trimIndent(),
            ),
            threadProgramme(monday, events),
        )
        assertEquals(listOf("**Teden 30.11.–6.12.** · ta teden nimajo več dogodkov"), threadProgramme(monday, emptyList()))
    }

    @Test fun `reuses the thread, and edits this week's programme in place when it changes`() {
        val events = List(4) { event(tplj, "session-$it") }
        val store = Store()
        val discord = Discord(channel, thread)
        publish(events, discord, store, "first")
        publish(events, discord, store, "second")
        assertEquals(1, discord.posted.count { it.first == thread })
        assertEquals(0, discord.edits.size, "an unchanged programme isn't touched")
        publish(events + event(tplj, "added-session"), discord, store, "third")
        assertEquals(1, discord.posted.count { it.first == thread }, "nor posted again")
        assertEquals(1, discord.edits.size)
        assertTrue("added-session" in discord.content(thread))
        assertTrue("· 5 dogodkov" in discord.content(thread))
        assertEquals(1, discord.created)
        assertEquals(1, discord.posted.count { it.second.startsWith("**Program:") })
        assertEquals(discord.inThread().keys.toList(), store.find(channel, tplj.id!!)?.messages)
    }

    @Test fun `a new week's programme goes under the week before's, which stays as it was`() {
        val store = Store()
        val discord = Discord(channel, thread)
        publish(List(4) { event(tplj, "first-$it") }, discord, store, "first")
        publish(List(4) { event(tplj, "next-$it", "2026-12-09") }, discord, store, "next", monday.plusWeeks(1))
        val weeks = discord.inThread().values.map { it.second }
        assertEquals(2, weeks.size)
        assertTrue(weeks[0].startsWith("**Teden 30.11.–6.12.**") && "first-0" in weeks[0])
        assertTrue(weeks[1].startsWith("**Teden 7.12.–13.12.**") && "next-0" in weeks[1])
        assertEquals(0, discord.edits.size)
    }

    @Test fun `an organiser keeps its thread for the week with fewer events, and its programme says when none are left`() {
        val store = Store()
        val discord = Discord(channel, thread)
        val events = List(4) { event(tplj, "session-$it") }
        publish(events, discord, store, "first")
        var mark = discord.posted.size
        publish(events.take(2), discord, store, "second")
        assertTrue("**2 dogodka** v niti <#$thread>" in discord.postedSince(mark, channel))
        assertTrue("· 2 dogodka" in discord.content(thread))
        mark = discord.posted.size
        publish(emptyList(), discord, store, "third")
        assertFalse("<#$thread>" in discord.postedSince(mark, channel))
        assertEquals("**Teden 30.11.–6.12.** · ta teden nimajo več dogodkov", discord.content(thread))
        assertEquals(1, discord.posted.count { it.first == thread })
        // A new week starts over: three are too few
        mark = discord.posted.size
        publish(List(3) { event(tplj, "next-$it", "2026-12-09") }, discord, store, "next", monday.plusWeeks(1))
        assertTrue("[next-0]" in discord.postedSince(mark, channel))
    }

    private fun long(n: Int) = List(n) { event(tplj, "long-$it-" + "x".repeat(150)) }

    @Test fun `a long programme goes on in more messages, its day and slot said again`() {
        val discord = Discord(channel, thread)
        publish(long(12), discord, Store(), "first")
        val messages = discord.inThread().values.map { it.second }
        assertTrue(messages.size >= 3)
        assertTrue(messages.drop(1).all { it.startsWith("## Sreda 2.12.\n**16:00** · Shared venue\n- [long-") })
        assertEquals(12, messages.sumOf { m -> m.lines().count { it.startsWith("- [") } })
    }

    @Test fun `a message someone deleted is posted again, with those after it, in order`() {
        val store = Store()
        val discord = Discord(channel, thread)
        publish(long(12), discord, store, "first")
        val (first, second, third) = discord.inThread().keys.toList()
        discord.deleted(second)
        publish(long(12) + event(tplj, "added-session"), discord, store, "second")
        val now = discord.inThread()
        assertEquals(first, now.keys.first(), "what's still there is edited")
        assertTrue(third in discord.deletes, "what came after the deleted one goes, to keep the order")
        assertFalse(second in now || third in now)
        assertEquals(13, now.values.sumOf { (_, m) -> m.lines().count { it.startsWith("- [") } })
        assertEquals(now.keys.toList(), store.find(channel, tplj.id!!)?.messages)
    }

    @Test fun `a shorter programme deletes the messages it no longer needs`() {
        val store = Store()
        val discord = Discord(channel, thread)
        publish(long(12), discord, store, "first")
        val before = discord.inThread().keys.toList()
        publish(long(2), discord, store, "second")
        assertEquals(listOf(before.first()), discord.inThread().keys.toList())
        assertEquals(before.drop(1), discord.deletes)
        assertEquals(listOf(before.first()), store.find(channel, tplj.id!!)?.messages)
    }

    @Test fun `a thread whose first message was deleted starts over`() {
        val store = Store()
        store.rememberStarter(channel, tplj.id!!, "999999999999999999")
        val discord = Discord(channel, thread).apply { goneStarters += "999999999999999999" }
        publish(List(4) { event(tplj, "session-$it") }, discord, store, "first")
        assertEquals(thread, store.find(channel, tplj.id!!)?.starter)
        assertTrue("<#$thread>" in discord.content(channel))
        assertTrue("session-3" in discord.content(thread))
    }

    @Test fun `keeps every event inline if the bot cannot post in the thread`() {
        val events = List(4) { event(tplj, "session-$it") }
        val store = Store()
        val discord = Discord(channel, thread, refuseThreadPost = true)
        publish(events, discord, store, "first")
        assertTrue(events.all { "[${it.title}]" in discord.content(channel) })
        assertFalse("<#$thread>" in discord.content(channel))
        assertNull(store.find(channel, tplj.id!!)?.hash)
    }

    @Test fun `keeps quiet organisers inline`() {
        val events = List(3) { event(tplj, "session-$it") }
        val discord = Discord(channel, thread)
        publish(events, discord, Store(), "first")
        assertEquals(0, discord.created)
        assertEquals(previewMessages(monday, events).single().content, discord.content(channel))
    }

    @Test fun `posts nothing in a channel everyone sees, such as the live one`() {
        val discord = Discord(channel, thread, hidden = false)
        val store = Store()
        assertFailsWith<IllegalStateException> { publish(List(4) { event(tplj, "session-$it") }, discord, store, "first") }
        assertTrue(discord.posted.isEmpty())
        assertTrue(store.saved.isEmpty())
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

    private fun threadOf(parent: String, locked: Boolean = false, archived: Boolean = false) =
        """{"id": "$thread", "type": 11, "parent_id": "$parent", "thread_metadata": {"locked": $locked, "archived": $archived}}"""

    @Test fun `Iva posts without mentions, once by its nonce, and says which message`() = iva(
        mapOf("POST /channels/$channel/messages" to (200 to """{"id": "$thread"}""")),
    ) { discord, calls ->
        assertEquals(thread, discord.post(channel, "Dogodki", "preview:run:0"))
        val body = JsonMapper.builder().build().readTree(calls.single().substringAfter("/messages "))
        assertEquals(0, body.path("allowed_mentions").path("parse").size())
        assertTrue(body.path("enforce_nonce").asBoolean())
        assertEquals(25, body.path("nonce").asString("").length)
    }

    @Test fun `Iva edits its messages without mentions, and says when one is gone`() {
        val message = "223456789012345678"
        iva(mapOf("PATCH /channels/$thread/messages/$message" to (200 to """{"id": "$message"}"""))) { discord, calls ->
            assertTrue(discord.edit(thread, message, "Program"))
            val body = JsonMapper.builder().build().readTree(calls.single().substringAfter("$message "))
            assertEquals(0, body.path("allowed_mentions").path("parse").size())
        }
        iva(emptyMap()) { discord, _ -> assertFalse(discord.edit(thread, message, "Program")) }
        iva(mapOf("PATCH /channels/$thread/messages/$message" to (403 to """{"message": "Missing Access", "code": 50001}"""))) { discord, _ ->
            assertFailsWith<DiscordPreviewFailure> { discord.edit(thread, message, "Program") }
        }
        iva(emptyMap()) { discord, calls ->
            discord.delete(thread, message)
            assertEquals("DELETE /channels/$thread/messages/$message", calls.single().trim())
        }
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

    @Test fun `Iva opens an archived thread again, and says when its starter is gone`() {
        iva(mapOf(
            "GET /channels/$thread" to (200 to threadOf(channel, archived = true)),
            "PATCH /channels/$thread" to (200 to threadOf(channel)),
        )) { discord, calls ->
            discord.ensureThread(channel, thread, "TPLJ")
            assertEquals("""PATCH /channels/$thread {"archived":false}""", calls.last())
        }
        iva(mapOf("POST /channels/$channel/messages/$thread/threads" to (404 to """{"message": "Unknown Message", "code": 10008}"""))) { discord, _ ->
            assertFailsWith<PreviewStarterGone> { discord.ensureThread(channel, thread, "TPLJ") }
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
        iva(mapOf("DELETE /channels/$thread/messages/$thread" to (403 to """{"message": "Missing Access", "code": 50001}"""))) { discord, _ ->
            assertFailsWith<DiscordPreviewFailure> { discord.delete(thread, thread) }
        }
    }

    @Test fun `Iva tells a private channel by its @everyone not seeing it`() {
        val guild = "323456789012345678"
        fun channelWith(vararg overwrites: String) = """{"id": "$channel", "type": 0, "guild_id": "$guild",
            |"permission_overwrites": [${overwrites.joinToString()}]}""".trimMargin()
        fun everyone(deny: Long) = """{"id": "$guild", "type": 0, "allow": "0", "deny": "$deny"}"""
        val someone = """{"id": "423456789012345678", "type": 1, "allow": "0", "deny": "1024"}"""
        // #dogodki-dev's: @everyone can't view it, those let in can
        iva(mapOf("GET /channels/$channel" to (200 to channelWith(everyone(1024L or 2048L), someone)))) { discord, _ ->
            assertTrue(discord.isPrivate(channel))
        }
        // #📅-dogodki's: no override, or one that takes nothing away from @everyone
        for (seen in listOf(channelWith(), channelWith(everyone(0)), channelWith(everyone(2048)), channelWith(someone))) {
            iva(mapOf("GET /channels/$channel" to (200 to seen))) { discord, _ -> assertFalse(discord.isPrivate(channel)) }
        }
        iva(mapOf("GET /channels/$channel" to (403 to """{"message": "Missing Access", "code": 50001}"""))) { discord, _ ->
            assertFailsWith<DiscordPreviewFailure> { discord.isPrivate(channel) }
        }
    }
}
