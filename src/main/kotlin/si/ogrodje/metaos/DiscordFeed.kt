package si.ogrodje.metaos

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails
import org.springframework.context.SmartLifecycle
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.TransientDataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import org.postgresql.ds.PGSimpleDataSource
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.sql.Connection
import java.time.Duration
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

// Postgres's advisory locks, so one pod does each (pg_try_advisory_*lock): any numbers, MetaOS's own
private const val FEED_LOCK = 0x4D4554_0001L
private const val ATTENTION_LOCK = 0x4D4554_0002L
private const val ROLES_LOCK = 0x4D4554_0003L
private const val GATEWAY_LOCK = 0x4D4554_0004L
private const val THREAD_LOCK = 0x4D4554_0005L

// How much of the audit log the feed tells at a time; how old a row has to be is metaos.discord.feed-settled (15 s): a
// transaction that began before a row's may still commit one with a lower ID, so the feed waits that long for it
private const val FEED_BATCH = 200

// Discord's message flags: no previews of the links in it
private const val SUPPRESS_EMBEDS = 1 shl 2

// What a message in an episode's thread may be, as a comment: text, and its attachments' links
private const val MAX_MIRRORED = 1800

/**
 * The episodes' posts in the team's forum (metaos.discord.forum-channel), a thread each, with their card, which Iva keeps
 * up to date (DiscordFeed), and their comments both ways: a comment in MetaOS is told in its thread, and a message in the
 * thread, by someone on the team, is their comment, made as them (DiscordGateway). A post someone on the team makes in
 * the forum is a new idea, by its title.
 */
@Component
class DiscordThreads(
    private val config: DiscordConfig,
    private val api: DiscordApi,
    private val cards: DiscordCards,
    private val users: DiscordUsers,
    private val tools: LocalTools,
    private val accounts: Accounts,
    private val jdbc: JdbcTemplate,
    transactions: PlatformTransactionManager,
) {
    private val log = LoggerFactory.getLogger(DiscordThreads::class.java)
    private val writing = TransactionTemplate(transactions)

    // Posts made in the forum by people since Iva last connected, whose first message makes them ideas
    private val newPosts = ConcurrentHashMap.newKeySet<String>()

    fun of(episode: UUID): String? =
        jdbc.queryForList("select thread_id from discord_threads where episode_id = ?", String::class.java, episode).firstOrNull()

    private fun episodeOf(thread: String): UUID? =
        jdbc.queryForList("select episode_id from discord_threads where thread_id = ?", UUID::class.java, thread).firstOrNull()

    /** An episode's thread, its post made now where it has none */
    fun open(episode: UUID): String {
        require(config.forumChannel.isNotBlank()) { "Iva nima foruma (metaos.discord.forum-channel)." }
        of(episode)?.let { return it }
        return writing.execute {
            // One pod at a time, so an episode gets one post
            jdbc.queryForList("select pg_advisory_xact_lock(?)", THREAD_LOCK)
            of(episode) ?: run {
                val post = api.forumPost(config.forumChannel, postName(episode), starter(episode))
                val thread = post.path("id").asString()
                jdbc.update("insert into discord_threads (episode_id, thread_id, card_id) values (?, ?, ?)", episode, thread, thread)
                thread
            }
        }!!
    }

    /** The card of an episode's post, as everyone in the forum sees it */
    fun starter(episode: UUID): Map<String, Any?> = DiscordUi.message(cards.episodeCard(episode, forum = true))

    /** Its card and its post's title as they are now, where it has a post */
    fun refresh(episode: UUID) {
        val (thread, card) = jdbc.query("select thread_id, card_id from discord_threads where episode_id = ?", { rs, _ ->
            rs.getString(1) to rs.getString(2)
        }, episode).firstOrNull() ?: return
        try {
            api.edit(thread, card, starter(episode))
            api.patch("/channels/$thread", mapOf("name" to postName(episode)))
        } catch (e: DiscordRefused) {
            // Deleted in Discord: opened again when it's needed
            if (e.status == 404) jdbc.update("delete from discord_threads where episode_id = ?", episode) else throw e
        }
    }

    private fun postName(episode: UUID): String = jdbc.query("select code, title from episodes where id = ?", { rs, _ ->
        listOfNotNull(rs.getString(1), rs.getString(2)).joinToString(" · ")
    }, episode).first().let { DiscordUi.cut(it, 100) }

    /** Tells a comment written in MetaOS in its episode's thread, where it has one, unless it came from there */
    fun told(row: AuditRow) {
        val comment = row.rowId
        val episode = (row.new["episode_id"] ?: row.old["episode_id"])?.toString()?.let(UUID::fromString) ?: return
        val mirrored = jdbc.query("select message_id, thread_id, from_discord from discord_messages where comment_id = ?", { rs, _ ->
            Triple(rs.getString(1), rs.getString(2), rs.getBoolean(3))
        }, comment).firstOrNull()
        val deleted = row.new["deleted_at"] != null || row.operation == "DELETE"
        when {
            mirrored == null && row.operation == "INSERT" -> {
                val thread = of(episode) ?: return
                val sent = api.send(thread, mirror(row))
                jdbc.update(
                    "insert into discord_messages (comment_id, message_id, thread_id, from_discord) values (?, ?, ?, false) on conflict do nothing",
                    comment, sent.path("id").asString(), thread,
                )
            }
            // Only Iva's own messages: a message someone wrote in Discord is theirs to change
            mirrored == null || mirrored.third -> return
            deleted -> {
                runCatching { api.delete("/channels/${mirrored.second}/messages/${mirrored.first}") }
                jdbc.update("delete from discord_messages where comment_id = ?", comment)
            }
            row.old["body"] != row.new["body"] -> api.edit(mirrored.second, mirrored.first, mirror(row))
        }
    }

    private fun mirror(row: AuditRow): Map<String, Any?> {
        val author = (row.new["author_id"] as? String)?.let { accounts.people(listOf(it))[it]?.name } ?: row.new["author"] as? String ?: "Nekdo"
        val episode = row.new["episode_id"]
        val link = "${config.siteUrl}/episodes/$episode#comment-${row.rowId}"
        val body = (row.new["body"] as? String).orEmpty()
        val text = if (body.length <= MAX_MIRRORED) body else DiscordUi.cut(body, MAX_MIRRORED) + "\n-# [Cel komentar v MetaOS]($link)"
        return mapOf(
            "content" to "**${DiscordUi.escaped(author)}** v [MetaOS]($link):\n$text",
            "flags" to SUPPRESS_EMBEDS,
            "allowed_mentions" to mapOf("parse" to emptyList<String>()),
        )
    }

    /** What the Gateway hears in the server (DiscordGateway), on a thread of its own, in order */
    fun heard(type: String, d: JsonNode) {
        if (config.forumChannel.isBlank()) return
        when (type) {
            "THREAD_CREATE" -> if (d.path("parent_id").asString("") == config.forumChannel && d.path("newly_created").asBoolean(false)) {
                newPosts += d.path("id").asString()
            }
            "THREAD_DELETE" -> jdbc.update("delete from discord_threads where thread_id = ?", d.path("id").asString())
            "MESSAGE_CREATE" -> created(d)
            "MESSAGE_UPDATE" -> updated(d)
            "MESSAGE_DELETE" -> deleted(d)
        }
    }

    private fun created(message: JsonNode) {
        val author = message.path("author")
        // People's messages only, and replies, not Discord's own (a pin, a thread renamed)
        if (author.path("bot").asBoolean(false) || message.has("webhook_id") || message.path("type").asInt(0) !in setOf(0, 19)) return
        val channel = message.path("channel_id").asString()
        if (message.path("id").asString() == channel && newPosts.remove(channel)) return post(channel, message)
        val episode = episodeOf(channel) ?: return
        val body = text(message) ?: return
        val user = users.find(author.path("id").asString())?.takeIf { it.staff } ?: return react(channel, message, "🔒")
        val comment = user.acting { tools.call("comment_on_episode", mapOf("code" to episode.toString(), "body" to body)) as CommentDto }
        jdbc.update(
            "insert into discord_messages (comment_id, message_id, thread_id, from_discord, discord_user_id) values (?, ?, ?, true, ?)",
            comment.id, message.path("id").asString(), channel, user.discordId,
        )
    }

    // Someone on the team's post in the forum: an idea, by its title, its first message its summary, with its card in it
    private fun post(thread: String, message: JsonNode) {
        val user = users.find(message.path("author").path("id").asString())?.takeIf { it.staff } ?: return react(thread, message, "🔒")
        val title = api.get("/channels/$thread")?.path("name")?.asString()?.trim().orEmpty()
        if (title.isBlank()) return
        val idea = user.acting {
            val created = tools.call("create_episode", mapOf("title" to title)) as EpisodeDto
            text(message)?.let { tools.call("update_episode", mapOf("code" to created.id.toString(), "tinySummary" to DiscordUi.cut(it, 1000))) }
            checkNotNull(created.id)
        }
        val card = api.send(thread, starter(idea))
        jdbc.update("insert into discord_threads (episode_id, thread_id, card_id) values (?, ?, ?)", idea, thread, card.path("id").asString())
    }

    private fun updated(message: JsonNode) {
        if (!message.has("content")) return
        val (comment, userId) = fromDiscord(message.path("id").asString()) ?: return
        val body = text(message) ?: return
        val user = users.find(userId)?.takeIf { it.staff } ?: return
        user.acting { tools.call("edit_comment", mapOf("commentId" to comment, "body" to body)) }
    }

    private fun deleted(message: JsonNode) {
        val (comment, userId) = fromDiscord(message.path("id").asString()) ?: return
        val user = users.find(userId)?.takeIf { it.staff } ?: return
        runCatching { user.acting { tools.call("delete_comment", mapOf("commentId" to comment)) } }
            .onFailure { log.info("Didn't delete comment {} with its message in Discord: {}", comment, it.message) }
        jdbc.update("delete from discord_messages where comment_id = ?", comment)
    }

    private fun fromDiscord(message: String): Pair<UUID, String>? = jdbc.query(
        "select comment_id, discord_user_id from discord_messages where message_id = ? and from_discord",
        { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getString(2) }, message,
    ).firstOrNull()

    // A message as a comment: its text, and links to what's attached to it
    private fun text(message: JsonNode): String? = (
        listOf(message.path("content").asString("")) +
            message.path("attachments").values().map { "[${it.path("filename").asString("priloga")}](${it.path("url").asString()})" }
        ).filter { it.isNotBlank() }.joinToString("\n").trim().ifEmpty { null }?.take(MAX_COMMENT_LENGTH)

    private fun react(channel: String, message: JsonNode, emoji: String) {
        runCatching {
            api.put("/channels/$channel/messages/${message.path("id").asString()}/reactions/${URLEncoder.encode(emoji, Charsets.UTF_8)}/@me")
        }
    }
}

/**
 * Tells Discord what happens in MetaOS, from the audit log, as one pod at a time: an idea's post in the forum as it's
 * added, the posts' cards as their episodes change, comments in their threads (DiscordThreads), what the team did in
 * the activity channel, as Home's recent activity tells it (History.told), and every weekday morning what needs
 * attention in the production channel (Attention). It goes on from where it stopped (discord_cursors), and starts from
 * the latest change the first time, so it never tells the past.
 */
@Component
class DiscordFeed(
    private val config: DiscordConfig,
    private val api: DiscordApi,
    private val auditLog: AuditLog,
    private val history: History,
    private val threads: DiscordThreads,
    private val cards: DiscordCards,
    private val attention: Attention,
    private val jdbc: JdbcTemplate,
    transactions: PlatformTransactionManager,
    @Value("\${metaos.discord.feed-settled:15s}") private val settled: Duration,
) {
    private val log = LoggerFactory.getLogger(DiscordFeed::class.java)
    private val writing = TransactionTemplate(transactions)

    // Each row's forum work in a transaction of its own: what fails there (a card Discord refuses, a tool's rule) rolls
    // back only that, never the feed's, whose cursor would then stay where it was while the activity channel was told,
    // and the next round would tell it again, every round
    private val row = TransactionTemplate(transactions).apply { propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW }

    @Scheduled(fixedDelayString = "\${metaos.discord.feed-every:20s}", initialDelayString = "\${metaos.discord.feed-after:30s}")
    fun tell() {
        if (!config.enabled || (config.activityChannel.isBlank() && config.forumChannel.isBlank())) return
        writing.executeWithoutResult {
            if (!locked(FEED_LOCK)) return@executeWithoutResult
            val after = position("feed") ?: return@executeWithoutResult save("feed", auditLog.latestId())
            val rows = auditLog.toldAfter(after, FEED_BATCH, settled)
            if (rows.isEmpty()) return@executeWithoutResult
            save("feed", tell(rows))
        }
    }

    /**
     * Tells [rows], oldest first; the last one told, which is the last one, unless Discord or the database couldn't be
     * asked for now. A row Discord refuses, or that fails otherwise, is passed over, so it can't hold the rest up.
     */
    fun tell(rows: List<AuditRow>): Long {
        var told = rows.first().id - 1
        val refreshed = mutableSetOf<UUID>()
        for (audited in rows) {
            try {
                if (config.forumChannel.isNotBlank()) row.executeWithoutResult { forum(audited, refreshed) }
            } catch (e: Exception) {
                when {
                    e.forNow() -> {
                        log.warn("Stopped telling Discord at audit row {}, till the next round: {}", audited.id, e.message)
                        break
                    }
                    e is DiscordRefused && e.status in 400..499 ->
                        log.warn("Discord refused to tell audit row {} ({}): {}", audited.id, audited.table, e.message)
                    else -> log.error("Couldn't tell Discord audit row {} ({})", audited.id, audited.table, e)
                }
            }
            told = audited.id
        }
        if (config.activityChannel.isNotBlank()) activity(rows.filter { it.id <= told })
        return told
    }

    private fun forum(row: AuditRow, refreshed: MutableSet<UUID>) {
        fun id(column: String) = (row.new[column] ?: row.old[column])?.toString()?.let(UUID::fromString)
        when (row.table) {
            "episodes" -> {
                val becameIdea = row.new["status"] == EpisodeStatus.IDEA.name && (row.operation == "INSERT" || row.old["status"] != EpisodeStatus.IDEA.name)
                when {
                    becameIdea && row.new["deleted_at"] == null -> threads.open(row.rowId).also { refreshed += row.rowId }
                    row.operation != "DELETE" && refreshed.add(row.rowId) -> threads.refresh(row.rowId)
                }
            }
            "idea_votes", "episode_people" -> id("episode_id")?.takeIf(refreshed::add)?.let(threads::refresh)
            "comments" -> if (id("episode_id") != null) threads.told(row)
        }
    }

    // What the team did, a line a change, as Home tells it, in as few messages as it takes
    private fun activity(rows: List<AuditRow>) {
        val lines = history.told(rows).map { entry ->
            val about = entry.about?.let { subject ->
                val path = when (subject.kind) {
                    ChangeKind.EPISODE -> "/episodes/${subject.code ?: subject.id}"
                    ChangeKind.SESSION -> "/sessions/${subject.id}"
                    ChangeKind.ORGANISATION -> "/organizacije/${subject.id}"
                    ChangeKind.POST -> subject.path ?: "/write/${subject.id}"
                    else -> "/people/${subject.id}"
                }
                " · [${DiscordUi.escaped(listOfNotNull(subject.code, subject.name).joinToString(" "))}](${config.siteUrl}$path)"
            }.orEmpty()
            val via = if (entry.client == DISCORD_CLIENT) " (Discord)" else ""
            "**${DiscordUi.escaped(entry.actor ?: "MetaOS")}**$via ${DiscordUi.escaped(DiscordUi.cut(entry.summary, 300))}$about"
        }
        lines.fold(mutableListOf<MutableList<String>>()) { messages, line ->
            val last = messages.lastOrNull()
            if (last == null || last.sumOf { it.length + 1 } + line.length > 1900) messages += mutableListOf(line) else last += line
            messages
        }.forEach { message ->
            try {
                api.send(config.activityChannel, mapOf(
                    "content" to message.joinToString("\n"), "flags" to SUPPRESS_EMBEDS,
                    "allowed_mentions" to mapOf("parse" to emptyList<String>()),
                ))
            } catch (e: Exception) {
                log.warn("Couldn't tell the activity channel: {}", e.message)
            }
        }
    }

    /** What needs attention, each weekday morning, once, in the production channel; nothing when nothing does */
    @Scheduled(cron = "\${metaos.discord.attention-cron:0 0 8 * * MON-FRI}", zone = "Europe/Ljubljana")
    fun morning() {
        if (!config.enabled || config.productionChannel.isBlank()) return
        writing.executeWithoutResult {
            if (!locked(ATTENTION_LOCK)) return@executeWithoutResult
            val today = LocalDate.now(LJUBLJANA).toEpochDay()
            if (position("attention") == today) return@executeWithoutResult
            val concerns = attention.concerns()
            if (concerns.isNotEmpty()) {
                api.send(config.productionChannel, cards.attention(concerns, private = false, heading = "Dobro jutro! To potrebuje pozornost"))
            }
            save("attention", today)
        }
    }

    // What may well work in a while: Discord's or the database's trouble, not what was asked of them
    private fun Exception.forNow() = this is DiscordUnavailable || this is DiscordRateLimited ||
        this is TransientDataAccessException || this is DataAccessResourceFailureException || this is CannotCreateTransactionException

    private fun locked(key: Long) = jdbc.queryForObject("select pg_try_advisory_xact_lock(?)", Boolean::class.java, key) == true

    private fun position(name: String): Long? =
        jdbc.queryForList("select position from discord_cursors where name = ?", Long::class.java, name).firstOrNull()

    private fun save(name: String, position: Long) {
        jdbc.update(
            "insert into discord_cursors (name, position) values (?, ?) on conflict (name) do update set position = excluded.position, updated_at = now()",
            name, position,
        )
    }
}

/**
 * Keeps the team's role in the server (metaos.discord.team-role) in step with who's staff in Keycloak (metaos-user),
 * every ten minutes, as one pod: whoever is staff and in the server gets it, whoever isn't loses it. Never takes it from
 * everyone, as when Keycloak says there's no staff, which is more likely a mistake. Needs the bot's Manage Roles, its
 * role above the team's, and the Server Members intent.
 */
@Component
class DiscordRoles(
    private val config: DiscordConfig,
    private val api: DiscordApi,
    private val users: DiscordUsers,
    private val jdbc: JdbcTemplate,
    transactions: PlatformTransactionManager,
) {
    private val log = LoggerFactory.getLogger(DiscordRoles::class.java)
    private val writing = TransactionTemplate(transactions)

    @Scheduled(fixedDelayString = "\${metaos.discord.roles-every:10m}", initialDelayString = "\${metaos.discord.roles-after:2m}")
    fun sync() {
        if (!config.enabled || config.teamRole.isBlank() || config.guildId.isBlank() || !users.enabled) return
        writing.executeWithoutResult {
            if (jdbc.queryForObject("select pg_try_advisory_xact_lock(?)", Boolean::class.java, ROLES_LOCK) != true) return@executeWithoutResult
            try {
                sync(users.staffDiscordIds().keys)
            } catch (e: Exception) {
                log.warn("Couldn't keep the team's role in Discord in step: {}", e.message)
            }
        }
    }

    /** Gives [staff] the team's role and takes it from the rest; what it changed, as (added, removed) */
    fun sync(staff: Set<String>): Pair<Int, Int> {
        if (staff.isEmpty()) return 0 to 0
        var added = 0
        var removed = 0
        members().forEach { member ->
            val id = member.path("user").path("id").asString()
            if (member.path("user").path("bot").asBoolean(false)) return@forEach
            val has = member.path("roles").any { it.asString() == config.teamRole }
            val path = "/guilds/${config.guildId}/members/$id/roles/${config.teamRole}"
            when {
                id in staff && !has -> api.put(path).also { added++ }
                id !in staff && has -> api.delete(path).also { removed++ }
            }
        }
        if (added + removed > 0) log.info("The team's role in Discord: {} given, {} taken", added, removed)
        return added to removed
    }

    private fun members(): Sequence<JsonNode> = sequence {
        var after = "0"
        while (true) {
            val page = api.get("/guilds/${config.guildId}/members?limit=1000&after=$after")?.toList().orEmpty()
            yieldAll(page)
            if (page.size < 1000) break
            after = page.last().path("user").path("id").asString()
        }
    }
}

/**
 * Iva's connection to Discord's Gateway, for what only it tells: messages in the forum's threads, which become comments
 * (DiscordThreads.heard). One pod holds it, by an advisory lock on a connection of its own, as Changes listens on one;
 * the other takes over once that's gone. Without a forum, or with metaos.discord.gateway off, there's none.
 */
@Component
class DiscordGateway(
    private val config: DiscordConfig,
    private val api: DiscordApi,
    private val database: JdbcConnectionDetails,
    private val threads: DiscordThreads,
    private val json: JsonMapper,
) : SmartLifecycle {
    private val log = LoggerFactory.getLogger(DiscordGateway::class.java)
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    private val timers = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("discord-gateway-", 0).factory())
    private val dispatches = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("discord-dispatch").factory())

    @Volatile private var running = false
    @Volatile private var lock: Connection? = null
    @Volatile private var socket: WebSocket? = null
    @Volatile private var heartbeat: ScheduledFuture<*>? = null
    @Volatile private var acknowledged = true
    @Volatile private var sequence: Long? = null
    @Volatile private var sessionId: String? = null
    @Volatile private var resumeUrl: String? = null
    @Volatile private var failures = 0
    // Each connection's callbacks act only while it's the current one
    private val generation = AtomicInteger()

    /** Whether this pod holds the Gateway and is connected to it */
    val connected get() = socket != null && sessionId != null

    override fun start() {
        running = true
    }

    override fun stop() {
        running = false
        disconnect()
        lock?.let { runCatching { it.close() } }
        lock = null
    }

    override fun isRunning() = running

    @Scheduled(fixedDelayString = "\${metaos.discord.gateway-check:30s}", initialDelayString = "\${metaos.discord.gateway-after:15s}")
    fun check() {
        if (!running || !config.enabled || !config.gateway || config.forumChannel.isBlank()) return
        val held = lock
        try {
            if (held == null) {
                val connection = PGSimpleDataSource().apply {
                    setUrl(database.jdbcUrl)
                    user = database.username
                    password = database.password
                    applicationName = "metaos-discord-gateway"
                    tcpKeepAlive = true
                }.connection
                val got = connection.createStatement().use { statement ->
                    statement.executeQuery("select pg_try_advisory_lock($GATEWAY_LOCK)").use { it.next() && it.getBoolean(1) }
                }
                if (!got) return connection.close()
                lock = connection
                log.info("This pod holds Discord's Gateway")
                connect(resume = false)
            } else if (!held.isValid(5)) {
                // Another pod may hold it by now
                log.warn("Lost the lock on Discord's Gateway")
                disconnect()
                runCatching { held.abort { it.run() } }
                lock = null
            }
        } catch (e: Exception) {
            log.warn("Couldn't check on Discord's Gateway: {}", e.message)
        }
    }

    private fun connect(resume: Boolean) {
        if (!running || lock == null) return
        val mine = generation.incrementAndGet()
        val base = (if (resume) resumeUrl else null) ?: api.get("/gateway/bot")?.path("url")?.asString() ?: "wss://gateway.discord.gg"
        http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(10))
            .buildAsync(URI.create("$base/?v=10&encoding=json"), Listener(mine, resume))
            .whenComplete { opened, e ->
                if (e != null) {
                    log.warn("Couldn't connect to Discord's Gateway: {}", e.message)
                    later(resume)
                } else if (generation.get() == mine) {
                    socket = opened
                } else {
                    opened.abort()
                }
            }
    }

    private fun disconnect() {
        generation.incrementAndGet()
        heartbeat?.cancel(false)
        heartbeat = null
        socket?.abort()
        socket = null
    }

    // Again in a while, ever longer after failures, up to a couple of minutes
    private fun later(resume: Boolean) {
        disconnect()
        if (!running) return
        val wait = minOf(1000L shl minOf(failures++, 7), 120_000L) + ThreadLocalRandom.current().nextLong(1000, 5000)
        timers.schedule({ connect(resume && sessionId != null) }, wait, TimeUnit.MILLISECONDS)
    }

    private fun send(payload: Map<String, Any?>) {
        val socket = socket ?: return
        synchronized(this) { socket.sendText(json.writeValueAsString(payload), true).join() }
    }

    private fun beat(mine: Int) {
        if (generation.get() != mine) return
        if (!acknowledged) {
            log.info("Discord's Gateway stopped answering: connecting again")
            return later(resume = true)
        }
        acknowledged = false
        send(mapOf("op" to 1, "d" to sequence))
    }

    private fun receive(mine: Int, resume: Boolean, text: String) {
        val payload = json.readTree(text)
        payload.path("s").takeIf { it.isNumber }?.let { sequence = it.asLong() }
        when (payload.path("op").asInt()) {
            10 -> {
                val interval = payload.path("d").path("heartbeat_interval").asLong(41_250)
                acknowledged = true
                heartbeat?.cancel(false)
                heartbeat = timers.scheduleAtFixedRate(
                    { runCatching { beat(mine) } }, (interval * ThreadLocalRandom.current().nextDouble()).toLong(), interval, TimeUnit.MILLISECONDS,
                )
                if (resume && sessionId != null) {
                    send(mapOf("op" to 6, "d" to mapOf("token" to config.botToken, "session_id" to sessionId, "seq" to sequence)))
                } else {
                    send(mapOf("op" to 2, "d" to mapOf(
                        "token" to config.botToken,
                        "intents" to INTENTS,
                        "properties" to mapOf("os" to "linux", "browser" to "metaos", "device" to "metaos"),
                    )))
                }
            }
            11 -> acknowledged = true
            1 -> send(mapOf("op" to 1, "d" to sequence))
            7 -> later(resume = true)
            9 -> {
                if (!payload.path("d").asBoolean(false)) sessionId = null
                later(resume = sessionId != null)
            }
            0 -> {
                val type = payload.path("t").asString()
                val d = payload.path("d")
                when (type) {
                    "READY" -> {
                        sessionId = d.path("session_id").asString()
                        resumeUrl = d.path("resume_gateway_url").asString(null)
                        failures = 0
                        log.info("Connected to Discord's Gateway as {}", d.path("user").path("username").asString())
                    }
                    "RESUMED" -> failures = 0
                    else -> dispatches.execute {
                        try {
                            threads.heard(type, d)
                        } catch (e: Exception) {
                            log.warn("Couldn't take Discord's {}: {}", type, e.message)
                        }
                    }
                }
            }
        }
    }

    private inner class Listener(private val mine: Int, private val resume: Boolean) : WebSocket.Listener {
        private val text = StringBuilder()

        override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
            text.append(data)
            if (last) {
                val message = text.toString()
                text.setLength(0)
                // On the timers' one thread, in order, and never sending from the socket's own
                timers.execute {
                    if (generation.get() == mine) {
                        try {
                            receive(mine, resume, message)
                        } catch (e: Exception) {
                            log.warn("Couldn't read Discord's Gateway: {}", e.message)
                        }
                    }
                }
            }
            webSocket.request(1)
            return null
        }

        override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String?): CompletionStage<*>? {
            if (generation.get() != mine) return null
            when (statusCode) {
                // Its token, its version or its intents are wrong: connecting again won't help, until they're fixed
                4004, 4010, 4011, 4012, 4013, 4014 -> {
                    log.error("Discord's Gateway won't take Iva ({}): {}", statusCode, reason)
                    disconnect()
                }
                4007, 4009 -> {
                    sessionId = null
                    later(resume = false)
                }
                else -> later(resume = true)
            }
            return null
        }

        override fun onError(webSocket: WebSocket, error: Throwable) {
            if (generation.get() != mine) return
            log.warn("Discord's Gateway broke: {}", error.message)
            later(resume = true)
        }
    }

    private companion object {
        // GUILDS, GUILD_MESSAGES and MESSAGE_CONTENT, which has to be on in the Developer Portal
        const val INTENTS = (1 shl 0) or (1 shl 9) or (1 shl 15)
    }
}
