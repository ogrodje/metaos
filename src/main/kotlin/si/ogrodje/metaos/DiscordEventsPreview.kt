package si.ogrodje.metaos

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import java.security.MessageDigest
import java.time.LocalDate
import java.util.HexFormat
import java.util.UUID

private val snowflake = Regex("[0-9]{17,20}")
private fun String.sha256(): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(toByteArray(Charsets.UTF_8)))

/** An organiser has a thread of its own in the preview from this many of its events in the week */
internal const val PREVIEW_THREAD_MINIMUM = 4

internal fun busyPreviewOrganisers(
    events: List<Event>, optedIn: Set<UUID>, minimum: Int,
): Map<UUID, List<Event>> = events.mapNotNull { event ->
    event.organisation.id?.takeIf { it in optedIn }?.let { it to event }
}.groupBy({ it.first }, { it.second }).filterValues { it.size >= minimum }

internal data class PreviewThread(val starter: String, val lastProgram: String?)
internal interface PreviewThreadStore {
    fun find(channel: String, organiser: UUID): PreviewThread?
    fun rememberStarter(channel: String, organiser: UUID, starter: String): PreviewThread
    fun rememberProgram(channel: String, organiser: UUID, starter: String, hash: String)
}

@Component
internal class JdbcPreviewThreadStore(private val db: JdbcTemplate) : PreviewThreadStore {
    override fun find(channel: String, organiser: UUID): PreviewThread? = db.query(
        "SELECT starter_id, last_program_hash FROM discord_preview_threads WHERE channel_id = ? AND organisation_id = ?",
        { rs, _ -> PreviewThread(rs.getString(1), rs.getString(2)) }, channel, organiser,
    ).singleOrNull()

    override fun rememberStarter(channel: String, organiser: UUID, starter: String): PreviewThread {
        db.update(
            "INSERT INTO discord_preview_threads (channel_id, organisation_id, starter_id) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
            channel, organiser, starter,
        )
        return checkNotNull(find(channel, organiser))
    }

    override fun rememberProgram(channel: String, organiser: UUID, starter: String, hash: String) {
        db.update(
            "UPDATE discord_preview_threads SET last_program_hash = ? WHERE channel_id = ? AND organisation_id = ? AND starter_id = ?",
            hash, channel, organiser, starter,
        )
    }
}

/** Discord refused, didn't answer or didn't say it took it: a delivery the preview can't count on */
internal class DiscordPreviewFailure(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
internal interface PreviewDiscord {
    fun post(channel: String, content: String, key: String): String
    fun ensureThread(channel: String, starter: String, name: String)
}

/** The preview's posts and threads as Iva, through its [DiscordApi], which keeps Discord's rate limits */
internal class IvaPreviewDiscord(private val api: DiscordApi) : PreviewDiscord {
    override fun post(channel: String, content: String, key: String): String {
        val sent = asked {
            api.send(channel, mapOf(
                "content" to content, "allowed_mentions" to mapOf("parse" to emptyList<String>()),
                // Discord deduplicates messages by nonce for a short window.
                "nonce" to "$channel:$key".sha256().take(25), "enforce_nonce" to true,
            ))
        }
        return sent.path("id").asString("").takeIf(snowflake::matches)
            ?: throw DiscordPreviewFailure("Discord did not confirm the preview message")
    }

    override fun ensureThread(channel: String, starter: String, name: String) {
        val thread = channel(starter) ?: run {
            // Thread ID equals starter ID; a second creation attempt cannot create a duplicate thread.
            val created = try {
                asked {
                    api.post("/channels/$channel/messages/$starter/threads", mapOf("name" to name.take(100), "auto_archive_duration" to 10080))
                }
            } catch (_: DiscordPreviewFailure) {
                null
            }
            // A concurrent attempt or an unconfirmed earlier request may already have made the thread.
            created?.takeIf { it.path("id").asString("") == starter } ?: channel(starter)
        }
        if (thread == null || thread.path("parent_id").asString("") != channel || thread.path("type").asInt(0) != 11 ||
            thread.path("thread_metadata").path("locked").asBoolean(false)
        ) throw DiscordPreviewFailure("Discord preview thread is unavailable")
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

internal fun publishGroupedPreview(
    monday: LocalDate, events: List<Event>, channel: String, optedIn: Set<UUID>, minimum: Int,
    runId: String, store: PreviewThreadStore, discord: PreviewDiscord,
) {
    val log = LoggerFactory.getLogger(DiscordEventsPreview::class.java)
    val routed = mutableMapOf<UUID, String>()
    for ((id, programme) in busyPreviewOrganisers(weekEvents(monday, events), optedIn, minimum)) {
        val organiser = programme.first().organisation.name
        try {
            val state = store.find(channel, id) ?: store.rememberStarter(channel, id,
                discord.post(channel, "Program: ${organiser.previewText(160)}", "starter:$id"))
            check(snowflake.matches(state.starter)) { "Invalid stored Discord starter ID" }
            discord.ensureThread(channel, state.starter, organiser.replace(Regex("\\s+"), " ").trim().ifBlank { "Dogodki" })
            val posts = previewMessages(monday, programme)
            val hash = posts.joinToString("\u0000") { it.content }.sha256()
            if (hash != state.lastProgram) {
                for ((index, post) in posts.withIndex()) {
                    discord.post(state.starter, post.content, "$hash:$index:$runId")
                }
                store.rememberProgram(channel, id, state.starter, hash)
            }
            routed[id] = state.starter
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
 * The events digest's daily sample as Iva, in the test channel rather than through its webhook (DEPLOY.md, Weekly
 * Discord event digest): an organiser opted in with [PREVIEW_THREAD_MINIMUM] or more events that week gets a thread of
 * its own there, which the sample links to with a count a day, so it isn't half the list. Off without Iva or the
 * channel; then the sample goes to the test webhook, as before. The weekly post stays the live channel's webhook.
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
