package com.nozzleitall.companion.scanprobe

import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

// The camera as the Turntable session sees it. No Android camera or ARCore type appears here, so that the session runs
// on the JVM with a fake, and so that the capture path can move to the main source set later.

/** A size of still the camera offers, in the sensor's own orientation. [high] sizes are slower ("high resolution"). */
data class Resolution(val width: Int, val height: Int, val high: Boolean = false) {
    val id: String get() = "${width}x$height"
}

enum class SourcePhase { CLOSED, OPENING, OPEN, FAILED }

/**
 * [problem] is said on the screen. [lock] says what became of the focus and exposure lock, and [lockMissed] that it
 * was wanted and not made.
 */
data class SourceState(
    val phase: SourcePhase = SourcePhase.CLOSED,
    val problem: String? = null,
    val resolutions: List<Resolution> = emptyList(),
    val cameraId: String = "",
    val lock: String = "",
    val lockMissed: Boolean = false,
    /** What the camera says of itself, for the receiver. */
    val description: JSONObject? = null,
)

/** What one session asks of the camera. */
data class SourceOptions(val resolutionId: String, val jpegQuality: Int, val lockFocus: Boolean)

/** A color picture to aim by, already upright. */
class PreviewFrame(val preview: Preview, val sharpness: Double, val timestampNs: Long, val convertMs: Double = 0.0)

/**
 * One still. [jpeg] is what the camera gave, unchanged; [width] and [height] are its pixels as stored, and
 * [rotationDegrees] is the clockwise turn that stands it upright. [intrinsics] belong to the stored pixels.
 */
class CapturedStill(
    val jpeg: ByteArray,
    val width: Int,
    val height: Int,
    val rotationDegrees: Int,
    val timestampNs: Long,
    val sharpness: Double,
    val intrinsics: Intrinsics?,
    val intrinsicsSource: String?,
    val metadata: JSONObject = JSONObject(),
)

interface FrameSource {
    /** Named in every frame's header. */
    val kind: String
    val states: StateFlow<SourceState>

    /** Where preview pictures go; called on any thread. */
    fun onPreview(listener: (PreviewFrame) -> Unit)

    /** Reads what the camera offers, without opening it. */
    fun prepare()
    fun start(options: SourceOptions)
    /** Releases the camera. [start] opens it again. */
    fun stop()
    /** One still. [result] is called once, on any thread, or never if the camera is stopped or another still is asked for first. */
    fun capture(result: (Result<CapturedStill>) -> Unit)
    /** Lets focus and exposure move again, for the phone at another height. The next still locks them anew. */
    fun unlock()
    fun close()
}
