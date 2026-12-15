package si.ogrodje.clipper

import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.objdetect.FaceDetectorYN
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * A face: its centre and size (the engine's, YuNet's width x [SIZE_SCALE]) in the source's pixels, how sure YuNet is,
 * and its mouth's corners, for how much it moves (Cameras.kt).
 */
data class Face(val x: Double, val y: Double, val size: Double, val score: Double, val mouth: DoubleArray? = null) {
    override fun equals(other: Any?) = other is Face && x == other.x && y == other.y && size == other.size && score == other.score
    override fun hashCode() = listOf(x, y, size, score).hashCode()
}

/**
 * Faces in pictures, with YuNet (OpenCV's FaceDetectorYN; resources/models, MIT): ported from podcast-clipper's
 * faces.py (Frenk Dragar, MIT; see NOTICE). It finds profiles and tilted heads, and ignores the shirt logos, hands and
 * mics that older detectors took for faces: real faces score 0.82 and up, the odd back of a head 0.6 to 0.65.
 * One detector for each thread and size, as one mustn't be shared.
 */
object Faces {
    const val MIN_SCORE = 0.75f
    /** YuNet's box is tighter than the size the framing was tuned with (Haar's): 0.775 of its width, the same centre */
    const val SIZE_SCALE = 1.29

    private val model: String by lazy {
        loaded
        val file = File(System.getProperty("java.io.tmpdir"), "clipper-yunet-${hashCode()}.onnx")
        requireNotNull(Faces::class.java.getResourceAsStream("/models/face_detection_yunet_2023mar.onnx")) { "No YuNet" }.use {
            Files.copy(it, file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        file.deleteOnExit()
        file.absolutePath
    }

    /** OpenCV's natives, unpacked to java.io.tmpdir by openpnp's loader */
    val loaded: Unit by lazy { nu.pattern.OpenCV.loadLocally() }

    private val detectors = ThreadLocal.withInitial { HashMap<Pair<Int, Int>, FaceDetectorYN>() }

    private fun detector(w: Int, h: Int): FaceDetectorYN = detectors.get().getOrPut(w to h) {
        FaceDetectorYN.create(model, "", Size(w.toDouble(), h.toDouble()), MIN_SCORE, 0.3f, 5000)
    }

    /**
     * Every face in a picture of [width] x [height], BGR bytes a row after another, largest first; [scale] maps its
     * pixels to the source's (the source's width over the picture's).
     */
    fun detect(bgr: ByteArray, width: Int, height: Int, scale: Double = 1.0): List<Face> {
        loaded
        val img = Mat(height, width, CvType.CV_8UC3)
        img.put(0, 0, bgr)
        val found = Mat()
        try {
            detector(width, height).detect(img, found)
            val out = ArrayList<Face>(found.rows())
            val row = FloatArray(15)
            for (i in 0 until found.rows()) {
                found.get(i, 0, row)
                val (x, y, w, h) = listOf(row[0], row[1], row[2], row[3]).map { it * scale }
                out += Face(
                    x + w / 2, y + h / 2, w * SIZE_SCALE, row[14].toDouble(),
                    doubleArrayOf(row[10] * scale, row[11] * scale, row[12] * scale, row[13] * scale),
                )
            }
            return out.sortedByDescending { it.size }
        } finally {
            img.release()
            found.release()
        }
    }
}
