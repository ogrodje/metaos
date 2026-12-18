package si.ogrodje.metaos

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress

class ImageGeneratorTest {

    // A stand-in OpenRouter whose answer names where its picture is, rather than sending it
    private fun answering(pictureUrl: String, test: (url: String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/images") { ex ->
                val body = """{"data":[{"url":"$pictureUrl","media_type":"image/png"}]}""".toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }
        try {
            test("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `a picture OpenRouter names on a private address is refused, not fetched`() = listOf(
        "https://127.0.0.1/picture.png", "https://169.254.169.254/latest/meta-data", "http://example.com/picture.png",
    ).forEach { picture ->
        answering(picture) { url ->
            val images = OpenRouterImages(url, "key", "model", JsonMapper.builder().build(), PublicWeb(allowLocal = false, bodySeconds = 1))
            assertThrows<ImageGeneratorRefused>(picture) { images.generate("model", "a prompt", emptyList(), "16:9", "2K") }
        }
    }
}
