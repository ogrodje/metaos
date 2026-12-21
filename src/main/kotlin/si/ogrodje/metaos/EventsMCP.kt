package si.ogrodje.metaos

import org.springframework.ai.mcp.annotation.McpTool
import org.springframework.ai.mcp.annotation.McpToolParam
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

data class EventDto(
    val id: UUID?,
    val title: String,
    val organisationId: UUID?,
    val organisation: String,
    val start: Instant,
    val end: Instant?,
    val hasStartTime: Boolean,
    val hasEndTime: Boolean,
    val description: String?,
    val url: String?,
    val locationName: String?,
    val locationAddress: String?,
    // Where it is: its own location, else its organisation's venue (fromOrganisation)
    val place: EventPlace?,
    // Where that is, for the Events page's filter: its own region, else its organisation's; and whether the team gave it
    val region: Region?,
    val regionManual: Boolean,
    val hidden: Boolean,
    val promoted: Boolean,
    // Which scraper found it, or MANUAL for the team's own
    val source: String,
    val sourceUrl: String?,
    val registrationUrl: String?,
)

fun Event.toDto() = EventDto(
    id, title, organisation.id, organisation.name, startsAt.toInstant(), endsAt?.toInstant(), hasStartTime, hasEndTime,
    publishedDescription, url, locationName, locationAddress, place(), region(), regionManual, hiddenAt != null, promotedAt != null, source, sourceUrl, registrationUrl,
)

private const val EVENT_ID = "Event ID (list_events)"
private const val TIME = "a time, e.g. 2026-11-16T18:00 (in Ljubljana) or 2026-11-16T17:00:00Z, or a day, e.g. 2026-11-16, which has no time of day"

@Component
class EventsMCP(private val events: Events, private val organisations: Organisations, private val syncs: EventsSyncs) {

    @Transactional(readOnly = true)
    @McpTool(
        name = "list_events",
        annotations = McpTool.McpAnnotations(
            title = "List events",
            readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false
        ),
        description = "List Slovenia's tech, developer and startup events on the Events page: those that haven't ended, " +
            "the soonest first, as the scrapers gather them from organisations' links and the team adds them; or every " +
            "event of one organisation, the latest first. from and to narrow them to those on between them, e.g. a " +
            "day's or a few days'. Each has its region, which region narrows them to"
    )
    fun list(
        @McpToolParam(description = "Only this organisation's, past ones too (list_organisations)", required = false) organisationId: UUID? = null,
        @McpToolParam(description = "The hidden ones too", required = false) hidden: Boolean? = null,
        @McpToolParam(description = "Only those on at some point from then: $TIME; a day is from its start. Past ones too, as far back as MetaOS keeps them", required = false) from: String? = null,
        @McpToolParam(description = "Only those that start before then: $TIME; a day is to its end, so from and to the same day list that day's, those still on from before included", required = false) to: String? = null,
        @McpToolParam(description = "Only those in this region: $REGION", required = false) region: String? = null,
    ): List<EventDto> {
        // The hidden ones are the team's: members get the Events page's (Members.kt)
        val withHidden = hidden == true && teamView()
        val wanted = region?.trim()?.ifEmpty { null }?.let(Region::parse)
        val start = from?.let { Events.time(it, "from")?.first?.toInstant() }
        val until = to?.let { Events.time(it, "to") }
        val end = until?.let { (time, hasTime) -> if (hasTime) time else time.atZoneSameInstant(LJUBLJANA).plusDays(1).toOffsetDateTime() }?.toInstant()
        val last = if (until?.second == false) end?.minusNanos(1) else end
        require(start == null || last == null || last >= start) { "to ($to) is before from ($from)" }
        val listed = if (organisationId != null) {
            val organisation = organisations.find(organisationId)
            events.of(listOf(organisation)).getValue(organisation).filter {
                (withHidden || it.hiddenAt == null) && (start == null || it.upcoming(start)) && it.startsBefore(end)
            }
        } else events.between(start, end, hidden = withHidden)
        return listed.filter { wanted == null || it.region() == wanted }.map { it.toDto() }
    }

    @Transactional
    @McpTool(
        name = "create_event",
        annotations = McpTool.McpAnnotations(
            title = "Create event",
            readOnlyHint = false, destructiveHint = false, idempotentHint = false, openWorldHint = true
        ),
        description = "Add an event the scrapers don't find, by an organisation, to the Events page: the team's own, " +
            "which update_event changes wholly"
    )
    fun create(
        @McpToolParam(description = "ID of the organisation it's by (list_organisations)") organisationId: UUID,
        @McpToolParam(description = "Its title") title: String,
        @McpToolParam(description = "When it starts: $TIME") start: String,
        @McpToolParam(description = "When it ends: $TIME", required = false) end: String? = null,
        @McpToolParam(description = "Where it's announced (http or https)", required = false) url: String? = null,
        @McpToolParam(description = "What it's about", required = false) description: String? = null,
        @McpToolParam(description = "Where it is, e.g. Kovačnica", required = false) locationName: String? = null,
        @McpToolParam(description = "Its address", required = false) locationAddress: String? = null,
        @McpToolParam(description = "One of Ogrodje's picks, which stand out", required = false) promoted: Boolean? = null,
        @McpToolParam(description = "$REGION; by default the one its place tells, else its organisation's", required = false) region: String? = null,
    ): EventDto = events.create(
        EventChanges(organisationId, title, start, end, description, url, locationName, locationAddress, promoted = promoted, region = region)
    ).toDto()

    @Transactional
    @McpTool(
        name = "update_event",
        annotations = McpTool.McpAnnotations(
            title = "Update event",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = true
        ),
        description = "Change an event: hide it from the Events page or show it again, make it one of Ogrodje's " +
            "picks, give it its region, or correct its description or registration link across refreshes. The team's own " +
            "(source MANUAL) can also change wholly. Omitted fields stay as they are; an empty imported description restores the scraped text. Nothing is deleted"
    )
    fun update(
        @McpToolParam(description = EVENT_ID) id: UUID,
        @McpToolParam(description = "Hidden from the Events page", required = false) hidden: Boolean? = null,
        @McpToolParam(description = "One of Ogrodje's picks", required = false) promoted: Boolean? = null,
        @McpToolParam(description = "Its title (the team's own only)", required = false) title: String? = null,
        @McpToolParam(description = "When it starts: $TIME (the team's own only)", required = false) start: String? = null,
        @McpToolParam(description = "When it ends: $TIME; empty for none (the team's own only)", required = false) end: String? = null,
        @McpToolParam(description = "Where it's announced; empty clears it (the team's own only)", required = false) url: String? = null,
        @McpToolParam(description = "Public description; empty restores the scraped description on imported events", required = false) description: String? = null,
        @McpToolParam(description = "Where it is (the team's own only)", required = false) locationName: String? = null,
        @McpToolParam(description = "Its address (the team's own only)", required = false) locationAddress: String? = null,
        @McpToolParam(description = "ID of the organisation it's by (the team's own only)", required = false) organisationId: UUID? = null,
        @McpToolParam(description = "$REGION; empty for the one its place tells, else its organisation's", required = false) region: String? = null,
        @McpToolParam(description = "Separate HTTP(S) signup link; empty clears it", required = false) registrationUrl: String? = null,
    ): EventDto = events.update(
        id, EventChanges(organisationId, title, start, end, description, url, locationName, locationAddress, hidden, promoted, region, registrationUrl),
    ).toDto()

    @McpTool(
        name = "refresh_events",
        annotations = McpTool.McpAnnotations(
            title = "Refresh events",
            readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = true
        ),
        description = "Gather events from organisations' links again now, as the scrapers do every hour: every " +
            "organisation's that collects them, or one's. It answers at once and goes on; the events come as they're " +
            "found, and get_organisation says how each link was last scraped. Not again while one is on"
    )
    fun refresh(
        @McpToolParam(description = "Only this organisation's (list_organisations)", required = false) organisationId: UUID? = null,
    ): EventsRefresh = syncs.refresh(organisationId)
}
