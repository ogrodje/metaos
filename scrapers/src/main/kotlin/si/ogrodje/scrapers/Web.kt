package si.ogrodje.scrapers

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.Charset
import java.time.Duration

/** A site answered with something other than a page, e.g. 404 or 503 */
class WebException(val status: Int, message: String) : IOException(message)

/** What a parser fetches: pages, JSON and calendars, by GET, or by POST where a site's API takes one */
interface Web {
    /** The body of [url], as text, after redirects; fails with [WebException] on anything but 2xx */
    fun get(url: URI, headers: Map<String, String> = emptyMap()): String

    /** [body] POSTed to [url] as [contentType], and what it answered */
    fun post(url: URI, body: String, contentType: String, headers: Map<String, String> = emptyMap()): String

    /** [url]'s page, parsed, with links resolved against it (`abs:href`) */
    fun document(url: URI, headers: Map<String, String> = emptyMap()): Document = Jsoup.parse(get(url, headers), url.toString())

    fun json(url: URI, headers: Map<String, String> = emptyMap()): JsonNode = MAPPER.readTree(get(url, headers + ("Accept" to "application/json")))

    companion object {
        val MAPPER: JsonMapper = JsonMapper.builder().build()
    }
}

/**
 * The web as a browser on a desktop sees it: a realistic user agent and language, as some sites turn away what looks
 * like a bot, 20 s a request. An organisation's link is anyone's, so it fetches from public addresses only: every
 * request's host, each redirect's too, has to resolve to public addresses alone ([isPublicAddress]); it follows at
 * most [MAX_REDIRECTS] redirects; and a body over [MAX_BODY_BYTES] is refused, not cut short. `webcal://` is
 * `https://`. A refusal is an [IllegalArgumentException], which the activity doesn't try again.
 *
 * ponytail: the check resolves a host and the client resolves it again, so a DNS answer that changes in between gets
 * through; the pod's egress NetworkPolicy (deployment-scrapers.yaml) is the second wall.
 */
class HttpWeb(private val timeout: Duration = Duration.ofSeconds(20)) : Web {
    private val http = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofSeconds(10))
        .build()

    override fun get(url: URI, headers: Map<String, String>): String = send(url, headers) { it.GET() }

    override fun post(url: URI, body: String, contentType: String, headers: Map<String, String>): String =
        send(url, headers) { it.header("Content-Type", contentType).POST(HttpRequest.BodyPublishers.ofString(body)) }

    private fun request(url: URI, headers: Map<String, String>) = HttpRequest.newBuilder(url).timeout(timeout).apply {
        header("User-Agent", USER_AGENT)
        header("Accept-Language", "sl-SI,sl;q=0.9,en;q=0.8")
        if ("Accept" !in headers) header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        headers.forEach { (name, value) -> header(name, value) }
    }

    private fun send(url: URI, headers: Map<String, String>, method: (HttpRequest.Builder) -> HttpRequest.Builder): String {
        var current = fetchable(url)
        var build = method
        repeat(MAX_REDIRECTS + 1) {
            requirePublic(current)
            val response = http.send(build(request(current, headers)).build(), HttpResponse.BodyHandlers.ofInputStream())
            response.body().use { body ->
                val location = response.headers().firstValue("Location").orElse(null)
                if (response.statusCode() in 300..399 && location != null) {
                    current = fetchable(current.resolve(location.trim()))
                    // As browsers and Redirect.NORMAL do: a POST goes on as a GET, but for 307 and 308
                    if (response.statusCode() !in setOf(307, 308)) build = { it.GET() }
                    return@repeat
                }
                if (response.statusCode() !in 200..299) {
                    throw WebException(response.statusCode(), "$current answered ${response.statusCode()}")
                }
                // As BodyHandlers.ofString read it: the Content-Type's charset, else UTF-8
                val charset = response.headers().firstValue("Content-Type").orElse("").let { CHARSET.find(it)?.groupValues?.get(1) }
                    ?.let { runCatching { Charset.forName(it) }.getOrNull() }
                return readCapped(body, MAX_BODY_BYTES, current, charset ?: Charsets.UTF_8)
            }
        }
        throw IOException("$url redirects more than $MAX_REDIRECTS times")
    }

    companion object {
        const val USER_AGENT = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0.0.0 Safari/537.36"
        const val MAX_REDIRECTS = 5
        const val MAX_BODY_BYTES = 10 * 1024 * 1024
        private val CHARSET = Regex("""charset="?([\w.:-]+)""", RegexOption.IGNORE_CASE)
    }
}

/** [url] as it's fetched: a `webcal://` calendar is `https://`, and only http and https are fetched at all */
internal fun fetchable(url: URI): URI {
    val fetched = if (url.scheme.equals("webcal", ignoreCase = true)) URI("https:${url.rawSchemeSpecificPart}") else url
    require(fetched.scheme?.lowercase() in setOf("http", "https") && !fetched.host.isNullOrEmpty()) { "$url isn't a web address" }
    return fetched
}

private fun requirePublic(url: URI) {
    // A host that doesn't resolve is an IOException, which is tried again; one that isn't public isn't
    val addresses = InetAddress.getAllByName(url.host)
    require(addresses.all(::isPublicAddress)) { "${url.host} isn't a public address, which the scrapers don't fetch from" }
}

/** What [body] says as text, whole: over [max] bytes is refused */
internal fun readCapped(body: InputStream, max: Int, url: URI, charset: Charset = Charsets.UTF_8): String {
    val bytes = body.readNBytes(max + 1)
    require(bytes.size <= max) { "$url is over $max bytes" }
    return String(bytes, charset)
}

private val NAT64 = byteArrayOf(0, 0x64, 0xff.toByte(), 0x9b.toByte(), 0, 0, 0, 0, 0, 0, 0, 0)

/**
 * Whether the scrapers may fetch from an address: not their own or their network's (loopback, private, link-local, e.g.
 * the cloud metadata server at 169.254.169.254, the tailnet's 100.64.0.0/10, IPv6's unique local ones). A copy of
 * MetaOS's (DistributionPreview.kt), a module of its own, with the IPv6 ranges that carry an IPv4 address added.
 */
internal fun isPublicAddress(address: InetAddress): Boolean {
    if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress || address.isSiteLocalAddress ||
        address.isMulticastAddress
    ) return false
    val bytes = address.address
    return when (address) {
        is Inet4Address -> {
            val (a, b) = bytes[0].toInt() and 0xff to (bytes[1].toInt() and 0xff)
            // 0.0.0.0/8, carrier-grade NAT (Tailscale's), IETF protocol assignments (192.0.0.0/24), and the
            // benchmarking and reserved ranges
            !(a == 0 || (a == 100 && b in 64..127) || (a == 192 && b == 0 && (bytes[2].toInt() and 0xff) == 0) ||
                (a == 198 && b in 18..19) || a >= 240)
        }
        // Unique local, fc00::/7; NAT64, 64:ff9b::/96, and 6to4, 2002::/16, which hide an IPv4 address that isn't looked
        // at; Teredo, 2001::/32, a tunnel to wherever its server says; and IPv4-compatible ::a.b.c.d, as public as the
        // address it carries
        is Inet6Address -> when {
            bytes.copyOf(12).all { it.toInt() == 0 } -> isPublicAddress(InetAddress.getByAddress(bytes.copyOfRange(12, 16)))
            else -> (bytes[0].toInt() and 0xfe) != 0xfc && !bytes.copyOf(12).contentEquals(NAT64) &&
                !(bytes[0] == 0x20.toByte() && bytes[1] == 0x02.toByte()) &&
                !(bytes[0] == 0x20.toByte() && bytes[1] == 0x01.toByte() && bytes[2].toInt() == 0 && bytes[3].toInt() == 0)
        }
        else -> false
    }
}
