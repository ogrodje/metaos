package si.ogrodje.metaos

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.request.RequestPostProcessor
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Blogs (OG-143, Posts.kt): staff turn writing on for a member, who then writes and publishes at once; what they write
 * is a draft nobody else sees until it's published; staff hide what shouldn't be there; members vote. Over MCP and
 * GraphQL alike.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfig::class)
class PostsTest @Autowired constructor(
    private val mvc: MockMvc,
    private val jdbc: JdbcTemplate,
    private val history: History,
) {

    // Each test's own people, so the tests don't see each other's
    private val run = UUID.randomUUID().toString().take(8)
    private val ana = UUID.randomUUID()
    private val mia = UUID.randomUUID()
    private val bor = UUID.randomUUID()

    private fun member(name: String, email: String, roles: Map<String, Any> = MEMBER) = jwt().jwt {
        it.subject("$name-$run").claim("preferred_username", "$name$run").claim("azp", "metaos-ui").claim("realm_access", roles)
            .claim("email", email).claim("email_verified", true)
            .claim("scope", "openid profile email $API_ACCOUNT_SCOPE $API_READ_SCOPE $API_WRITE_SCOPE $MCP_SCOPE")
    }

    // Ana is staff; Mia a member the team turns writing on for; Bor a member who isn't a writer; Cene a member nobody
    // in MetaOS is
    private val staff = member("ana", "ana.$run@example.com", APPROVED)
    private val writer = member("mia", "mia.$run@example.com")
    private val reader = member("bor", "bor.$run@example.com")
    private val stranger = member("cene", "cene.$run@example.com")

    @BeforeEach
    fun people() {
        SecurityContextHolder.clearContext()
        jdbc.update("insert into people (id, name, email) values (?, ?, ?)", ana, "Ana Novak $run", "ana.$run@example.com")
        jdbc.update("insert into people (id, name, email) values (?, ?, ?)", mia, "Mia Čuk $run", "mia.$run@example.com")
        jdbc.update("insert into people (id, name, email) values (?, ?, ?)", bor, "Bor Bor $run", "bor.$run@example.com")
    }

    @Suppress("UNCHECKED_CAST")
    private fun mcp(method: String, params: String, auth: RequestPostProcessor) = mvc.post("/mcp") {
        contentType = MediaType.APPLICATION_JSON
        accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
        content = """{"jsonrpc":"2.0","id":1,"method":"$method","params":$params}"""
        with(auth)
    }.andExpect { status { isOk() } }.andReturn().response.contentAsString.let { parse(it)["result"] as Map<String, Any?> }

    private fun call(name: String, arguments: Map<String, Any?>, auth: RequestPostProcessor) =
        mcp("tools/call", JsonMapper.builder().build().writeValueAsString(mapOf("name" to name, "arguments" to arguments)), auth)

    private fun Map<String, Any?>.text() = ((this["content"] as List<*>).single() as Map<*, *>)["text"] as String

    /** A tool's answer, which has to be one, not an error */
    private fun tool(name: String, arguments: Map<String, Any?>, auth: RequestPostProcessor): Map<String, Any?> {
        val result = call(name, arguments, auth)
        assertNotEquals(true, result["isError"], "$name: ${result.text()}")
        return parse(result.text())
    }

    /** A tool's answer that's a list */
    @Suppress("UNCHECKED_CAST")
    private fun list(name: String, arguments: Map<String, Any?>, auth: RequestPostProcessor): List<Map<String, Any?>> {
        val result = call(name, arguments, auth)
        assertNotEquals(true, result["isError"], "$name: ${result.text()}")
        return JsonMapper.builder().build().readValue(result.text(), List::class.java) as List<Map<String, Any?>>
    }

    /** Why a tool refused */
    private fun refused(name: String, arguments: Map<String, Any?>, auth: RequestPostProcessor): String {
        val result = call(name, arguments, auth)
        assertEquals(true, result["isError"], "$name should have failed: ${result.text()}")
        return result.text()
    }

    @Suppress("UNCHECKED_CAST")
    private fun graphql(query: String, auth: RequestPostProcessor? = null): Map<String, Any?> {
        val request = MockMvcRequestBuilders.post("/graphql").contentType(MediaType.APPLICATION_JSON)
            .content(JsonMapper.builder().build().writeValueAsString(mapOf("query" to query)))
        auth?.let(request::with)
        return parse(mvc.perform(request).andExpect(status().isOk).andReturn().response.contentAsString)
    }

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.data(field: String) = (this["data"] as Map<String, Any?>?)?.get(field) as Map<String, Any?>?

    private fun handleOf(person: UUID) = jdbc.queryForObject("select handle from people where id = ?", String::class.java, person)

    private fun enableWriter() = tool("set_person_writer", mapOf("personId" to mia.toString(), "writer" to true), staff)

    @Test
    fun `everyone has a handle from their name, the first that's free, never one of the site's own`() {
        // However they're added: by SQL, as the seed and these tests add them
        assertEquals("bor-bor-$run", handleOf(bor))
        // Over MCP, which has it at once
        val created = tool("create_person", mapOf("name" to "Đuro Ćosić Müller $run"), staff)
        assertEquals("duro-cosic-muller-$run", created["handle"])
        // Two of one name, and one whose name is someone's handle from before
        assertEquals("duro-cosic-muller-$run-2", tool("create_person", mapOf("name" to "Đuro Ćosić Müller $run"), staff)["handle"])
        tool("set_person_handle", mapOf("personId" to bor.toString(), "handle" to "bor-pise-$run"), staff)
        assertEquals("bor-bor-$run-2", tool("create_person", mapOf("name" to "Bor Bor $run"), staff)["handle"])
        // Postgres keeps to the site's own words, as MetaOS does
        for (word in RESERVED_HANDLES) {
            assertNotEquals(word, jdbc.queryForObject("select handle_for(?, null)", String::class.java, word), word)
        }
        assertEquals("ab-oseba", jdbc.queryForObject("select handle_for('Ab', null)", String::class.java))
    }

    @Test
    fun `staff turn writing on for a member, who then writes, nobody else does`() {
        assertContains(refused("create_post", mapOf("title" to "Ne smem"), reader), "Writing posts is for Ogrodje's writers")
        assertContains(refused("create_post", mapOf("title" to "Še ne"), writer), "Writing posts is for Ogrodje's writers")
        assertContains(refused("create_post", mapOf("title" to "Nihče"), stranger), "isn't anyone's in MetaOS")
        // Turning writing on is staff's
        assertContains(refused("set_person_writer", mapOf("personId" to mia.toString(), "writer" to true), reader), "for Ogrodje's team only")

        val person = enableWriter()
        // A handle from their name, without its diacritics
        assertEquals("mia-cuk-$run", person["handle"])
        assertEquals(true, person["writer"])

        val post = tool("create_post", mapOf("title" to "Prvi zapis", "body" to "Živjo, **svet**."), writer)
        assertEquals("DRAFT", post["status"])
        assertEquals("Prvi zapis", post["title"])
        // Staff write anyway
        assertEquals("DRAFT", tool("create_post", mapOf("title" to "Od ekipe"), staff)["status"])
        assertNotNull(handleOf(ana))

        // Turned off, they write no more, but their posts stay theirs
        tool("set_person_writer", mapOf("personId" to mia.toString(), "writer" to false), staff)
        assertContains(refused("update_post_draft", mapOf("post" to post["id"], "title" to "Ne"), writer), "for Ogrodje's writers")
        assertEquals(listOf("Prvi zapis"), list("list_my_posts", emptyMap(), writer).map { it["title"] })
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `a draft is its author's alone until it's published, and saves don't undo each other`() {
        enableWriter()
        val post = tool("create_post", mapOf("title" to "Kotlin v praksi", "body" to "Prvi osnutek"), writer)
        val id = post["id"].toString()
        assertEquals(1, (post["draft"] as Map<*, *>)["version"])

        // Nobody else sees it: not anyone, not another member, not over MCP
        assertNull(graphql("""{ post(id: "$id") { title } }""").data("post"))
        assertNull(graphql("""{ post(id: "$id") { title } }""", reader).data("post"))
        assertContains(refused("get_post", mapOf("post" to id), reader), "not found")

        val saved = tool("update_post_draft", mapOf("post" to id, "body" to "Drugi osnutek", "version" to 1), writer)
        assertEquals(2, (saved["draft"] as Map<*, *>)["version"])
        // A save from a page that had the first version is refused rather than undo the second
        assertContains(refused("update_post_draft", mapOf("post" to id, "body" to "Star", "version" to 1), writer), "saved elsewhere since")
        // Another writer doesn't find it, so can't change it, nor over GraphQL, by its ID
        tool("set_person_writer", mapOf("personId" to bor.toString(), "writer" to true), staff)
        assertContains(refused("update_post_draft", mapOf("post" to id, "body" to "Moje"), reader), "not found")
        assertContains(graphql("""mutation { publishPost(id: "$id") { id } }""", reader)["errors"].toString(), "FORBIDDEN")

        val published = tool("publish_post", mapOf("post" to id), writer)
        assertEquals("PUBLISHED", published["status"])
        assertEquals("kotlin-v-praksi", published["slug"])
        val handle = handleOf(mia)
        assertTrue(published["url"].toString().endsWith("/people/$handle/kotlin-v-praksi"), published["url"].toString())
        assertNull(published["draft"])

        // Anyone sees it now, by its address too
        val at = graphql("""{ postAt(handle: "$handle", slug: "kotlin-v-praksi") { handle slug post { title body status author { name } } } }""")
            .data("postAt")!!
        assertEquals("Drugi osnutek", (at["post"] as Map<*, *>)["body"])
        assertEquals("Mia Čuk $run", ((at["post"] as Map<*, *>)["author"] as Map<*, *>)["name"])

        // A change is a draft again until it's published, which anyone then sees, dated as edited
        tool("update_post_draft", mapOf("post" to id, "title" to "Kotlin v praksi, drugič"), writer)
        assertEquals("Kotlin v praksi", (graphql("""{ post(id: "$id") { title } }""").data("post")!!)["title"])
        assertEquals("Kotlin v praksi", tool("get_post", mapOf("post" to "$handle/kotlin-v-praksi"), reader)["title"])
        val again = tool("publish_post", mapOf("post" to id), writer)
        assertEquals("Kotlin v praksi, drugič", again["title"])
        assertNotNull(again["editedAt"])
        // Its slug stays, as links to it do
        assertEquals("kotlin-v-praksi", again["slug"])

        // A new slug, and its old address leads to it
        tool("publish_post", mapOf("post" to id, "slug" to "Kotlin!"), writer)
        val moved = graphql("""{ postAt(handle: "$handle", slug: "kotlin-v-praksi") { handle slug } }""").data("postAt")!!
        assertEquals("kotlin", moved["slug"])
        // So does an old handle
        tool("set_my_handle", mapOf("handle" to "mia-pise-$run"), writer)
        val renamed = graphql("""{ postAt(handle: "$handle", slug: "kotlin") { handle slug } }""").data("postAt")!!
        assertEquals("mia-pise-$run", renamed["handle"])
        assertEquals("mia-pise-$run", (graphql("""{ personByHandle(handle: "$handle") { handle } }""").data("personByHandle")!!)["handle"])
        // Which nobody else takes
        assertContains(refused("set_person_handle", mapOf("personId" to bor.toString(), "handle" to handle), staff), "still leads to them")

        // Taken off, it's its author's again
        assertEquals("UNPUBLISHED", tool("unpublish_post", mapOf("post" to id), writer)["status"])
        assertNull(graphql("""{ post(id: "$id") { title } }""").data("post"))
        assertEquals("UNPUBLISHED", tool("get_post", mapOf("post" to id), writer)["status"])

        // The history tells what went out, not the saves in between
        val told = history.of(UUID.fromString(id)).map { it.summary }
        assertEquals(
            listOf(
                "Started a post", "Published the post \"Kotlin v praksi\"", "Updated the post \"Kotlin v praksi, drugič\"",
                "Updated the post \"Kotlin v praksi, drugič\"", "Unpublished the post \"Kotlin v praksi, drugič\"",
            ),
            told,
        )
        assertTrue(history.recent(50).any { it.summary == "Published the post \"Kotlin v praksi\"" && it.about?.kind == ChangeKind.POST })

        assertEquals("true", call("delete_post", mapOf("post" to id), writer).text())
        assertNull(graphql("""{ postAt(handle: "mia-pise-$run", slug: "kotlin") { slug } }""").data("postAt"))
    }

    @Test
    fun `a post needs its title and text to be published, and a draft never published is deleted, not discarded`() {
        enableWriter()
        val id = tool("create_post", mapOf("title" to "Brez besedila"), writer)["id"].toString()
        assertContains(refused("publish_post", mapOf("post" to id), writer), "needs its text")
        assertContains(refused("discard_post_draft", mapOf("post" to id), writer), "delete it instead")
        assertContains(refused("update_post_draft", mapOf("post" to id, "language" to "de"), writer), "sl or en")
        assertContains(refused("update_post_draft", mapOf("post" to id, "title" to "x".repeat(MAX_POST_TITLE + 1)), writer), "at most")
        assertContains(refused("set_my_handle", mapOf("handle" to "admin"), writer), "the site's own")
        assertContains(refused("set_my_handle", mapOf("handle" to "-a"), writer), "3 to 30")

        assertEquals("true", call("delete_post", mapOf("post" to id), writer).text())
        assertContains(refused("get_post", mapOf("post" to id), writer), "not found")
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `staff hide a post, saying why, which its author sees and nobody else`() {
        enableWriter()
        val id = tool("create_post", mapOf("title" to "Sporno", "body" to "Besedilo"), writer)["id"].toString()
        tool("publish_post", mapOf("post" to id), writer)
        assertContains(refused("hide_post", mapOf("post" to id, "reason" to "Ne"), writer), "for Ogrodje's team only")

        val hidden = tool("hide_post", mapOf("post" to id, "reason" to "Kršitev pravil"), staff)
        assertEquals(true, hidden["hidden"])
        assertNull(graphql("""{ post(id: "$id") { title } }""").data("post"))
        assertEquals("Kršitev pravil", tool("get_post", mapOf("post" to id), writer)["hiddenReason"])
        assertTrue(list("list_posts", mapOf("hidden" to true), staff).any { it["id"] == id })
        assertTrue(list("list_posts", mapOf("limit" to 100), reader).none { it["id"] == id })
        assertContains(refused("list_posts", mapOf("hidden" to true), reader), "Only Ogrodje's team")
        assertContains(refused("vote_on_post", mapOf("post" to id, "vote" to "UP"), staff), "Only published posts")

        tool("unhide_post", mapOf("post" to id), staff)
        assertEquals("Sporno", (graphql("""{ post(id: "$id") { title } }""").data("post")!!)["title"])
        assertTrue(history.of(UUID.fromString(id)).any { it.summary == "Hid the post \"Sporno\"" })
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `members vote on published posts, not their own, the score is anyone's, the voters the team's`() {
        enableWriter()
        val id = tool("create_post", mapOf("title" to "Glasujte", "body" to "Besedilo"), writer)["id"].toString()
        // A draft is nobody else's to find
        assertContains(refused("upvote_post", mapOf("post" to id), reader), "not found")
        assertContains(graphql("""mutation { voteOnPost(id: "$id", vote: UP) { score } }""", reader)["errors"].toString(), "Only published posts")
        tool("publish_post", mapOf("post" to id), writer)

        assertEquals(1, tool("upvote_post", mapOf("post" to id), reader)["score"])
        assertEquals(1, tool("upvote_post", mapOf("post" to id), reader)["score"])
        assertEquals(0, tool("downvote_post", mapOf("post" to id), staff)["score"])
        assertContains(refused("upvote_post", mapOf("post" to id), writer), "own posts")

        val votes = """{ post(id: "$id") { votes { score up down mine voters { name vote } } } }"""
        val anyone = (graphql(votes).data("post")!!)["votes"] as Map<String, Any?>
        assertEquals(mapOf("score" to 0, "up" to 1, "down" to 1, "mine" to "NONE", "voters" to emptyList<Any>()), anyone)
        val bors = (graphql(votes, reader).data("post")!!)["votes"] as Map<String, Any?>
        assertEquals("UP", bors["mine"])
        assertEquals(emptyList<Any>(), bors["voters"])
        val team = (graphql(votes, staff).data("post")!!)["votes"] as Map<String, Any?>
        assertEquals(listOf("Bor Bor $run", "Ana Novak $run"), (team["voters"] as List<Map<*, *>>).map { it["name"] })

        // Over GraphQL too, and taken back
        val back = graphql("""mutation { voteOnPost(id: "$id", vote: NONE) { score mine } }""", reader).data("voteOnPost")!!
        assertEquals(mapOf("score" to -1, "mine" to "NONE"), back)
        assertTrue(history.of(UUID.fromString(id)).any { it.summary == "Voted up" })
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `an archived post stays at its address, said to be archived, with the votes it had`() {
        enableWriter()
        val id = tool("create_post", mapOf("title" to "Staro", "body" to "Besedilo"), writer)["id"].toString()
        assertContains(refused("archive_post", mapOf("post" to id), writer), "Only a published post")
        tool("publish_post", mapOf("post" to id), writer)
        tool("upvote_post", mapOf("post" to id), reader)
        // Its author's alone, as unpublishing is
        assertContains(refused("archive_post", mapOf("post" to id), staff), "Only its author")

        val archived = tool("archive_post", mapOf("post" to id), writer)
        assertNotNull(archived["archivedAt"])
        assertEquals(archived["archivedAt"], tool("archive_post", mapOf("post" to id), writer)["archivedAt"])
        val shown = graphql("""{ post(id: "$id") { title archived votes { score } } }""").data("post")!!
        assertEquals(mapOf("title" to "Staro", "archived" to true, "votes" to mapOf("score" to 1)), shown)
        assertContains(refused("downvote_post", mapOf("post" to id), staff), "archived post")

        assertEquals(false, (graphql("""mutation { unarchivePost(id: "$id") { archived } }""", writer).data("unarchivePost")!!)["archived"])
        assertEquals(0, tool("downvote_post", mapOf("post" to id), staff)["score"])
        // Unpublished, it's out of the archive too
        tool("archive_post", mapOf("post" to id), writer)
        assertNull(tool("unpublish_post", mapOf("post" to id), writer)["archivedAt"])

        val told = history.of(UUID.fromString(id)).map { it.summary }
        assertTrue("Archived the post \"Staro\"" in told, told.toString())
        assertTrue("Took the post \"Staro\" out of the archive" in told, told.toString())
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `writers are listed their tools, other members only theirs`() {
        fun listed(auth: RequestPostProcessor) = (mcp("tools/list", "{}", auth)["tools"] as List<Map<String, Any?>>).map { it["name"] }.toSet()
        assertEquals(MEMBER_TOOLS, listed(reader))
        enableWriter()
        assertEquals(MEMBER_TOOLS + WRITER_TOOLS, listed(writer))
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `a writer's page is anyone's once they've published, with their posts, GraphQL writes as MCP does`() {
        enableWriter()
        val handle = handleOf(mia)
        assertNull(graphql("""{ personByHandle(handle: "$handle") { name } }""").data("personByHandle"))
        assertEquals(true, (graphql("{ me { writer } }", writer).data("me")!!)["writer"])
        assertEquals(false, (graphql("{ me { writer } }", reader).data("me")!!)["writer"])

        val created = graphql(
            """mutation { createPost(title: "Iz brskalnika", body: "Besedilo") { id status draft { version } } }""", writer,
        ).data("createPost")!!
        val id = created["id"]
        assertEquals(1, (created["draft"] as Map<*, *>)["version"])
        val saved = graphql("""mutation { savePostDraft(id: "$id", version: 1, summary: "Kratko") { draft { version summary } } }""", writer)
            .data("savePostDraft")!!
        assertEquals(mapOf("version" to 2, "summary" to "Kratko"), saved["draft"])
        assertEquals("PUBLISHED", (graphql("""mutation { publishPost(id: "$id") { status path } }""", writer).data("publishPost")!!)["status"])
        // A member who isn't a writer can't
        val refused = graphql("""mutation { createPost(title: "Ne") { id } }""", reader)
        assertContains(refused["errors"].toString(), "FORBIDDEN")

        val page = graphql("""{ personByHandle(handle: "$handle") { name writer posts { title summary path } } }""").data("personByHandle")!!
        assertEquals("Mia Čuk $run", page["name"])
        assertEquals(listOf(mapOf("title" to "Iz brskalnika", "summary" to "Kratko", "path" to "/people/$handle/iz-brskalnika")), page["posts"])
        // The same, signed in, as the page loads it again: a member, the writer themself and staff
        for (who in listOf(reader, writer, staff)) {
            val signedIn = graphql("""{ personByHandle(handle: "$handle") { posts { title } } }""", who)
            assertNull(signedIn["errors"], signedIn.toString())
            assertEquals(listOf(mapOf("title" to "Iz brskalnika")), (signedIn.data("personByHandle")!!)["posts"])
        }
        @Suppress("UNCHECKED_CAST")
        val all = ((graphql("{ posts(limit: 100) { id } }")["data"] as Map<String, Any?>)["posts"] as List<Map<*, *>>).map { it["id"] }
        assertTrue(id in all)
    }
}
