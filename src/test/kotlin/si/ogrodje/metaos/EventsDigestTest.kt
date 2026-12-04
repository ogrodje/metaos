package si.ogrodje.metaos

import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class EventsDigestTest {
    private val monday = LocalDate.parse("2026-03-30")
    private fun event(day: String) = Event(Organisation("Klub"), MANUAL_SOURCE, null, day, OffsetDateTime.parse(day)).apply {
        url = "https://example.org/listing"
    }

    @Test fun `schedule uses Ljubljana time after the spring clock change`() {
        assertNull(digestWeek(Instant.parse("2026-03-29T16:59:59Z")))
        assertEquals(monday, digestWeek(Instant.parse("2026-03-29T17:00:00Z")))
        assertEquals(monday, digestWeek(Instant.parse("2026-03-30T09:59:59Z")))
        assertNull(digestWeek(Instant.parse("2026-03-30T10:00:00Z")))
    }

    @Test fun `public starts precede ongoing events including those lasting beyond the week`() {
        val ongoing = event("2026-03-28T12:00:00Z").apply { endsAt = startsAt.plusWeeks(2) }
        val start = event("2026-04-05T21:59:00Z")
        val hidden = event(start.title).apply { hiddenAt = startsAt }
        val archived = event(start.title).apply { organisation.archivedAt = startsAt }
        val next = event("2026-04-05T22:00:00Z")
        val batch = digestMessages(monday, listOf(hidden, archived, ongoing, next, start)).single()
        assertEquals(listOf(start, ongoing).map { "Klub / ${it.title}" }, batch.embeds.map { it.title })
        assertEquals(start.url, batch.embeds.first().url)
    }

    @Test fun `same day range prints the date once`() {
        val event = event("2026-03-31T16:00:00Z").apply { endsAt = startsAt.plusHours(2) }
        assertEquals("2026-03-31 18:00 – 20:00", digestMessages(monday, listOf(event)).single().embeds.single().fields.first().value)
    }

    @Test fun `compact previews keep all events and repeat the day across message breaks`() {
        val events = (1..30).map { number ->
            event("2026-03-31T16:00:00Z").apply { locationAddress = "Večna pot 113, 1000 Ljubljana"; title = "Dogodek $number " + "x".repeat(100) }
        }
        val posts = previewMessages(monday, events)
        kotlin.test.assertTrue(posts.size > 1)
        for (post in posts) {
            kotlin.test.assertTrue(post.content.length <= 2000)
            kotlin.test.assertTrue("## Torek 31.3." in post.content.lines())
            kotlin.test.assertTrue(post.embeds.isEmpty())
        }
        assertEquals(events.map { "Ljubljana · 18:00 [Klub] [${it.title}](<${it.url}>)" },
            posts.flatMap { it.content.lines() }.filter { it.startsWith("Ljubljana · ") })
    }

    @Test fun `a day that fits on its own moves together to the next post`() {
        val events = listOf("2026-03-31", "2026-04-01").flatMap { date ->
            List(6) { event("${date}T10:00:00Z").apply { title = "x".repeat(180) } }
        }
        val posts = previewMessages(monday, events)
        assertEquals(2, posts.size)
        assertEquals(listOf(6, 6), posts.map { post -> post.content.lines().count { "](<" in it } })
        kotlin.test.assertTrue(posts.last().content.startsWith("## Sreda 1.4."))
    }

    @Test fun `five per post and an explicit notice for an empty week`() {
        val messages = digestMessages(monday, List(6) { event("2026-03-31T12:00:00Z") })
        assertEquals(listOf(5, 1), messages.map { it.embeds.size })
        assertEquals("Dogodki za obdobje **2026-03-30** do **2026-04-05**.", messages.first().content)
        assertEquals("Paket 2.", messages.last().content)
        assertEquals("Za obdobje od **2026-03-30** do **2026-04-05** nismo našli nobenega dogodka.",
            digestMessages(monday, emptyList()).single().content)
    }

    @Test fun `an organiser's place can't add links, headings or quotes to the post`() {
        val events = listOf(event("2026-03-31T16:00:00Z").apply {
            locationName = "[Klikni](https://evil.example)"
            locationAddress = "# Naslov <https://evil.example>"
        })
        val line = previewMessages(monday, events).single().content.lines().single { "](<" in it }
        assertFalse("[Klikni](" in line, line)
        assertFalse("<https://evil" in line.replace("\\<", ""), line)
        val field = digestMessages(monday, events).single().embeds.single().fields.last().value
        assertEquals("\\[Klikni\\](https://evil.example), \\# Naslov \\<https://evil.example\\>", field)
    }

    @Test fun `what a scraper found is cut to what an event can say`() {
        val found = FoundEvent(
            "meetup", "1", null, "t".repeat(MAX_TITLE + 50), Instant.parse("2026-03-31T16:00:00Z"),
            description = "d".repeat(MAX_DESCRIPTION + 1), locationName = "n".repeat(MAX_LOCATION_NAME * 2),
            locationAddress = "a".repeat(MAX_LOCATION_ADDRESS + 1),
        ).capped()
        assertEquals(MAX_TITLE, found.title.length)
        assertEquals(MAX_DESCRIPTION, found.description?.length)
        assertEquals(MAX_LOCATION_NAME, found.locationName?.length)
        assertEquals(MAX_LOCATION_ADDRESS, found.locationAddress?.length)
        assertEquals("short", found.copy(title = "short").capped().title)
        // Not in the middle of an emoji
        val emoji = found.copy(title = "x".repeat(MAX_TITLE - 1) + "😀").capped().title
        assertEquals(MAX_TITLE - 1, emoji.length)
    }
}
