package si.ogrodje.metaos

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A file of a ZIP made by hand: its name, bytes and how they're kept (stored or deflated) */
data class ZipPart(val name: String, val bytes: ByteArray, val method: Int = ZIP_STORED)

/**
 * A ZIP as Google's exports may be: ZIP64 where [zip64] (its sizes and offsets in ZIP64's extra fields and its end of
 * central directory in ZIP64's record, as an archive over 4 GB has them, here for kilobytes), UTF-8 names, a comment
 */
fun zipOf(files: List<ZipPart>, zip64: Boolean, comment: String = ""): ByteArray {
    val out = ByteArrayOutputStream()
    fun le(size: Int, fill: ByteBuffer.() -> Unit) = out.write(ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply(fill).array())
    val directory = ByteArrayOutputStream()
    files.forEach { file ->
        val data = if (file.method == ZIP_DEFLATED) {
            val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true).apply { setInput(file.bytes); finish() }
            val buffer = ByteArray(file.bytes.size + 1024)
            ByteArrayOutputStream().apply { while (!deflater.finished()) write(buffer, 0, deflater.deflate(buffer)) }.toByteArray()
        } else file.bytes
        val crc = CRC32().apply { update(file.bytes) }.value
        val name = file.name.toByteArray()
        val offset = out.size().toLong()
        val wide = 0xFFFFFFFF.toInt()
        le(30) {
            putInt(0x04034b50); putShort(if (zip64) 45 else 20); putShort(0x0800); putShort(file.method.toShort())
            putShort(0); putShort(0x21); putInt(crc.toInt())
            putInt(if (zip64) wide else data.size); putInt(if (zip64) wide else file.bytes.size)
            putShort(name.size.toShort()); putShort(if (zip64) 20 else 0)
        }
        out.write(name)
        if (zip64) le(20) { putShort(1); putShort(16); putLong(file.bytes.size.toLong()); putLong(data.size.toLong()) }
        out.write(data)
        directory.write(ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x02014b50); putShort(45); putShort(if (zip64) 45 else 20); putShort(0x0800); putShort(file.method.toShort())
            putShort(0); putShort(0x21); putInt(crc.toInt())
            putInt(if (zip64) wide else data.size); putInt(if (zip64) wide else file.bytes.size)
            putShort(name.size.toShort()); putShort(if (zip64) 28 else 0); putShort(0); putShort(0); putShort(0); putInt(0)
            putInt(if (zip64) wide else offset.toInt())
        }.array())
        directory.write(name)
        if (zip64) directory.write(ByteBuffer.allocate(28).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(1); putShort(24); putLong(file.bytes.size.toLong()); putLong(data.size.toLong()); putLong(offset)
        }.array())
    }
    val directoryOffset = out.size().toLong()
    out.write(directory.toByteArray())
    val comments = comment.toByteArray()
    if (zip64) {
        val record = out.size().toLong()
        le(56) {
            putInt(0x06064b50); putLong(44); putShort(45); putShort(45); putInt(0); putInt(0)
            putLong(files.size.toLong()); putLong(files.size.toLong()); putLong(directory.size().toLong()); putLong(directoryOffset)
        }
        le(20) { putInt(0x07064b50); putInt(0); putLong(record); putInt(1) }
        le(22) {
            putInt(0x06054b50); putShort(0); putShort(0); putShort(-1); putShort(-1); putInt(-1); putInt(-1)
            putShort(comments.size.toShort())
        }
    } else le(22) {
        putInt(0x06054b50); putShort(0); putShort(0); putShort(files.size.toShort()); putShort(files.size.toShort())
        putInt(directory.size()); putInt(directoryOffset.toInt()); putShort(comments.size.toShort())
    }
    out.write(comments)
    return out.toByteArray()
}

/**
 * A server of files that takes range requests, as Cloud Storage serves Google's export: how many bytes it sent of each,
 * and the ranges it was asked for; a file it [refuses] it answers 403, as an expired signed link
 */
class RangedServer : AutoCloseable {
    val files = ConcurrentHashMap<String, ByteArray>()
    val sent = ConcurrentHashMap<String, AtomicLong>()
    val ranges: MutableList<Pair<String, String?>> = CopyOnWriteArrayList()
    val queries: MutableList<String> = CopyOnWriteArrayList()
    @Volatile var refuses = false

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val path = exchange.requestURI.path
            val range = exchange.requestHeaders.getFirst("Range")
            ranges += path to range
            exchange.requestURI.rawQuery?.let(queries::add)
            val file = files[path]
            when {
                refuses -> exchange.sendResponseHeaders(403, -1)
                file == null -> exchange.sendResponseHeaders(404, -1)
                range == null -> {
                    exchange.sendResponseHeaders(200, file.size.toLong())
                    exchange.responseBody.write(file)
                    sent.computeIfAbsent(path) { AtomicLong() }.addAndGet(file.size.toLong())
                }
                else -> {
                    val (from, to) = Regex("bytes=(\\d+)-(\\d*)").find(range)!!.destructured
                    val start = from.toInt()
                    val end = if (to.isEmpty()) file.size - 1 else minOf(to.toInt(), file.size - 1)
                    exchange.responseHeaders.add("Content-Range", "bytes $start-$end/${file.size}")
                    exchange.sendResponseHeaders(206, (end - start + 1).toLong())
                    exchange.responseBody.write(file, start, end - start + 1)
                    sent.computeIfAbsent(path) { AtomicLong() }.addAndGet((end - start + 1).toLong())
                }
            }
            exchange.close()
        }
        start()
    }

    val port get() = server.address.port
    fun url(path: String, query: String = "") = "http://127.0.0.1:$port$path${if (query.isEmpty()) "" else "?$query"}"
    fun sent(path: String) = sent[path]?.get() ?: 0

    override fun close() = server.stop(0)
}

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class YouTubeExportArchivesTest {

    private val server = RangedServer()
    private val downloads = PublicDownloads(allowLocal = true)

    @AfterAll
    fun stop() = server.close()

    // Not as a video compresses, but enough that a range is told from the whole
    private fun bytes(size: Int, seed: Int = size) = Random(seed).nextBytes(size)

    @Test
    fun `reads a ZIP64 part's directory and its files, stored and deflated, by ranges`() {
        val video = bytes(600_000)
        val spoken = "Dober dan, to je Ogrodje. ".repeat(20_000).toByteArray()
        val part = zipOf(
            listOf(
                ZipPart("Takeout/YouTube in YouTube Music/videoposnetki/S05E08 Vres gams.mp4", video),
                ZipPart("Takeout/YouTube in YouTube Music/videoposnetki/Šumniki čšž.mp4", spoken, ZIP_DEFLATED),
                ZipPart("Takeout/YouTube in YouTube Music/metapodatki videoposnetkov/videoposnetki.csv", "Video ID,Title\nabcdefghijk,Vres gams\n".toByteArray()),
            ),
            zip64 = true, comment = "Google",
        )
        // What Java's own ZIP reader makes of it, so the hand-made ZIP64 is one
        val onDisk = Files.createTempFile("export", ".zip").also { Files.write(it, part) }
        ZipFile(onDisk.toFile()).use { zip -> assertContentEquals(spoken, zip.getInputStream(zip.getEntry("Takeout/YouTube in YouTube Music/videoposnetki/Šumniki čšž.mp4")).readAllBytes()) }
        Files.delete(onDisk)
        server.files["/part-0.zip"] = part

        val file = WebRangedFile(downloads, server.url("/part-0.zip", "X-Goog-Signature=secret"))
        val entries = zipEntries(file)
        assertEquals(part.size.toLong(), file.size)
        assertEquals(
            listOf("S05E08 Vres gams.mp4" to ZIP_STORED, "Šumniki čšž.mp4" to ZIP_DEFLATED, "videoposnetki.csv" to ZIP_STORED),
            entries.map { it.name.substringAfterLast('/') to it.method },
        )
        assertEquals(listOf(video.size.toLong(), spoken.size.toLong()), entries.take(2).map { it.size })
        // Its end and directory, never the files in it
        assertTrue(server.sent("/part-0.zip") < 70_000 + 2_000, "sent ${server.sent("/part-0.zip")} of ${part.size}")

        val stored = entries[0].let { ZippedFile(it.method, it.crc, it.compressedSize, it.size, zipDataOffset(file, it)) }
        assertContentEquals(video, openZipped(file, stored, 0).use { it.readAllBytes() })
        // From the middle, by a range of its own
        server.ranges.clear()
        assertContentEquals(video.copyOfRange(250_000, video.size), openZipped(file, stored, 250_000).use { it.readAllBytes() })
        assertEquals("bytes=${stored.dataOffset + 250_000}-${stored.dataOffset + video.size - 1}", server.ranges.single().second)

        val deflated = entries[1].let { ZippedFile(it.method, it.crc, it.compressedSize, it.size, zipDataOffset(file, it)) }
        assertTrue(deflated.compressedSize < spoken.size / 10)
        assertContentEquals(spoken, openZipped(file, deflated, 0).use { it.readAllBytes() })
        // Inflated from its start, past what comes before
        assertContentEquals(spoken.copyOfRange(123_457, spoken.size), openZipped(file, deflated, 123_457).use { it.readAllBytes() })

        val csv = entries[2].let { ZippedFile(it.method, it.crc, it.compressedSize, it.size, zipDataOffset(file, it)) }
        assertEquals(listOf(ExportedVideo("abcdefghijk", "Vres gams")), exportedVideos(openZipped(file, csv, 0).use { it.readAllBytes().decodeToString() }))
        // Never its link's query, which is its signature, in what it says
        assertTrue(server.queries.all { it == "X-Goog-Signature=secret" })
    }

    @Test
    fun `reads a ZIP as Java writes them, its sizes after the files, and finds a file that isn't as its directory says`() {
        val video = bytes(300_000, 7)
        val part = ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                zip.setComment("Part 2 of 2")
                zip.putNextEntry(ZipEntry("videos/Bonus.mov"))
                zip.write(video)
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("videos/").apply { method = ZipEntry.STORED; size = 0; crc = 0 })
                zip.closeEntry()
            }
        }.toByteArray()
        val file = BytesRangedFile(part)
        val entries = zipEntries(file)
        assertEquals(listOf("videos/Bonus.mov", "videos/"), entries.map { it.name })
        assertTrue(entries[1].directory)
        val zipped = entries[0].let { ZippedFile(it.method, it.crc, it.compressedSize, it.size, zipDataOffset(file, it)) }
        assertContentEquals(video, openZipped(file, zipped, 0).use { it.readAllBytes() })

        // A byte changed in it, as a broken download would: its CRC-32 says so once it's read whole
        val stored = zipOf(listOf(ZipPart("a.mp4", video)), zip64 = false)
        val broken = stored.copyOf().also { it[100] = (it[100] + 1).toByte() }
        val brokenFile = BytesRangedFile(broken)
        val entry = zipEntries(brokenFile).single()
        val brokenZipped = ZippedFile(entry.method, entry.crc, entry.compressedSize, entry.size, zipDataOffset(brokenFile, entry))
        assertFailsWith<IOException> { openZipped(brokenFile, brokenZipped, 0).use { it.readAllBytes() } }
        // Nor a method it can't read
        assertFailsWith<IllegalArgumentException> { openZipped(brokenFile, brokenZipped.copy(method = 12), 0) }
    }

    @Test
    fun `a file that isn't a ZIP, and a link that's refused, say so`() {
        assertFailsWith<NotAZip> { zipEntries(BytesRangedFile(bytes(100_000))) }
        assertFailsWith<NotAZip> { zipEntries(BytesRangedFile(ByteArray(10))) }

        server.files["/gone.zip"] = zipOf(listOf(ZipPart("a.mp4", bytes(1000))), zip64 = false)
        server.refuses = true
        try {
            val refused = assertFailsWith<DownloadRefused> { zipEntries(WebRangedFile(downloads, server.url("/gone.zip", "X-Goog-Signature=secret"))) }
            assertEquals(403, refused.status)
            assertTrue("secret" !in refused.message.orEmpty(), refused.message)
        } finally {
            server.refuses = false
        }
    }

    @Test
    fun `reads the export's metadata by its columns, whatever they're called`() {
        val csv = "﻿Video ID,Approximate Duration (ms),Video Audio Language,Video Category,Video Description (Original),Channel ID,Video Title (Original),Privacy\r\n" +
            "abcdefghijk,3600000,sl,Science & Technology,\"Pogovor o AI, \"\"in\"\" o\npodatkih\",UCx,\"S05E08: Vres, gams\",Public\r\n" +
            "lmnopqrstu_,600000,sl,,,UCx,Napovednik,Unlisted\r\n" +
            "not-an-id,0,,,,UCx,Broken,Public\r\n"
        assertEquals(
            listOf(ExportedVideo("abcdefghijk", "S05E08: Vres, gams"), ExportedVideo("lmnopqrstu_", "Napovednik")),
            exportedVideos(csv),
        )
        assertEquals(listOf(ExportedVideo("abcdefghijk", null)), exportedVideos("id,length\nabcdefghijk,3\n"))
        assertEquals(listOf(ExportedVideo("abcdefghijk", "Naslov")), exportedVideos("video_id,naslov\nabcdefghijk,Naslov\n"))
        // Another CSV of the export, e.g. its channel's, isn't the videos'
        assertEquals(emptyList(), exportedVideos("Channel ID,Channel Title\nUCx,Ogrodje\n"))
        assertEquals(listOf(listOf("a", "b,c", "d\"e"), listOf("1", "", "3")), csvRows("a,\"b,c\",\"d\"\"e\"\n1,,3"))
    }

    @Test
    fun `tells when a signed link stops working`() {
        assertEquals(
            Instant.parse("2026-12-11T09:30:00Z"),
            signedUrlExpiry("https://storage.googleapis.com/b/o.zip?X-Goog-Algorithm=GOOG4-RSA-SHA256&X-Goog-Date=20261204T093000Z&X-Goog-Expires=604800&X-Goog-Signature=ab"),
        )
        assertEquals(Instant.ofEpochSecond(1_796_000_000), signedUrlExpiry("https://storage.googleapis.com/b/o.zip?GoogleAccessId=x&Expires=1796000000&Signature=y"))
        assertNull(signedUrlExpiry("https://takeout-download.usercontent.google.com/download/part-1.zip?j=abc&i=0"))
    }

    @Test
    fun `fetches a file from a host's https port only, with no login in its address, as PublicWeb does`() {
        val web = PublicDownloads(allowLocal = false)
        for (url in listOf("http://example.com/a.mp4", "https://example.com:8443/a.mp4", "https://user:secret@example.com/a.mp4")) {
            assertFailsWith<IllegalArgumentException>(url) { web.open(url, emptyMap(), 0) }
        }
        val refused = assertFailsWith<IllegalArgumentException> { web.open("https://user:secret@example.com/a.mp4?sig=x", emptyMap(), 0) }
        assertTrue("secret" !in refused.message.orEmpty() && "sig=x" !in refused.message.orEmpty(), refused.message)
    }

    @Test
    fun `connects only to the address it looked up, so DNS that answers otherwise the second time reaches nothing private`() {
        ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { server ->
            val reached = AtomicInteger()
            thread(isDaemon = true) {
                while (true) runCatching { server.accept() }.getOrNull()?.also { reached.incrementAndGet() }?.close() ?: break
            }
            // Public the first time, this machine every time after that
            val answers = ArrayDeque(listOf(InetAddress.getByName("2001:db8::1")))
            val web = PublicDownloads(allowLocal = true) { listOf(answers.removeFirstOrNull() ?: InetAddress.getLoopbackAddress()) }
            assertFailsWith<Exception> { web.open("http://localhost:${server.localPort}/a.mp4", emptyMap(), 0) }
            assertEquals(0, reached.get())
        }
    }

    @Test
    fun `refuses a host whose address is private, as it connects`() {
        val web = PublicDownloads(allowLocal = false) { listOf(InetAddress.getByName("10.0.0.7")) }
        val refused = assertFailsWith<IllegalArgumentException> { web.open("https://videos.example/a.mp4?sig=x", emptyMap(), 0) }
        assertTrue("is a private address" in refused.message.orEmpty() && "sig=x" !in refused.message.orEmpty(), refused.message)
    }
}
