package si.ogrodje.metaos

import io.temporal.client.WorkflowClient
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
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.RequestPostProcessor
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayInputStream
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An image model that draws a plain picture of its own size, as Nano Banana makes its own (16:9 at 1K is 1376 × 768),
 * and keeps what it was asked; it refuses prompts that have any of [refusing] in them, and waits while [holding]
 */
class FakeImages : ImageGenerator {
    override val model = "fake/nano-banana"

    data class Asked(val model: String, val prompt: String, val references: List<String>, val aspect: String, val resolution: String)

    val asked = ConcurrentLinkedQueue<Asked>()
    val refusing: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    @Volatile var holding = false

    override fun generate(model: String, prompt: String, references: List<String>, aspect: String, resolution: String): GeneratedImage {
        asked += Asked(model, prompt, references, aspect, resolution)
        val until = System.nanoTime() + Duration.ofSeconds(20).toNanos()
        while (holding && System.nanoTime() < until) Thread.sleep(20)
        if (refusing.any { it in prompt }) throw ImageGeneratorRefused("OpenRouter answered 400: the request was refused")
        // Each its own, as a model's are
        val color = java.awt.Color(java.util.concurrent.ThreadLocalRandom.current().nextInt(0xFFFFFF))
        val bytes = if (aspect == "1:1") picture(1024, 1024, "jpeg", color = color) else picture(1376, 768, "jpeg", color = color)
        return GeneratedImage(bytes, "image/jpeg", 0.0835)
    }
}

@SpringBootTest(
    properties = [
        "metaos.storage.bucket=ogrodje-metaos-test", "metaos.media.bucket=ogrodje-metaos-public-test",
        // Temporal in memory, MetaOS its worker
        "spring.temporal.test-server.enabled=true",
    ]
)
@AutoConfigureMockMvc
@Import(TestcontainersConfig::class, ImagesTest.Config::class, ArtworkTest.Config::class)
class ArtworkTest @Autowired constructor(
    private val mvc: MockMvc,
    private val episodes: EpisodesRepository,
    private val people: PeopleRepository,
    private val episodePeople: EpisodePeopleRepository,
    private val images: Images,
    private val storage: Storage,
    private val mcp: ArtworkMCP,
    private val generator: ImageGenerator,
    private val client: WorkflowClient,
    private val history: History,
    private val jsonMapper: JsonMapper,
) {

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun storageKey(registry: DynamicPropertyRegistry) {
            registry.add("metaos.storage.key", ::fakeServiceAccountKey)
        }
    }

    @TestConfiguration
    class Config {
        @Bean
        @Primary
        fun fakeImages(): ImageGenerator = FakeImages()
    }

    private val fake get() = generator as FakeImages

    private fun signedInAs(username: String) {
        val jwt = Jwt.withTokenValue("token").header("alg", "none").subject("$username-id")
            .claim("preferred_username", username).claim("azp", "claude-code").claim("realm_access", APPROVED).build()
        SecurityContextHolder.getContext().authentication = JwtAuthenticationToken(jwt)
    }

    @AfterEach
    fun signOut() {
        SecurityContextHolder.clearContext()
        fake.refusing.clear()
        fake.holding = false
        fake.asked.clear()
    }

    // An episode with a guest who has an avatar, as drafting needs one
    private fun episode(code: String, titleB: String? = null): Episode {
        val episode = episodes.saveAndFlush(Episode(title = "Ana Novak: Rust v produkciji", code = code).also { it.titleB = titleB })
        val avatar = images.publish(PictureFrom.Data(picture(800, 800, "jpeg"), "ana-$code.jpg"))
        val ana = people.saveAndFlush(Person(name = "Ana Novak", email = null).also { it.avatarImageId = avatar.id })
        episodePeople.saveAndFlush(EpisodePerson(episode, ana, Role.GUEST))
        return episode
    }

    private fun await(episode: Episode): ArtworkResult =
        client.newUntypedWorkflowStub(ArtworkWorkflow.workflowId(checkNotNull(episode.id))).getResult(30, TimeUnit.SECONDS, ArtworkResult::class.java)

    private fun until(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos()
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Never $what" }
            Thread.sleep(20)
        }
    }

    private fun size(bytes: ByteArray) = ImageIO.read(ByteArrayInputStream(bytes)).let { it.width to it.height }

    @Test
    fun `drafts each variant's web picture, then its thumbnails and cover from it, at the episode's pictures' sizes`() {
        val episode = episode("S09E90", titleB = "Rust brez strahu")
        signedInAs("ana")
        val started = mcp.generateEpisodeArtwork("S09E90", null, 2, "Use the pink brackets", null)
        assertEquals(listOf(EpisodeImage.THUMBNAIL, EpisodeImage.THUMBNAIL_B, EpisodeImage.WEB, EpisodeImage.COVER), started.kinds)
        assertEquals(8, started.total)
        assertEquals("ana", started.requestedBy)
        assertEquals("fake/nano-banana", started.model)
        assertTrue(started.status.on, started.status.name)

        assertEquals(ArtworkResult(8, 0), await(episode))
        val done = mcp.getArtworkGeneration(started.id)
        assertEquals(ArtworkStatus.DONE, done.status)
        assertEquals(8 to 0, done.made to done.failed)
        assertEquals(0.668, checkNotNull(done.cost).toDouble(), 0.0001)
        assertNotNull(done.startedAt)
        assertNotNull(done.finishedAt)

        // Each variant has one of each, exactly the size of the picture it's for, in the private bucket
        assertEquals(listOf(1, 1, 1, 1, 2, 2, 2, 2), done.drafts.map { it.variant })
        for (draft in done.drafts) {
            assertEquals(draft.kind.width to draft.kind.height, draft.width to draft.height)
            val stored = (storage as FakeStorage).downloaded(draft.url)
            assertNotNull(stored, draft.url)
            assertEquals(draft.kind.width to draft.kind.height, size(stored.bytes))
        }
        assertEquals("Ana Novak: Rust v produkciji", done.drafts.single { it.kind == EpisodeImage.THUMBNAIL && it.variant == 1 }.text)
        assertEquals("Rust brez strahu", done.drafts.single { it.kind == EpisodeImage.THUMBNAIL_B && it.variant == 1 }.text)
        assertEquals("Ana Novak", done.drafts.single { it.kind == EpisodeImage.COVER && it.variant == 1 }.text)
        assertNull(done.drafts.single { it.kind == EpisodeImage.WEB && it.variant == 1 }.text)

        val asked = fake.asked.toList()
        assertEquals(8, asked.size)
        // The web picture from the guest's avatar, public; the rest from it, inline, as the drafts are private
        val web = asked.filter { "No text: no letters" in it.prompt }
        assertEquals(2, web.size)
        assertTrue(web.all { it.references.first().startsWith("https://media.example.com/images/") }, web.first().references.toString())
        val fromWeb = asked - web.toSet()
        assertTrue(fromWeb.all { it.references.first().startsWith("data:image/png;base64,") })
        assertTrue(fromWeb.filter { it.aspect == "16:9" }.all { "Add the title to image 1" in it.prompt })
        assertEquals(2, fromWeb.count { "«Rust brez strahu»" in it.prompt })
        assertEquals(setOf("2K"), asked.filter { it.aspect == "16:9" }.map { it.resolution }.toSet())
        assertEquals(setOf("4K"), asked.filter { it.aspect == "1:1" }.map { it.resolution }.toSet())
        assertTrue(asked.all { "Use the pink brackets" in it.prompt && it.model == "fake/nano-banana" })

        // Listed with the episode's, and only those
        assertEquals(listOf(started.id), mcp.listArtworkGenerations("S09E90", null, null).map { it.id })
        assertEquals(listOf(started.id), mcp.listArtworkGenerations("S09E90", "done", null).map { it.id })
        assertTrue(mcp.listArtworkGenerations("S09E90", "on", null).isEmpty())

        // Looked at as a JPEG, as MCP clients show their model
        val viewed = mcp.viewArtworkDraft(done.drafts.first().id)
        assertEquals(2, viewed.content().size)
    }

    @Test
    fun `sets a draft as the episode's picture, published and in its history, and only the size it is`() {
        val episode = episode("S09E91")
        signedInAs("ana")
        val started = mcp.generateEpisodeArtwork("S09E91", listOf("thumbnail", "cover"), 2, null, null)
        assertEquals(listOf(EpisodeImage.THUMBNAIL, EpisodeImage.COVER), started.kinds)
        await(episode)
        val drafts = mcp.getArtworkGeneration(started.id).drafts
        val thumbnail = drafts.single { it.kind == EpisodeImage.THUMBNAIL && it.variant == 1 }
        val other = drafts.single { it.kind == EpisodeImage.THUMBNAIL && it.variant == 2 }
        val cover = drafts.single { it.kind == EpisodeImage.COVER && it.variant == 1 }
        // Without the web picture, each from the guest's photo
        assertTrue(fake.asked.none { it.references.first().startsWith("data:") })

        val used = mcp.useArtworkDraft(thumbnail.id, null, null)
        assertEquals(EpisodeImage.THUMBNAIL, used.draft.usedAs)
        assertEquals(EpisodeImage.THUMBNAIL, used.set.kind)
        assertEquals("S09E91-thumb1-draft1.png", used.set.image.name)
        assertEquals(1920 to 1080, used.set.image.width to used.set.image.height)
        assertTrue(used.set.image.url.startsWith("https://media.example.com/images/"), used.set.image.url)
        assertNotNull(episodes.findById(checkNotNull(episode.id)).get().thumbnailImageId)
        val told = history.of(checkNotNull(episode.id)).flatMap { it.fields }
        assertTrue(told.any { it.to == "S09E91-thumb1-draft1.png" }, told.toString())

        // The same draft as the web picture, which is the same size; not as the cover, which isn't
        assertEquals(EpisodeImage.WEB, mcp.useArtworkDraft(thumbnail.id, EpisodeImage.WEB, null).set.kind)
        val wrongSize = assertFailsWith<IllegalArgumentException> { mcp.useArtworkDraft(thumbnail.id, EpisodeImage.COVER, null) }
        assertTrue("3000 × 3000" in wrongSize.message.orEmpty(), wrongSize.message)
        // Set again, it's as it was; another is set in its place only when asked
        assertEquals(used.set.image.sha256, mcp.useArtworkDraft(thumbnail.id, null, null).set.image.sha256)
        val taken = assertFailsWith<IllegalArgumentException> { mcp.useArtworkDraft(other.id, null, null) }
        assertTrue("replace" in taken.message.orEmpty(), taken.message)
        assertEquals("S09E91-thumb1-draft2.png", mcp.useArtworkDraft(other.id, null, true).set.image.name)
        assertEquals(EpisodeImage.COVER, mcp.useArtworkDraft(cover.id, null, null).set.kind)
    }

    @Test
    fun `needs a guest with an avatar, an episode's title B for its thumbnail B, and drafts an episode once at a time`() {
        signedInAs("ana")
        episodes.saveAndFlush(Episode(title = "Brez gostov", code = "S09E92"))
        val noGuests = assertFailsWith<IllegalArgumentException> { mcp.generateEpisodeArtwork("S09E92", null, null, null, null) }
        assertTrue("no guests" in noGuests.message.orEmpty(), noGuests.message)

        val noAvatar = episodes.saveAndFlush(Episode(title = "Brez slike", code = "S09E93"))
        episodePeople.saveAndFlush(EpisodePerson(noAvatar, people.saveAndFlush(Person(name = "Bojan Brez", email = null)), Role.GUEST))
        val none = assertFailsWith<IllegalArgumentException> { mcp.generateEpisodeArtwork("S09E93", null, null, null, null) }
        assertTrue("avatar" in none.message.orEmpty(), none.message)

        val episode = episode("S09E94")
        val noTitleB = assertFailsWith<IllegalArgumentException> { mcp.generateEpisodeArtwork("S09E94", listOf("THUMBNAIL_B"), null, null, null) }
        assertTrue("title B" in noTitleB.message.orEmpty(), noTitleB.message)
        assertFailsWith<IllegalArgumentException> { mcp.generateEpisodeArtwork("S09E94", null, 9, null, null) }

        fake.holding = true
        val started = mcp.generateEpisodeArtwork("S09E94", listOf("WEB"), 1, null, null)
        val twice = assertFailsWith<IllegalArgumentException> { mcp.generateEpisodeArtwork("S09E94", listOf("WEB"), 1, null, null) }
        assertTrue("being drafted already" in twice.message.orEmpty(), twice.message)

        // Cancelled, it ends so
        until("generating") { mcp.getArtworkGeneration(started.id).status == ArtworkStatus.GENERATING }
        mcp.cancelArtworkGeneration(started.id)
        until("cancelled") { mcp.getArtworkGeneration(started.id).status == ArtworkStatus.CANCELLED }
        fake.holding = false
        assertFailsWith<IllegalArgumentException> { mcp.cancelArtworkGeneration(started.id) }
        // and another may start
        val again = mcp.generateEpisodeArtwork("S09E94", listOf("WEB"), 1, null, null)
        await(episode)
        assertEquals(ArtworkStatus.DONE, mcp.getArtworkGeneration(again.id).status)
    }

    @Test
    fun `a draft the model refuses leaves the rest, and one that makes none fails`() {
        val episode = episode("S09E95")
        signedInAs("ana")
        // The cover's prompt alone says "square"
        fake.refusing += "square 1:1 cover"
        val some = mcp.generateEpisodeArtwork("S09E95", listOf("THUMBNAIL", "COVER"), 1, null, null)
        assertEquals(ArtworkResult(1, 1), await(episode))
        val partly = mcp.getArtworkGeneration(some.id)
        assertEquals(ArtworkStatus.DONE, partly.status)
        assertTrue("cover, variant 1" in partly.error.orEmpty() && "refused" in partly.error.orEmpty(), partly.error)

        val none = mcp.generateEpisodeArtwork("S09E95", listOf("COVER"), 1, null, null)
        assertEquals(ArtworkResult(0, 1), await(episode))
        val failed = mcp.getArtworkGeneration(none.id)
        assertEquals(ArtworkStatus.FAILED, failed.status)
        assertTrue("refused" in failed.error.orEmpty(), failed.error)
    }

    // Approved users, through MetaOS's pages: one who may only read, and one who may also write
    private val reader = user("ana", API_READ_SCOPE)
    private val writer = user("bojan", "$API_READ_SCOPE $API_WRITE_SCOPE")

    private fun user(username: String, scope: String) = jwt().jwt {
        it.subject("$username-id").claim("preferred_username", username).claim("azp", "metaos-ui")
            .claim("realm_access", APPROVED).claim("scope", scope)
    }

    private fun graphql(query: String, auth: RequestPostProcessor? = null): ResultActions {
        val request = post("/graphql").contentType(MediaType.APPLICATION_JSON).content(jsonMapper.writeValueAsString(mapOf("query" to query)))
        auth?.let(request::with)
        return mvc.perform(request).andExpect(status().isOk)
    }

    @Test
    fun `the team drafts and uses artwork over GraphQL, and nobody else sees it`() {
        val episode = episode("S09E96")
        val generate = """mutation { generateArtwork(ref: "S09E96", kinds: [WEB], variants: 1, note: "Brackets") { id status total requestedBy } }"""
        graphql(generate, reader).andExpect(jsonPath("$.errors[0].extensions.classification").value("FORBIDDEN"))
        graphql(generate, writer)
            .andExpect(jsonPath("$.data.generateArtwork.total").value(1))
            .andExpect(jsonPath("$.data.generateArtwork.requestedBy").value("bojan"))
        await(episode)

        val query = """{ episode(ref: "S09E96") { artworkGenerations { status made cost drafts { id kind variant width height url previewUrl } } } }"""
        val read = graphql(query, reader)
            .andExpect(jsonPath("$.data.episode.artworkGenerations[0].status").value("DONE"))
            .andExpect(jsonPath("$.data.episode.artworkGenerations[0].drafts[0].kind").value("WEB"))
            .andExpect(jsonPath("$.data.episode.artworkGenerations[0].drafts[0].width").value(1920))
            .andReturn().response.contentAsString
        val draft = com.jayway.jsonpath.JsonPath.read<String>(read, "$.data.episode.artworkGenerations[0].drafts[0].id")
        assertTrue(com.jayway.jsonpath.JsonPath.read<String>(read, "$.data.episode.artworkGenerations[0].drafts[0].url").contains("X-Goog-Signature"))
        val preview = com.jayway.jsonpath.JsonPath.read<String>(read, "\$.data.episode.artworkGenerations[0].drafts[0].previewUrl")
        assertEquals(640, size(checkNotNull((storage as FakeStorage).downloaded(preview)).bytes).first)

        // Not for anyone who isn't on the team, nor the episode, which isn't released
        graphql("""{ artworkGenerations { id } }""").andExpect(jsonPath("$.errors[0].extensions.classification").exists())

        graphql("""mutation { useArtworkDraft(id: "$draft") { draft { usedAs } set { kind image { width } } } }""", writer)
            .andExpect(jsonPath("$.data.useArtworkDraft.draft.usedAs").value("WEB"))
            .andExpect(jsonPath("$.data.useArtworkDraft.set.image.width").value(1920))
        assertNotNull(episodes.findById(checkNotNull(episode.id)).get().webImageId)
        graphql("""{ artworkGenerations(statuses: [DONE]) { episode { code } } }""", reader)
            .andExpect(jsonPath("$.data.artworkGenerations[?(@.episode.code == 'S09E96')]").exists())
    }

    @Test
    fun `fits a picture of any size to exactly the size asked for`() {
        assertEquals(1920 to 1080, size(fitted(picture(1376, 768, "png"), 1920, 1080)))
        assertEquals(1920 to 1080, size(fitted(picture(2752, 1536, "jpeg"), 1920, 1080)))
        assertEquals(3000 to 3000, size(fitted(picture(1024, 1024, "jpeg"), 3000, 3000)))
        assertEquals(1920 to 1080, size(fitted(picture(1000, 1000, "png"), 1920, 1080)))
    }
}
