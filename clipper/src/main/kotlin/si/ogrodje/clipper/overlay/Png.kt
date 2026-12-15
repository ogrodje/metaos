package si.ogrodje.clipper.overlay

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

/**
 * PNG, RGBA, for the overlays ffmpeg reads: written here rather than by ImageIO, which takes several times as long, as
 * a render writes a few hundred. Each row filtered by Sub, deflated fast: the overlays are mostly transparent, so they
 * stay small anyway.
 */
object Png {
    private val SIGNATURE = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)

    fun write(rgba: ByteArray, width: Int, height: Int, out: OutputStream, level: Int = 2) {
        require(rgba.size == width * height * 4) { "${rgba.size} bytes aren't $width x $height RGBA" }
        val data = DataOutputStream(out)
        data.write(SIGNATURE)
        chunk(data, "IHDR", ByteArrayOutputStream().also {
            DataOutputStream(it).apply {
                writeInt(width); writeInt(height)
                writeByte(8); writeByte(6); writeByte(0); writeByte(0); writeByte(0)
            }
        }.toByteArray())
        val idat = ByteArrayOutputStream(rgba.size / 8 + 1024)
        val deflater = Deflater(level)
        DeflaterOutputStream(idat, deflater, 1 shl 16).use { z ->
            val row = ByteArray(1 + width * 4)
            row[0] = 1 // Sub
            val stride = width * 4
            for (y in 0 until height) {
                val o = y * stride
                for (x in 0 until stride) {
                    val left = if (x >= 4) rgba[o + x - 4].toInt() else 0
                    row[1 + x] = (rgba[o + x].toInt() - left).toByte()
                }
                z.write(row)
            }
        }
        deflater.end()
        chunk(data, "IDAT", idat.toByteArray())
        chunk(data, "IEND", ByteArray(0))
        data.flush()
    }

    fun bytes(rgba: ByteArray, width: Int, height: Int, level: Int = 2): ByteArray =
        ByteArrayOutputStream().also { write(rgba, width, height, it, level) }.toByteArray()

    private fun chunk(out: DataOutputStream, type: String, body: ByteArray) {
        out.writeInt(body.size)
        val t = type.toByteArray(Charsets.US_ASCII)
        out.write(t)
        out.write(body)
        val crc = CRC32()
        crc.update(t)
        crc.update(body)
        out.writeInt(crc.value.toInt())
    }
}

/** The box of an RGBA picture's pixels more opaque than [threshold], or null when there are none: (x0, y0, x1, y1) */
fun opaqueBox(rgba: ByteArray, width: Int, height: Int, threshold: Int = 40): IntArray? {
    var x0 = width; var y0 = height; var x1 = -1; var y1 = -1
    for (y in 0 until height) {
        val o = y * width * 4
        for (x in 0 until width) {
            if ((rgba[o + x * 4 + 3].toInt() and 0xFF) > threshold) {
                if (x < x0) x0 = x
                if (x > x1) x1 = x
                if (y < y0) y0 = y
                y1 = y
            }
        }
    }
    return if (x1 < 0) null else intArrayOf(x0, y0, x1 + 1, y1 + 1)
}
