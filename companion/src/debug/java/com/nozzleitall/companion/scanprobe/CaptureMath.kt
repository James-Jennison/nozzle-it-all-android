package com.nozzleitall.companion.scanprobe

import kotlin.math.abs
import org.json.JSONObject

// The arithmetic of the camera capture path: sizes, turns, intrinsics, the frame's header. No Android, no ARCore.

private fun near(a: Double, b: Double) = abs(a - b) / b < 0.01

/** "4:3", "16:9" or the ratio as a number. */
fun aspectWords(width: Int, height: Int): String {
    if (height <= 0) return "?"
    val r = maxOf(width, height).toDouble() / minOf(width, height)
    return when { near(r, 4.0 / 3) -> "4:3"; near(r, 16.0 / 9) -> "16:9"; near(r, 1.0) -> "1:1"; near(r, 3.0 / 2) -> "3:2"; else -> String.format(java.util.Locale.US, "%.2f:1", r) }
}

fun resolutionLabel(r: Resolution): String =
    "${r.width} x ${r.height} (${aspectWords(r.width, r.height)}, ${String.format(java.util.Locale.US, "%.1f", r.width.toLong() * r.height / 1e6)} MP)" + if (r.high) ", high resolution, slower" else ""

/** The camera's two lists as one, largest first. A size in both is the ordinary one. */
fun orderResolutions(standard: List<Resolution>, high: List<Resolution>): List<Resolution> =
    (standard + high.map { it.copy(high = true) }).distinctBy { it.id }.sortedByDescending { it.width.toLong() * it.height }

/** The largest ordinary size shaped 4:3 or 16:9; failing that the largest ordinary one, then the largest. */
fun defaultResolution(sizes: List<Resolution>): Resolution? {
    val largest = sizes.sortedByDescending { it.width.toLong() * it.height }
    return largest.firstOrNull { !it.high && aspectWords(it.width, it.height).let { a -> a == "4:3" || a == "16:9" } }
        ?: largest.firstOrNull { !it.high } ?: largest.firstOrNull()
}

/** The saved choice if the camera still offers it, else [defaultResolution]. */
fun chooseResolution(sizes: List<Resolution>, id: String): Resolution? = sizes.firstOrNull { it.id == id } ?: defaultResolution(sizes)

/** What the camera says of its lens and sensor. Sizes in pixels, lengths in mm, [calibration] as fx, fy, cx, cy, skew. */
data class SensorFacts(
    val pixelArrayWidth: Int, val pixelArrayHeight: Int,
    val physicalWidthMm: Float, val physicalHeightMm: Float,
    val activeWidth: Int, val activeHeight: Int,
    val preCorrectionWidth: Int, val preCorrectionHeight: Int,
    val focalMm: Float,
    val calibration: List<Float>? = null,
)

const val INTRINSICS_CALIBRATION = "lens_intrinsic_calibration"
const val INTRINSICS_COMPUTED = "focal_length_and_sensor_size"

/** The pixels turned [degrees] clockwise, and the intrinsics with them. */
fun rotateIntrinsics(k: Intrinsics, degrees: Int): Intrinsics = when (((degrees % 360) + 360) % 360) {
    90 -> Intrinsics(k.fy, k.fx, k.height - k.cy, k.cx, k.height, k.width)
    180 -> Intrinsics(k.fx, k.fy, k.width - k.cx, k.height - k.cy, k.width, k.height)
    270 -> Intrinsics(k.fy, k.fx, k.cy, k.width - k.cx, k.height, k.width)
    else -> k
}

/**
 * Intrinsics of a picture [width] x [height] in the sensor's orientation, from a middle crop of the sensor in the
 * picture's shape. The phone's lens calibration is used when it has one, else the focal length and the sensor's size.
 * Neither has been checked against a measurement. Null when the camera says too little.
 */
fun sensorIntrinsics(f: SensorFacts, width: Int, height: Int): Pair<Intrinsics, String>? {
    if (width <= 0 || height <= 0) return null
    val c = f.calibration?.takeIf { it.size >= 4 && it[0] > 0 && it[1] > 0 && it[2] > 0 && it[3] > 0 && f.preCorrectionWidth > 0 && f.preCorrectionHeight > 0 }
    val arrayWidth: Int; val arrayHeight: Int; val fx: Float; val fy: Float; val cx: Float; val cy: Float
    if (c != null) {
        arrayWidth = f.preCorrectionWidth; arrayHeight = f.preCorrectionHeight
        fx = c[0]; fy = c[1]; cx = c[2]; cy = c[3]
    } else {
        if (f.focalMm <= 0 || f.physicalWidthMm <= 0 || f.physicalHeightMm <= 0 || f.pixelArrayWidth <= 0 || f.pixelArrayHeight <= 0 || f.activeWidth <= 0 || f.activeHeight <= 0) return null
        arrayWidth = f.activeWidth; arrayHeight = f.activeHeight
        fx = f.focalMm * f.pixelArrayWidth / f.physicalWidthMm; fy = f.focalMm * f.pixelArrayHeight / f.physicalHeightMm
        cx = f.activeWidth / 2f; cy = f.activeHeight / 2f
    }
    val scale = maxOf(width.toFloat() / arrayWidth, height.toFloat() / arrayHeight)
    val left = (arrayWidth - width / scale) / 2; val top = (arrayHeight - height / scale) / 2
    return Intrinsics(fx * scale, fy * scale, (cx - left) * scale, (cy - top) * scale, width, height) to if (c != null) INTRINSICS_CALIBRATION else INTRINSICS_COMPUTED
}

/**
 * [sensorIntrinsics] for a stored JPEG. [needed] is the clockwise turn from the sensor's pixels to upright, [remaining]
 * the turn the JPEG still asks for: a phone may turn the pixels itself, and then the intrinsics turn with them.
 */
fun jpegIntrinsics(f: SensorFacts, width: Int, height: Int, needed: Int, remaining: Int): Pair<Intrinsics, String>? {
    val applied = (((needed - remaining) % 360) + 360) % 360
    val turned = applied == 90 || applied == 270
    val (k, source) = sensorIntrinsics(f, if (turned) height else width, if (turned) width else height) ?: return null
    return rotateIntrinsics(k, applied) to source
}

/** Brightness (BT.601) of ARGB pixels, for the sharpness of a still. */
fun lumaFromArgb(pixels: IntArray): ByteArray = ByteArray(pixels.size) {
    val p = pixels[it]
    ((19595 * ((p shr 16) and 255) + 38470 * ((p shr 8) and 255) + 7471 * (p and 255) + 32768) shr 16).toByte()
}

/**
 * The header of a Turntable still, protocol 2 without a pose: the computer solves the cameras. "intrinsics" are left out
 * when the camera says too little.
 */
fun stillHeader(still: CapturedStill, source: String, configId: String, height: Int, step: Int, seq: Int, jpegQuality: Int, sentNs: Long): JSONObject =
    JSONObject().put("type", "keyframe").put("mode", "turntable").put("height", height).put("step", step).put("seq", seq)
        .put("timestampNs", still.timestampNs).put("sentNs", sentNs).put("tracking", "NONE").put("source", source).put("configId", configId)
        .put("width", still.width).put("imageHeight", still.height).put("rotationDegrees", still.rotationDegrees)
        .put("intrinsics", still.intrinsics?.json()).put("intrinsicsSource", still.intrinsicsSource).put("intrinsicsVerified", false)
        .put("sharpness", still.sharpness).put("jpegQuality", jpegQuality).put("capture", still.metadata)
