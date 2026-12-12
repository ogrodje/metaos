package si.ogrodje.metaos

import io.temporal.activity.ActivityInterface
import io.temporal.activity.ActivityOptions
import io.temporal.api.enums.v1.WorkflowIdConflictPolicy
import io.temporal.api.enums.v1.WorkflowIdReusePolicy
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowOptions
import io.temporal.common.RetryOptions
import io.temporal.failure.ActivityFailure
import io.temporal.failure.ApplicationFailure
import io.temporal.spring.boot.ActivityImpl
import io.temporal.spring.boot.WorkflowImpl
import io.temporal.workflow.Workflow
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.domain.Pageable
import org.springframework.data.repository.findByIdOrNull
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.Charset
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory
import java.time.Duration
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** What a page says about itself, from its OpenGraph tags (or Twitter's, or its title), for a distribution's preview */
data class LinkPreview(
    val title: String?,
    val description: String?,
    val site: String?,
    val publishedAt: OffsetDateTime?,
    // Where its picture is, absolute
    val image: String?,
)

/** There's no preview to be had, e.g. a page behind a login, and asking again won't change that */
class PreviewUnavailable(message: String) : IllegalArgumentException(message)

/** The page didn't answer as it might later, e.g. too many requests (429) or down (5xx); it's asked again */
class PreviewNotYet(message: String) : IOException(message)

/** What a page answered: from where, after redirects, and up to as much of it as was asked for */
class WebPage(val url: URI, val status: Int, val contentType: String?, val body: ByteArray) {
    val host: String get() = url.host

    fun charset(): Charset? = contentType?.substringAfter("charset=", "")?.substringBefore(';')?.trim('"', ' ')
        ?.ifEmpty { null }?.let { runCatching { Charset.forName(it) }.getOrNull() }
}

/**
 * Whether MetaOS may fetch from an address: not its own or its network's (loopback, private, link-local, e.g. Google's
 * metadata server at 169.254.169.254, the tailnet's 100.64.0.0/10, IPv6's unique local addresses, and IPv6 addresses
 * that carry an IPv4 one, e.g. NAT64's 64:ff9b::a9fe:a9fe, which are as public as what they carry), so a URL someone
 * adds can't make it ask what's inside the cluster
 */
fun isPublicAddress(address: InetAddress): Boolean {
    if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress || address.isSiteLocalAddress ||
        address.isMulticastAddress
    ) return false
    val bytes = address.address
    return when (address) {
        is Inet4Address -> {
            val (a, b) = bytes[0].toInt() and 0xff to (bytes[1].toInt() and 0xff)
            // 0.0.0.0/8, carrier-grade NAT (Tailscale's), and the benchmarking and reserved ranges
            !(a == 0 || (a == 100 && b in 64..127) || (a == 192 && b == 0 && (bytes[2].toInt() and 0xff) == 0) ||
                (a == 198 && b in 18..19) || a >= 240)
        }
        is Inet6Address -> when {
            // Unique local addresses, fc00::/7
            (bytes[0].toInt() and 0xfe) == 0xfc -> false
            // Teredo, 2001::/32: a tunnel to wherever its server says
            bytes[0].toInt() == 0x20 && bytes[1].toInt() == 0x01 && bytes[2].toInt() == 0 && bytes[3].toInt() == 0 -> false
            else -> embeddedIpv4(bytes)?.let(::isPublicAddress) ?: true
        }
        else -> false
    }
}

// The IPv4 address an IPv6 one carries: IPv4-compatible (::a.b.c.d), NAT64's (64:ff9b::/96) and 6to4's (2002::/16)
private fun embeddedIpv4(bytes: ByteArray): InetAddress? {
    fun zeros(range: IntRange) = range.all { bytes[it].toInt() == 0 }
    val at = when {
        zeros(0..11) -> 12
        bytes[0].toInt() == 0 && bytes[1].toInt() == 0x64 && (bytes[2].toInt() and 0xff) == 0xff &&
            (bytes[3].toInt() and 0xff) == 0x9b && zeros(4..11) -> 12
        (bytes[0].toInt() and 0xff) == 0x20 && bytes[1].toInt() == 0x02 -> 2
        else -> return null
    }
    return InetAddress.getByAddress(bytes.copyOfRange(at, at + 4))
}

/**
 * An [SSLSocketFactory] that validates every resolved address with [isPublicAddress] before connecting, so a DNS
 * rebinding between a prior check and the actual connection cannot redirect the request to a private address. Wraps
 * the JVM's default factory for TLS; the hostname goes through as-is, so SNI and certificate verification work
 * normally.
 */
private class PublicAddressSSLSocketFactory(private val delegate: SSLSocketFactory) : SSLSocketFactory() {
    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

    override fun createSocket(host: String, port: Int): Socket {
        validateHost(host)
        return delegate.createSocket(host, port)
    }

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket {
        validateHost(host)
        return delegate.createSocket(host, port, localHost, localPort)
    }

    override fun createSocket(address: InetAddress, port: Int): Socket {
        validateAddress(address)
        return delegate.createSocket(address, port)
    }

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket {
        validateAddress(address)
        return delegate.createSocket(address, port, localAddress, localPort)
    }

    override fun createSocket(socket: Socket, host: String, port: Int, autoClose: Boolean): Socket =
        delegate.createSocket(socket, host, port, autoClose)

    private fun validateHost(host: String) {
        val addresses = InetAddress.getAllByName(host)
        for (addr in addresses) {
            if (!isPublicAddress(addr)) {
                throw IOException("$host resolves to a private address (${addr.hostAddress}), which MetaOS doesn't fetch from")
            }
        }
    }

    private fun validateAddress(address: InetAddress) {
        if (!isPublicAddress(address)) {
            throw IOException("${address.hostAddress} is a private address, which MetaOS doesn't fetch from")
        }
    }
}

/**
 * The web, as MetaOS fetches previews from it: https only, from public addresses only ([isPublicAddress], checked at
 * connect time by a validating [SSLSocketFactory] that rejects private addresses during DNS resolution, closing the
 * DNS-rebinding window), within seconds, and only so much of a page. [allowLocal] (tests only,
 * `metaos.previews.allow-local`) lets it fetch from a stand-in server on this machine, over http too.
 */
@Component
class PublicWeb(
    @Value("\${metaos.previews.allow-local:false}") private val allowLocal: Boolean,
    @Value("\${metaos.previews.body-seconds:30}") private val bodySeconds: Long,
) {

    private val sslSocketFactory = PublicAddressSSLSocketFactory(
        HttpsURLConnection.getDefaultSSLSocketFactory()
    )

    fun get(url: String, accept: String, maxBytes: Int): WebPage {
        var current = runCatching { URI(url) }.getOrElse { throw PreviewUnavailable("$url is not a URL") }
        repeat(MAX_REDIRECTS + 1) {
            check(current)
            val connection = current.toURL().openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = CONNECT_TIMEOUT_MS
                connection.readTimeout = READ_TIMEOUT_MS
                connection.setRequestProperty("User-Agent", USER_AGENT)
                connection.setRequestProperty("Accept", accept)
                connection.setRequestProperty("Accept-Language", "sl,en;q=0.8")
                // Validate resolved addresses at connect time, preventing DNS rebinding
                if (connection is HttpsURLConnection && !allowLocal) {
                    connection.sslSocketFactory = sslSocketFactory
                }
                val status = try {
                    connection.responseCode
                } catch (e: IOException) {
                    throw IOException("${current.host} can't be reached: ${e.message ?: e.javaClass.simpleName}", e)
                }
                val location = connection.getHeaderField("Location")
                if (status in 300..399 && location != null) {
                    current = runCatching { current.resolve(location.trim()) }.getOrElse { throw PreviewUnavailable("${current.host} redirects to $location") }
                    return@repeat
                }
                val contentType = connection.contentType
                val stream = if (status in 400..599) (connection.errorStream ?: connection.inputStream) else connection.inputStream
                val body = readWithin(stream, current.host, maxBytes)
                return WebPage(current, status, contentType, body)
            } finally {
                connection.disconnect()
            }
        }
        throw PreviewUnavailable("${current.host} redirects more than $MAX_REDIRECTS times")
    }

    // The request's timeout ends with the headers: a server that stalls its body would hold its reader (e.g. Images'
    // lock) for ever, so a watchdog closes the stream when the body takes too long
    private fun readWithin(stream: InputStream, host: String, maxBytes: Int): ByteArray {
        val tooSlow = AtomicBoolean()
        val watchdog = watchdogs.schedule({ tooSlow.set(true); runCatching { stream.close() } }, bodySeconds, TimeUnit.SECONDS)
        try {
            return stream.use { it.readNBytes(maxBytes) }
        } catch (e: IOException) {
            if (tooSlow.get()) throw IOException("$host sends its answer too slowly", e)
            throw e
        } finally {
            watchdog.cancel(false)
        }
    }

    private fun check(uri: URI) {
        val local = allowLocal && uri.scheme == "http"
        if (uri.scheme != "https" && !local) throw PreviewUnavailable("MetaOS fetches from the web over https only, not $uri")
        val host = uri.host ?: throw PreviewUnavailable("$uri has no host")
        // A page on the web is on its https port, with no login in its address; any other port asks what else a host runs
        if (!allowLocal && (uri.userInfo != null || uri.port !in listOf(-1, 443))) {
            throw PreviewUnavailable("MetaOS fetches from $host's https port only, and from an address with no login in it")
        }
        val addresses = try {
            InetAddress.getAllByName(host)
        } catch (e: IOException) {
            throw PreviewUnavailable("$host isn't on the internet: ${e.message}")
        }
        if (!allowLocal && addresses.any { !isPublicAddress(it) }) {
            throw PreviewUnavailable("$host is a private address, which MetaOS doesn't fetch from")
        }
    }

    private companion object {
        const val MAX_REDIRECTS = 4
        const val CONNECT_TIMEOUT_MS = 10_000
        const val READ_TIMEOUT_MS = 20_000
        val watchdogs: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "public-web-watchdog").apply { isDaemon = true }
        }
        const val USER_AGENT = "Mozilla/5.0 (compatible; MetaOS/1.0; +https://ogrodje.si)"
    }
}

/**
 * Previews of pages, from their OpenGraph tags, Twitter's where they have none, and their title and description; a
 * YouTube video's from YouTube's oEmbed, as its pages ask Europe's visitors to consent first
 */
@Component
class LinkPreviews(private val web: PublicWeb, private val mapper: JsonMapper) {

    fun of(url: String): LinkPreview {
        if (Channel.of(url) == Channel.YOUTUBE) youtube(url)?.let { return it }
        val page = web.get(url, "text/html,application/xhtml+xml;q=0.9,*/*;q=0.5", MAX_PAGE_BYTES)
        answered(page)
        val type = page.contentType?.substringBefore(';')?.trim()?.lowercase()
        if (type != null && type != "text/html" && type != "application/xhtml+xml") {
            throw PreviewUnavailable("${page.host} answered with $type, not a web page")
        }
        val preview = parse(Jsoup.parse(ByteArrayInputStream(page.body), page.charset()?.name(), page.url.toString()), page.host)
        if (preview.title == null && preview.description == null && preview.image == null) {
            throw PreviewUnavailable("${page.host}'s page says nothing about itself; it may need signing in")
        }
        return preview
    }

    // Only for videos, which oEmbed knows; a channel or a playlist is a page as any other
    private fun youtube(url: String): LinkPreview? {
        val oembed = "https://www.youtube.com/oembed?format=json&url=${URLEncoder.encode(url, Charsets.UTF_8)}"
        val page = web.get(oembed, "application/json", MAX_PAGE_BYTES)
        if (page.status != 200) return null
        val json = runCatching { mapper.readTree(page.body) }.getOrNull() ?: return null
        fun text(name: String) = json.get(name)?.takeUnless { it.isNull }?.asString()?.trim()?.ifEmpty { null }
        val title = text("title") ?: return null
        // oEmbed's is 480 × 360, letterboxed; the video's own 1280 × 720, where it has one
        val thumbnail = text("thumbnail_url")
        val large = thumbnail?.replace("/hqdefault.", "/maxresdefault.")?.takeIf { it != thumbnail }
            ?.takeIf { runCatching { web.get(it, "image/*", 1).status == 200 }.getOrDefault(false) }
        return LinkPreview(title, text("author_name"), "YouTube", null, large ?: thumbnail)
    }

    companion object {
        // A page's head is in its first few hundred kilobytes, however long the page
        const val MAX_PAGE_BYTES = 1024 * 1024

        /** A page that didn't answer with what it has: asked again later for what may pass, not for what won't */
        fun answered(page: WebPage) {
            when (page.status) {
                200, 203 -> return
                429, in 500..599 -> throw PreviewNotYet("${page.host} answered ${page.status}")
                401, 403, 999 -> throw PreviewUnavailable("${page.host} answered ${page.status}; it may need signing in")
                else -> throw PreviewUnavailable("${page.host} answered ${page.status}")
            }
        }

        fun parse(document: Document, host: String): LinkPreview {
            fun meta(vararg names: String): String? = names.firstNotNullOfOrNull { name ->
                document.select("meta[property=$name], meta[name=$name]").firstNotNullOfOrNull { element ->
                    element.attr("content").trim().ifEmpty { null }
                }
            }
            fun image(vararg names: String): String? = names.firstNotNullOfOrNull { name ->
                document.select("meta[property=$name], meta[name=$name]").firstNotNullOfOrNull { element ->
                    element.absUrl("content").ifEmpty { null }?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                }
            }
            return LinkPreview(
                title = (meta("og:title", "twitter:title") ?: document.title().trim().ifEmpty { null })?.take(500),
                description = meta("og:description", "twitter:description", "description")?.take(2000),
                site = (meta("og:site_name") ?: host.removePrefix("www."))?.take(200),
                publishedAt = meta("article:published_time", "og:article:published_time", "datePublished")?.let(::instant),
                image = image("og:image:secure_url", "og:image", "og:image:url", "twitter:image", "twitter:image:src"),
            )
        }

        private fun instant(value: String): OffsetDateTime? = try {
            OffsetDateTime.parse(value).truncatedTo(ChronoUnit.MICROS)
        } catch (_: DateTimeParseException) {
            runCatching { java.time.LocalDate.parse(value.take(10)).atStartOfDay().atOffset(ZoneOffset.UTC) }.getOrNull()
        }
    }
}

/** A distribution's preview to fetch, for whom: whoever asked for it, in the audit log */
data class PreviewRequest(val distributionId: UUID, val actorId: String?, val actor: String?)

/**
 * A distribution's preview (Distributions.kt): its page's OpenGraph tags, and its picture copied to the public bucket
 * (Images), as the networks' own picture URLs expire. A page that's busy or down is asked again a few times; one that
 * won't say, e.g. behind a login, isn't, and the distribution says why. Its ID is the distribution's ([workflowId]), so
 * one is fetched at a time.
 */
@WorkflowInterface
interface DistributionPreviewWorkflow {
    @WorkflowMethod
    fun preview(request: PreviewRequest)

    companion object {
        fun workflowId(distributionId: UUID) = "preview-$distributionId"
    }
}

@ActivityInterface
interface DistributionPreviewActivities {
    /** Fetches the page and its picture, and the distribution has them; again while its URL changed meanwhile */
    fun fetchPreview(request: PreviewRequest)

    /** The distribution says there's no preview, and why; it keeps the one it had, if any */
    fun previewUnavailable(request: PreviewRequest, why: String)
}

@WorkflowImpl(taskQueues = [WORKFLOWS_QUEUE])
class DistributionPreviewWorkflowImpl : DistributionPreviewWorkflow {

    private val fetching = Workflow.newActivityStub(
        DistributionPreviewActivities::class.java,
        ActivityOptions.newBuilder()
            .setStartToCloseTimeout(Duration.ofMinutes(2))
            .setRetryOptions(
                RetryOptions.newBuilder()
                    .setInitialInterval(Duration.ofSeconds(30)).setBackoffCoefficient(3.0).setMaximumAttempts(4)
                    .setDoNotRetry(IllegalArgumentException::class.java.name, PreviewUnavailable::class.java.name).build()
            )
            .build(),
    )

    private val quick = Workflow.newActivityStub(
        DistributionPreviewActivities::class.java,
        ActivityOptions.newBuilder()
            .setStartToCloseTimeout(Duration.ofMinutes(1))
            .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(5).build())
            .build(),
    )

    override fun preview(request: PreviewRequest) {
        try {
            fetching.fetchPreview(request)
        } catch (failed: ActivityFailure) {
            quick.previewUnavailable(request, why(failed))
        }
    }

    // What went wrong, as the activity said it, without Temporal's wrapping
    private fun why(failure: Throwable): String {
        var cause: Throwable? = failure
        while (cause is ActivityFailure) cause = cause.cause
        return ((cause as? ApplicationFailure)?.originalMessage ?: cause?.message ?: failure.message ?: "It failed").take(500)
    }
}

// To the microsecond, as Postgres keeps it
private fun now() = OffsetDateTime.now().truncatedTo(ChronoUnit.MICROS)

@Component
@ActivityImpl(taskQueues = [WORKFLOWS_QUEUE])
class DistributionPreviewActivitiesImpl(
    private val distributions: DistributionsRepository,
    private val previews: LinkPreviews,
    private val web: PublicWeb,
    private val images: ObjectProvider<Images>,
    transactionManager: PlatformTransactionManager,
) : DistributionPreviewActivities {

    private val log = LoggerFactory.getLogger(javaClass)
    private val transaction = TransactionTemplate(transactionManager)

    override fun fetchPreview(request: PreviewRequest) {
        repeat(3) {
            val url = distributions.findByIdOrNull(request.distributionId)?.url ?: return
            val preview = previews.of(url)
            val imageId = preview.image?.let(::picture)
            val saved = changing(request) { entry ->
                // Its URL changed while this one was fetched, so that one's fetched instead
                if (entry.url != url) return@changing false
                entry.previewStatus = PreviewStatus.OK
                entry.previewTitle = preview.title
                entry.previewDescription = preview.description
                entry.previewSite = preview.site
                entry.previewPublishedAt = preview.publishedAt
                entry.previewImageId = imageId ?: entry.previewImageId.takeIf { preview.image != null }
                entry.previewError = null
                entry.previewedAt = now()
                true
            }
            if (saved != false) return
        }
    }

    override fun previewUnavailable(request: PreviewRequest, why: String) {
        changing(request) { entry ->
            entry.previewStatus = PreviewStatus.UNAVAILABLE
            entry.previewError = why
            entry.previewedAt = now()
        }
    }

    // The preview's picture, in the public bucket; a preview does without one MetaOS can't fetch or read, e.g. an SVG
    private fun picture(url: String): UUID? {
        val images = images.ifAvailable ?: return null
        return try {
            val page = web.get(url, "image/*", MAX_IMAGE_BYTES + 1)
            LinkPreviews.answered(page)
            require(page.body.size <= MAX_IMAGE_BYTES) { "$url is more than ${MAX_IMAGE_BYTES / 1024 / 1024} MB" }
            val name = page.url.path.substringAfterLast('/').ifEmpty { "preview" }
            images.publish(page.url.toString(), name, page.body).id
        } catch (e: PreviewNotYet) {
            throw e
        } catch (e: Exception) {
            log.info("No preview picture from {}: {}", url, e.message)
            null
        }
    }

    // The distribution, changed as whoever asked for its preview, in the audit log; nothing for one that's gone
    private fun <T> changing(request: PreviewRequest, change: (Distribution) -> T): T? =
        actingFor(Actor(request.actorId, request.actor)) {
            transaction.execute {
                distributions.findByIdOrNull(request.distributionId)?.let(change).also { distributions.flush() }
            }
        }
}

/**
 * Starts fetching distributions' previews, each in its workflow ([DistributionPreviewWorkflow]); without Temporal
 * (TEMPORAL_ADDRESS) they wait. Every ten minutes, those that are still to be fetched are started again, e.g. the
 * episodes' links V34 made entries of, or one whose workflow didn't start; one that's on goes on.
 */
@Component
class DistributionPreviews(
    private val client: ObjectProvider<WorkflowClient>,
    private val distributions: ObjectProvider<DistributionsRepository>,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    fun start(distributionId: UUID, actor: Actor) {
        val workflows = client.ifAvailable ?: return
        val workflow = workflows.newWorkflowStub(
            DistributionPreviewWorkflow::class.java,
            WorkflowOptions.newBuilder()
                .setTaskQueue(WORKFLOWS_QUEUE)
                .setWorkflowId(DistributionPreviewWorkflow.workflowId(distributionId))
                .setWorkflowIdReusePolicy(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_ALLOW_DUPLICATE)
                .setWorkflowIdConflictPolicy(WorkflowIdConflictPolicy.WORKFLOW_ID_CONFLICT_POLICY_USE_EXISTING)
                .build(),
        )
        try {
            WorkflowClient.start(workflow::preview, PreviewRequest(distributionId, actor.id, actor.name))
        } catch (e: RuntimeException) {
            // The sweep starts it again
            log.warn("The preview of distribution {} didn't start: {}", distributionId, e.message)
        }
    }

    @Scheduled(fixedDelay = 10, initialDelay = 2, timeUnit = TimeUnit.MINUTES)
    fun startPending() {
        if (client.ifAvailable == null) return
        val repository = distributions.ifAvailable ?: return
        repository.findByPreviewStatusAndUpdatedAtBefore(PreviewStatus.PENDING, OffsetDateTime.now().minusMinutes(5), Pageable.ofSize(50))
            .forEach { start(checkNotNull(it.id), Actor(it.addedById, it.addedBy)) }
    }
}
