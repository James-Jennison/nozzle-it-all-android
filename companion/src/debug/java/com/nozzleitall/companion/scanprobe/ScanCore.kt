package com.nozzleitall.companion.scanprobe

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.Deflater
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.min
import kotlin.math.sqrt
import org.json.JSONObject

// The parts of the Scan probe that need neither Android nor ARCore, so that the JVM tests run them.

/** A camera pose as ARCore gives it: position in metres and a unit quaternion (x, y, z, w). */
data class PoseSample(val tx: Double, val ty: Double, val tz: Double, val qx: Double, val qy: Double, val qz: Double, val qw: Double) {
    fun json(): JSONObject = JSONObject().put("tx", tx).put("ty", ty).put("tz", tz).put("qx", qx).put("qy", qy).put("qz", qz).put("qw", qw)
}

/** The straight-line distance between two poses, in millimetres. */
fun distanceMm(a: PoseSample, b: PoseSample): Double {
    val x = b.tx - a.tx; val y = b.ty - a.ty; val z = b.tz - a.tz
    return sqrt(x * x + y * y + z * z) * 1000.0
}

/** The smallest angle that turns one orientation into the other, in degrees. q and -q are the same orientation. */
fun angleDeg(a: PoseSample, b: PoseSample): Double {
    val dot = a.qx * b.qx + a.qy * b.qy + a.qz * b.qz + a.qw * b.qw
    val na = sqrt(a.qx * a.qx + a.qy * a.qy + a.qz * a.qz + a.qw * a.qw)
    val nb = sqrt(b.qx * b.qx + b.qy * b.qy + b.qz * b.qz + b.qw * b.qw)
    if (na == 0.0 || nb == 0.0) return 0.0
    return Math.toDegrees(2.0 * acos(min(1.0, abs(dot) / (na * nb))))
}

/** What the two marks of a loop say: how far apart the start and end poses are, and how long the way between was. */
data class Drift(val positionMm: Double, val rotationDeg: Double, val pathMm: Double, val seconds: Double, val trackingLosses: Int) {
    fun json(): JSONObject = JSONObject().put("positionMm", positionMm).put("rotationDeg", rotationDeg).put("pathMm", pathMm)
        .put("seconds", seconds).put("trackingLosses", trackingLosses)
}

/**
 * The loop between "mark start" and "mark end". Every tracked frame's step is added to the path (so the path includes
 * the pose's own jitter). A stretch without tracking is counted, and the step across it is still added.
 */
class LoopMeter {
    private var start: PoseSample? = null
    private var last: PoseSample? = null
    private var startNs = 0L
    private var pathMm = 0.0
    private var losses = 0
    private var lost = false
    val running: Boolean get() = start != null

    fun markStart(pose: PoseSample, timestampNs: Long) {
        start = pose; last = pose; startNs = timestampNs; pathMm = 0.0; losses = 0; lost = false
    }

    /** One frame: its pose, or null when the camera was not tracking. */
    fun add(pose: PoseSample?) {
        if (start == null) return
        if (pose == null) { if (!lost) losses++; lost = true; return }
        lost = false
        last?.let { pathMm += distanceMm(it, pose) }
        last = pose
    }

    val pathSoFarMm: Double get() = pathMm

    fun markEnd(pose: PoseSample, timestampNs: Long): Drift? {
        val from = start ?: return null
        add(pose)
        start = null
        return Drift(distanceMm(from, pose), angleDeg(from, pose), pathMm, (timestampNs - startNs) / 1e9, losses)
    }
}

/** When a frame is taken as a keyframe. [maxPerSecond] zero or less is no rate limit; [minSharpness] zero is off. */
data class GateSettings(val minMoveMm: Double = 15.0, val minTurnDeg: Double = 4.0, val maxPerSecond: Double = 5.0, val minSharpness: Double = 0.0) {
    fun json(): JSONObject = JSONObject().put("minMoveMm", minMoveMm).put("minTurnDeg", minTurnDeg).put("maxPerSecond", maxPerSecond).put("minSharpness", minSharpness)
}

/**
 * A minimum change of pose (moved far enough, or turned far enough), a highest rate, and a lowest sharpness. With both
 * pose minimums at zero every frame the rate allows is taken. The first frame needs no change of pose.
 */
class KeyframeGate {
    private var lastPose: PoseSample? = null
    private var lastNs = 0L

    /** Whether the pose and the time allow a keyframe. Cheap, asked before the sharpness is measured. */
    fun due(pose: PoseSample, timestampNs: Long, s: GateSettings): Boolean {
        val before = lastPose ?: return true
        if (s.maxPerSecond > 0 && timestampNs - lastNs < (1e9 / s.maxPerSecond).toLong()) return false
        if (s.minMoveMm <= 0 && s.minTurnDeg <= 0) return true
        return (s.minMoveMm > 0 && distanceMm(before, pose) >= s.minMoveMm) || (s.minTurnDeg > 0 && angleDeg(before, pose) >= s.minTurnDeg)
    }

    fun taken(pose: PoseSample, timestampNs: Long) { lastPose = pose; lastNs = timestampNs }
    fun reset() { lastPose = null; lastNs = 0L }
}

/** Events in the last second or so, as a rate per second. */
class RateMeter(private val windowNs: Long = 2_000_000_000L) {
    private val times = ArrayDeque<Long>()
    private val sizes = ArrayDeque<Long>()

    fun add(nowNs: Long, size: Long = 0) { times.addLast(nowNs); sizes.addLast(size); trim(nowNs) }
    private fun trim(nowNs: Long) { while (times.isNotEmpty() && nowNs - times.first() > windowNs) { times.removeFirst(); sizes.removeFirst() } }

    fun perSecond(nowNs: Long): Double {
        trim(nowNs)
        if (times.size < 2) return 0.0
        val span = times.last() - times.first()
        return if (span <= 0) 0.0 else (times.size - 1) * 1e9 / span
    }

    /** Megabits a second of what was added within the window, over the whole window. */
    fun mbitPerSecond(nowNs: Long): Double { trim(nowNs); return sizes.sum() * 8.0 / (windowNs / 1e9) / 1e6 }
    fun reset() { times.clear(); sizes.clear() }
}

/** The variance of the Laplacian of the brightness, sampled every [step] pixels: higher is sharper. */
fun sharpness(y: ByteArray, width: Int, height: Int, step: Int = 4): Double {
    if (width < 3 || height < 3 || y.size < width * height) return 0.0
    var n = 0; var sum = 0.0; var squares = 0.0
    var row = 1
    while (row < height - 1) {
        var col = 1
        while (col < width - 1) {
            val i = row * width + col
            val v = 4 * (y[i].toInt() and 255) - (y[i - 1].toInt() and 255) - (y[i + 1].toInt() and 255) - (y[i - width].toInt() and 255) - (y[i + width].toInt() and 255)
            n++; sum += v; squares += v.toDouble() * v
            col += step
        }
        row += step
    }
    if (n == 0) return 0.0
    val mean = sum / n
    return squares / n - mean * mean
}

/** [sharpness] of the middle half of the picture in each direction, where the object stands. */
fun centerSharpness(y: ByteArray, width: Int, height: Int): Double {
    val w = width / 2; val h = height / 2
    if (w < 3 || h < 3 || y.size < width * height) return 0.0
    val middle = ByteArray(w * h)
    for (row in 0 until h) y.copyInto(middle, row * w, (row + height / 4) * width + width / 4, (row + height / 4) * width + width / 4 + w)
    return sharpness(middle, w, h)
}

/** A color picture to aim by: ARGB pixels, row by row. */
class Preview(val pixels: IntArray, val width: Int, val height: Int)

/**
 * The viewfinder: the camera's picture made smaller (the longer side of the camera's picture at most [maxLong]) and
 * turned [rotation] degrees clockwise so that it stands upright (90 for a phone held upright with the usual sensor).
 * [y] is the packed brightness, [u] and [v] the packed quarter-size color planes. Full-range BT.601, as JPEG uses, in
 * 16-bit fixed point.
 */
fun previewArgb(y: ByteArray, u: ByteArray, v: ByteArray, width: Int, height: Int, maxLong: Int = 640, rotation: Int = 90): Preview {
    val step = maxOf(1, (width + maxLong - 1) / maxLong)
    val quarter = rotation == 90 || rotation == 270
    val w = (if (quarter) height else width) / step; val h = (if (quarter) width else height) / step
    val pixels = IntArray(w * h)
    val chromaWidth = width / 2; val chromaHeight = height / 2
    for (row in 0 until h) {
        for (col in 0 until w) {
            val x: Int; val line: Int
            when (rotation) {
                90 -> { x = row * step; line = height - 1 - col * step }
                180 -> { x = width - 1 - col * step; line = height - 1 - row * step }
                270 -> { x = width - 1 - row * step; line = col * step }
                else -> { x = col * step; line = row * step }
            }
            val c = min(line / 2, chromaHeight - 1) * chromaWidth + min(x / 2, chromaWidth - 1)
            val l = ((y[line * width + x].toInt() and 255) shl 16) + 32768
            val cb = (u[c].toInt() and 255) - 128; val cr = (v[c].toInt() and 255) - 128
            val r = ((l + 91881 * cr) shr 16).coerceIn(0, 255)
            val g = ((l - 22554 * cb - 46802 * cr) shr 16).coerceIn(0, 255)
            val b = ((l + 116130 * cb) shr 16).coerceIn(0, 255)
            pixels[row * w + col] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
    return Preview(pixels, w, h)
}

/** A plane of an image with rows and pixels spaced as Android gives them, copied out tightly packed. */
fun packPlane(source: ByteBuffer, width: Int, height: Int, rowStride: Int, pixelStride: Int, bytesPerPixel: Int = 1): ByteArray {
    val out = ByteArray(width * height * bytesPerPixel)
    val from = source.duplicate()
    val rowBytes = width * bytesPerPixel
    for (row in 0 until height) {
        val begin = row * rowStride
        if (pixelStride == bytesPerPixel) { from.position(begin); from.get(out, row * rowBytes, rowBytes) }
        else for (col in 0 until width) for (b in 0 until bytesPerPixel) out[row * rowBytes + col * bytesPerPixel + b] = from.get(begin + col * pixelStride + b)
    }
    return out
}

/** Packed Y, U and V planes (U and V a quarter the size) as NV21: Y, then V and U in turn. Width and height are even. */
fun nv21(y: ByteArray, u: ByteArray, v: ByteArray): ByteArray {
    val out = ByteArray(y.size + u.size + v.size)
    y.copyInto(out)
    var at = y.size
    for (i in u.indices) { out[at++] = v[i]; out[at++] = u[i] }
    return out
}

/** zlib (RFC 1950) at the fastest level: the receiver reads it with Python's zlib. */
fun deflate(data: ByteArray): ByteArray {
    val d = Deflater(Deflater.BEST_SPEED)
    try {
        d.setInput(data); d.finish()
        val out = ByteArrayOutputStream(data.size / 2 + 64)
        val buffer = ByteArray(16 * 1024)
        while (!d.finished()) out.write(buffer, 0, d.deflate(buffer))
        return out.toByteArray()
    } finally { d.end() }
}

val MAGIC = byteArrayOf('N'.code.toByte(), 'S'.code.toByte(), 'P'.code.toByte(), '1'.code.toByte())

/**
 * One binary message: "NSP1", the header's length (4 bytes, big-endian), the header as UTF-8 JSON, the JPEG, then the
 * compressed depth and confidence when there are any. The lengths of the three are written into the header here.
 */
fun keyframeMessage(header: JSONObject, jpeg: ByteArray, depth: ByteArray? = null, confidence: ByteArray? = null): ByteArray {
    header.put("jpegBytes", jpeg.size)
    header.put("depthBytes", depth?.size ?: 0)
    header.put("confidenceBytes", confidence?.size ?: 0)
    val json = header.toString().toByteArray(Charsets.UTF_8)
    val out = ByteBuffer.allocate(8 + json.size + jpeg.size + (depth?.size ?: 0) + (confidence?.size ?: 0))
    out.put(MAGIC).putInt(json.size).put(json).put(jpeg)
    depth?.let { out.put(it) }
    confidence?.let { out.put(it) }
    return out.array()
}

/** One of the camera configurations ARCore offers. */
data class CameraChoice(val index: Int, val cameraId: String, val cpuWidth: Int, val cpuHeight: Int, val gpuWidth: Int, val gpuHeight: Int, val fpsMin: Int, val fpsMax: Int, val depthSensor: String) {
    /** What names this configuration in every keyframe's header. */
    val id: String get() = "$index:$cameraId:${cpuWidth}x$cpuHeight:${gpuWidth}x$gpuHeight:$fpsMin-$fpsMax"
    val label: String get() = "CPU ${cpuWidth}x$cpuHeight, GPU ${gpuWidth}x$gpuHeight, " +
        (if (fpsMin == fpsMax) "$fpsMax fps" else "$fpsMin to $fpsMax fps") + ", depth sensor $depthSensor, camera $cameraId"
    fun json(): JSONObject = JSONObject().put("id", id).put("index", index).put("cameraId", cameraId).put("cpuWidth", cpuWidth).put("cpuHeight", cpuHeight)
        .put("gpuWidth", gpuWidth).put("gpuHeight", gpuHeight).put("fpsMin", fpsMin).put("fpsMax", fpsMax).put("depthSensor", depthSensor)
}

/** "host:port" as typed (a leading ws:// is allowed), or null. An IPv6 address is written in brackets. */
fun parseHostPort(text: String): Pair<String, Int>? {
    val t = text.trim().removePrefix("ws://").trimEnd('/')
    val colon = t.lastIndexOf(':')
    if (colon <= 0) return null
    val host = t.substring(0, colon)
    val port = t.substring(colon + 1).toIntOrNull() ?: return null
    if (port !in 1..65535 || host.any { it.isWhitespace() || it in "/?#@" }) return null
    if (':' in host && !(host.startsWith("[") && host.endsWith("]"))) return null
    return host to port
}
