package si.ogrodje.metaos

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.request.RequestPostProcessor
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Members (OG-109, Members.kt): anyone signed in with a verified email, who isn't staff. Over MCP they're listed and may
 * call only their tools, which leave out what's the team's; over GraphQL they see what's in the works without what's
 * the team's of it, and keep their own profile.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfig::class)
class MembersTest @Autowired constructor(
    private val mvc: MockMvc,
    private val jdbc: JdbcTemplate,
    private val localTools: LocalTools,
) {

    // Each test's own rows, so the tests don't see each other's
    private val run = UUID.randomUUID().toString().take(8)
    private val mia = UUID.randomUUID()
    private val guest = UUID.randomUUID()
    private val candidate = UUID.randomUUID()
    private val working = UUID.randomUUID()
    private val idea = UUID.randomUUID()
    private val workingCode = "mb-$run"
    private val miaEmail = "mia.$run@example.com"

    // Mia, a member, as metaos-ui's tokens have her: every scope of its, and of an MCP client's, but not the role
    private val member = jwt().jwt {
        it.subject("mia-$run").claim("preferred_username", "mia$run").claim("azp", "metaos-ui").claim("realm_access", MEMBER)
            .claim("email", miaEmail).claim("email_verified", true)
            .claim("scope", "openid profile email $API_ACCOUNT_SCOPE $API_READ_SCOPE $API_WRITE_SCOPE $MCP_SCOPE")
    }

    private val staff = jwt().jwt {
        it.subject("ana-id").claim("preferred_username", "ana").claim("azp", "metaos-ui").claim("realm_access", APPROVED)
            .claim("scope", "$API_READ_SCOPE $API_WRITE_SCOPE $MCP_SCOPE")
    }

    @BeforeEach
    fun episodes() {
        jdbc.update("insert into people (id, name, email) values (?, ?, ?)", mia, "Mia $run", miaEmail)
        jdbc.update("insert into people (id, name) values (?, ?)", guest, "Gal $run")
        jdbc.update("insert into people (id, name) values (?, ?)", candidate, "Cilka $run")
        jdbc.update(
            """
            insert into episodes (id, code, title, title_b, status, summary, machine_summary, recommended_by, added_date)
            values (?, ?, 'In the works', 'Its B title', 'IN_PRODUCTION', 'What it is about', 'What the AI says', ?, current_date)
            """.trimIndent(),
            working, workingCode, guest,
        )
        jdbc.update(
            "insert into episodes (id, title, status, recommended_by, added_date) values (?, ?, 'IDEA', ?, current_date)",
            idea, "An idea $run", guest,
        )
        for ((episode, person, role) in listOf(
            Triple(working, mia, "GUEST"), Triple(working, candidate, "CANDIDATE"), Triple(idea, mia, "CANDIDATE"),
        )) jdbc.update("insert into episode_people (id, episode_id, person_id, role) values (?, ?, ?, ?)", UUID.randomUUID(), episode, person, role)
    }

    @Suppress("UNCHECKED_CAST")
    private fun mcp(method: String, params: String, auth: RequestPostProcessor = member) = mvc.post("/mcp") {
        contentType = MediaType.APPLICATION_JSON
        accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
        content = """{"jsonrpc":"2.0","id":1,"method":"$method","params":$params}"""
        with(auth)
    }.andExpect { status { isOk() } }.andReturn().response.contentAsString.let { parse(it)["result"] as Map<String, Any?> }

    private fun tool(name: String, arguments: String = "{}", auth: RequestPostProcessor = member) =
        mcp("tools/call", """{"name":"$name","arguments":$arguments}""", auth)

    private fun Map<String, Any?>.text() = ((this["content"] as List<*>).single() as Map<*, *>)["text"] as String

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.answer() = parse(text())

    private fun graphql(query: String, auth: RequestPostProcessor? = member): ResultActions {
        val request = MockMvcRequestBuilders.post("/graphql").contentType(MediaType.APPLICATION_JSON)
            .content(JsonMapper.builder().build().writeValueAsString(mapOf("query" to query)))
        auth?.let(request::with)
        return mvc.perform(request).andExpect(status().isOk)
    }

    @Test
    fun `every member tool is one of MetaOS's tools`() {
        assertEquals(emptySet(), MEMBER_TOOLS - localTools.tools.keys)
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `lists members only their tools, and staff all of them`() {
        val listed = (mcp("tools/list", "{}")["tools"] as List<Map<String, Any?>>).map { it["name"] }.toSet()
        assertEquals(MEMBER_TOOLS, listed)
        val staffs = (mcp("tools/list", "{}", staff)["tools"] as List<Map<String, Any?>>).map { it["name"] }
        assertTrue(staffs.size > 50, "Staff's tools: ${staffs.size}")
    }

    @Test
    fun `refuses members the team's tools, before they do anything`() {
        val result = tool("delete_episode", """{"code":"$workingCode"}""")
        assertEquals(true, result["isError"])
        assertContains(result.text(), "delete_episode is for Ogrodje's team only")
        assertEquals(1, jdbc.queryForObject("select count(*) from episodes where id = ? and deleted_at is null", Int::class.java, working))
        assertEquals(true, tool("list_people")["isError"])
    }

    @Test
    fun `gives members an episode in the works without what's the team's`() {
        val episode = tool("get_episode", """{"code":"$workingCode"}""").answer()
        assertEquals("In the works", episode["title"])
        assertEquals("What it is about", episode["summary"])
        assertNull(episode["titleB"])
        assertNull(episode["machineSummary"])
        assertNull(episode["recommendedBy"])
        // Staff get it all
        val staffs = tool("get_episode", """{"code":"$workingCode"}""", staff).answer()
        assertEquals("Its B title", staffs["titleB"])
        assertEquals("Gal $run", staffs["recommendedBy"])
    }

    @Test
    fun `members vote on ideas over MCP, and their episodes leave out what they're a candidate for`() {
        val votes = tool("upvote_idea", """{"code":"$idea"}""").answer()
        assertEquals(1, votes["score"])
        assertEquals("UP", votes["mine"])
        assertEquals(emptyList<Any>(), votes["voters"])

        val mine = tool("my_episodes").text()
        assertContains(mine, workingCode)
        assertTrue("An idea $run" !in mine, mine)
    }

    @Test
    fun `members see what's in the works over GraphQL, without candidates or what's the team's`() {
        graphql("""{ episodes { code } }""")
            .andExpect(jsonPath("$.data.episodes[?(@.code == '$workingCode')]").isNotEmpty())
        graphql("""{ episodes { code } }""", null)
            .andExpect(jsonPath("$.data.episodes[?(@.code == '$workingCode')]").isEmpty())

        graphql("""{ episode(ref: "$workingCode") { title titleB machineSummary recommendedBy { name } people { name roles } comments { id } history { at } } }""")
            .andExpect(jsonPath("$.errors").doesNotExist())
            .andExpect(jsonPath("$.data.episode.title").value("In the works"))
            .andExpect(jsonPath("$.data.episode.titleB").value(null as Any?))
            .andExpect(jsonPath("$.data.episode.machineSummary").value(null as Any?))
            .andExpect(jsonPath("$.data.episode.recommendedBy").value(null as Any?))
            .andExpect(jsonPath("$.data.episode.people.length()").value(1))
            .andExpect(jsonPath("$.data.episode.people[0].name").value("Mia $run"))
            .andExpect(jsonPath("$.data.episode.comments").isEmpty())
            .andExpect(jsonPath("$.data.episode.history").isEmpty())
        graphql("""{ ideas { title } }""").andExpect(jsonPath("$.data.ideas[?(@.title == 'An idea $run')]").isNotEmpty())
        // Not someone who's only a candidate, nor sessions
        graphql("""{ person(id: "$candidate") { name } }""").andExpect(jsonPath("$.data.person").value(null as Any?))
        graphql("""{ person(id: "$guest") { name } }""").andExpect(jsonPath("$.data.person").value(null as Any?))
        graphql("""{ upcomingRecordings { id } }""").andExpect(jsonPath("$.errors[0].extensions.classification").value("FORBIDDEN"))
    }

    @Test
    fun `members keep their own profile, and only theirs`() {
        val update = { person: UUID, field: String ->
            """mutation { updateProfile(personId: "$person", $field) { name bio linkedinUrl } }"""
        }
        graphql(update(mia, """bio: "  Engineer, Ljubljana ", linkedinUrl: "https://www.linkedin.com/in/mia" """))
            .andExpect(jsonPath("$.errors").doesNotExist())
            .andExpect(jsonPath("$.data.updateProfile.name").value("Mia $run"))
            .andExpect(jsonPath("$.data.updateProfile.bio").value("Engineer, Ljubljana"))
            .andExpect(jsonPath("$.data.updateProfile.linkedinUrl").value("https://www.linkedin.com/in/mia"))
        // Their own page, which they find as me.person
        graphql("""{ me { person { id } } person(id: "$mia") { bio } }""")
            .andExpect(jsonPath("$.data.me.person.id").value(mia.toString()))
            .andExpect(jsonPath("$.data.person.bio").value("Engineer, Ljubljana"))
        // Empty clears; what's left out stays
        graphql(update(mia, """linkedinUrl: "" """))
            .andExpect(jsonPath("$.data.updateProfile.bio").value("Engineer, Ljubljana"))
            .andExpect(jsonPath("$.data.updateProfile.linkedinUrl").value(null as Any?))
        graphql(update(mia, """linkedinUrl: "https://example.com/mia" """))
            .andExpect(jsonPath("$.errors[0].extensions.classification").value("BAD_REQUEST"))

        // Not someone else's, nor their picture
        graphql(update(guest, """bio: "Not mine" """)).andExpect(jsonPath("$.errors[0].extensions.classification").value("FORBIDDEN"))
        graphql("""mutation { removePersonAvatar(personId: "$guest") { sha256 } }""")
            .andExpect(jsonPath("$.errors[0].extensions.classification").value("FORBIDDEN"))
        assertNull(jdbc.queryForObject("select bio from people where id = ?", String::class.java, guest))
        // Nor anyone without a token, while staff keep anyone's
        graphql(update(mia, """bio: "Anonymous" """), null)
            .andExpect(jsonPath("$.errors[0].extensions.classification", org.hamcrest.Matchers.anyOf(
                org.hamcrest.Matchers.equalTo("UNAUTHORIZED"), org.hamcrest.Matchers.equalTo("FORBIDDEN"),
            )))
        graphql(update(guest, """bio: "The team's" """), staff).andExpect(jsonPath("$.data.updateProfile.bio").value("The team's"))
    }
}
