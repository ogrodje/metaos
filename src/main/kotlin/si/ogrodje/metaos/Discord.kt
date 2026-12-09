package si.ogrodje.metaos

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * Iva, MetaOS's Discord bot (CLAUDE.md, Discord): its application, the server it's in and the channels it posts to.
 * Off without the bot token; the interactions endpoint also needs the application's public key.
 */
@Component
class DiscordConfig(
    @Value("\${metaos.discord.bot-token:}") val botToken: String,
    @Value("\${metaos.discord.public-key:}") val publicKey: String,
    @Value("\${metaos.discord.application-id:}") val applicationId: String,
    @Value("\${metaos.discord.guild-id:}") val guildId: String,
    @Value("\${metaos.discord.api-url:https://discord.com/api/v10}") val apiUrl: String,
    // The front-end, for links to its pages
    @Value("\${metaos.discord.site-url:http://localhost:5173}") siteUrl: String,
    // Channels where Iva may answer the team's questions for all to see; elsewhere only the one who asked sees them
    @Value("\${metaos.discord.team-channels:}") teamChannels: String,
    // What the team did, as Home's recent activity tells it
    @Value("\${metaos.discord.activity-channel:}") val activityChannel: String,
    // A forum, a post an episode: every idea gets one, any other episode when the team asks; its comments go both ways
    @Value("\${metaos.discord.forum-channel:}") val forumChannel: String,
    // What needs attention, every morning
    @Value("\${metaos.discord.production-channel:}") val productionChannel: String,
    // The role staff have in the server, which Iva keeps in step with Keycloak's metaos-user
    @Value("\${metaos.discord.team-role:}") val teamRole: String,
    // Whether this MetaOS may hold the Gateway, for the forum's messages (DiscordGateway)
    @Value("\${metaos.discord.gateway:true}") val gateway: Boolean,
) {
    val siteUrl = siteUrl.trimEnd('/')
    val teamChannels = teamChannels.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    val enabled get() = botToken.isNotBlank()
    val interactions get() = publicKey.isNotBlank()
}

/** What Discord refused, e.g. a missing permission, with its own code and message */
class DiscordRefused(val status: Int, val code: Int?, message: String) : RuntimeException("Discord refused ($status): $message")

/** Discord couldn't be reached, or answered with its own error (5xx) every time it was asked: worth asking again later */
class DiscordUnavailable(message: String) : IllegalStateException(message)

/** Discord asked to wait longer than a request should, e.g. a workflow's activity tries again then */
class DiscordRateLimited(val retryAfterMillis: Long) : RuntimeException("Discord rate limited for $retryAfterMillis ms")

/**
 * Discord's REST API as the bot ("Bot <token>"), over the JDK's client and Jackson, as YouTube.kt's, so a stand-in API
 * tests it whole. It keeps each route's rate limit as Discord's headers say, waits out a short one, and gives up on a
 * long one ([DiscordRateLimited]), as the invalid requests a bot keeps sending get its address banned for a while.
 * Interactions' webhooks (their token in the path) never go into a log or an exception.
 */
@Component
class DiscordApi(private val config: DiscordConfig, private val json: JsonMapper) {
    private val log = LoggerFactory.getLogger(DiscordApi::class.java)
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()

    private class Bucket(@Volatile var remaining: Int = 1, @Volatile var resetAt: Long = 0)

    private val buckets = ConcurrentHashMap<String, Bucket>()

    @Volatile
    private var globalUntil = 0L

    val enabled get() = config.enabled

    fun get(path: String): JsonNode? = request("GET", path, null)
    fun post(path: String, body: Any?): JsonNode? = request("POST", path, body)
    fun patch(path: String, body: Any?): JsonNode? = request("PATCH", path, body)
    fun put(path: String, body: Any? = null): JsonNode? = request("PUT", path, body)
    fun delete(path: String): JsonNode? = request("DELETE", path, null)

    fun send(channel: String, message: Map<String, Any?>): JsonNode = checkNotNull(post("/channels/$channel/messages", message))
    fun edit(channel: String, messageId: String, message: Map<String, Any?>): JsonNode? =
        patch("/channels/$channel/messages/$messageId", message)

    /** A post in a forum channel: a thread with its first message, whose ID is the thread's */
    fun forumPost(forum: String, name: String, message: Map<String, Any?>): JsonNode =
        checkNotNull(post("/channels/$forum/threads", mapOf("name" to name.take(100), "auto_archive_duration" to 10080, "message" to message)))

    /**
     * The reply to an interaction, once deferred, or after a component's answer: whether only the one who asked sees it
     * was said when it was deferred, and an edit can't change it
     */
    fun editReply(token: String, message: Map<String, Any?>): JsonNode? =
        patch("/webhooks/${config.applicationId}/$token/messages/@original", message + ("flags" to ((message["flags"] as? Int ?: 0) and DiscordUi.EPHEMERAL.inv())))

    fun followUp(token: String, message: Map<String, Any?>): JsonNode? =
        post("/webhooks/${config.applicationId}/$token", message)

    /** The guild's commands, all of them at once, as Iva declares them (DiscordCommands) */
    fun overwriteGuildCommands(commands: List<Map<String, Any?>>): JsonNode? =
        put("/applications/${config.applicationId}/guilds/${config.guildId}/commands", commands)

    fun request(method: String, path: String, body: Any?, attempt: Int = 1): JsonNode? {
        check(config.enabled) { "Discord isn't configured" }
        val route = routeOf(method, path)
        val webhook = path.startsWith("/webhooks/")
        waitFor(route)
        val request = HttpRequest.newBuilder(URI.create(config.apiUrl.trimEnd('/') + path))
            .timeout(Duration.ofSeconds(20))
            .header("User-Agent", "DiscordBot (https://github.com/ogrodje/metaos, 1)")
            .header("Content-Type", "application/json")
            .apply { if (!webhook) header("Authorization", "Bot ${config.botToken}") }
            .method(method, body?.let { HttpRequest.BodyPublishers.ofString(json.writeValueAsString(it)) } ?: HttpRequest.BodyPublishers.noBody())
            .build()
        val response = try {
            http.send(request, HttpResponse.BodyHandlers.ofString())
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("Interrupted while asking Discord")
        } catch (e: java.io.IOException) {
            // Its message may have the URL, an interaction's token with it
            throw DiscordUnavailable("Couldn't reach Discord (${e.javaClass.simpleName})")
        }
        remember(route, response)
        val text = response.body().orEmpty()
        return when (val status = response.statusCode()) {
            in 200..299 -> if (text.isBlank()) null else json.readTree(text)
            429 -> {
                val node = runCatching { json.readTree(text) }.getOrNull()
                val wait = ((node?.path("retry_after")?.asDouble(1.0) ?: 1.0) * 1000).toLong().coerceAtLeast(100)
                if (node?.path("global")?.asBoolean(false) == true) globalUntil = System.currentTimeMillis() + wait
                if (wait > 5000 || attempt >= 3) throw DiscordRateLimited(wait)
                Thread.sleep(wait)
                request(method, path, body, attempt + 1)
            }
            in 500..599 -> {
                if (attempt >= 3) throw DiscordUnavailable("Discord answered $status")
                Thread.sleep(500L * attempt)
                request(method, path, body, attempt + 1)
            }
            else -> {
                val node = runCatching { json.readTree(text) }.getOrNull()
                val code = node?.path("code")?.takeIf { it.isNumber }?.asInt()
                val message = (node?.path("message")?.asString("")?.ifBlank { null } ?: "HTTP $status") +
                    node?.path("errors")?.let(::fieldErrors)?.let { " ($it)" }.orEmpty()
                if (!webhook) log.debug("Discord refused {} {}: {} {}", method, route, status, message)
                throw DiscordRefused(status, code, message)
            }
        }
    }

    private fun waitFor(route: String) {
        val now = System.currentTimeMillis()
        val until = maxOf(globalUntil, buckets[route]?.takeIf { it.remaining <= 0 }?.resetAt ?: 0)
        if (until <= now) return
        val wait = until - now
        if (wait > 5000) throw DiscordRateLimited(wait)
        Thread.sleep(wait)
    }

    private fun remember(route: String, response: HttpResponse<String>) {
        val headers = response.headers()
        val remaining = headers.firstValue("X-RateLimit-Remaining").orElse(null)?.toIntOrNull() ?: return
        val after = headers.firstValue("X-RateLimit-Reset-After").orElse(null)?.toDoubleOrNull() ?: return
        buckets.compute(route) { _, bucket ->
            (bucket ?: Bucket()).also {
                it.remaining = remaining
                it.resetAt = System.currentTimeMillis() + (after * 1000).toLong()
            }
        }
    }

    companion object {
        private val ID = Regex("""\d{15,21}""")
        private val MAJOR = setOf("channels", "guilds", "webhooks")

        /**
         * What Discord said was wrong with a body it refused ("Invalid Form Body"), field by field, e.g.
         * `components.0.components.1.emoji.name: Invalid emoji (BUTTON_COMPONENT_INVALID_EMOJI)`: the first few
         */
        fun fieldErrors(errors: JsonNode): String? {
            val found = mutableListOf<String>()
            fun walk(node: JsonNode, path: List<String>) {
                if (!node.isObject) return
                for ((key, value) in node.properties()) {
                    if (key == "_errors") value.values().forEach { error ->
                        found += "${path.joinToString(".")}: ${error.path("message").asString("")} (${error.path("code").asString("")})"
                    } else walk(value, path + key)
                }
            }
            walk(errors, emptyList())
            return found.takeIf { it.isNotEmpty() }?.let { DiscordUi.cut(it.take(5).joinToString("; "), 600) }
        }

        /**
         * A route as Discord limits it: its method and path, IDs but the major one (a channel's, guild's or webhook's)
         * as placeholders, and an interaction's token never in it
         */
        internal fun routeOf(method: String, path: String): String {
            val parts = path.substringBefore('?').trim('/').split('/')
            return method + " /" + parts.mapIndexed { i, part ->
                val previous = parts.getOrNull(i - 1)
                when {
                    previous == "webhooks" -> part
                    parts.getOrNull(i - 2) == "webhooks" && i == 2 -> ":token"
                    ID.matches(part) && previous in MAJOR -> part
                    ID.matches(part) -> ":id"
                    else -> part
                }
            }.joinToString("/")
        }
    }
}

/**
 * Discord's messages with its components ("Components V2": containers, text, sections, thumbnails, galleries), as
 * maps Jackson writes; with them a message has no content of its own. Mentions are off unless a message names whom.
 */
object DiscordUi {
    const val COMPONENTS_V2 = 1 shl 15
    const val EPHEMERAL = 1 shl 6
    const val MAX_TEXT = 4000

    // Ogrodje's pink, the logo's (DESIGN.md)
    const val ACCENT = 0xE4007C
    const val QUIET = 0x6B7280
    const val DANGER = 0xDC2626

    fun message(vararg components: Map<String, Any?>, ephemeral: Boolean = false, mentions: List<String> = emptyList()) = mapOf(
        "flags" to (COMPONENTS_V2 or (if (ephemeral) EPHEMERAL else 0)),
        "components" to fit(components.toList()),
        "allowed_mentions" to mapOf("parse" to emptyList<String>(), "users" to mentions),
    )

    fun container(components: List<Map<String, Any?>?>, accent: Int? = ACCENT) =
        mapOf("type" to 17, "components" to components.filterNotNull(), "accent_color" to accent).withoutNulls()

    fun text(content: String) = mapOf("type" to 10, "content" to content.take(MAX_TEXT))

    fun section(texts: List<String>, accessory: Map<String, Any?>) =
        mapOf("type" to 9, "components" to texts.take(3).map(::text), "accessory" to accessory)

    fun thumbnail(url: String, description: String? = null) =
        mapOf("type" to 11, "media" to mapOf("url" to url), "description" to description?.take(1024)).withoutNulls()

    fun gallery(urls: List<String>) = mapOf("type" to 12, "items" to urls.take(10).map { mapOf("media" to mapOf("url" to it)) })

    fun separator(divider: Boolean = true) = mapOf("type" to 14, "divider" to divider, "spacing" to 1)

    fun row(buttons: List<Map<String, Any?>?>) = buttons.filterNotNull().takeIf { it.isNotEmpty() }?.let {
        mapOf("type" to 1, "components" to it.take(5))
    }

    fun button(label: String, id: String, style: Int = 2, emoji: String? = null, disabled: Boolean = false) = mapOf(
        "type" to 2, "style" to style, "label" to label.take(80), "custom_id" to id.take(100), "disabled" to disabled,
        "emoji" to emoji?.let { mapOf("name" to it) },
    ).withoutNulls()

    fun link(label: String, url: String) = mapOf("type" to 2, "style" to 5, "label" to label.take(80), "url" to url)

    /** A modal: its title, and up to five fields, each a label with its input */
    fun modal(id: String, title: String, fields: List<Map<String, Any?>>) =
        mapOf("custom_id" to id.take(100), "title" to title.take(45), "components" to fields.take(5))

    fun input(id: String, label: String, value: String? = null, long: Boolean = false, required: Boolean = true, max: Int = 4000) = mapOf(
        "type" to 18, "label" to label.take(45),
        "component" to mapOf(
            "type" to 4, "custom_id" to id, "style" to if (long) 2 else 1, "required" to required, "max_length" to max,
            "value" to value?.take(max)?.ifBlank { null },
        ).withoutNulls(),
    )

    // What a component doesn't have is left out, not sent as null, which Discord doesn't take everywhere
    private fun Map<String, Any?>.withoutNulls() = filterValues { it != null }

    /** Text as Discord's Markdown shows it, nothing in it taken for formatting, a mention or a link */
    fun escaped(text: String) = text.map { if (it in """\[]*_~`|<>#@-""") "\\$it" else it.toString() }.joinToString("")

    /** Cut to [max] characters, at a word where it can */
    fun cut(text: String, max: Int): String {
        if (text.length <= max) return text
        val cut = text.take(max - 1)
        return cut.substringBeforeLast(' ', cut).trimEnd() + "…"
    }

    fun url(path: String, query: Map<String, String> = emptyMap()) =
        path + query.entries.joinToString("&", prefix = if (query.isEmpty()) "" else "?") { (k, v) ->
            "$k=${URLEncoder.encode(v, Charsets.UTF_8)}"
        }

    // Discord takes 4000 characters of text in all of a message's components: what's over is cut from the end
    private fun fit(components: List<Map<String, Any?>>): List<Map<String, Any?>> {
        var left = MAX_TEXT
        fun walk(node: Any?): Any? = when (node) {
            is Map<*, *> -> if (node["type"] == 10) {
                val content = node["content"] as String
                val kept = if (content.length <= left) content else cut(content, left.coerceAtLeast(1))
                left -= kept.length
                node + ("content" to kept)
            } else node.mapValues { (_, v) -> walk(v) }
            is List<*> -> node.map(::walk)
            else -> node
        }
        @Suppress("UNCHECKED_CAST")
        return walk(components) as List<Map<String, Any?>>
    }
}
