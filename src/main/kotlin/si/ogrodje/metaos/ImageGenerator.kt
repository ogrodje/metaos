package si.ogrodje.metaos

import net.coobird.thumbnailator.Thumbnails
import net.coobird.thumbnailator.geometry.Positions
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Base64

/** OpenRouter's API key (OPENROUTER_API_KEY) turns drafting artwork on, as it does agents */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@ConditionalOnExpression("'\${metaos.artwork.api-key:}' != ''")
annotation class ConditionalOnArtwork

/** The image model couldn't be asked, or answered with an error that asking again may not have (busy, down) */
class ImageGeneratorException(message: String) : RuntimeException(message)

/** The image model turned the request down, e.g. as invalid, unsafe, or with no credit: asking again won't do */
class ImageGeneratorRefused(message: String) : RuntimeException(message)

/** A picture the model made, as it made it, and what it cost, in US dollars, where it says */
class GeneratedImage(val bytes: ByteArray, val contentType: String, val cost: Double?)

/**
 * An image model: it makes a picture from a prompt and pictures to go by ([references], https: or data: URLs), in an
 * aspect ratio (16:9, 1:1) and resolution (1K, 2K, 4K), as its provider takes them
 */
interface ImageGenerator {
    /** The model asked unless another is (metaos.artwork.model) */
    val model: String

    fun generate(model: String, prompt: String, references: List<String>, aspect: String, resolution: String): GeneratedImage
}

/**
 * OpenRouter's Image API (POST /images), which has Google's image models, Nano Banana, among others, with the same key
 * as agents (OPENROUTER_API_KEY): the picture comes back inline, as base64, or, where OpenRouter would rather, from a
 * signed URL of its own, which it keeps a day.
 */
@Component
@ConditionalOnArtwork
class OpenRouterImages(
    @Value("\${metaos.artwork.url}") private val url: String,
    @Value("\${metaos.artwork.api-key}") private val key: String,
    @Value("\${metaos.artwork.model}") override val model: String,
    private val mapper: JsonMapper,
    private val web: PublicWeb,
) : ImageGenerator {

    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NORMAL).build()

    override fun generate(model: String, prompt: String, references: List<String>, aspect: String, resolution: String): GeneratedImage {
        val body = mapOf(
            "model" to model,
            "prompt" to prompt,
            "aspect_ratio" to aspect,
            "resolution" to resolution,
            "input_references" to references.map { mapOf("type" to "image_url", "image_url" to mapOf("url" to it)) },
        )
        val request = HttpRequest.newBuilder(URI.create(url.trimEnd('/') + "/images"))
            .header("Authorization", "Bearer $key")
            .header("Content-Type", "application/json")
            // OpenRouter's name for whoever asks, on its activity page
            .header("X-Title", "MetaOS")
            .timeout(Duration.ofMinutes(3))
            .POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(body)))
            .build()
        val response = try {
            http.send(request, HttpResponse.BodyHandlers.ofString())
        } catch (e: java.io.IOException) {
            throw ImageGeneratorException("OpenRouter can't be reached: ${e.message}")
        }
        val tree = runCatching { mapper.readTree(response.body()) }.getOrNull() ?: mapper.createObjectNode()
        val status = response.statusCode()
        if (status !in 200..299) {
            val why = "OpenRouter answered $status: ${tree["error"]?.get("message")?.asString() ?: response.body().take(300)}"
            // Busy (429), or the model's provider down (5xx, OpenRouter's 502 and 503 too): the workflow asks again
            throw if (status == 429 || status >= 500 || status == 408) ImageGeneratorException(why) else ImageGeneratorRefused(why)
        }
        val image = tree["data"]?.get(0) ?: throw ImageGeneratorException("OpenRouter answered with no picture: ${response.body().take(300)}")
        val type = image["media_type"]?.asString() ?: "image/png"
        val bytes = image["b64_json"]?.asString()?.let { Base64.getDecoder().decode(it) }
            ?: image["url"]?.asString()?.let(::download)
            ?: throw ImageGeneratorException("OpenRouter answered with no picture: ${response.body().take(300)}")
        return GeneratedImage(bytes, type, tree["usage"]?.get("cost")?.takeIf { it.isNumber }?.asDouble())
    }

    // OpenRouter names the URL, so it is fetched as any picture on the web is: public addresses only, at each
    // redirect, and no bigger than a picture MetaOS takes (Images)
    private fun download(url: String): ByteArray {
        val page = try {
            web.get(url, "image/*", MAX_IMAGE_BYTES + 1)
        } catch (e: PreviewUnavailable) {
            throw ImageGeneratorRefused("OpenRouter's picture can't be fetched: ${e.message}")
        } catch (e: java.io.IOException) {
            throw ImageGeneratorException("OpenRouter's picture can't be fetched: ${e.message}")
        }
        if (page.status != 200) throw ImageGeneratorException("OpenRouter's picture answered ${page.status}")
        if (page.body.size > MAX_IMAGE_BYTES) throw ImageGeneratorRefused("OpenRouter's picture is over ${MAX_IMAGE_BYTES / 1024 / 1024} MB")
        return page.body
    }
}

/**
 * [bytes], a picture of any size, as exactly [width] × [height]: as large as it takes to cover them, then cut to them
 * in the middle, as an image model makes its own sizes (Nano Banana's 16:9 at 2K is 2752 × 1536), and an episode's
 * pictures are exactly theirs; a PNG
 */
fun fitted(bytes: ByteArray, width: Int, height: Int): ByteArray {
    val out = ByteArrayOutputStream()
    Thumbnails.of(ByteArrayInputStream(bytes)).size(width, height).crop(Positions.CENTER).outputFormat("png").toOutputStream(out)
    return out.toByteArray()
}

/** A JPEG of [png], 640 px wide, for pages that show many pictures at once */
fun previewOf(png: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    Thumbnails.of(ByteArrayInputStream(png)).width(640).outputFormat("jpg").outputQuality(0.85f).toOutputStream(out)
    return out.toByteArray()
}
