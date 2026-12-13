package si.ogrodje.metaos

import org.junit.jupiter.api.Test
import org.springframework.test.util.ReflectionTestUtils
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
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
}
