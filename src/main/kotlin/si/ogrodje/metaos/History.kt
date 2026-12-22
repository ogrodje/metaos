package si.ogrodje.metaos

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/** One field of a change, as people read it; from and to are null where there's nothing short to show, e.g. a summary */
data class FieldChangeDto(val field: String, val from: String?, val to: String?)

/** What a change is to, so the front-end can tell changes apart without reading their words, e.g. to group them */
enum class ChangeKind {
    EPISODE, SESSION, PERSON, DOCUMENT, KOOFR_FOLDER, DROPBOX_FOLDER, COMMENT, VOTE, ACCOUNT, MEDIA, DISTRIBUTION, ORGANISATION, EVENT, CLIP,
    POST, OTHER,
}

/** A change to an episode or session, or to what's linked to it, as the front-end shows it */
data class HistoryEntryDto(
    val at: OffsetDateTime,
    val actor: String?,
    val client: String?,
    val tool: String?,
    val kind: ChangeKind,
    // The comment a change is to, which the discussion may still show
    val commentId: UUID?,
    val summary: String,
    val fields: List<FieldChangeDto>,
    // What it's a change to, where the page it's on doesn't say: among the latest changes to everything
    val about: ChangeSubjectDto? = null,
)

/** The episode, session, person or organisation a change is to, by name, e.g. Poletna vročica, with its code */
data class ChangeSubjectDto(val kind: ChangeKind, val id: UUID, val name: String, val code: String?, val path: String? = null)

// Each table by what its changes are to; an episode moving in or out of a session is one to the episode
private fun kindOf(table: String) = when (table) {
    "episodes" -> ChangeKind.EPISODE
    "sessions" -> ChangeKind.SESSION
    "episode_people" -> ChangeKind.PERSON
    "episode_documents", "session_documents" -> ChangeKind.DOCUMENT
    "episode_koofr_folders", "session_koofr_folders" -> ChangeKind.KOOFR_FOLDER
    "episode_dropbox_folders", "session_dropbox_folders" -> ChangeKind.DROPBOX_FOLDER
    "comments" -> ChangeKind.COMMENT
    "idea_votes", "post_votes" -> ChangeKind.VOTE
    "posts" -> ChangeKind.POST
    "accounts" -> ChangeKind.ACCOUNT
    "episode_media", "transcripts", "transcript_edits", "youtube_videos" -> ChangeKind.MEDIA
    "distributions" -> ChangeKind.DISTRIBUTION
    "people" -> ChangeKind.PERSON
    "organisations", "person_organisations", "episode_organisations" -> ChangeKind.ORGANISATION
    "events" -> ChangeKind.EVENT
    "clips", "clip_analyses", "clip_suggestion_runs" -> ChangeKind.CLIP
    else -> ChangeKind.OTHER
}

// The episode, session or person a change is to, by kind and ID; null for one no history tells
private fun AuditRow.subject(): Pair<ChangeKind, String>? {
    fun id(column: String) = (new[column] ?: old[column])?.toString()
    return when (table) {
        "episodes" -> ChangeKind.EPISODE to rowId.toString()
        "sessions" -> ChangeKind.SESSION to rowId.toString()
        "people" -> ChangeKind.PERSON to rowId.toString()
        "episode_people", "episode_documents", "episode_koofr_folders", "episode_dropbox_folders", "episode_media",
        "transcripts", "transcript_edits", "distributions", "youtube_videos", "idea_votes", "clips", "clip_analyses", "clip_suggestion_runs" ->
            id("episode_id")?.let { ChangeKind.EPISODE to it }
        "session_documents", "session_koofr_folders", "session_dropbox_folders" -> id("session_id")?.let { ChangeKind.SESSION to it }
        "comments" -> id("episode_id")?.let { ChangeKind.EPISODE to it } ?: id("session_id")?.let { ChangeKind.SESSION to it }
        "accounts" -> id("person_id")?.let { ChangeKind.PERSON to it }
        "organisations" -> ChangeKind.ORGANISATION to rowId.toString()
        "person_organisations", "episode_organisations", "events" -> id("organisation_id")?.let { ChangeKind.ORGANISATION to it }
        "posts" -> ChangeKind.POST to rowId.toString()
        "post_votes" -> id("post_id")?.let { ChangeKind.POST to it }
        else -> null
    }
}

// A clip's spec's fields that the history shows, by their names
private val CLIP_SPEC_COLUMNS = linkedMapOf(
    "pieces" to "Range", "style" to "Style", "formats" to "Formats", "headline" to "Headline", "sticker" to "Sticker",
    "focus" to "Focus", "who" to "Who's on screen", "fixes" to "Spelling", "tight" to "Pauses", "endCard" to "End card",
)

/** The seats a person set in a video's cameras (clip_analyses.angles), e.g. "seat 2 of A1", by whom they said sits there */
private fun seatedBy(row: Map<String, Any?>): Map<String, String> =
    (row["angles"] as? List<*>).orEmpty().flatMap { angle ->
        angle as Map<*, *>
        (angle["seats"] as? List<*>).orEmpty().mapNotNull { seat ->
            seat as Map<*, *>
            val person = seat["personId"]?.toString()
            if (seat["manual"] == true && person != null) "seat ${seat["id"]} of ${angle["id"]}" to person else null
        }
    }.toMap()

private val DATE = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.UK)
private val EVENT_TIME = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Locale.UK)

// The columns people care about, in the order they're shown, by their names
private val EPISODE_COLUMNS = linkedMapOf(
    "code" to "Code", "title" to "Title", "title_b" to "Title B", "title_c" to "Title C", "status" to "Status",
    "show_id" to "Show", "session_id" to "Session", "recommended_by" to "Recommended by",
    "recording_date" to "Recording date", "aired_date" to "Aired", "added_date" to "Added",
    "youtube_url" to "YouTube", "spotify_url" to "Spotify", "apple_podcasts_url" to "Apple Podcasts",
    "patreon_url" to "Patreon", "patreon_audio_url" to "Patreon (audio only)", "patreon_bonus_url" to "Patreon bonus",
    "patreon_bonus_audio_url" to "Patreon bonus (audio only)", "summary" to "Summary", "tiny_summary" to "Tiny summary", "machine_summary" to "AI summary",
    "thumbnail_image_id" to "Thumbnail", "thumbnail_b_image_id" to "Thumbnail B", "thumbnail_c_image_id" to "Thumbnail C",
    "web_image_id" to "Web picture", "cover_image_id" to "Cover",
)
private val SESSION_COLUMNS = linkedMapOf(
    "name" to "Name", "date" to "Date", "location" to "Location", "address" to "Address", "cancel_reason" to "Reason",
)
// A person's, but for their email, which their page doesn't show either
private val PERSON_COLUMNS = linkedMapOf(
    "name" to "Name", "bio" to "Bio", "homepage_url" to "Website", "linkedin_url" to "LinkedIn", "twitter_url" to "X",
    "instagram_url" to "Instagram", "facebook_url" to "Facebook", "github_url" to "GitHub", "avatar_image_id" to "Avatar", "team" to "Team",
)

// An organisation's, its finance details too, as its history is the team's
private val ORGANISATION_COLUMNS = linkedMapOf(
    "name" to "Name", "description" to "Description", "tier" to "Tier", "support_started_at" to "Supporting since",
    "support_ended_at" to "Supporting until", "website_url" to "Website", "linkedin_url" to "LinkedIn", "twitter_url" to "X",
    "instagram_url" to "Instagram", "facebook_url" to "Facebook", "logo_image_id" to "Logo", "vat_id" to "VAT ID",
    "company_id" to "Company ID", "address" to "Address", "contact_person_id" to "Contact", "meetup_url" to "Meetup",
    "eventbrite_url" to "Eventbrite", "ical_url" to "Calendar", "luma_url" to "Luma", "discord_url" to "Discord",
    "kompot_url" to "Kompot", "main_color" to "Badge text", "background_color" to "Badge background",
    "collects_events" to "Collects events", "venue_name" to "Venue", "venue_address" to "Venue address", "region" to "Region",
)

// An event's, as the team gives them to its own
private val EVENT_COLUMNS = linkedMapOf(
    "title" to "Title", "starts_at" to "Starts", "ends_at" to "Ends", "url" to "Link", "location_name" to "Where",
    "location_address" to "Address", "region" to "Region", "description" to "Description", "organisation_id" to "By",
)

// A person's work at an organisation
private val WORK_COLUMNS = linkedMapOf("title" to "Title", "started_at" to "Started", "ended_at" to "Left")

// A writer's post's, as they published it (Posts.kt)
private val POST_COLUMNS = linkedMapOf(
    "title" to "Title", "summary" to "Summary", "body" to "Text", "slug" to "Address", "cover_image_id" to "Cover",
    "language" to "Language",
)

// A post's, as someone gave them
private val DISTRIBUTION_COLUMNS = linkedMapOf(
    "channel" to "Channel", "url" to "URL", "title" to "Title", "note" to "Note", "posted_at" to "Posted",
)

// Too long to show what they were and what they became
private val LONG_COLUMNS = setOf("summary", "machine_summary", "description", "body")
private val DATE_COLUMNS =
    setOf("recording_date", "aired_date", "added_date", "date", "support_started_at", "support_ended_at", "started_at", "ended_at")
// Pictures, by the names of the files they were made from
private val IMAGE_COLUMNS =
    setOf(
        "thumbnail_image_id", "thumbnail_b_image_id", "thumbnail_c_image_id", "web_image_id", "cover_image_id",
        "avatar_image_id", "logo_image_id",
    )

// How much of a comment the history shows
private const val EXCERPT_LENGTH = 100
private val WHITESPACE = Regex("\\s+")

// The start of a comment, on one line
private fun excerpt(body: Any?): String? = body?.toString()?.replace(WHITESPACE, " ")?.trim()
    ?.let { if (it.length > EXCERPT_LENGTH) it.take(EXCERPT_LENGTH).trimEnd() + "…" else it }

/**
 * The history of an episode or a session, from the audit log (AuditLog): each change told as what happened, with
 * people, shows and sessions by name rather than by ID.
 */
@Component
class History(private val auditLog: AuditLog, private val jdbcTemplate: JdbcTemplate, private val accounts: Accounts) {

    fun of(id: UUID): List<HistoryEntryDto> {
        val rows = auditLog.history(id)
        val names = namesOf(rows)
        return rows.map { row -> names.entry(row, subject = id.toString()) }
    }

    /**
     * The latest [limit] changes to episodes, sessions and people, and to what's linked to them, oldest first, each
     * with what it's a change to, as no page says it, e.g. on the home page
     */
    fun recent(limit: Int): List<HistoryEntryDto> = told(auditLog.recentTold(limit).reversed())

    /** What [rows] tell, as [recent] does, each with what it's a change to; those that tell nothing left out */
    fun told(rows: List<AuditRow>): List<HistoryEntryDto> {
        val subjects = rows.mapNotNull { it.subject() }
        fun ids(kind: ChangeKind) = subjects.filter { it.first == kind }.map { it.second }.toSet()
        val names = namesOf(
            rows, people = ids(ChangeKind.PERSON), sessions = ids(ChangeKind.SESSION), organisations = ids(ChangeKind.ORGANISATION),
        )
        val episodes = byId("select id, code, title from episodes", ids(ChangeKind.EPISODE)) { it.getString(2) to it.getString(3) }
        // A post by its title, and where it is, once it's published
        val posts = byId(
            "select * from (select posts.id, coalesce(posts.title, '') as title, people.handle, posts.slug from posts " +
                "join people on people.id = posts.person_id) post",
            ids(ChangeKind.POST),
        ) { rs -> rs.getString(2) to rs.getString(3)?.let { handle -> rs.getString(4)?.let { postPath(handle, it) } } }
        // A person's page, at their handle
        val handles = byId("select id, handle from people", ids(ChangeKind.PERSON)) { rs -> rs.getString(2) }
        return rows.mapNotNull { row ->
            val (kind, id) = row.subject() ?: return@mapNotNull null
            val about = when (kind) {
                ChangeKind.EPISODE -> episodes[id]?.let { (code, title) -> ChangeSubjectDto(kind, UUID.fromString(id), title, code) }
                ChangeKind.SESSION -> names.sessions[id]?.let { ChangeSubjectDto(kind, UUID.fromString(id), it, null) }
                ChangeKind.ORGANISATION -> names.organisations[id]?.let { ChangeSubjectDto(kind, UUID.fromString(id), it, null) }
                ChangeKind.POST -> posts[id]?.let { (title, path) -> ChangeSubjectDto(kind, UUID.fromString(id), title, null, path) }
                else -> names.people[id]?.let { ChangeSubjectDto(kind, UUID.fromString(id), it, null, handles[id]?.let(::personPath)) }
            }
            names.entry(row, subject = id, about)
        }
    }

    // Who made the changes, by their person's name once their account is linked, and the people, shows, sessions and
    // pictures they have by ID, by name
    private fun namesOf(
        rows: List<AuditRow>,
        people: Set<String> = emptySet(),
        sessions: Set<String> = emptySet(),
        organisations: Set<String> = emptySet(),
    ) = Names(
        actors = accounts.people(rows.mapNotNull { it.actorId }).mapValues { it.value.name },
        people = names(
            "select id, name from people",
            rows.ids("person_id") + rows.ids("recommended_by") + rows.ids("contact_person_id") + rows.seated() + people,
        ),
        organisations = names("select id, cast(name as text) from organisations", rows.ids("organisation_id") + organisations),
        // An episode by its code, else its title, where a change to an organisation or a clip names it
        episodes = names(
            "select id, coalesce(cast(code as text), title) from episodes",
            rows.filter { it.table == "episode_organisations" || it.table == "clips" }.ids("episode_id"),
        ),
        shows = names("select id, name from shows", rows.ids("show_id")),
        // A session by its date and what it goes by, as the front-end's sessionTitle has it
        sessions = names("select id, date, coalesce(name, location) from sessions", rows.ids("session_id") + sessions) { rs ->
            listOfNotNull(DATE.format(rs.getObject("date", LocalDate::class.java)), rs.getString(3)).joinToString(" · ")
        },
        images = names("select id, name from images", IMAGE_COLUMNS.flatMap { rows.ids(it) }.toSet()),
    )

    private fun List<AuditRow>.ids(column: String): Set<String> =
        flatMap { listOf(it.old[column], it.new[column]) }.mapNotNull { it?.toString() }.toSet()

    // Those a person said sit in a video's cameras' seats
    private fun List<AuditRow>.seated(): Set<String> =
        filter { it.table == "clip_analyses" }.flatMap { seatedBy(it.old).values + seatedBy(it.new).values }.toSet()

    // Soft-deleted ones too: a change shows what was there when it was made
    private fun names(
        select: String,
        ids: Set<String>,
        name: (java.sql.ResultSet) -> String = { it.getString(2) },
    ): Map<String, String> = byId(select, ids, name)

    private fun <T> byId(select: String, ids: Set<String>, value: (java.sql.ResultSet) -> T): Map<String, T> =
        if (ids.isEmpty()) emptyMap()
        else jdbcTemplate.query("$select where id::text in (${ids.joinToString { "?" }})", { rs, _ -> rs.getString(1) to value(rs) },
            *ids.toTypedArray()).toMap()
}

private data class Described(val summary: String, val fields: List<FieldChangeDto> = emptyList())

private class Names(
    // Who made changes, by their accounts' IDs (sub)
    val actors: Map<String, String>,
    val people: Map<String, String>,
    val shows: Map<String, String>,
    val sessions: Map<String, String>,
    val images: Map<String, String>,
    val organisations: Map<String, String>,
    val episodes: Map<String, String>,
) {

    fun entry(row: AuditRow, subject: String, about: ChangeSubjectDto? = null): HistoryEntryDto {
        val described = describe(row, subject)
        return HistoryEntryDto(
            row.at, row.actorId?.let(actors::get) ?: row.actor, row.client, row.tool, kindOf(row.table),
            row.rowId.takeIf { row.table == "comments" }, described.summary, described.fields, about,
        )
    }

    fun describe(row: AuditRow, subject: String): Described = when (row.table) {
        "episodes" -> if (row.rowId.toString() == subject) change(row, "episode", EPISODE_COLUMNS) else inSession(row, subject)
        "sessions" -> change(row, "session", SESSION_COLUMNS)
        "episode_people" -> role(row)
        "episode_documents", "session_documents" ->
            Described(if (row.operation == "DELETE") "Unlinked a Google Doc" else "Linked a Google Doc")
        "episode_koofr_folders", "session_koofr_folders" -> folder(row, "Koofr")
        "episode_dropbox_folders", "session_dropbox_folders" -> folder(row, "Dropbox")
        "comments" -> comment(row)
        "idea_votes", "post_votes" -> vote(row)
        "posts" -> post(row)
        "accounts" -> account(row)
        "episode_media" -> media(row)
        "transcripts" -> transcript(row)
        "transcript_edits" -> transcriptEdit(row)
        "youtube_videos" -> youtubeVideo(row, subject)
        "distributions" -> distribution(row)
        "people" -> change(row, "person", PERSON_COLUMNS)
        "organisations" -> change(row, "organisation", ORGANISATION_COLUMNS)
        "person_organisations" -> work(row, subject)
        "episode_organisations" -> support(row, subject)
        "events" -> event(row, subject)
        "clips" -> clip(row)
        "clip_suggestion_runs" -> moments(row)
        "clip_analyses" -> seats(row)
        else -> Described("Changed ${row.table}")
    }

    // A clip of the episode's video, by its title: made, changed, its finals rendered, removed
    private fun clip(row: AuditRow): Described {
        val title = (row.new["title"] ?: row.old["title"]).toString()
        val diff = row.diff()
        return when {
            row.operation == "INSERT" -> {
                val code = row.new["episode_id"]?.toString()?.let(episodes::get)
                Described(if (code == null) "Made a clip: $title" else "Made a clip of $code: ${title.removePrefix("$code: ")}")
            }
            row.operation == "DELETE" -> Described("Deleted the clip \"$title\"")
            // An agent's suggestion nobody took is dismissed, not removed
            diff["deleted_at"] != null && row.new["suggestion"] != null && row.new["accepted_at"] == null ->
                Described(if (row.new["deleted_at"] != null) "Dismissed the suggested clip \"$title\"" else "Brought back the suggested clip \"$title\"")
            diff["deleted_at"] != null ->
                Described(if (row.new["deleted_at"] != null) "Removed the clip \"$title\"" else "Brought back the clip \"$title\"")
            diff["accepted_at"] != null -> Described("Accepted the suggested clip \"$title\"")
            diff["status"] != null && row.new["status"] == "READY" && row.new["quality"] == "FINAL" ->
                Described("Rendered the finals of \"$title\"")
            else -> {
                val fields = listOfNotNull(diff["title"]?.let { FieldChangeDto("Title", it.from?.toString(), it.to?.toString()) }) +
                    specChanges(row.old["spec"] as? Map<*, *>, row.new["spec"] as? Map<*, *>)
                val summary = if (diff["title"] != null && diff["spec"] == null) "Retitled the clip \"${diff["title"]?.from}\": $title"
                else "Changed the clip \"$title\""
                Described(summary, fields)
            }
        }
    }

    // A run that found moments to clip in a video, once it's done
    private fun moments(row: AuditRow): Described {
        val media = row.new["media_name"]?.toString() ?: "the episode's video"
        val found = (row.new["found"] as? Number)?.toInt() ?: 0
        val summary = when (found) {
            0 -> "Found no moments in $media"
            1 -> "Found a moment in $media"
            else -> "Found $found moments in $media"
        }
        return Described(summary, listOfNotNull(row.new["notes"]?.let { FieldChangeDto("Asked for", null, excerpt(it)) }))
    }

    // What changed in a clip's spec, field by field: its pieces as times, its texts as they are, the rest by name only
    private fun specChanges(old: Map<*, *>?, new: Map<*, *>?): List<FieldChangeDto> {
        fun pieces(spec: Map<*, *>?) = (spec?.get("pieces") as? List<*>)?.joinToString(", ") {
            val piece = it as Map<*, *>
            "${clipTime((piece["start"] as Number).toDouble())}-${clipTime((piece["end"] as Number).toDouble())}"
        }
        fun shown(key: String, spec: Map<*, *>?): String? = when (key) {
            "pieces" -> pieces(spec)
            "formats" -> (spec?.get(key) as? List<*>)?.joinToString(" and ")
            "sticker" -> (spec?.get(key) as? Map<*, *>)?.get("text")?.toString()
            "who", "fixes" -> null
            else -> spec?.get(key)?.toString()
        }
        return CLIP_SPEC_COLUMNS.filter { (key, _) -> old?.get(key) != new?.get(key) }
            .map { (key, label) -> FieldChangeDto(label, shown(key, old), shown(key, new)) }
    }

    // Who a person said sits in a seat of a video's camera angle, or took off it
    private fun seats(row: AuditRow): Described {
        val media = (row.new["media_name"] ?: row.old["media_name"]).toString()
        val before = seatedBy(row.old)
        val after = seatedBy(row.new)
        val set = after.filter { (seat, person) -> before[seat] != person }
        val cleared = before.keys - after.keys
        return when {
            set.size == 1 && cleared.isEmpty() -> set.entries.single().let { (seat, person) ->
                Described("Said ${people[person] ?: "someone deleted since"} sits in $seat of $media")
            }
            cleared.size == 1 && set.isEmpty() -> Described("Took the person off ${cleared.single()} of $media")
            else -> Described("Said who sits where in $media")
        }
    }

    // An event of the organisation's, by its title: added by the team, hidden or shown, picked, or changed
    private fun event(row: AuditRow, subject: String): Described {
        val title = "\"${row.new["title"] ?: row.old["title"]}\""
        moved(row, subject, "the event $title")?.let { return it }
        val diff = row.diff()
        val hidden = diff["hidden_at"]
        val promoted = diff["promoted_at"]
        return when {
            row.operation == "INSERT" -> Described("Added the event $title", fields(diff, EVENT_COLUMNS))
            row.operation == "DELETE" -> Described("Deleted the event $title for good")
            hidden != null -> Described(if (hidden.to != null) "Hid the event $title" else "Showed the event $title again")
            promoted != null -> Described(if (promoted.to != null) "Made the event $title one of Ogrodje's picks" else "Took the event $title off Ogrodje's picks")
            else -> Described("Changed the event $title", fields(diff, EVENT_COLUMNS))
        }
    }

    // A row moved from one organisation to another, as merging them does (OrganisationMerges), told on each
    private fun moved(row: AuditRow, subject: String, what: String): Described? {
        if (row.operation != "UPDATE") return null
        val (old, new) = row.old["organisation_id"]?.toString() to row.new["organisation_id"]?.toString()
        if (old == null || new == null || old == new) return null
        fun name(id: String) = organisations[id] ?: "an organisation deleted since"
        return Described(when (subject) {
            old -> "Moved $what to ${name(new)}"
            new -> "Moved $what here from ${name(old)}"
            else -> "Moved $what from ${name(old)} to ${name(new)}"
        })
    }

    private fun organisation(row: AuditRow) =
        organisations[(row.new["organisation_id"] ?: row.old["organisation_id"]).toString()] ?: "an organisation deleted since"

    // Someone working at an organisation, told on their page as where, and on the organisation's as who
    private fun work(row: AuditRow, subject: String): Described {
        val person = people[(row.new["person_id"] ?: row.old["person_id"]).toString()] ?: "someone deleted since"
        val organisation = organisation(row)
        val onOrganisation = (row.new["organisation_id"] ?: row.old["organisation_id"]).toString() == subject
        moved(row, subject, if (row.new["person_id"].toString() == subject) "their work" else "$person's work")?.let { return it }
        return when (row.operation) {
            "INSERT" -> Described(
                if (onOrganisation) "Added $person, who works there" else "Added that they work at $organisation",
                fields(row.diff(), WORK_COLUMNS),
            )
            "DELETE" -> Described(if (onOrganisation) "Removed $person, who worked there" else "Removed their work at $organisation")
            else -> Described(
                if (onOrganisation) "Changed $person's work there" else "Changed their work at $organisation",
                fields(row.diff(), WORK_COLUMNS),
            )
        }
    }

    // An organisation that supported an episode, told on the episode's page as who, and on the organisation's as which
    private fun support(row: AuditRow, subject: String): Described {
        val episode = (row.new["episode_id"] ?: row.old["episode_id"]).toString()
        moved(row, subject, if (episode == subject) "its supporter" else "its support of ${episodes[episode] ?: "an episode deleted since"}")?.let { return it }
        val onOrganisation = (row.new["organisation_id"] ?: row.old["organisation_id"]).toString() == subject
        val what = if (onOrganisation) episodes[(row.new["episode_id"] ?: row.old["episode_id"]).toString()] ?: "an episode deleted since"
        else organisation(row)
        return when {
            row.operation == "DELETE" && onOrganisation -> Described("Removed it as a supporter of $what")
            row.operation == "DELETE" -> Described("Removed $what as a supporter")
            onOrganisation -> Described("Added it as a supporter of $what")
            else -> Described("Added $what as a supporter")
        }
    }

    // An account linked to a person or unlinked from them, by its username or email
    private fun account(row: AuditRow): Described {
        val account = (row.new["username"] ?: row.new["email"] ?: row.old["username"] ?: row.old["email"])?.toString() ?: "An account"
        val to = row.new["person_id"]?.let { people[it.toString()] ?: "someone deleted since" }
        val from = row.old["person_id"]?.let { people[it.toString()] ?: "someone deleted since" }
        return when {
            to != null -> Described("Linked $account to $to" + if (row.new["linked_how"] == "EMAIL") " (by email)" else "")
            from != null -> Described("Unlinked $account from $from")
            else -> Described("Changed the account $account")
        }
    }

    // A video or audio file, by its name: the full ones are the episode's only one of their kind, bonuses one of several
    private fun media(row: AuditRow): Described {
        fun kind(values: Map<String, Any?>) = values["kind"]?.toString()?.let { runCatching { MediaKind.valueOf(it) }.getOrNull() }
        fun what(kind: MediaKind?) = when {
            kind == null -> "a file"
            kind.full -> "the ${kind.label}"
            else -> "a ${kind.label}"
        }
        val name = (row.new["name"] ?: row.old["name"])?.toString()
        // Fetched by MetaOS, from where it was (MediaImports)
        val fetchedFrom = row.new["fetched_from"]?.toString()?.let { runCatching { VideoSourceKind.valueOf(it) }.getOrNull() }
        return when (row.operation) {
            "INSERT" if fetchedFrom != null -> Described("Fetched ${what(kind(row.new))} from ${fetchedFrom.label}: $name")
            "INSERT" -> Described((if (kind(row.new)?.full == true) "Uploaded " else "Added ") + "${what(kind(row.new))}: $name")
            "DELETE" -> Described("Removed ${what(kind(row.old))}: $name")
            // In words that say it all, as the front-end's activity shows fields only for the episode's own changes
            else -> {
                val diff = row.diff()
                val kindChange = diff["kind"]
                val titleChange = diff["title"]
                val fields = listOfNotNull(
                    kindChange?.let { FieldChangeDto("Kind", kind(row.old)?.label, kind(row.new)?.label) },
                    titleChange?.let { FieldChangeDto("Title", it.from?.toString(), it.to?.toString()) },
                )
                val summary = when {
                    kindChange != null && titleChange == null -> "Made $name ${what(kind(row.new))}"
                    titleChange != null && kindChange == null && titleChange.to != null ->
                        "Titled ${what(kind(row.new))} $name: ${titleChange.to}"
                    titleChange != null && kindChange == null -> "Took the title off ${what(kind(row.new))} $name"
                    else -> "Changed ${what(kind(row.old))}: $name"
                }
                Described(summary, fields)
            }
        }
    }

    // A transcript of one of the episode's files (Transcription.kt), by the file's name: made, made again, or named
    // One of the channel's videos, by its title: sent there by MetaOS, changed, or said to be this episode's or not
    private fun youtubeVideo(row: AuditRow, subject: String): Described {
        val title = "\"${row.new["title"] ?: row.old["title"]}\""
        val diff = row.diff()
        return when {
            row.operation == "INSERT" && row.new["media_id"] != null ->
                Described("Sent $title to YouTube, as a private video", listOf(FieldChangeDto("Video", null, row.new["video_id"]?.toString()?.let(::youtubeUrl))))
            row.operation == "INSERT" -> Described("Added the YouTube video $title")
            row.operation == "DELETE" -> Described("Removed the YouTube video $title from MetaOS")
            "episode_id" in diff ->
                Described(if (row.new["episode_id"]?.toString() == subject) "Said the YouTube video $title is this episode's" else "Said the YouTube video $title isn't this episode's")
            else -> Described(
                "Changed the YouTube video $title",
                listOfNotNull(
                    diff["title"]?.let { FieldChangeDto("Title", it.from?.toString(), it.to?.toString()) },
                    diff["description"]?.let { FieldChangeDto("Description", excerpt(it.from), excerpt(it.to)) },
                    diff["tags"]?.let { FieldChangeDto("Tags", (it.from as? List<*>)?.joinToString(), (it.to as? List<*>)?.joinToString()) },
                ),
            )
        }
    }

    private fun transcript(row: AuditRow): Described {
        val name = (row.new["media_name"] ?: row.old["media_name"])?.toString()
        return when (row.operation) {
            "INSERT" -> Described("Transcribed $name")
            "DELETE" -> Described("Removed the transcript of $name")
            else -> row.diff()["speakers"]?.let { speakersNamed(name, it) } ?: Described("Changed the transcript of $name")
        }
    }

    // A stretch of a transcript corrected, or a correction undone (TranscriptEdits.kt): Corrected the transcript of S05E13.mp3 at 0:06:09
    private fun transcriptEdit(row: AuditRow): Described {
        val values = row.new.ifEmpty { row.old }
        val where = "the transcript of ${values["media_name"]} at ${(values["segment_start"] as? Number)?.let { timestamp(it.toDouble()) }}"
        // An undone one is told as what undoing it did: the text and speaker it had before
        val undone = row.operation == "UPDATE" && row.new["undone_at"] != null && row.old["undone_at"] == null
        val (oldText, newText) = values["old_text"]?.toString() to values["new_text"]?.toString()
        val (oldSpeaker, newSpeaker) = values["old_speaker"]?.toString() to values["new_speaker"]?.toString()
        val (fromText, toText) = if (undone) newText to oldText else oldText to newText
        val (fromSpeaker, toSpeaker) = if (undone) newSpeaker to oldSpeaker else oldSpeaker to newSpeaker
        val fields = listOfNotNull(
            if (fromText != toText) FieldChangeDto("Text", fromText, toText) else null,
            if (fromSpeaker != toSpeaker) FieldChangeDto("Speaker", fromSpeaker?.let(::speakerTitle), toSpeaker?.let(::speakerTitle)) else null,
        )
        return when {
            row.operation == "DELETE" -> Described("Removed a correction to $where")
            undone -> Described("Undid a correction to $where", fields)
            row.operation == "UPDATE" -> Described("Changed a correction to $where")
            oldText != newText -> Described("Corrected $where", fields)
            else -> Described("Moved a line of $where to ${newSpeaker?.let(::speakerTitle)}", fields)
        }
    }

    // Its speakers as the audit log has them: by label, their names
    private fun speakerNames(value: Any?): Map<String, String?> = (value as? List<*>).orEmpty()
        .mapNotNull { it as? Map<*, *> }
        .mapNotNull { speaker -> speaker["label"]?.toString()?.let { it to speaker["name"]?.toString() } }
        .toMap()

    // One speaker named, renamed or cleared, as name_transcript_speaker does it: Named Speaker 2 in S04E11.mp3: Miha
    private fun speakersNamed(name: String?, change: ColumnChange): Described {
        val before = speakerNames(change.from)
        val after = speakerNames(change.to)
        val changed = (before.keys + after.keys).filter { before[it] != after[it] }
        val fields = changed.map { FieldChangeDto(speakerTitle(it), before[it], after[it]) }
        val label = changed.singleOrNull() ?: return Described("Named the speakers in the transcript of $name", fields)
        val speaker = speakerTitle(label)
        return when (val to = after[label]) {
            null -> Described("Took the name off $speaker in $name", fields)
            else -> Described("Named $speaker in $name: $to", fields)
        }
    }

    // A post that promotes the episode (Distributions.kt), by where it is; its links' changes are the episode's
    private fun distribution(row: AuditRow): Described {
        fun channel(values: Map<String, Any?>) =
            values["channel"]?.toString()?.let { runCatching { Channel.valueOf(it).label }.getOrNull() } ?: "a channel"
        val on = channel(row.new.ifEmpty { row.old })
        val url = (row.new["url"] ?: row.old["url"])?.toString()
        val diff = row.diff()
        val deletedAt = diff["deleted_at"]
        val fields = DISTRIBUTION_COLUMNS.filterKeys { it in diff }.map { (column, label) ->
            val change = diff.getValue(column)
            if (column == "channel") FieldChangeDto(label, row.old["channel"]?.let { channel(row.old) }, channel(row.new))
            else FieldChangeDto(label, change.from?.toString(), change.to?.toString())
        }
        return when {
            row.operation == "INSERT" -> Described("Shared it on $on", listOf(FieldChangeDto("Post", null, url)))
            row.operation == "DELETE" -> Described("Removed a post on $on for good")
            deletedAt != null -> Described(if (deletedAt.to != null) "Removed a post on $on" else "Restored a post on $on")
            else -> Described("Changed a post on $on", fields)
        }
    }

    // A comment in the discussion, with the start of what it said; comments are long, so an edit doesn't show the text
    private fun comment(row: AuditRow): Described {
        val deletedAt = row.diff()["deleted_at"]
        return when {
            row.operation == "INSERT" -> Described("Commented", listOf(FieldChangeDto("Comment", null, excerpt(row.new["body"]))))
            row.operation == "DELETE" -> Described("Deleted a comment for good")
            deletedAt != null -> Described(if (deletedAt.to != null) "Deleted a comment" else "Restored a comment")
            else -> Described("Edited a comment")
        }
    }

    // A vote on an idea (Votes.kt), whose voter is the change's actor: cast, changed or taken back
    private fun vote(row: AuditRow): Described {
        fun way(values: Map<String, Any?>) = if (values["value"]?.toString()?.toIntOrNull() == -1) "down" else "up"
        return when (row.operation) {
            "INSERT" -> Described("Voted ${way(row.new)}")
            "DELETE" -> Described("Took back a vote ${way(row.old)}")
            else -> Described("Changed a vote to ${way(row.new)}")
        }
    }

    // A writer's post (Posts.kt), by its title: published, changed, taken off, hidden by staff, deleted
    private fun post(row: AuditRow): Described {
        val title = (row.new["title"] ?: row.old["title"])?.toString()?.let { "\"$it\"" } ?: "a post"
        val diff = row.diff()
        val change = { what: String -> diff[what] }
        return when {
            row.operation == "INSERT" -> Described("Started a post")
            row.operation == "DELETE" -> Described("Deleted the post $title for good")
            change("deleted_at") != null ->
                Described(if (change("deleted_at")?.to != null) "Deleted the post $title" else "Restored the post $title")
            change("hidden_at") != null -> if (change("hidden_at")?.to != null) {
                Described("Hid the post $title", listOf(FieldChangeDto("Why", null, row.new["hidden_reason"]?.toString())))
            } else Described("Showed the post $title again")
            change("first_published_at") != null -> Described("Published the post $title")
            change("published_at")?.to != null -> Described("Published the post $title again", fields(diff, POST_COLUMNS))
            change("published_at") != null -> Described("Unpublished the post $title")
            change("archived_at") != null ->
                Described(if (change("archived_at")?.to != null) "Archived the post $title" else "Took the post $title out of the archive")
            else -> Described("Updated the post $title", fields(diff, POST_COLUMNS))
        }
    }

    // The episode or the session itself; soft deletes set deleted_at
    private fun change(row: AuditRow, what: String, columns: Map<String, String>): Described {
        val diff = row.diff()
        val deletedAt = diff["deleted_at"]
        return when {
            row.operation == "INSERT" -> Described("Created the $what", fields(diff, columns))
            row.operation == "DELETE" -> Described("Deleted the $what for good")
            deletedAt != null -> Described(if (deletedAt.to != null) "Deleted the $what" else "Restored the $what")
            diff["cancelled_at"] != null -> Described(
                if (diff.getValue("cancelled_at").to != null) "Cancelled the $what" else "Reinstated the $what",
                fields(diff, columns),
            )
            diff["archived_at"] != null -> Described(
                if (diff.getValue("archived_at").to != null) "Archived the $what" else "Brought the $what back from the archive",
                fields(diff, columns),
            )
            else -> Described("Changed the $what", fields(diff, columns))
        }
    }

    private fun fields(diff: Map<String, ColumnChange>, columns: Map<String, String>): List<FieldChangeDto> =
        columns.filterKeys { it in diff }.map { (column, label) ->
            val change = diff.getValue(column)
            if (column in LONG_COLUMNS) FieldChangeDto(label, null, null)
            else FieldChangeDto(label, value(column, change.from), value(column, change.to))
        }

    private fun value(column: String, value: Any?): String? = when {
        value == null -> null
        column == "status" -> value.toString().lowercase().replace('_', ' ')
        column == "show_id" -> shows[value.toString()] ?: "a show deleted since"
        column == "session_id" -> sessions[value.toString()] ?: "a session deleted since"
        column == "recommended_by" || column == "contact_person_id" -> people[value.toString()] ?: "someone deleted since"
        column == "tier" -> value.toString().lowercase()
        column == "region" -> runCatching { Region.valueOf(value.toString()).label }.getOrDefault(value.toString())
        column == "organisation_id" -> organisations[value.toString()] ?: "an organisation deleted since"
        column == "starts_at" || column == "ends_at" ->
            runCatching { EVENT_TIME.format(OffsetDateTime.parse(value.toString()).atZoneSameInstant(LJUBLJANA)) }.getOrDefault(value.toString())
        column in IMAGE_COLUMNS -> images[value.toString()] ?: "a picture"
        column in DATE_COLUMNS -> runCatching { DATE.format(LocalDate.parse(value.toString())) }.getOrDefault(value.toString())
        else -> value.toString()
    }

    // An episode moving in or out of the session whose history this is
    private fun inSession(row: AuditRow, session: String): Described {
        val episode = (row.new["code"] ?: row.old["code"])?.toString() ?: "\"${row.new["title"] ?: row.old["title"]}\""
        return Described(if (row.new["session_id"]?.toString() == session) "Added $episode to the session" else "Took $episode out of the session")
    }

    private fun role(row: AuditRow): Described {
        val person = people[(row.new["person_id"] ?: row.old["person_id"]).toString()] ?: "someone deleted since"
        // CO_HOST -> co-host, as the front-end has it
        fun role(values: Map<String, Any?>) = values["role"]?.toString()?.lowercase()?.replace('_', '-')
        return when (row.operation) {
            "INSERT" -> Described("Added $person as ${role(row.new)}")
            "DELETE" -> Described("Removed $person as ${role(row.old)}")
            else -> Described("Changed $person's role", listOf(FieldChangeDto("Role", role(row.old), role(row.new))))
        }
    }

    // A Dropbox folder's link changes only to get a link to it
    private fun folder(row: AuditRow, service: String): Described = when {
        row.operation == "INSERT" -> Described("Linked the $service folder ${row.new["path"]}")
        row.operation == "DELETE" -> Described("Unlinked the $service folder ${row.old["path"]}")
        row.old["path"] == row.new["path"] -> Described("Made a link to the $service folder ${row.new["path"]}")
        else -> Described("Moved a $service folder", listOf(FieldChangeDto("Path", row.old["path"]?.toString(), row.new["path"]?.toString())))
    }
}
