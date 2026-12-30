package si.ogrodje.scrapers.parsers

import com.microsoft.playwright.Locator
import com.microsoft.playwright.Page
import org.jsoup.Jsoup
import si.ogrodje.scrapers.*
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.URI
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EventbriteParserTest {
    private val url = URI("https://www.eventbrite.com/o/ogrodje-103424018581")

    private val withVenue = """{
        "id": "1986276123354", "name": "After Hours Premier: Pride Celebration",
        "url": "https://www.eventbrite.com/e/after-hours-premier-pride-celebration-tickets-1986276123354",
        "start_date": "2026-07-17", "start_time": "19:00:00", "end_date": "2026-07-17", "end_time": "22:30:00",
        "timezone": "Europe/Ljubljana", "is_online_event": false, "hide_start_date": false, "hide_end_date": false,
        "summary": "An evening celebration.",
        "primary_venue": {"name": "Kino Šiška", "address": {"localized_address_display": "Trg prekomorskih brigad 3, Ljubljana"}}
    }"""

    private val online = """{
        "id": "2000000000001", "name": "Online Webinar",
        "url": "https://www.eventbrite.com/e/online-webinar-tickets-2000000000001",
        "start_date": "2026-08-01", "start_time": "10:00:00", "end_date": "2026-08-01", "end_time": "11:00:00",
        "timezone": "Europe/Ljubljana", "is_online_event": true, "hide_start_date": false, "hide_end_date": true,
        "summary": "", "primary_venue": null
    }"""

    private fun nextData(items: String) = """{"props":{"pageProps":{"upcomingEventsTotal":2,"upcomingEvents":[$items]}}}"""

    private fun detail(modules: String) = org.jsoup.Jsoup.parse("""
        <script id="__NEXT_DATA__" type="application/json">{"props":{"pageProps":{"context":{
        "structuredContent":{"modules":[$modules]},"basicInfo":{"summary":"Short summary"}
        }}}}</script>
    """)

    @Test
    fun `only blank listings fetch detail text blocks in order then fall back to the detail summary`() {
        val events = EventbriteParser.events(url, nextData("$withVenue,$online"))
        val requests = mutableListOf<URI>()
        val enriched = EventbriteParser.withDescriptions(events) {
            requests += it
            detail("""{"type":"text","text":"<p>First paragraph.</p>"},{"type":"image"},{"type":"text","text":"<ul><li>A</li><li>B</li></ul>"}""")
        }
        assertEquals(listOf(URI(events.last().eventUrl!!)), requests)
        assertEquals(events.first(), enriched.first())
        assertEquals("First paragraph.\n\nA\n\nB", enriched.last().description)
        assertFalse(enriched.last().descriptionIsFallback)
        assertEquals("Short summary", EventbriteParser.withDescriptions(events) { detail("") }.last().description)
    }

    // The organizer's page and the event's page as Eventbrite served them on 30 December 2026, trimmed. The organizer's
    // page is on eventbrite.com, its event's link on eventbrite.ie, and the listing's summary is empty (OG-171)
    private val finalFinal = URI("https://www.eventbrite.com/o/final-final-122087418229")
    private val finalFinalEvent = "https://www.eventbrite.ie/e/final-final-meetup-01-tickets-2007538752450"

    @Test
    fun `an event linked on another Eventbrite domain gets its description from its page, in paragraphs`() {
        val listed = EventbriteParser.events(finalFinal, FakeWeb.fixture("eventbrite-final-final.json")).single()
        assertNull(listed.description)

        val web = FakeWeb(mapOf(finalFinalEvent to FakeWeb.fixture("eventbrite-final-final-event.html")))
        val event = EventbriteParser.withDescriptions(listOf(listed)) { web.document(it) }.single()
        assertEquals(listOf(finalFinalEvent), web.asked)

        val paragraphs = checkNotNull(event.description).split("\n\n")
        assertEquals(6, paragraphs.size)
        assertTrue(paragraphs.first().startsWith("Final_final_Meetup_01 je srečanje grafičnih oblikovalcev"))
        assertTrue("Lučka Fabijan, Luka Kopajtič, Goran Radinović" in paragraphs[2])
        assertEquals("Vstop je brezplačen, prijava pa obvezna.", paragraphs[4])
        assertFalse(event.descriptionIsFallback)
        assertFalse(event.descriptionConfirmedEmpty)
        assertEquals(listed.copy(description = event.description), event)
        assertEquals("eventbrite-2007538752450", event.externalId)
        assertEquals(Instant.parse("2027-01-13T18:00:00Z"), event.start)
        assertEquals("Pritličje", event.locationName)
        assertEquals("Mestni trg 2, 1000 Ljubljana", event.locationAddress)
        assertEquals(finalFinalEvent, event.eventUrl)
        assertEquals(finalFinal.toString(), event.sourceUrl)
    }

    @Test
    fun `a page with no overview and no summary is the organizer giving none, one that is incomplete or isn't an event's page isn't`() {
        val none = EventbriteParser.events(finalFinal, FakeWeb.fixture("eventbrite-final-final.json")).single()
        fun read(page: String) = EventbriteParser.withDescriptions(listOf(none)) { Jsoup.parse(page) }.single()

        val empty = read(FakeWeb.fixture("eventbrite-no-description-event.html"))
        assertNull(empty.description)
        assertTrue(empty.descriptionIsFallback)
        assertTrue(empty.descriptionConfirmedEmpty)

        listOf(
            "<html><body>Are you a human?</body></html>",
            """<script id="__NEXT_DATA__">{"props":{"pageProps":{}}}</script>""",
            // A summary that's empty where the overview isn't there at all, and the other way round: incomplete, not empty
            """<script id="__NEXT_DATA__">{"props":{"pageProps":{"context":{"basicInfo":{"summary":""}}}}}</script>""",
            """<script id="__NEXT_DATA__">{"props":{"pageProps":{"context":{"structuredContent":{"modules":[]}}}}}</script>""",
        ).forEach { page ->
            val unknown = read(page)
            assertNull(unknown.description, page)
            assertTrue(unknown.descriptionIsFallback)
            assertFalse(unknown.descriptionConfirmedEmpty, page)
        }
        val failed = EventbriteParser.withDescriptions(listOf(none)) { throw WebException(503, "Unavailable") }.single()
        assertTrue(failed.descriptionIsFallback)
        assertFalse(failed.descriptionConfirmedEmpty)
    }

    @Test
    fun `a positive summary or overview is read whichever the page lacks the other of`() {
        val none = EventbriteParser.events(finalFinal, FakeWeb.fixture("eventbrite-final-final.json")).single()
        fun read(page: String) = EventbriteParser.withDescriptions(listOf(none)) { Jsoup.parse(page) }.single()

        val summaryOnly = read(FakeWeb.fixture("eventbrite-no-modules-event.html"))
        assertEquals("Prvo srečanje grafičnih oblikovalcev. Vstop je brezplačen.", summaryOnly.description)
        assertFalse(summaryOnly.descriptionIsFallback)
        assertFalse(summaryOnly.descriptionConfirmedEmpty)

        val overviewOnly = read("""<script id="__NEXT_DATA__">{"props":{"pageProps":{"context":{"structuredContent":{"modules":[{"type":"text","text":"<p>Overview.</p>"}]}}}}}</script>""")
        assertEquals("Overview.", overviewOnly.description)
        assertFalse(overviewOnly.descriptionIsFallback)
        assertFalse(overviewOnly.descriptionConfirmedEmpty)

        val blankOverview = read("""<script id="__NEXT_DATA__">{"props":{"pageProps":{"context":{"basicInfo":{"summary":" Summary. "},"structuredContent":{"modules":[{"type":"text","text":"<p><br></p>"}]}}}}}</script>""")
        assertEquals("Summary.", blankOverview.description)
    }

    @Test
    fun `scraping the organizer through the entry point fills the description of an event linked on eventbrite ie`() {
        val web = FakeWeb(mapOf(finalFinalEvent to FakeWeb.fixture("eventbrite-final-final-event.html")))
        val result = scrape(ScrapeRequest("o", "final_final", SourceField.EVENTBRITE, finalFinal.toString(), Instant.parse("2026-12-01T00:00:00Z")), web, organizerPage(FakeWeb.fixture("eventbrite-final-final.json")))
        assertEquals(Source.EVENTBRITE, result.source)
        val event = result.events.single()
        assertTrue(checkNotNull(event.description).startsWith("Final_final_Meetup_01 je srečanje"))
        assertEquals("eventbrite-2007538752450", event.externalId)
        assertEquals(listOf(finalFinalEvent), web.asked)
    }

    // A browser that shows [nextData] as the organizer's page: navigate, wait for the script, read it
    private fun organizerPage(nextData: String) = object : Pages {
        override fun <T> use(work: (Page) -> T): T {
            val locator = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Locator::class.java)) { self, method, _ ->
                when (method.name) {
                    "first" -> self
                    "innerHTML" -> nextData
                    else -> null
                }
            } as Locator
            val page = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Page::class.java)) { _, method, _ ->
                if (method.name == "locator") locator else null
            } as Page
            return work(page)
        }
    }

    @Test
    fun `takes an event's page on the sites Eventbrite runs, not any other eventbrite name`() {
        listOf(
            "https://www.eventbrite.com/e/x-1", "https://www.eventbrite.ie/e/x-1", "https://eventbrite.co.uk/e/x-1",
            "https://www.eventbrite.com.au/e/x-1", "https://www.eventbrite.de/e/x-1", "https://WWW.EVENTBRITE.SE/e/x-1",
            "https://www.eventbrite.co/e/x-1", "https://www.eventbrite.com.pe/e/x-1",
        ).forEach { assertTrue(EventbriteParser.onEventbrite(URI(it)), it) }
        listOf(
            "http://www.eventbrite.ie/e/x-1", "https://eventbrite.ie.example.org/e/x-1", "https://noteventbrite.ie/e/x-1",
            "https://example.org/eventbrite.ie", "https://eventbrite.com.example/e/x-1", "https://www.eventbrite.example.org/e/x-1",
            "https://www.eventbrite.xyz/e/x-1", "https://www.eventbrite.ru/e/x-1", "https://www.eventbrite.io/e/x-1",
            "https://www.eventbrite.com.co/e/x-1", "https://evil.eventbrite.ie/e/x-1", "https://user@www.eventbrite.ie.evil.example/e/x-1",
        ).forEach { assertFalse(EventbriteParser.onEventbrite(URI(it)), it) }
    }

    @Test
    fun `a rate limited second import keeps every listing and stops further detail requests`() {
        val events = EventbriteParser.events(url, nextData("$online,${withVenue.replace("An evening celebration.", "")}"))
        val first = EventbriteParser.withDescriptions(events) { detail("""{"type":"text","text":"Full details"}""") }
        assertTrue(first.all { it.description == "Full details" })
        var requests = 0
        val second = EventbriteParser.withDescriptions(events) {
            requests++
            throw WebException(429, "Too many requests")
        }
        assertEquals(1, requests)
        assertEquals(first.map { it.externalId }, second.map { it.externalId })
        assertTrue(second.all { it.description == null && it.descriptionIsFallback })
    }

    @Test
    fun `reads the upcoming events of the next data`() {
        val events = EventbriteParser.events(url, nextData("$withVenue,$online"))
        assertEquals(2, events.size)
        assertEquals(listOf("eventbrite-1986276123354", "eventbrite-2000000000001"), events.map { it.externalId })
        assertTrue(events.all { it.source == Source.EVENTBRITE && it.sourceUrl == url.toString() })
    }

    @Test
    fun `reads the date, time and time zone apart`() {
        val event = EventbriteParser.events(url, nextData(withVenue)).single()
        assertEquals(Instant.parse("2026-07-17T17:00:00Z"), event.start)
        assertEquals(Instant.parse("2026-07-17T20:30:00Z"), event.end)
        assertEquals("An evening celebration.", event.description)
        assertEquals("Kino Šiška", event.locationName)
        assertEquals("Trg prekomorskih brigad 3, Ljubljana", event.locationAddress)
        assertEquals("https://www.eventbrite.com/e/after-hours-premier-pride-celebration-tickets-1986276123354", event.eventUrl)
    }

    @Test
    fun `an online event is online`() {
        val event = EventbriteParser.events(url, nextData(online)).single()
        assertEquals("Online", event.locationName)
        assertNull(event.locationAddress)
        assertNull(event.description)
        assertFalse(event.hasEndTime)
        assertTrue(event.hasStartTime)
    }

    @Test
    fun `gives the saved organizers' events their venues, the street's number last`() {
        // Kovačnica's and Klub Ada's pages' __NEXT_DATA__, saved on 18 November 2026, trimmed to their events
        val kovacnica = EventbriteParser.events(URI("https://www.eventbrite.com/o/kovacnica-8627636641"), FakeWeb.fixture("eventbrite-kovacnica.json"))
        assertEquals(3, kovacnica.size)
        assertTrue(kovacnica.all { it.locationName == "Kovačnica - podjetniški inkubator Kranj" })
        assertTrue(kovacnica.all { it.locationAddress == "Poštna ulica 4, 4000 Kranj" })

        val adaHack = EventbriteParser.events(URI("https://www.eventbrite.com/o/klub-ada-110471256331"), FakeWeb.fixture("eventbrite-klub-ada.json")).single()
        assertEquals("AdaHack: Code for change", adaHack.title)
        assertEquals("Epilog", adaHack.locationName)
        assertEquals("Tehnološki park 22a, 1000 Ljubljana", adaHack.locationAddress)
    }

    @Test
    fun `no events, and a broken one skipped`() {
        assertTrue(EventbriteParser.events(url, nextData("")).isEmpty())
        val events = EventbriteParser.events(url, nextData("""{"id":"x","name":"No dates"},$withVenue"""))
        assertEquals("After Hours Premier: Pride Celebration", events.single().title)
    }

    @Test
    fun `an organizer without events is no events, the bot check and invalid json fail`() {
        val empty = """{"props":{"pageProps":{"organizer":{"id":"1","name":"Ogrodje"},"upcomingEvents":[],"upcomingEventsTotal":0}}}"""
        assertTrue(EventbriteParser.events(url, empty).isEmpty())

        val challenge = """{"props":{"pageProps":{"locale":"en-US","messages":{"Captcha":"x"},"globalHeaderProps":{},"footerProps":{},"serverUrl":"x"}}}"""
        assertFailsWith<EventbriteParser.Blocked> { EventbriteParser.events(url, challenge) }
        assertFailsWith<IOException> { EventbriteParser.events(url, "not json") }
    }

    @Test
    fun `takes eventbrite's urls`() {
        assertTrue(EventbriteParser.accepts(SourceField.EVENTBRITE, url))
        assertTrue(EventbriteParser.accepts(SourceField.WEBSITE, URI("https://www.eventbrite.co.uk/o/x")).not())
        assertTrue(EventbriteParser.accepts(SourceField.WEBSITE, URI("https://www.eventbrite.com/e/x")))
    }
}
