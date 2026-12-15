package si.ogrodje.clipper

import kotlin.math.abs
import kotlin.math.sqrt

/*
 * Camera cuts and angles by the picture's structure, ported from podcast-clipper's video.py and angles.py (Frenk
 * Dragar, MIT; see NOTICE): a frame's fingerprint is its edges, from a 64 x 36 grey thumbnail, which lighting and
 * people moving change little and a cut changes a lot.
 */

const val THUMB_W = 64
const val THUMB_H = 36

/** Two frames of the same camera, people moving, stay above this; a cut drops below it */
const val SAME_SHOT = 0.8
/** Two samples this alike are the same camera angle (angles.py's SAME_ANGLE) */
const val SAME_ANGLE = 0.62
/** An angle under this share of the video is a title card, a transition or a one-off, and has no seats */
const val MIN_SHARE = 0.01

/**
 * The fingerprint of a [THUMB_W] x [THUMB_H] grey thumbnail: blurred a little (3 x 3 Gaussian), its edges (|Sobel x| +
 * |Sobel y|), less their mean, as a unit vector; two pictures' likeness is their fingerprints' dot product.
 */
fun fingerprint(gray: ByteArray, offset: Int = 0, w: Int = THUMB_W, h: Int = THUMB_H): FloatArray {
    val g = FloatArray(w * h) { (gray[offset + it].toInt() and 0xFF).toFloat() }
    val b = convolve3(g, w, h, floatArrayOf(.25f, .5f, .25f), floatArrayOf(.25f, .5f, .25f))
    val sx = convolve3(b, w, h, floatArrayOf(-1f, 0f, 1f), floatArrayOf(1f, 2f, 1f))
    val sy = convolve3(b, w, h, floatArrayOf(1f, 2f, 1f), floatArrayOf(-1f, 0f, 1f))
    val e = FloatArray(w * h) { abs(sx[it]) + abs(sy[it]) }
    val mean = e.average().toFloat()
    for (i in e.indices) e[i] -= mean
    return unit(e)
}

/** A separable 3 x 3 filter, [kx] across and [ky] down, with OpenCV's default border (reflect 101) */
private fun convolve3(src: FloatArray, w: Int, h: Int, kx: FloatArray, ky: FloatArray): FloatArray {
    fun rx(x: Int) = if (x < 0) 1 else if (x >= w) w - 2 else x
    fun ry(y: Int) = if (y < 0) 1 else if (y >= h) h - 2 else y
    val tmp = FloatArray(w * h)
    for (y in 0 until h) for (x in 0 until w) {
        tmp[y * w + x] = kx[0] * src[y * w + rx(x - 1)] + kx[1] * src[y * w + x] + kx[2] * src[y * w + rx(x + 1)]
    }
    val out = FloatArray(w * h)
    for (y in 0 until h) for (x in 0 until w) {
        out[y * w + x] = ky[0] * tmp[ry(y - 1) * w + x] + ky[1] * tmp[y * w + x] + ky[2] * tmp[ry(y + 1) * w + x]
    }
    return out
}

fun unit(v: FloatArray): FloatArray {
    var n = 0.0
    for (x in v) n += x * x
    val k = (1 / (sqrt(n) + 1e-6)).toFloat()
    return FloatArray(v.size) { v[it] * k }
}

fun dot(a: FloatArray, b: FloatArray): Double {
    var s = 0.0
    for (i in a.indices) s += a[i] * b[i]
    return s
}

/** Whether a thumbnail says anything about the camera: black frames, fades and flat titles don't */
fun informative(gray: ByteArray, offset: Int = 0, n: Int = THUMB_W * THUMB_H): Boolean {
    var s = 0.0; var s2 = 0.0
    for (i in 0 until n) {
        val v = (gray[offset + i].toInt() and 0xFF).toDouble()
        s += v; s2 += v * v
    }
    val mean = s / n
    return sqrt((s2 / n - mean * mean).coerceAtLeast(0.0)) > 4
}

/** The frames' fingerprints in order, and the indices where a new shot starts (always 0) */
fun cuts(prints: List<FloatArray>): List<Int> =
    listOf(0) + (1 until prints.size).filter { dot(prints[it], prints[it - 1]) < SAME_SHOT }

/**
 * Samples clustered into camera angles (angles.py's _cluster): a sample starts an angle when it's like none so far,
 * then three rounds of each sample going to the angle it's most like, angles that turn out alike merging. Returns each
 * sample's angle and the angles' centroids, unit vectors.
 */
fun cluster(prints: List<FloatArray>): Pair<IntArray, List<FloatArray>> {
    require(prints.isNotEmpty())
    var centroids = mutableListOf<FloatArray>()
    for (f in prints) if (centroids.none { dot(it, f) >= SAME_ANGLE }) centroids += f
    var labels = IntArray(prints.size)
    repeat(3) {
        labels = IntArray(prints.size) { i -> centroids.indices.maxBy { dot(centroids[it], prints[i]) } }
        val means = centroids.indices.mapNotNull { k ->
            val members = prints.indices.filter { labels[it] == k }
            if (members.isEmpty()) null else unit(FloatArray(prints[0].size) { d -> members.sumOf { prints[it][d].toDouble() }.toFloat() })
        }
        val kept = mutableListOf<FloatArray>()
        for (c in means) if (kept.all { dot(it, c) < SAME_SHOT }) kept += c
        centroids = kept
    }
    labels = IntArray(prints.size) { i -> centroids.indices.maxBy { dot(centroids[it], prints[i]) } }
    return labels to centroids
}

/**
 * Which of [angles] a shot is, from some of its frames' fingerprints (angles.py's classify), or null when it's like
 * none of them well enough, e.g. a title card.
 */
fun classify(angles: List<CameraAngle>, prints: List<FloatArray>): CameraAngle? {
    val known = angles.filter { it.signature.size == THUMB_W * THUMB_H }
    if (known.isEmpty() || prints.isEmpty()) return null
    val mean = unit(FloatArray(prints[0].size) { d -> prints.sumOf { it[d].toDouble() }.toFloat() })
    val best = known.maxBy { dot(signature(it), mean) }
    return best.takeIf { dot(signature(it), mean) >= SAME_ANGLE * 0.85 }
}

private val signatures = java.util.concurrent.ConcurrentHashMap<List<Double>, FloatArray>()

fun signature(angle: CameraAngle): FloatArray = signatures.getOrPut(angle.signature) {
    FloatArray(angle.signature.size) { angle.signature[it].toFloat() }
}
