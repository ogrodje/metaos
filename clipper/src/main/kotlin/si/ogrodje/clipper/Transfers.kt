package si.ogrodje.clipper

import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.channels.Channels
import java.time.Duration

/**
 * What the worker fetches and sends, over https: a source to scratch, where the camera analysis reads it many times,
 * and what it makes, to the resumable uploads MetaOS started (fe/src/resumable.ts does the same from the browser).
 * Each goes on from where it broke off, a few times, before it fails, which Temporal then tries again.
 */
class Transfers(
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20))
        .followRedirects(HttpClient.Redirect.NORMAL).build(),
    private val tries: Int = 5,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** [url] to [into], going on from what's there after a broken connection, as Range requests do */
    fun download(url: String, into: File, work: Work? = null, progress: (Long, Long) -> Unit = { _, _ -> }) {
        into.delete()
        var failures = 0
        while (true) {
            work?.check()
            val have = into.length()
            val request = HttpRequest.newBuilder(URI(url)).timeout(Duration.ofMinutes(2)).GET()
                .apply { if (have > 0) header("Range", "bytes=$have-") }.build()
            try {
                val response = http.send(request, HttpResponse.BodyHandlers.ofInputStream())
                val total = when (response.statusCode()) {
                    200 -> {
                        if (have > 0) into.delete()
                        response.headers().firstValueAsLong("Content-Length").orElse(-1)
                    }
                    206 -> response.headers().firstValue("Content-Range").map { it.substringAfter('/').toLongOrNull() ?: -1 }.orElse(-1)
                    416 -> return
                    in 400..499 -> {
                        response.body().close()
                        throw ClipperRefused("The source can't be fetched: HTTP ${response.statusCode()}")
                    }
                    else -> throw IOException("HTTP ${response.statusCode()}")
                }
                response.body().use { body ->
                    RandomAccessFile(into, "rw").use { out ->
                        out.seek(into.length())
                        val buf = ByteArray(1 shl 20)
                        var done = out.filePointer
                        var last = 0L
                        while (true) {
                            val n = body.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            if (done - last > 32 shl 20) {
                                work?.check()
                                progress(done, total)
                                last = done
                            }
                        }
                        progress(done, total)
                        if (total < 0 || done >= total) return
                    }
                }
            } catch (e: IOException) {
                if (++failures >= tries) throw e
                log.warn("Fetching the source broke off at {} bytes ({}), going on", into.length(), e.message)
                Thread.sleep(2000L * failures)
            }
        }
    }

    /**
     * [file] to a signed resumable upload: its session from POST to [upload]'s URL with its headers and no body (201,
     * `Location`), then the whole file PUT there; after a broken connection, Cloud Storage says how much it has (308
     * and `Range`) and the rest goes.
     */
    fun upload(upload: Upload, file: File, work: Work? = null) {
        val start = HttpRequest.newBuilder(URI(upload.url)).timeout(Duration.ofMinutes(1))
            .POST(HttpRequest.BodyPublishers.noBody())
            .apply { upload.headers.forEach { (k, v) -> if (k.lowercase() !in RESTRICTED) header(k, v) } }.build()
        val started = http.send(start, HttpResponse.BodyHandlers.ofString())
        if (started.statusCode() !in 200..201) {
            val said = started.body().take(300)
            if (started.statusCode() in 400..499) throw ClipperRefused("The upload wasn't started: HTTP ${started.statusCode()} $said")
            throw IOException("The upload wasn't started: HTTP ${started.statusCode()} $said")
        }
        val session = started.headers().firstValue("Location").orElseThrow { IOException("The upload has no session (Location)") }
        val size = file.length()
        var from = 0L
        var failures = 0
        while (true) {
            work?.check()
            try {
                val put = HttpRequest.newBuilder(URI(session)).timeout(Duration.ofMinutes(30))
                    .apply { if (from > 0) header("Content-Range", "bytes $from-${size - 1}/$size") }
                    .PUT(slice(file, from, size)).build()
                val response = http.send(put, HttpResponse.BodyHandlers.ofString())
                when (response.statusCode()) {
                    200, 201 -> return
                    308 -> from = said(response)
                    in 400..499 -> throw ClipperRefused("The upload was refused: HTTP ${response.statusCode()} ${response.body().take(300)}")
                    else -> throw IOException("HTTP ${response.statusCode()}")
                }
            } catch (e: IOException) {
                if (++failures >= tries) throw e
                log.warn("Sending {} broke off ({}), going on", file.name, e.message)
                Thread.sleep(2000L * failures)
                // how much Cloud Storage has: PUT with no body and "bytes */size"
                val status = http.send(HttpRequest.newBuilder(URI(session)).timeout(Duration.ofMinutes(1))
                    .header("Content-Range", "bytes */$size").PUT(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString())
                when (status.statusCode()) {
                    200, 201 -> return
                    308 -> from = said(status)
                    else -> throw IOException("The upload's session is gone: HTTP ${status.statusCode()}")
                }
            }
        }
    }

    /** The next byte, from Cloud Storage's `Range: bytes=0-N`, or 0 when it has none */
    private fun said(response: HttpResponse<*>): Long =
        response.headers().firstValue("Range").map { it.substringAfterLast('-').toLong() + 1 }.orElse(0L)

    private fun slice(file: File, from: Long, size: Long): HttpRequest.BodyPublisher =
        HttpRequest.BodyPublishers.fromPublisher(HttpRequest.BodyPublishers.ofInputStream {
            val ch = RandomAccessFile(file, "r").channel
            ch.position(from)
            Channels.newInputStream(ch)
        }, size - from)

    private companion object {
        /** Headers Java's client sets itself and won't take */
        val RESTRICTED = setOf("content-length", "host", "connection", "expect", "upgrade")
    }
}
