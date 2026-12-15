package si.ogrodje.metaos

import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.net.URI
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/*
 * Reading the ZIP parts of Google's export of the channel's videos (YouTubeExports.kt) where they are, by range
 * requests: a part's central directory, at its end, says where each file is in it, so a part of tens of gigabytes is
 * read in a few requests of kilobytes, and a video is read from where its bytes start, as stored or through an inflater,
 * never by downloading the part. ZIP64, as parts are bigger than 4 GB, and so are videos.
 */

/** A file somewhere else, read by ranges of its bytes */
interface RangedFile {
    /** How big it is */
    val size: Long

    /** [length] bytes of it, from [from] on */
    fun read(from: Long, length: Int): ByteArray

    /** Its bytes from [from] to [to], both included, as they come */
    fun open(from: Long, to: Long): InputStream
}

/** A file whose bytes are in memory, e.g. a part in a test */
class BytesRangedFile(private val bytes: ByteArray) : RangedFile {
    override val size get() = bytes.size.toLong()
    override fun read(from: Long, length: Int): ByteArray = bytes.copyOfRange(from.toInt(), from.toInt() + length)
    override fun open(from: Long, to: Long): InputStream = ByteArrayInputStream(bytes, from.toInt(), (to - from + 1).toInt())
}

/**
 * A file on the web read by ranges ([PublicDownloads]: https, public addresses only), e.g. a part of Google's export at
 * its signed link, which is never in what it says when it fails. Its size is asked for once, with its first byte.
 */
class WebRangedFile(private val downloads: PublicDownloads, private val url: String, knownSize: Long? = null) : RangedFile {

    override val size: Long by lazy { knownSize ?: downloads.open(url, emptyMap(), 0, 0).use { it.size } }

    override fun read(from: Long, length: Int): ByteArray {
        require(length >= 0 && from >= 0 && from + length <= size) { "Bytes $from to ${from + length} are past the file's $size" }
        if (length == 0) return ByteArray(0)
        return open(from, from + length - 1).use { stream ->
            stream.readNBytes(length).also { if (it.size < length) throw IOException("The file ended $from + ${it.size} bytes in, short of $length") }
        }
    }

    override fun open(from: Long, to: Long): InputStream = downloads.open(url, emptyMap(), from, to).stream
}

/** Thrown where a file isn't a ZIP MetaOS can read, e.g. one whose end isn't a ZIP's */
class NotAZip(message: String) : IOException(message)

/** A file in a ZIP, as its central directory says: how its bytes are kept (0 stored, 8 deflated), their CRC-32 and sizes, and where its local header is */
data class ZipEntryInfo(
    val name: String,
    val method: Int,
    val flags: Int,
    val crc: Long,
    val compressedSize: Long,
    val size: Long,
    val headerOffset: Long,
) {
    val directory get() = name.endsWith('/')
}

/** How a ZIP keeps a file MetaOS reads: as it is, or deflated */
const val ZIP_STORED = 0
const val ZIP_DEFLATED = 8

private const val END_OF_DIRECTORY = 0x06054b50
private const val ZIP64_LOCATOR = 0x07064b50
private const val ZIP64_END_OF_DIRECTORY = 0x06064b50
private const val DIRECTORY_ENTRY = 0x02014b50
private const val LOCAL_HEADER = 0x04034b50
private const val ZIP64_EXTRA = 0x0001
private const val UTF8_NAMES = 0x0800
private const val MAX_32 = 0xFFFFFFFFL

// The end of a central directory, with the longest comment a ZIP may have, and ZIP64's locator right before it
private const val END_SEARCHED = 22 + 0xFFFF + 20

// A part's central directory, of hundreds of files, is kilobytes; more is no export of videos
private const val MAX_DIRECTORY_BYTES = 64 * 1024 * 1024

private fun ByteArray.le() = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)
private fun ByteBuffer.u16(at: Int) = getShort(at).toInt() and 0xFFFF
private fun ByteBuffer.u32(at: Int) = getInt(at).toLong() and MAX_32

// UTF-8 where the entry says so, or where its bytes are; else as the ZIP's own code page (IBM437) has them, where Java
// has it
private fun entryName(bytes: ByteArray, flags: Int): String {
    if (flags and UTF8_NAMES != 0) return bytes.decodeToString()
    return try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        String(bytes, runCatching { Charset.forName("IBM437") }.getOrDefault(Charsets.ISO_8859_1))
    }
}

/**
 * The files a ZIP has, as its central directory lists them, read from its end: its end of central directory, ZIP64's
 * where it's there (a part over 4 GB, or with a file that is), then the directory itself, ZIP64's sizes and offsets
 * from each entry's extra field. A part is a ZIP of its own, not a disk of a split one.
 */
fun zipEntries(file: RangedFile): List<ZipEntryInfo> {
    val size = file.size
    if (size < 22) throw NotAZip("It's ${size} bytes, too few for a ZIP")
    val tailLength = minOf(size, END_SEARCHED.toLong()).toInt()
    val tailStart = size - tailLength
    val tail = file.read(tailStart, tailLength).le()
    var end = tailLength - 22
    while (end >= 0 && tail.getInt(end) != END_OF_DIRECTORY) end--
    if (end < 0) throw NotAZip("Its end isn't a ZIP's")

    var directorySize = tail.u32(end + 12)
    var directoryOffset = tail.u32(end + 16)
    // ZIP64: its locator is right before, and points at its own end of central directory
    if (end >= 20 && tail.getInt(end - 20) == ZIP64_LOCATOR) {
        val at = tail.getLong(end - 20 + 8)
        if (at < 0 || at + 56 > size) throw NotAZip("Its ZIP64 end of central directory is past its end")
        val zip64 = file.read(at, 56).le()
        if (zip64.getInt(0) != ZIP64_END_OF_DIRECTORY) throw NotAZip("Its ZIP64 end of central directory isn't where it says")
        directorySize = zip64.getLong(40)
        directoryOffset = zip64.getLong(48)
    }
    if (directorySize > MAX_DIRECTORY_BYTES) throw NotAZip("Its central directory is ${directorySize / 1_000_000} MB, more than an export's")
    if (directoryOffset < 0 || directoryOffset + directorySize > size) throw NotAZip("Its central directory is past its end")

    val directory = file.read(directoryOffset, directorySize.toInt())
    val bytes = directory.le()
    return buildList {
        var at = 0
        while (at + 46 <= directory.size && bytes.getInt(at) == DIRECTORY_ENTRY) {
            val flags = bytes.u16(at + 8)
            val method = bytes.u16(at + 10)
            val crc = bytes.u32(at + 16)
            var compressed = bytes.u32(at + 20)
            var uncompressed = bytes.u32(at + 24)
            val nameLength = bytes.u16(at + 28)
            val extraLength = bytes.u16(at + 30)
            val commentLength = bytes.u16(at + 32)
            var offset = bytes.u32(at + 42)
            val next = at + 46 + nameLength + extraLength + commentLength
            if (next > directory.size) throw NotAZip("Its central directory ends inside an entry")
            val name = entryName(directory.copyOfRange(at + 46, at + 46 + nameLength), flags)

            // ZIP64's sizes and offset, those that didn't fit in 32 bits, in this order
            var extra = at + 46 + nameLength
            val extraEnd = extra + extraLength
            while (extra + 4 <= extraEnd) {
                val id = bytes.u16(extra)
                val length = bytes.u16(extra + 2)
                if (id == ZIP64_EXTRA) {
                    var field = extra + 4
                    val fieldsEnd = minOf(field + length, extraEnd)
                    if (uncompressed == MAX_32 && field + 8 <= fieldsEnd) uncompressed = bytes.getLong(field).also { field += 8 }
                    if (compressed == MAX_32 && field + 8 <= fieldsEnd) compressed = bytes.getLong(field).also { field += 8 }
                    if (offset == MAX_32 && field + 8 <= fieldsEnd) offset = bytes.getLong(field)
                }
                extra += 4 + length
            }
            add(ZipEntryInfo(name, method, flags, crc, compressed, uncompressed, offset))
            at = next
        }
    }
}

/** Where a file's bytes start in its ZIP: past its local header, whose name and extra field may differ from the directory's */
fun zipDataOffset(file: RangedFile, entry: ZipEntryInfo): Long {
    if (entry.headerOffset < 0 || entry.headerOffset + 30 > file.size) throw NotAZip("${entry.name}'s local header is past the file's end")
    val header = file.read(entry.headerOffset, 30).le()
    if (header.getInt(0) != LOCAL_HEADER) throw NotAZip("${entry.name}'s local header isn't where the central directory says")
    val start = entry.headerOffset + 30 + header.u16(26) + header.u16(28)
    if (start + entry.compressedSize > file.size) throw NotAZip("${entry.name} goes past the file's end")
    return start
}

/** A file in a ZIP, as MetaOS keeps where it is (youtube_export_entries) */
data class ZippedFile(val method: Int, val crc: Long, val compressedSize: Long, val size: Long, val dataOffset: Long)

/**
 * A zipped file's own bytes, from [from] on: a stored one by a range of its part, from there; a deflated one through an
 * inflater, from its start, past what comes before [from], as deflate can't start in the middle. Checked against its
 * CRC-32 when it's read from its start to its end.
 */
fun openZipped(file: RangedFile, zipped: ZippedFile, from: Long): InputStream {
    require(from in 0..zipped.size) { "Byte $from is past the file's ${zipped.size}" }
    return when (zipped.method) {
        ZIP_STORED -> {
            if (from == zipped.size) return InputStream.nullInputStream()
            val raw = file.open(zipped.dataOffset + from, zipped.dataOffset + zipped.size - 1)
            Checked(raw, zipped.size - from, zipped.crc.takeIf { from == 0L })
        }
        ZIP_DEFLATED -> {
            val raw = file.open(zipped.dataOffset, zipped.dataOffset + zipped.compressedSize - 1)
            // A byte after the deflated ones, as zlib may want with no header of its own (java.util.zip.ZipFile does too)
            val inflated = InflaterInputStream(SequenceInputStream(raw, ByteArrayInputStream(ByteArray(1))), Inflater(true), 64 * 1024)
            Checked(inflated, zipped.size, zipped.crc).also { it.skipNBytes(from) }
        }
        else -> throw IllegalArgumentException("It's compressed as ZIP's method ${zipped.method}, which MetaOS can't read; only stored and deflated")
    }
}

// At most [length] bytes of [stream], all of them or an IOException; with [crc], their CRC-32 is checked once they're read
private class Checked(stream: InputStream, private val length: Long, private val crc: Long?) : FilterInputStream(stream) {
    private val sum = CRC32()
    private var read = 0L

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) == 1) one[0].toInt() and 0xFF else -1
    }

    override fun read(buffer: ByteArray, offset: Int, wanted: Int): Int {
        if (wanted == 0) return 0
        if (read >= length) return -1
        val count = super.read(buffer, offset, minOf(wanted.toLong(), length - read).toInt())
        if (count < 0) throw IOException("The file ended after $read of its $length bytes")
        if (crc != null) sum.update(buffer, offset, count)
        read += count
        if (read == length && crc != null && sum.value != crc) throw IOException("The file isn't as the ZIP says: its CRC-32 is ${sum.value}, not $crc")
        return count
    }

    // Read past, not skipped, so what's skipped counts towards the CRC-32
    override fun skip(n: Long): Long {
        val buffer = ByteArray(64 * 1024)
        var left = n
        while (left > 0) {
            val count = read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (count < 0) break
            left -= count
        }
        return n - left
    }

    override fun available() = minOf(super.available().toLong(), length - read).toInt()
    override fun markSupported() = false
}

/** The rows of a CSV, as RFC 4180 has them: fields in quotes may have commas, quotes ("") and line breaks */
fun csvRows(text: String): List<List<String>> {
    val rows = mutableListOf<List<String>>()
    var row = mutableListOf<String>()
    val field = StringBuilder()
    var quoted = false
    var i = if (text.startsWith('﻿')) 1 else 0
    fun endField() {
        row += field.toString()
        field.clear()
    }
    fun endRow() {
        endField()
        if (row.size > 1 || row.single().isNotEmpty()) rows += row
        row = mutableListOf()
    }
    while (i < text.length) {
        val c = text[i]
        when {
            quoted && c == '"' && text.getOrNull(i + 1) == '"' -> field.append('"').also { i++ }
            quoted && c == '"' -> quoted = false
            quoted -> field.append(c)
            c == '"' -> quoted = true
            c == ',' -> endField()
            c == '\r' && text.getOrNull(i + 1) == '\n' -> Unit
            c == '\n' || c == '\r' -> endRow()
            else -> field.append(c)
        }
        i++
    }
    if (field.isNotEmpty() || row.isNotEmpty()) endRow()
    return rows
}

private val YOUTUBE_ID = Regex("[A-Za-z0-9_-]{11}")

// A column's name as it's compared: its letters and digits, lower case
private fun squashed(name: String) = fold(name).filter { it.isLetterOrDigit() }

/**
 * The videos a CSV of the export's metadata lists, by its column of video IDs and its column of titles, whatever their
 * names: one called Video ID (or the like: video_id, videoId), else ID; and the first with "title" in its name. None
 * from one without such a column, as it isn't the videos' metadata.
 */
fun exportedVideos(csv: String): List<ExportedVideo> {
    val rows = csvRows(csv)
    val header = rows.firstOrNull()?.map(::squashed) ?: return emptyList()
    val id = header.indexOfFirst { it == "videoid" }.takeIf { it >= 0 }
        ?: header.indexOfFirst { it.endsWith("videoid") }.takeIf { it >= 0 }
        ?: header.indexOfFirst { it == "id" }.takeIf { it >= 0 }
        ?: return emptyList()
    val title = header.indexOfFirst { "title" in it || it == "naslov" }.takeIf { it >= 0 }
    return rows.drop(1).mapNotNull { row ->
        val videoId = row.getOrNull(id)?.trim()?.takeIf(YOUTUBE_ID::matches) ?: return@mapNotNull null
        ExportedVideo(videoId, title?.let { row.getOrNull(it)?.trim()?.ifEmpty { null } })
    }
}

private val GOOGLE_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")

/**
 * When a signed link stops working, where it says: Cloud Storage's V4 (X-Goog-Date and X-Goog-Expires, seconds), or V2
 * and the like (Expires, seconds since 1970). None where it doesn't say.
 */
fun signedUrlExpiry(url: String): Instant? {
    val query = runCatching { URI(url).rawQuery }.getOrNull() ?: return null
    val params = query.split('&').mapNotNull { pair ->
        val name = pair.substringBefore('=')
        if (name.isEmpty()) null else URLDecoder.decode(name, Charsets.UTF_8).lowercase() to URLDecoder.decode(pair.substringAfter('=', ""), Charsets.UTF_8)
    }.toMap()
    val date = params["x-goog-date"] ?: params["x-amz-date"]
    val expires = params["x-goog-expires"] ?: params["x-amz-expires"]
    if (date != null && expires != null) {
        return runCatching { LocalDateTime.parse(date, GOOGLE_DATE).toInstant(ZoneOffset.UTC).plusSeconds(expires.toLong()) }.getOrNull()
    }
    return params["expires"]?.toLongOrNull()?.let(Instant::ofEpochSecond)
}
