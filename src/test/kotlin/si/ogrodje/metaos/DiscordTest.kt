package si.ogrodje.metaos

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a request to the stand-in Discord was: its method, path and body, and how it answered */
data class DiscordCall(val method: String, val path: String, val body: JsonNode?, val status: Int = 200)

/**
 * Iva (Discord.kt): what Discord sends to /discord/interactions, signed, answered as whoever used it, through MetaOS's
 * own tools; and what Iva tells Discord (DiscordFeed, DiscordThreads), against a stand-in Discord that answers as the
 * real one does
 */
@SpringBootTest(
    properties = [
        "metaos.discord.bot-token=bot-token",
        "metaos.discord.application-id=app-1",
        "metaos.discord.guild-id=guild-1",
        "metaos.discord.team-channels=team-1",
        "metaos.discord.forum-channel=forum-1",
        "metaos.discord.activity-channel=activity-1",
        "metaos.discord.site-url=https://ogrodje.si",
        "metaos.discord.gateway=false",
        // The feed only when a test asks it, and of what was just done
        "metaos.discord.feed-after=1h",
        "metaos.discord.feed-settled=0s",
    ],
)
@AutoConfigureMockMvc
@Import(TestcontainersConfig::class)
class DiscordTest @Autowired constructor(
    private val mvc: MockMvc,
    private val json: JsonMapper,
    private val episodes: EpisodesRepository,
    private val episodesMCP: EpisodesMCP,
    private val commentsMCP: CommentsMCP,
    private val auditLog: AuditLog,
    private val feed: DiscordFeed,
    private val threads: DiscordThreads,
    private val tools: LocalTools,
    private val jdbc: JdbcTemplate,
) {

    @TestConfiguration
    class Config {
        // Keycloak's users, as their Discord accounts are linked to them
        @Bean
        @Primary
        fun discordUsers(json: JsonMapper) = object : DiscordUsers("http://issuer.invalid/realms/metaos", "metaos-discord", "secret", json) {
            override val enabled get() = true
            override fun find(discordId: String): DiscordUser? = PEOPLE[discordId]
            override fun staffDiscordIds() = PEOPLE.values.filter { it.staff }.associate { it.discordId to it.subject }
        }
    }

    @AfterEach
    fun signOut() {
        SecurityContextHolder.clearContext()
        calls.clear()
        refusingPosts = false
    }

    private fun send(interaction: Map<String, Any?>, signedBy: KeyPair = KEYS, at: Instant = Instant.now()): JsonNode {
        val body = json.writeValueAsBytes(interaction)
        val timestamp = at.epochSecond.toString()
        val signature = Signature.getInstance("Ed25519").run {
            initSign(signedBy.private)
            update(timestamp.toByteArray())
            update(body)
            HexFormat.of().formatHex(sign())
        }
        val response = mvc.post("/discord/interactions") {
            contentType = MediaType.APPLICATION_JSON
            content = body
            header("X-Signature-Ed25519", signature)
            header("X-Signature-Timestamp", timestamp)
        }.andReturn().response
        return json.readTree(response.contentAsString.ifEmpty { "{}" }).also { (it as tools.jackson.databind.node.ObjectNode).put("status", response.status) }
    }

    private fun command(user: String, name: String, vararg options: Pair<String, Any?>, channel: String = "chat-1", token: String = UUID.randomUUID().toString()) = mapOf(
        "type" to 2, "id" to "i-$token", "application_id" to "app-1", "token" to token, "guild_id" to "guild-1", "channel_id" to channel,
        "member" to mapOf("user" to mapOf("id" to user, "username" to user)),
        "data" to mapOf("id" to "c-$name", "name" to name, "type" to 1, "options" to options.map { (n, v) -> mapOf("name" to n, "type" to 3, "value" to v) }),
    )

    private fun button(user: String, customId: String, channel: String = "chat-1", token: String = UUID.randomUUID().toString()) = mapOf(
        "type" to 3, "id" to "i-$token", "application_id" to "app-1", "token" to token, "guild_id" to "guild-1", "channel_id" to channel,
        "member" to mapOf("user" to mapOf("id" to user, "username" to user)),
        "data" to mapOf("custom_id" to customId, "component_type" to 2),
    )

    // The deferred reply's edit, once the work is done
    private fun reply(token: String): DiscordCall {
        val until = System.nanoTime() + Duration.ofSeconds(15).toNanos()
        while (System.nanoTime() < until) {
            calls.firstOrNull { it.method == "PATCH" && it.path == "/webhooks/app-1/$token/messages/@original" }?.let { return it }
            Thread.sleep(50)
        }
        throw AssertionError("No reply to $token: $calls")
    }

    private fun texts(message: JsonNode?): String = buildString {
        fun walk(node: JsonNode?) {
            when {
                node == null -> {}
                node.isObject -> {
                    if (node.path("type").asInt() == 10) append(node.path("content").asString()).append('\n')
                    node.properties().forEach { (_, v) -> walk(v) }
                }
                node.isArray -> node.forEach(::walk)
            }
        }
        walk(message)
        message?.path("content")?.takeIf { it.isString }?.let { append(it.asString()) }
    }

    @Test
    fun `answers Discord's pings, and only what it signed`() {
        assertEquals(1, send(mapOf("type" to 1, "id" to "p", "token" to "t")).path("type").asInt())
        assertEquals(401, send(mapOf("type" to 1, "id" to "p", "token" to "t"), signedBy = generate()).path("status").asInt())
        // Not one sent long ago and replayed
        assertEquals(401, send(mapOf("type" to 1, "id" to "p", "token" to "t"), at = Instant.now().minusSeconds(3600)).path("status").asInt())
    }

    @Test
    fun `declares its commands to the server as MetaOS starts`() {
        val declared = declarations.firstOrNull()
        assertNotNull(declared, "Iva declared no commands")
        val names = declared.map { it.path("name").asString() }
        assertTrue(names.containsAll(listOf("search", "episode", "idea", "ideas", "events", "attention", "ask", "tool", "whoami", "Shrani kot idejo")), names.toString())
    }

    @Test
    fun `tells someone it doesn't know how to be known, and members that it's the team's`() {
        val stranger = send(command("d-nobody", "search", "query" to "passkeys"))
        assertEquals(4, stranger.path("type").asInt())
        assertTrue(texts(stranger.path("data")).contains("Iva vas še ne pozna"), stranger.toString())
        assertEquals(DiscordUi.EPHEMERAL, stranger.path("data").path("flags").asInt() and DiscordUi.EPHEMERAL)

        val member = send(command("d-bor", "search", "query" to "passkeys"))
        assertTrue(texts(member.path("data")).contains("samo za ekipo"), member.toString())
        assertTrue(calls.none { it.path.startsWith("/webhooks") }, calls.toString())
    }

    @Test
    fun `adds an idea as whoever asked, which the history says was through Discord`() {
        val token = "idea-1"
        val deferred = send(command("d-ana", "idea", "title" to "Passkeys v Discordu", "summary" to "Kako brez gesel.", token = token))
        // Deferred, for them only, as it's not one of the team's channels
        assertEquals(5, deferred.path("type").asInt())
        assertEquals(DiscordUi.EPHEMERAL, deferred.path("data").path("flags").asInt())

        val answer = reply(token).body
        assertTrue(texts(answer).contains("Passkeys v Discordu"), answer.toString())
        val idea = assertNotNull(episodes.findAll().firstOrNull { it.title == "Passkeys v Discordu" })
        assertEquals(EpisodeStatus.IDEA, idea.status)
        assertEquals("Kako brez gesel.", idea.tinySummary)
        val created = jdbc.queryForMap(
            "select actor_id, client, tool from audit_log where table_name = 'episodes' and row_id = ? and operation = 'INSERT'", idea.id,
        )
        assertEquals(mapOf("actor_id" to "ana-sub", "client" to DISCORD_CLIENT, "tool" to "create_episode"), created)
    }

    @Test
    fun `answers the team's questions for everyone only in the team's channels`() {
        signInAs("ana-sub")
        episodesMCP.create(code = "dc-201", title = "Kriptografija za vse")
        SecurityContextHolder.clearContext()
        val everyone = send(command("d-ana", "search", "query" to "kriptografija", channel = "team-1", token = "team-search"))
        assertEquals(0, everyone.path("data").path("flags").asInt() and DiscordUi.EPHEMERAL)
        assertTrue(texts(reply("team-search").body).contains("Kriptografija za vse"))

        val elsewhere = send(command("d-ana", "search", "query" to "kriptografija", token = "chat-search"))
        assertEquals(DiscordUi.EPHEMERAL, elsewhere.path("data").path("flags").asInt())
        reply("chat-search")
    }

    @Test
    fun `votes on an idea with its card's buttons, as whoever pressed them, and a second press takes it back`() {
        signInAs("ana-sub")
        val idea = checkNotNull(episodesMCP.create(code = "dc-301", title = "Rust v produkciji").id)
        SecurityContextHolder.clearContext()

        assertEquals(6, send(button("d-ana", "iva:vote:$idea:UP", token = "vote-1")).path("type").asInt())
        assertTrue(texts(reply("vote-1").body).contains("Glasovi:** 1"))
        assertEquals(1, jdbc.queryForObject("select sum(value) from idea_votes where episode_id = ? and voter_id = 'ana-sub'", Int::class.java, idea))

        send(button("d-ana", "iva:vote:$idea:UP", token = "vote-2"))
        reply("vote-2")
        assertEquals(0, jdbc.queryForObject("select count(*) from idea_votes where episode_id = ?", Int::class.java, idea))
    }

    @Test
    fun `asks before a tool that changes or deletes, and calls one that reads`() {
        val destructive = tools.tools.values.first { it.destructive }
        send(command("d-ana", "tool", "name" to destructive.name, token = "tool-1"))
        assertTrue(texts(reply("tool-1").body).contains("confirm"))

        send(command("d-ana", "tool", "name" to "list_shows", "arguments" to "{}", token = "tool-2"))
        assertTrue(texts(reply("tool-2").body).contains("list_shows"))

        send(command("d-ana", "tool", "name" to "list_shows", "arguments" to """{"nope": 1}""", token = "tool-3"))
        assertTrue(texts(reply("tool-3").body).contains("has no parameters"))
    }

    @Test
    fun `MetaOS's tools are called in MetaOS by their parameters' names, as MCP's JSON has them`() {
        assertTrue(tools.tools.keys.containsAll(listOf("search", "create_episode", "vote_on_idea", "comment_on_episode")))
        assertTrue(tools.find("search").readOnly)
        assertFalse(tools.find("create_episode").readOnly)
        signInAs("ana-sub")
        val created = tools.call("create_episode", mapOf("title" to "Lokalno orodje", "code" to "dc-401")) as EpisodeDto
        assertEquals("dc-401", created.code)
        assertEquals("Lokalno orodje", (tools.call("get_episode", mapOf("code" to "dc-401")) as EpisodeDetailsDto).title)
        kotlin.test.assertFailsWith<IllegalArgumentException> { tools.call("create_episode", emptyMap()) }
        kotlin.test.assertFailsWith<IllegalArgumentException> { tools.call("no_such_tool", emptyMap()) }
    }

    @Test
    fun `tells the forum of a new idea, its comments in its thread, and takes the thread's messages as comments`() {
        val start = auditLog.latestId()
        signInAs("ana-sub")
        val idea = checkNotNull(episodesMCP.create(code = "dc-501", title = "Forum ideja").id)
        SecurityContextHolder.clearContext()
        feed.tell(auditLog.toldAfter(start, 200, Duration.ZERO))

        val post = assertNotNull(calls.firstOrNull { it.method == "POST" && it.path == "/channels/forum-1/threads" })
        assertEquals("dc-501 · Forum ideja", post.body?.path("name")?.asString())
        assertTrue(texts(post.body?.path("message")).contains("Forum ideja"))
        val thread = assertNotNull(threads.of(idea))
        // What the team did, in the activity channel
        assertTrue(calls.any { it.method == "POST" && it.path == "/channels/activity-1/messages" && texts(it.body).contains("ana") }, calls.toString())

        // A comment in MetaOS is told in the thread
        val before = auditLog.latestId()
        signInAs("ana-sub")
        val comment = commentsMCP.commentOnEpisode("dc-501", "Odlična ideja!")
        SecurityContextHolder.clearContext()
        calls.clear()
        feed.tell(auditLog.toldAfter(before, 200, Duration.ZERO))
        val told = assertNotNull(calls.firstOrNull { it.method == "POST" && it.path == "/channels/$thread/messages" })
        assertTrue(texts(told.body).contains("Odlična ideja!"))
        assertEquals(1, jdbc.queryForObject("select count(*) from discord_messages where comment_id = ? and not from_discord", Int::class.java, comment.id))

        // A message in the thread, by someone on the team, is their comment, through Discord, and isn't told back
        val heard = auditLog.latestId()
        threads.heard("MESSAGE_CREATE", json.readTree(
            """{"id":"m-77","channel_id":"$thread","type":0,"content":"Se strinjam.","author":{"id":"d-ana","username":"ana"},"attachments":[]}""",
        ))
        val fromDiscord = jdbc.queryForMap("select comment_id, from_discord, discord_user_id from discord_messages where message_id = 'm-77'")
        assertEquals(true, fromDiscord["from_discord"])
        val made = jdbc.queryForMap("select body, author_id from comments where id = ?", fromDiscord["comment_id"])
        assertEquals(mapOf("body" to "Se strinjam.", "author_id" to "ana-sub"), made)
        calls.clear()
        feed.tell(auditLog.toldAfter(heard, 200, Duration.ZERO))
        assertTrue(calls.none { it.path == "/channels/$thread/messages" }, calls.toString())

        // Its edit follows it; someone not on the team isn't heard
        threads.heard("MESSAGE_UPDATE", json.readTree("""{"id":"m-77","channel_id":"$thread","content":"Se zelo strinjam."}"""))
        assertEquals("Se zelo strinjam.", jdbc.queryForObject("select body from comments where id = ?", String::class.java, fromDiscord["comment_id"]))
        threads.heard("MESSAGE_CREATE", json.readTree(
            """{"id":"m-78","channel_id":"$thread","type":0,"content":"Jaz tudi!","author":{"id":"d-bor","username":"bor"},"attachments":[]}""",
        ))
        assertNull(jdbc.queryForList("select comment_id from discord_messages where message_id = 'm-78'").firstOrNull())
    }

    @Test
    fun `an idea's card has buttons Discord takes, in the forum and as a reply`() {
        signInAs("ana-sub")
        val idea = checkNotNull(episodesMCP.create(code = "dc-502", title = "Glasovi").id)
        SecurityContextHolder.clearContext()
        // The stand-in refuses a button's emoji Discord doesn't know, as Discord does
        threads.open(idea)
        assertNotNull(threads.of(idea))
        val post = calls.first { it.path == "/channels/forum-1/threads" }
        assertEquals(200, post.status)
        val buttons = post.body?.findValues("emoji").orEmpty().map { it.path("name").asString() }
        assertTrue(buttons.containsAll(listOf("👍", "👎")), buttons.toString())

        send(command("d-ana", "episode", "episode" to "dc-502", token = "card-1"))
        val answer = reply("card-1")
        assertEquals(200, answer.status, answer.toString())
        assertTrue(texts(answer.body).contains("Glasovi"))
    }

    @Test
    fun `a row Discord refuses is passed over, and the feed goes on, telling the activity channel once`() {
        jdbc.update(
            "insert into discord_cursors (name, position) values ('feed', ?) on conflict (name) do update set position = excluded.position",
            auditLog.latestId(),
        )
        refusingPosts = true
        signInAs("ana-sub")
        val idea = checkNotNull(episodesMCP.create(code = "dc-503", title = "Zavrnjena objava").id)
        SecurityContextHolder.clearContext()

        // Discord refuses its post, which used to roll the feed's cursor back, so it told the same again every round
        feed.tell()
        assertNull(threads.of(idea))
        assertTrue(calls.any { it.path == "/channels/forum-1/threads" })
        assertEquals(1, calls.count { it.path == "/channels/activity-1/messages" }, calls.toString())
        val created = jdbc.queryForObject("select max(id) from audit_log where table_name = 'episodes' and row_id = ?", Long::class.java, idea)
        assertTrue(jdbc.queryForObject("select position from discord_cursors where name = 'feed'", Long::class.java)!! >= created!!)

        calls.clear()
        feed.tell()
        assertTrue(calls.isEmpty(), calls.toString())
    }

    @Test
    fun `a post someone on the team makes in the forum is an idea, by its title`() {
        threads.heard("THREAD_CREATE", json.readTree("""{"id":"t-900","parent_id":"forum-1","newly_created":true,"name":"Zero trust"}"""))
        threads.heard("MESSAGE_CREATE", json.readTree(
            """{"id":"t-900","channel_id":"t-900","type":0,"content":"Kako Cloudflare Access varuje strani.","author":{"id":"d-ana","username":"ana"},"attachments":[]}""",
        ))
        val idea = assertNotNull(episodes.findAll().firstOrNull { it.title == "Zero trust" })
        assertEquals("Kako Cloudflare Access varuje strani.", idea.tinySummary)
        assertEquals("t-900", threads.of(checkNotNull(idea.id)))
        assertTrue(calls.any { it.method == "POST" && it.path == "/channels/t-900/messages" })
    }

    private fun signInAs(subject: String) {
        SecurityContextHolder.getContext().authentication = PEOPLE.values.first { it.subject == subject }.token()
    }

    companion object {
        private fun generate(): KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

        private val KEYS = generate()

        val PEOPLE = listOf(
            DiscordUser("d-ana", "ana-sub", "ana", "Ana Novak", "ana@example.com", true, setOf(MEMBER_ROLE, APPROVED_ROLE)),
            DiscordUser("d-bor", "bor-sub", "bor", "Bor Kranjc", "bor@example.com", true, setOf(MEMBER_ROLE)),
        ).associateBy { it.discordId }

        val calls = ConcurrentLinkedQueue<DiscordCall>()

        // The stand-in refuses the forum's posts, as Discord refuses a body it won't take
        @Volatile
        var refusingPosts = false
        val declarations = ConcurrentLinkedQueue<List<JsonNode>>()
        private val ids = AtomicInteger()
        private val mapper = JsonMapper.builder().build()

        // Discord's API, as it answers Iva
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                val path = exchange.requestURI.path.removePrefix("/api/v10")
                val body = exchange.requestBody.readAllBytes().takeIf { it.isNotEmpty() }?.let { mapper.readTree(it) }
                val call = DiscordCall(exchange.requestMethod, path, body)
                val refused = body?.let(::invalidEmoji) ?: if (refusingPosts && path == "/channels/forum-1/threads") "message.components" else null
                val answer = when {
                    refused != null -> {
                        calls += call.copy(status = 400)
                        """{"code":50035,"message":"Invalid Form Body","errors":${refusal(refused)}}"""
                    }
                    path.startsWith("/applications/") && path.endsWith("/commands") -> {
                        declarations += body?.toList().orEmpty()
                        "[]"
                    }
                    else -> {
                        calls += call
                        when {
                            call.method == "POST" && path == "/channels/forum-1/threads" -> """{"id":"thread-${ids.incrementAndGet()}"}"""
                            call.method == "POST" && path.endsWith("/messages") -> """{"id":"msg-${ids.incrementAndGet()}"}"""
                            call.method == "GET" && path.startsWith("/channels/") -> """{"id":"${path.removePrefix("/channels/")}","name":"Zero trust"}"""
                            else -> "{}"
                        }
                    }
                }
                val bytes = answer.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(if (refused != null) 400 else 200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }

        // Where a body has a component's emoji, by its name, that isn't one, as Discord refuses it ("Invalid emoji")
        private fun invalidEmoji(node: JsonNode, path: List<String> = emptyList()): String? {
            val emoji = node.path("emoji")
            if (emoji.isObject && emoji.path("id").isMissingNode) {
                val name = emoji.path("name").asString("")
                if (name.isEmpty() || !name.codePoints().allMatch { Character.isEmoji(it) || Character.isEmojiComponent(it) }) {
                    return (path + listOf("emoji", "name")).joinToString(".")
                }
            }
            return when {
                node.isObject -> node.properties().firstNotNullOfOrNull { (key, value) -> invalidEmoji(value, path + key) }
                node.isArray -> node.values().withIndex().firstNotNullOfOrNull { (i, value) -> invalidEmoji(value, path + i.toString()) }
                else -> null
            }
        }

        // Discord's errors for a field, nested by its path
        private fun refusal(path: String): String = path.split('.').foldRight(
            """{"_errors":[{"code":"BUTTON_COMPONENT_INVALID_EMOJI","message":"Invalid emoji"}]}""",
        ) { key, inner -> """{"$key":$inner}""" }

        @JvmStatic
        @DynamicPropertySource
        fun discord(registry: DynamicPropertyRegistry) {
            registry.add("metaos.discord.api-url") { "http://127.0.0.1:${server.address.port}/api/v10" }
            // The app's public key, as the Developer Portal shows it: its 32 bytes in hex
            registry.add("metaos.discord.public-key") { HexFormat.of().formatHex(KEYS.public.encoded.takeLast(32).toByteArray()) }
        }

        @JvmStatic
        @AfterAll
        fun stop() = server.stop(0)
    }
}
