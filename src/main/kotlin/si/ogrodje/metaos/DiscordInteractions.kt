package si.ogrodje.metaos

import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.access.AccessDeniedException
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.util.HexFormat
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Discord's signature on an interaction: Ed25519, by the application's public key, over the timestamp and the body as
 * sent. Discord sends some with a wrong one on purpose, and drops an endpoint that takes them.
 */
class DiscordSignature(publicKeyHex: String) {
    private val key: PublicKey = KeyFactory.getInstance("Ed25519").generatePublic(
        X509EncodedKeySpec(HexFormat.of().parseHex(ED25519_SPKI_PREFIX + publicKeyHex.trim())),
    )

    fun verify(signatureHex: String?, timestamp: String?, body: ByteArray, now: Instant = Instant.now()): Boolean {
        if (signatureHex.isNullOrBlank() || timestamp.isNullOrBlank()) return false
        // Not one sent long ago and replayed
        val sent = timestamp.toLongOrNull() ?: return false
        if (abs(now.epochSecond - sent) > MAX_SKEW_SECONDS) return false
        val signature = runCatching { HexFormat.of().parseHex(signatureHex) }.getOrNull()?.takeIf { it.size == 64 } ?: return false
        return Signature.getInstance("Ed25519").run {
            initVerify(key)
            update(timestamp.toByteArray())
            update(body)
            runCatching { verify(signature) }.getOrDefault(false)
        }
    }

    private companion object {
        // An Ed25519 public key's SubjectPublicKeyInfo, before its 32 bytes
        const val ED25519_SPKI_PREFIX = "302a300506032b6570032100"
        const val MAX_SKEW_SECONDS = 300L
    }
}

/** One interaction, as Discord sent it: who, where, and what they did */
class Interaction(val node: JsonNode) {
    val id: String get() = node.path("id").asString()
    val token: String get() = node.path("token").asString()
    val type: Int get() = node.path("type").asInt()
    val data: JsonNode get() = node.path("data")
    val channelId: String? get() = node.path("channel_id").asString("").ifBlank { null }
    val guildId: String? get() = node.path("guild_id").asString("").ifBlank { null }
    val user: JsonNode get() = node.path("member").path("user").takeIf { !it.isMissingNode } ?: node.path("user")
    val userId: String get() = user.path("id").asString()
    val commandName: String get() = data.path("name").asString()
    val customId: String get() = data.path("custom_id").asString()

    /** A slash command's option by its name, a subcommand's too */
    fun option(name: String): JsonNode? {
        fun find(options: JsonNode): JsonNode? = options.firstOrNull { it.path("name").asString() == name }
            ?: options.firstNotNullOfOrNull { if (it.has("options")) find(it.path("options")) else null }
        return find(data.path("options"))?.path("value")?.takeIf { !it.isMissingNode && !it.isNull }
    }

    fun string(name: String): String? = option(name)?.asString()?.trim()?.ifEmpty { null }

    /** The option an autocomplete is for, and what's typed in it */
    fun focused(): Pair<String, String>? {
        fun find(options: JsonNode): JsonNode? = options.firstOrNull { it.path("focused").asBoolean(false) }
            ?: options.firstNotNullOfOrNull { if (it.has("options")) find(it.path("options")) else null }
        return find(data.path("options"))?.let { it.path("name").asString() to it.path("value").asString("") }
    }

    /** A modal's field by its ID */
    fun field(id: String): String? {
        fun find(node: JsonNode): JsonNode? = when {
            node.path("custom_id").asString("") == id && node.has("value") -> node
            node.isArray -> node.firstNotNullOfOrNull(::find)
            node.has("component") -> find(node.path("component"))
            node.has("components") -> find(node.path("components"))
            else -> null
        }
        return find(data.path("components"))?.path("value")?.asString()?.trim()?.ifEmpty { null }
    }

    /** The message a message command was used on */
    val targetMessage: JsonNode? get() = data.path("target_id").asString("").ifBlank { null }
        ?.let { data.path("resolved").path("messages").path(it) }?.takeIf { !it.isMissingNode }

    companion object {
        const val PING = 1
        const val COMMAND = 2
        const val COMPONENT = 3
        const val AUTOCOMPLETE = 4
        const val MODAL = 5
    }
}

/** What an interaction is answered with, at once (Discord waits 3 s) */
object Reply {
    fun pong() = mapOf("type" to 1)
    fun message(message: Map<String, Any?>) = mapOf("type" to 4, "data" to message)
    fun deferred(ephemeral: Boolean) = mapOf("type" to 5, "data" to mapOf("flags" to if (ephemeral) DiscordUi.EPHEMERAL else 0))
    fun deferredUpdate() = mapOf("type" to 6)
    fun update(message: Map<String, Any?>) = mapOf("type" to 7, "data" to message)
    fun choices(choices: List<Pair<String, String>>) =
        mapOf("type" to 8, "data" to mapOf("choices" to choices.take(25).map { (name, value) -> mapOf("name" to name.take(100), "value" to value.take(100)) }))
    fun modal(modal: Map<String, Any?>) = mapOf("type" to 9, "data" to modal)

    /** A short note only the one who asked sees, e.g. why not */
    fun note(text: String, accent: Int = DiscordUi.QUIET) =
        message(DiscordUi.message(DiscordUi.container(listOf(DiscordUi.text(text)), accent), ephemeral = true))
}

/** What an interaction can't do, said to whoever asked, e.g. that it's for staff */
class DiscordNotAllowed(message: String) : RuntimeException(message)

/**
 * Iva's interactions endpoint, `/discord/interactions` (CLAUDE.md, Discord): the slash commands, buttons, modals and
 * autocomplete of the server's people, which Discord sends here, signed. Either pod answers, as nothing is kept between
 * requests: what takes longer than Discord waits is deferred, done on a thread of its own, and the reply edited once
 * it's there (within the 15 minutes an interaction's token lasts).
 */
@RestController
class DiscordInteractions(
    private val config: DiscordConfig,
    private val api: DiscordApi,
    private val commands: DiscordCommands,
    private val json: JsonMapper,
) {
    private val log = LoggerFactory.getLogger(DiscordInteractions::class.java)
    private val signature by lazy { DiscordSignature(config.publicKey) }
    private val later = Executors.newVirtualThreadPerTaskExecutor()

    @PostMapping("/discord/interactions", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun interaction(
        @RequestHeader("X-Signature-Ed25519", required = false) sig: String?,
        @RequestHeader("X-Signature-Timestamp", required = false) timestamp: String?,
        @RequestBody body: ByteArray,
    ): ResponseEntity<Any> {
        if (!config.interactions) return ResponseEntity.notFound().build()
        if (!signature.verify(sig, timestamp, body)) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(mapOf("error" to "invalid request signature"))
        val interaction = Interaction(json.readTree(body))
        if (interaction.type == Interaction.PING) return ResponseEntity.ok(Reply.pong())
        // Only Ogrodje's server: a command used elsewhere, e.g. in a DM, isn't answered with the team's data
        if (config.guildId.isNotBlank() && interaction.guildId != config.guildId && interaction.type != Interaction.AUTOCOMPLETE) {
            return ResponseEntity.ok(Reply.note("Iva odgovarja samo v Ogrodjevem strežniku."))
        }
        return ResponseEntity.ok(answer(interaction))
    }

    private fun answer(interaction: Interaction): Map<String, Any?> = try {
        when (val answer = commands.handle(interaction)) {
            is DiscordAnswer.Now -> answer.reply
            is DiscordAnswer.Later -> {
                later.execute { finish(interaction, answer) }
                if (answer.update) Reply.deferredUpdate() else Reply.deferred(answer.ephemeral)
            }
        }
    } catch (e: Exception) {
        if (interaction.type == Interaction.AUTOCOMPLETE) Reply.choices(emptyList()) else Reply.note(problem(interaction, e), DiscordUi.DANGER)
    }

    private fun finish(interaction: Interaction, answer: DiscordAnswer.Later) {
        val message = try {
            answer.work()
        } catch (e: Exception) {
            DiscordUi.message(DiscordUi.container(listOf(DiscordUi.text(problem(interaction, e))), DiscordUi.DANGER), ephemeral = answer.ephemeral)
        }
        try {
            api.editReply(interaction.token, message)
        } catch (e: Exception) {
            log.warn("Couldn't answer Discord's {} interaction: {}", interaction.commandName.ifBlank { interaction.customId.substringBefore(':') }, e.message)
        }
    }

    // What went wrong, as whoever asked can do something about it: the tools' own words for their mistakes (Sentry.kt's
    // callersMistake), else that it failed, which the log says more about
    private fun problem(interaction: Interaction, e: Exception): String = when (e) {
        is DiscordNotAllowed -> e.message.orEmpty()
        is AccessDeniedException -> "To je samo za ekipo Ogrodja."
        is IllegalArgumentException -> e.message ?: "Tega ni bilo mogoče narediti."
        is DiscordRateLimited -> "Discord prosi, naj počakam. Poskusite znova čez trenutek."
        else -> {
            log.error("Discord interaction {} failed", interaction.commandName.ifBlank { interaction.customId.substringBefore(':') }, e)
            "Nekaj je šlo narobe. Poskusite znova čez trenutek."
        }
    }
}

/** How a command answers: at once, or once it's done its work (deferred) */
sealed interface DiscordAnswer {
    class Now(val reply: Map<String, Any?>) : DiscordAnswer

    /** [update]: a component's, which edits the message it's on rather than answering below it */
    class Later(val ephemeral: Boolean, val update: Boolean = false, val work: () -> Map<String, Any?>) : DiscordAnswer
}
