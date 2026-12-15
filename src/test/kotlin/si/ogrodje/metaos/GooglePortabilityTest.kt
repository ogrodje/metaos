package si.ogrodje.metaos

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/** The Data Portability API's client, and what YouTube says was uploaded as each video, against stand-ins of Google's APIs */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GooglePortabilityTest {

    private data class Asked(val method: String, val path: String, val query: String?, val body: String, val authorization: String?)

    private val asked: MutableList<Asked> = CopyOnWriteArrayList()

    // What the stand-in answers next, by path
    @Volatile private var answers: Map<String, Pair<Int, String>> = emptyMap()

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val body = exchange.requestBody.readAllBytes().decodeToString()
            asked += Asked(exchange.requestMethod, exchange.requestURI.path, exchange.requestURI.rawQuery, body, exchange.requestHeaders.getFirst("Authorization"))
            val (status, answer) = answers[exchange.requestURI.path] ?: (404 to """{"error":{"code":404,"message":"Not found","status":"NOT_FOUND"}}""")
            val bytes = answer.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }

    private val api = "http://127.0.0.1:${server.address.port}"
    private val mapper = JsonMapper.builder().build()
    private val portability = GooglePortability(api, mapper) { "access-token" }

    @AfterAll
    fun stop() = server.stop(0)

    @Test
    fun `starts an export, asks how it is, and what the token may export`() {
        answers = mapOf(
            "/v1/portabilityArchive:initiate" to (200 to """{"archiveJobId":"job-1","accessType":"ACCESS_TYPE_TIME_BASED"}"""),
            "/v1/archiveJobs/job-1/portabilityArchiveState" to (200 to """{"name":"archiveJobs/job-1/portabilityArchiveState","state":"COMPLETE",
                "urls":["https://storage.googleapis.com/dataportability/a.zip?X-Goog-Signature=secret","https://storage.googleapis.com/dataportability/b.zip?X-Goog-Signature=secret"],
                "startTime":"2026-12-04T09:00:00Z","exportTime":"2026-12-04T09:00:01.5Z"}"""),
            "/v1/accessType:check" to (200 to """{"oneTimeResources":[],"timeBasedResources":["youtube.public_videos","youtube.unlisted_videos"]}"""),
        )
        asked.clear()

        assertEquals(ArchiveJob("job-1", "ACCESS_TYPE_TIME_BASED"), portability.initiate(EXPORTED_RESOURCES))
        val initiate = asked.single()
        assertEquals("POST", initiate.method)
        assertEquals("Bearer access-token", initiate.authorization)
        assertEquals(mapOf("resources" to EXPORTED_RESOURCES), mapper.readValue(initiate.body, Map::class.java))

        val state = portability.state("job-1")
        assertEquals("COMPLETE", state.state)
        assertEquals(2, state.urls.size)
        assertEquals(Instant.parse("2026-12-04T09:00:01.5Z"), state.exportTime)
        // Its links are never in what it says of itself, e.g. in a log
        assertFalse("secret" in state.toString(), state.toString())

        assertEquals(PortabilityAccess(emptyList(), EXPORTED_RESOURCES), portability.access())
        assertEquals("POST", asked.last().method)
    }

    @Test
    fun `a token Google no longer takes is told from Google being busy or down`() {
        answers = mapOf(
            "/v1/portabilityArchive:initiate" to (401 to """{"error":{"code":401,"message":"Request had invalid authentication credentials.","status":"UNAUTHENTICATED"}}"""),
            "/v1/archiveJobs/job-2/portabilityArchiveState" to (503 to """{"error":{"code":503,"message":"The service is currently unavailable.","status":"UNAVAILABLE"}}"""),
            "/v1/accessType:check" to (429 to """{"error":{"code":429,"message":"Resource has been exhausted (e.g. check quota).","status":"RESOURCE_EXHAUSTED"}}"""),
        )
        assertContains(assertFailsWith<PortabilityRefused> { portability.initiate(EXPORTED_RESOURCES) }.message!!, "google/refresh_token.sh portability")
        assertContains(assertFailsWith<PortabilityException> { portability.state("job-2") }.message!!, "503 (UNAVAILABLE)")
        assertContains(assertFailsWith<PortabilityException> { portability.access() }.message!!, "RESOURCE_EXHAUSTED")
    }

    @Test
    fun `YouTube says what was uploaded as each video, as only the channel sees it`() {
        answers = mapOf(
            "/youtube/v3/videos" to (200 to """{"items":[
                {"id":"aaaaaaaaaa1","fileDetails":{"fileName":"S05E08 master.mov","fileSize":"54321987654"}},
                {"id":"bbbbbbbbbb2","fileDetails":{"fileName":"short.mp4"}},
                {"id":"ccccccccc3c"}]}"""),
        )
        asked.clear()
        val youtube = GoogleYouTube(api, null, mapper) { "access-token" }
        assertEquals(
            listOf(OriginalUpload("aaaaaaaaaa1", "S05E08 master.mov", 54_321_987_654), OriginalUpload("bbbbbbbbbb2", "short.mp4", null)),
            youtube.originalUploads(listOf("aaaaaaaaaa1", "bbbbbbbbbb2", "ccccccccc3c")),
        )
        assertContains(asked.single().query!!, "part=fileDetails")
        assertContains(asked.single().query!!, "id=aaaaaaaaaa1%2Cbbbbbbbbbb2%2Cccccccccc3c")
    }
}
