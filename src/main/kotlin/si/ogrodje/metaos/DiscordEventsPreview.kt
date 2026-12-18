package si.ogrodje.metaos

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import java.security.MessageDigest
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.HexFormat
import java.util.UUID

private val snowflake = Regex("[0-9]{17,20}")
private fun String.sha256(): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(toByteArray(Charsets.UTF_8)))

/** An organiser has a thread of its own in the preview from this many of its events in the week */
internal const val PREVIEW_THREAD_MINIMUM = 4

/**
 * An organiser's thread in a channel: the message it was made from, which is also its ID, and the week whose programme
 * is in it, as its messages there, in order, and their hash, null while they're being written
 */
internal data class PreviewThread(
    val starter: String, val week: LocalDate? = null, val messages: List<String> = emptyList(), val hash: String? = null,
)

internal interface PreviewThreadStore {
    fun find(channel: String, organiser: UUID): PreviewThread?
    fun rememberStarter(channel: String, organiser: UUID, starter: String): PreviewThread
    fun rememberProgramme(channel: String, organiser: UUID, starter: String, week: LocalDate, messages: List<String>, hash: String?)
    /** Its thread is gone for good, as the message it was made from was deleted: the next run makes another */
    fun forget(channel: String, organiser: UUID, starter: String)
}

@Component
internal class JdbcPreviewThreadStore(private val db: JdbcTemplate) : PreviewThreadStore {
    override fun find(channel: String, organiser: UUID): PreviewThread? = db.query(
        "SELECT starter_id, programme_week, programme_messages, programme_hash FROM discord_preview_threads " +
            "WHERE channel_id = ? AND organisation_id = ?",
        { rs, _ ->
            PreviewThread(
                rs.getString(1), rs.getObject(2, LocalDate::class.java),
                rs.getString(3).split(',').filter(String::isNotEmpty), rs.getString(4),
            )
        },
        channel, organiser,
    ).singleOrNull()

    override fun rememberStarter(channel: String, organiser: UUID, starter: String): PreviewThread {
        db.update(
            "INSERT INTO discord_preview_threads (channel_id, organisation_id, starter_id) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
            channel, organiser, starter,
        )
        return checkNotNull(find(channel, organiser))
    }

    override fun rememberProgramme(
        channel: String, organiser: UUID, starter: String, week: LocalDate, messages: List<String>, hash: String?,
    ) {
        db.update(
            "UPDATE discord_preview_threads SET programme_week = ?, programme_messages = ?, programme_hash = ? " +
                "WHERE channel_id = ? AND organisation_id = ? AND starter_id = ?",
            week, messages.joinToString(","), hash, channel, organiser, starter,
        )
    }

    override fun forget(channel: String, organiser: UUID, starter: String) {
        db.update(
            "DELETE FROM discord_preview_threads WHERE channel_id = ? AND organisation_id = ? AND starter_id = ?",
            channel, organiser, starter,
        )
    }
}

/** Discord refused, didn't answer or didn't say it took it: a delivery the preview can't count on */
internal open class DiscordPreviewFailure(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** The message a thread was made from is gone, and its thread with it: it starts over */
internal class PreviewStarterGone(message: String, cause: Throwable? = null) : DiscordPreviewFailure(message, cause)

internal interface PreviewDiscord {
    fun post(channel: String, content: String, key: String): String
    /** Changes a message of Iva's; false when it isn't there any more */
    fun edit(channel: String, message: String, content: String): Boolean
    fun delete(channel: String, message: String)
    fun ensureThread(channel: String, starter: String, name: String)
    /** Whether only those let in see the channel: its @everyone may not view it */
    fun isPrivate(channel: String): Boolean
}

private const val VIEW_CHANNEL = 1L shl 10

/** The preview's posts and threads as Iva, through its [DiscordApi], which keeps Discord's rate limits */
internal class IvaPreviewDiscord(private val api: DiscordApi) : PreviewDiscord {
    private val noMentions = mapOf("parse" to emptyList<String>())

    override fun isPrivate(channel: String): Boolean {
        val found = asked { api.get("/channels/$channel") }
        // A guild's @everyone role has the guild's own ID
        val everyone = found.path("guild_id").asString("")
        return everyone.isNotEmpty() && found.path("permission_overwrites").any {
            it.path("id").asString("") == everyone &&
                ((it.path("deny").asString("0").toLongOrNull() ?: 0L) and VIEW_CHANNEL) != 0L
        }
    }

    override fun post(channel: String, content: String, key: String): String {
        val sent = asked {
            api.send(channel, mapOf(
                "content" to content, "allowed_mentions" to noMentions,
                // Discord deduplicates messages by nonce for a short window.
                "nonce" to "$channel:$key".sha256().take(25), "enforce_nonce" to true,
            ))
        }
        return sent.path("id").asString("").takeIf(snowflake::matches)
            ?: throw DiscordPreviewFailure("Discord did not confirm the preview message")
    }

    override fun edit(channel: String, message: String, content: String): Boolean = try {
        asked { api.patch("/channels/$channel/messages/$message", mapOf("content" to content, "allowed_mentions" to noMentions)) }
        true
    } catch (e: DiscordPreviewFailure) {
        if ((e.cause as? DiscordRefused)?.status == 404) false else throw e
    }

    override fun delete(channel: String, message: String) {
        try {
            api.delete("/channels/$channel/messages/$message")
        } catch (e: DiscordRefused) {
            if (e.status != 404) throw DiscordPreviewFailure(e.message.orEmpty(), e)
        } catch (e: DiscordUnavailable) {
            throw DiscordPreviewFailure(e.message.orEmpty())
        } catch (e: DiscordRateLimited) {
            throw DiscordPreviewFailure(e.message.orEmpty())
        }
    }

    override fun ensureThread(channel: String, starter: String, name: String) {
        var thread = channel(starter) ?: run {
            // Thread ID equals starter ID; a second creation attempt cannot create a duplicate thread.
            val created = try {
                asked {
                    api.post("/channels/$channel/messages/$starter/threads", mapOf("name" to name.take(100), "auto_archive_duration" to 10080))
                }
            } catch (e: DiscordPreviewFailure) {
                // Unknown Message: whoever deleted the starter took its thread with it
                if ((e.cause as? DiscordRefused)?.code == 10008) throw PreviewStarterGone("Discord preview thread's starter is gone", e)
                null
            }
            // A concurrent attempt or an unconfirmed earlier request may already have made the thread.
            created?.takeIf { it.path("id").asString("") == starter } ?: channel(starter)
        }
        if (thread == null || thread.path("parent_id").asString("") != channel || thread.path("type").asInt(0) != 11 ||
            thread.path("thread_metadata").path("locked").asBoolean(false)
        ) throw DiscordPreviewFailure("Discord preview thread is unavailable")
        // A week without a new programme archives it (auto_archive_duration); one that isn't locked opens again
        if (thread.path("thread_metadata").path("archived").asBoolean(false)) {
            thread = asked { api.patch("/channels/$starter", mapOf("archived" to false)) }
            if (thread.path("thread_metadata").path("archived").asBoolean(false)) {
                throw DiscordPreviewFailure("Discord preview thread stays archived")
            }
        }
    }

    /** A channel or thread, or null where Discord hasn't got it */
    private fun channel(id: String): JsonNode? = try {
        asked { api.get("/channels/$id") }
    } catch (e: DiscordPreviewFailure) {
        if ((e.cause as? DiscordRefused)?.status == 404) null else throw e
    }

    private fun <T> asked(call: () -> T?): T = try {
        call() ?: throw DiscordPreviewFailure("Discord answered with nothing")
    } catch (e: DiscordRefused) {
        throw DiscordPreviewFailure(e.message.orEmpty(), e)
    } catch (e: DiscordUnavailable) {
        throw DiscordPreviewFailure(e.message.orEmpty())
    } catch (e: DiscordRateLimited) {
        throw DiscordPreviewFailure(e.message.orEmpty())
    }
}

/** The message an organiser's thread is made from, in the channel, once */
internal fun threadStarter(organiser: String) =
    "**Program: ${organiser.previewText(160)}**\n" +
        "V niti je njihov tedenski program, kadar je njihovih dogodkov v tednu vsaj $PREVIEW_THREAD_MINIMUM."

private val shortDay = DateTimeFormatter.ofPattern("d.M.")
private val clock = DateTimeFormatter.ofPattern("HH:mm")

/**
 * An organiser's week in its thread, as a programme reads: the week and how many, then by day, by when and where, a
 * line for those that start together at the same place with its events under it, without the organiser, whose thread it
 * is; a week with none left says so
 */
internal fun threadProgramme(monday: LocalDate, programme: List<Event>): List<String> {
    val events = weekEvents(monday, programme)
    val week = "**Teden ${monday.format(shortDay)}–${monday.plusDays(6).format(shortDay)}**"
    val headline = if (events.isEmpty()) "$week · ta teden nimajo več dogodkov" else "$week · ${dogodki(events.size)}"
    val days = events.groupBy { event ->
        val day = event.startsAt.atZoneSameInstant(LJUBLJANA).toLocalDate()
        if (day < monday) "Še traja" else previewDay(day)
    }.map { (day, those) ->
        day to those.groupBy { programmeSlot(it, monday) }.map { (slot, at) ->
            listOf(slot) + at.map { event ->
                val star = if (event.promotedAt != null) "🌟 " else ""
                "- $star[${event.title.previewText(240)}](<${previewLink(event)}>)"
            }
        }
    }
    return packed(headline, days)
}

/** When and where, e.g. **16:00–18:00** · Tehnološki park Ljubljana, Tehnološki park 19, Ljubljana */
private fun programmeSlot(event: Event, monday: LocalDate): String {
    val start = event.startsAt.atZoneSameInstant(LJUBLJANA)
    val end = event.endsAt?.atZoneSameInstant(LJUBLJANA)
    val time = when {
        start.toLocalDate() < monday -> end?.let { "do ${it.format(shortDay)}" }
        !event.hasStartTime -> null
        end != null && event.hasEndTime && end.toLocalDate() == start.toLocalDate() && end.isAfter(start) ->
            "${start.format(clock)}–${end.format(clock)}"
        else -> start.format(clock)
    }
    val place = event.place()
    val where = when {
        event.region() == Region.ONLINE || (place?.address == null && place?.name?.let(::isOnline) == true) -> "Na spletu"
        else -> listOfNotNull(place?.name, place?.address).distinct().joinToString(", ").ifBlank { null }?.previewText(200)
    }
    return listOfNotNull(time?.let { "**$it**" }, where).joinToString(" · ").ifEmpty { "Kraj ni naveden" }
}

/**
 * Messages of at most [limit] characters, a day's events kept together where they fit; one that goes on in the next
 * message says its day again, and its when and where too where it's cut between them
 */
private fun packed(headline: String, days: List<Pair<String, List<List<String>>>>, limit: Int = 2000): List<String> {
    val posts = mutableListOf<String>()
    var post = headline
    var postDay: String? = null
    fun add(text: String): Boolean {
        val next = if (post.isEmpty()) text else "$post\n$text"
        if (next.length > limit) return false
        post = next
        return true
    }
    fun flush() {
        if (post.isNotEmpty()) posts += post
        post = ""
        postDay = null
    }
    for ((day, slots) in days) for (slot in slots) {
        fun heading() = if (post.isEmpty()) "## $day\n" else if (postDay == day) "" else "\n## $day\n"
        if (add(heading() + slot.joinToString("\n"))) {
            postDay = day
            continue
        }
        // Whole in a message of its own, unless there'd be nothing but the headline before it
        val alone = "## $day\n" + slot.joinToString("\n")
        if (post != headline && alone.length <= limit) {
            flush()
            add(alone)
            postDay = day
            continue
        }
        // As far as it goes, then on in the next message
        if (!add(heading() + slot.first())) {
            flush()
            add("## $day\n${slot.first()}")
        }
        postDay = day
        for (line in slot.drop(1)) if (!add(line)) {
            flush()
            add("## $day\n${slot.first()}\n$line")
            postDay = day
        }
    }
    flush()
    return posts
}

internal fun publishGroupedPreview(
    monday: LocalDate, events: List<Event>, channel: String, optedIn: Set<UUID>, minimum: Int,
    runId: String, store: PreviewThreadStore, discord: PreviewDiscord,
) {
    val log = LoggerFactory.getLogger(DiscordEventsPreview::class.java)
    // A test's sample: never in a channel everyone sees, such as the live one, where the weekly post is
    check(discord.isPrivate(channel)) { "The Discord preview's channel is one everyone sees; it's for a private test channel" }
    val week = weekEvents(monday, events)
    val routed = mutableMapOf<UUID, String>()
    for (id in optedIn) {
        val programme = week.filter { it.organisation.id == id }
        val organiser = programme.firstOrNull()?.organisation?.name.orEmpty()
        // One whose programme is in its thread this week keeps it there for the week, so it doesn't come and go
        val known = store.find(channel, id)
        if (programme.size < minimum && !(known?.week == monday && known.messages.isNotEmpty())) continue
        try {
            var state = known
            for (attempt in 1..2) {
                val thread = state ?: store.rememberStarter(channel, id, discord.post(channel, threadStarter(organiser), "starter:$id:$attempt"))
                check(snowflake.matches(thread.starter)) { "Invalid stored Discord starter ID" }
                try {
                    discord.ensureThread(channel, thread.starter, organiser.replace(Regex("\\s+"), " ").trim().ifBlank { "Dogodki" })
                    state = thread
                    break
                } catch (e: PreviewStarterGone) {
                    // Someone deleted the message it was made from: another one, once, while it has events
                    log.info("Discord preview thread {} of organiser {} is gone; starting it again", thread.starter, id)
                    store.forget(channel, id, thread.starter)
                    if (attempt == 2 || programme.isEmpty()) throw e
                    state = null
                }
            }
            writeProgramme(monday, programme, checkNotNull(state), channel, id, runId, store, discord)
            if (programme.isNotEmpty()) routed[id] = state.starter
        } catch (e: DiscordPreviewFailure) {
            // Never replace event links with a thread shortcut when delivery was not confirmed.
            log.warn("Discord thread delivery failed for organiser {}; keeping events in the preview: {}", id, e.message)
        }
    }
    for ((index, post) in previewMessages(monday, events, routed).withIndex()) {
        discord.post(channel, post.content, "preview:$runId:$index")
    }
}

/**
 * The week's programme in its thread: a new week's as new messages, under the weeks before; a change to this week's
 * edits its messages where they are, posts any more it needs after them and deletes what's left over, so the thread has
 * each week once, as it is now. A message someone deleted is posted again, with those after it, to keep them in order.
 * What's done is remembered as it's done, so a run cut short goes on from there.
 */
private fun writeProgramme(
    monday: LocalDate, programme: List<Event>, thread: PreviewThread, channel: String, organiser: UUID, runId: String,
    store: PreviewThreadStore, discord: PreviewDiscord,
) {
    val posts = threadProgramme(monday, programme)
    val hash = posts.joinToString("\u0000").sha256()
    if (thread.week == monday && thread.hash == hash) return
    val log = LoggerFactory.getLogger(DiscordEventsPreview::class.java)
    var old = if (thread.week == monday) thread.messages else emptyList()
    val written = mutableListOf<String>()
    fun remember(done: String?) = store.rememberProgramme(channel, organiser, thread.starter, monday, written + old, done)
    fun discard(messages: List<String>) = messages.forEach { message ->
        try {
            discord.delete(thread.starter, message)
        } catch (e: DiscordPreviewFailure) {
            log.warn("Could not delete Discord preview message {} of organiser {}: {}", message, organiser, e.message)
        }
    }
    for ((index, post) in posts.withIndex()) {
        val existing = old.firstOrNull()
        old = old.drop(1)
        if (existing != null && discord.edit(thread.starter, existing, post)) {
            written += existing
        } else {
            if (existing != null) {
                // It was deleted: those after it would now be above the rest, so they go, and the rest is posted anew
                discard(old)
                old = emptyList()
            }
            written += discord.post(thread.starter, post, "$hash:$index:$runId")
        }
        remember(null)
    }
    discard(old)
    old = emptyList()
    remember(hash)
}

/**
 * The events digest's daily sample as Iva, in the test channel rather than through its webhook (DEPLOY.md, Weekly
 * Discord event digest): an organiser opted in with [PREVIEW_THREAD_MINIMUM] or more events that week gets a thread of
 * its own there, with its programme of the week, kept as it is, which the sample links to with a count a day, so it
 * isn't half the list. Off without Iva or the channel; then the sample goes to the test webhook, as before. The weekly
 * post stays the live channel's webhook.
 */
@Component
class DiscordEventsPreview internal constructor(
    private val events: Events, private val api: DiscordApi, private val threads: PreviewThreadStore,
    @Value("\${metaos.discord.events-preview-channel:}") private val channel: String,
    @Value("\${metaos.discord.events-preview-organisers:}") private val organisers: String,
) {
    val enabled: Boolean get() = api.enabled && channel.isNotBlank()

    fun publish(monday: LocalDate, runId: String): Boolean {
        if (!enabled) return false
        require(snowflake.matches(channel)) { "Configure the Discord preview's test channel ID" }
        val optedIn = organisers.split(',').map(String::trim).filter(String::isNotEmpty).map {
            try {
                UUID.fromString(it)
            } catch (_: IllegalArgumentException) {
                error("Configure the Discord preview with valid organisation UUIDs")
            }
        }.toSet()
        val upcoming = events.upcoming(monday.atStartOfDay(LJUBLJANA).toInstant())
        publishGroupedPreview(monday, upcoming, channel, optedIn, PREVIEW_THREAD_MINIMUM, runId, threads, IvaPreviewDiscord(api))
        return true
    }
}
