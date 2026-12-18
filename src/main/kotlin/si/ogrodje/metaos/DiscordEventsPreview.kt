package si.ogrodje.metaos

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Duration
import java.time.LocalDate
import java.util.HexFormat
import java.util.UUID

private val snowflake = Regex("[0-9]{17,20}")
private fun String.sha256(): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(toByteArray(Charsets.UTF_8)))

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

internal class DiscordPreviewFailure(message: String) : RuntimeException(message)
internal interface PreviewDiscord {
    fun post(channel: String, content: String, key: String): String
    fun ensureThread(channel: String, starter: String, name: String)
}

internal class DiscordPreviewRest(private val json: JsonMapper, private val token: String) : PreviewDiscord {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    override fun post(channel: String, content: String, key: String): String {
        val response = request("/channels/$channel/messages", mapOf(
            "content" to content, "allowed_mentions" to mapOf("parse" to emptyList<String>()),
            // Discord deduplicates messages by nonce for a short window.
            "nonce" to "$channel:$key".sha256().take(25), "enforce_nonce" to true,
        ))
        return response.body?.path("id")?.asText()?.takeIf(snowflake::matches)
            ?: throw DiscordPreviewFailure("Discord did not confirm the preview message (HTTP ${response.status})")
    }

    override fun ensureThread(channel: String, starter: String, name: String) {
        val existing = request("/channels/$starter")
        if (existing.status == 404) {
            // Thread ID equals starter ID; a second creation attempt cannot create a duplicate thread.
            val created = request("/channels/$channel/messages/$starter/threads", mapOf("name" to name.take(100)))
            if (created.status in 200..299 && created.body?.path("id")?.asText() == starter) {
                validateThread(created, channel)
                return
            }
            // A concurrent attempt or an unconfirmed earlier request may already have made the thread.
            validateThread(request("/channels/$starter"), channel)
        } else {
            validateThread(existing, channel)
        }
    }

    private fun validateThread(response: Response, parent: String) {
        val body = response.body
        if (response.status !in 200..299 || body == null || body.path("parent_id").asText() != parent ||
            body.path("type").asInt() != 11 || body.path("thread_metadata").path("locked").asBoolean()
        ) throw DiscordPreviewFailure("Discord preview thread is unavailable (HTTP ${response.status})")
    }

    private data class Response(val status: Int, val body: JsonNode?)

    private fun request(path: String, payload: Map<String, Any>? = null): Response {
        val builder = HttpRequest.newBuilder(URI.create("https://discord.com/api/v10$path"))
            .timeout(Duration.ofSeconds(10))
            .header("Authorization", "Bot $token")
            .header("User-Agent", "DiscordBot (https://github.com/ogrodje/metaos, 1.0)")
        if (payload != null) {
            builder.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload)))
        }
        val request = builder.build()
        repeat(3) { attempt ->
            val response = try {
                http.send(request, HttpResponse.BodyHandlers.ofString())
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw DiscordPreviewFailure("Discord preview request interrupted")
            } catch (_: java.io.IOException) {
                throw DiscordPreviewFailure("Discord preview delivery unconfirmed")
            }
            val status = response.statusCode()
            val body = if (status in 200..299 || status == 429) try {
                json.readTree(response.body())
            } catch (_: tools.jackson.core.JacksonException) {
                null
            } else null
            if (status != 429 || attempt == 2) return Response(status, body)
            val seconds = body?.path("retry_after")?.asDouble(1.0) ?: 1.0
            if (!seconds.isFinite() || seconds > 10) return Response(status, body)
            try {
                Thread.sleep((seconds * 1000).toLong().coerceAtLeast(100))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw DiscordPreviewFailure("Discord preview rate-limit wait interrupted")
            }
        }
        error("Unreachable")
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
        } catch (_: DiscordPreviewFailure) {
            // Never replace event links with a thread shortcut when delivery was not confirmed.
            log.warn("Discord thread delivery failed for organiser {}; keeping events in the preview", id)
        }
    }
    for ((index, post) in previewMessages(monday, events, routed).withIndex()) {
        discord.post(channel, post.content, "preview:$runId:$index")
    }
}

@Component
class DiscordEventsPreview internal constructor(
    private val events: Events, private val json: JsonMapper, private val threads: PreviewThreadStore,
    @Value("\${DISCORD_EVENTS_PREVIEW_BOT_TOKEN:}") private val token: String,
    @Value("\${DISCORD_EVENTS_PREVIEW_CHANNEL_ID:}") private val channel: String,
    @Value("\${DISCORD_EVENTS_PREVIEW_ORGANISER_IDS:}") private val organisers: String,
) {
    val enabled: Boolean get() = token.isNotBlank()

    fun publish(monday: LocalDate, runId: String): Boolean {
        if (!enabled) return false
        require(token.all { (it.isLetterOrDigit() && it.code < 128) || it in "._-" }) {
            "Configure a valid Discord preview bot token"
        }
        require(snowflake.matches(channel)) { "Configure the Discord preview bot's test channel ID" }
        val optedIn = organisers.split(',').map(String::trim).filter(String::isNotEmpty).map {
            try {
                UUID.fromString(it)
            } catch (_: IllegalArgumentException) {
                error("Configure the Discord preview bot with valid organisation UUIDs")
            }
        }.toSet()
        require(optedIn.isNotEmpty()) { "Configure at least one Discord preview organiser ID" }
        val upcoming = events.upcoming(monday.atStartOfDay(LJUBLJANA).toInstant())
        publishGroupedPreview(monday, upcoming, channel, optedIn, 4, runId, threads, DiscordPreviewRest(json, token))
        return true
    }
}
