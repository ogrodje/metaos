package si.ogrodje.scrapers.parsers

import com.microsoft.playwright.Page
import com.microsoft.playwright.TimeoutError
import com.microsoft.playwright.options.WaitForSelectorState
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import si.ogrodje.scrapers.*
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import java.io.IOException
import java.net.URI
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * An Eventbrite organizer (https://www.eventbrite.com/o/<organizer>): its page, in a browser, as Eventbrite turns away
 * plain requests, has its upcoming events in Next.js's `__NEXT_DATA__`, each with its date, time and time zone apart.
 * A page with neither the organizer nor its events is Eventbrite's bot check, which fails so it's tried again. An
 * event is at its `primary_venue`, or online.
 */
object EventbriteParser : Parser {
    override val source = Source.EVENTBRITE

    /** Eventbrite showed its bot check instead of the organizer's page */
    class Blocked(url: URI) : IOException("Eventbrite served a bot check instead of events for $url")

    override fun accepts(field: SourceField, url: URI) = url.onSite("eventbrite.com")

    override fun parse(context: ScrapeContext, url: URI): List<ScrapedEvent> {
        val raw = try {
            context.withPage { page ->
                page.navigate(url.toString())
                page.waitForSelector(
                    "script#__NEXT_DATA__",
                    Page.WaitForSelectorOptions().setState(WaitForSelectorState.ATTACHED).setTimeout(10_000.0),
                )
                page.locator("script#__NEXT_DATA__").first().innerHTML()
            }
        } catch (_: TimeoutError) {
            throw Blocked(url)
        }
        return withDescriptions(events(url, raw)) { context.web.document(it) }
    }

    /**
     * Eventbrite writes an event's URL on the domain of the visitor's country, not the organizer page's, so an event's
     * own page is on any of these: the sites Eventbrite runs, which each answer with Eventbrite's own (checked
     * 2026-12-30: its footer's countries, and the sites that answer as Eventbrite, www. or not). Any other
     * eventbrite.<tld> may be anyone's, so none is fetched.
     */
    private val eventbriteHosts = setOf(
        "eventbrite.com", "eventbrite.ie", "eventbrite.co.uk", "eventbrite.com.au", "eventbrite.ca", "eventbrite.de",
        "eventbrite.es", "eventbrite.fr", "eventbrite.it", "eventbrite.nl", "eventbrite.at", "eventbrite.be",
        "eventbrite.ch", "eventbrite.dk", "eventbrite.fi", "eventbrite.se", "eventbrite.pt", "eventbrite.sg",
        "eventbrite.hk", "eventbrite.com.ar", "eventbrite.com.br", "eventbrite.cl", "eventbrite.co", "eventbrite.com.mx",
        "eventbrite.com.pe", "eventbrite.co.nz",
    )

    internal fun onEventbrite(url: URI) = url.scheme == "https" && on(url, *eventbriteHosts.toTypedArray())

    /** What an event's own page says: its text, or null where it says it has none */
    private data class Detail(val text: String?)

    /**
     * A rate-limited organizer keeps all its listings and waits until the next scrape for more detail. A page whose
     * overview or summary has text gives it, whichever the other says. One that says outright that both are empty is
     * the organizer giving none (confirmed empty); one that didn't load, or lacks either field, may only be
     * incomplete, and keeps what an earlier scrape found.
     */
    internal fun withDescriptions(events: List<ScrapedEvent>, fetch: (URI) -> Document): List<ScrapedEvent> {
        var rateLimited = false
        return events.map { event ->
            if (!event.description.isNullOrBlank()) return@map event
            val url = URI(event.eventUrl!!)
            val detail = if (rateLimited || !onEventbrite(url)) null else try {
                detail(fetch(url))
            } catch (e: WebException) {
                rateLimited = e.status == 429
                null
            } catch (_: IOException) {
                null
            } catch (_: JacksonException) {
                null
            }
            event.copy(
                description = detail?.text,
                descriptionIsFallback = detail?.text == null,
                descriptionConfirmedEmpty = detail != null && detail.text == null,
            )
        }
    }

    private fun detail(page: Document): Detail? {
        val data = page.selectFirst("script#__NEXT_DATA__")?.data() ?: return null
        val context = Web.MAPPER.readTree(data).path("props").path("pageProps").path("context")
        val modules = context.path("structuredContent").path("modules")
        val summary = context.path("basicInfo").path("summary")
        val overview = modules.values()
            .filter { it.text("type") == "text" }
            .mapNotNull { it.text("text")?.let { html -> EventText.description(Jsoup.parseBodyFragment(html).body()) } }
            .joinToString("\n\n").ifBlank { null }
        val text = overview ?: summary.takeIf { it.isString }?.stringValue()?.trim()?.ifBlank { null }
        return when {
            text != null -> Detail(text)
            modules.isArray && summary.isString -> Detail(null)
            else -> null
        }
    }

    /** The events in the organizer page's `__NEXT_DATA__`, [raw]; fails on invalid JSON and on the bot check */
    fun events(url: URI, raw: String): List<ScrapedEvent> {
        val json = try {
            Web.MAPPER.readTree(raw)
        } catch (e: JacksonException) {
            throw IOException("Eventbrite's page at $url has no valid __NEXT_DATA__: ${e.originalMessage}", e)
        }
        val props = json.path("props").path("pageProps")
        val hasOrganizer = props.has("organizer") && !props.get("organizer").isNull
        if (!hasOrganizer && !props.has("upcomingEvents")) throw Blocked(url)
        val items = props.path("upcomingEvents").takeIf { it.isArray }?.values().orEmpty()
        return items.mapNotNull { runCatching { event(url, it) }.getOrNull() }
    }

    private fun event(url: URI, item: JsonNode): ScrapedEvent {
        val zone = requireNotNull(item.text("timezone"))
        val start = time(requireNotNull(item.text("start_date")), requireNotNull(item.text("start_time")), zone)
        val name = requireNotNull(item.text("name"))
        val id = requireNotNull(item.text("id"))
        val eventUrl = URI(requireNotNull(item.text("url")))
        val end = runCatching { time(item.text("end_date")!!, item.text("end_time")!!, zone) }.getOrNull()
        val online = item.path("is_online_event").booleanValue(false)
        val venue = item.path("primary_venue")
        return ScrapedEvent(
            source = source,
            externalId = "eventbrite-$id",
            sourceUrl = url.toString(),
            title = name,
            start = start,
            end = end,
            hasStartTime = !item.path("hide_start_date").booleanValue(false),
            hasEndTime = !item.path("hide_end_date").booleanValue(false),
            description = item.text("summary")?.takeIf(String::isNotBlank),
            eventUrl = eventUrl.toString(),
            locationName = location(online, venue).name,
            locationAddress = location(online, venue).address,
        )
    }

    // "4 Poštna ulica": Eventbrite writes the number first, as in English, which a Slovenian street has last
    private val numberFirst = Regex("""^(\d{1,4}[a-zA-Z]?)\s+(\p{L}.*)$""")

    /**
     * An online event is online; else its venue, with its street (the number put last in Slovenia), postcode and
     * city, or Eventbrite's own line of them
     */
    internal fun location(online: Boolean, venue: JsonNode): Location {
        if (online) return Location.ONLINE
        val address = venue.path("address")
        val slovenian = address.text("country").let { it == null || it == "SI" }
        val street = listOfNotNull(address.text("address_1"), address.text("address_2")).joinToString(", ")
            .let { if (slovenian) numberFirst.replace(it, "$2 $1") else it }
        val line = Locations.address(street, Locations.postcodeCity(address.text("postal_code"), address.text("city")))
            ?: address.text("localized_address_display")
        return Locations.of(venue.text("name"), line)
    }

    private fun time(date: String, time: String, zone: String) =
        LocalDateTime.of(LocalDate.parse(date), LocalTime.parse(time)).atZone(ZoneId.of(zone)).toInstant()

    private fun JsonNode.text(name: String): String? = get(name)?.takeIf { it.isString }?.stringValue()
}
