package com.nozzleitall.companion.scanprobe

import android.graphics.Bitmap
import org.json.JSONObject

// What the screen shows of a session, for both modes. No ARCore here: the Turntable path reads this file.

/** Settings that may be changed while the camera runs. */
data class LiveSettings(val gate: GateSettings = GateSettings(), val jpegQuality: Int = 90, val delayMs: Long = 500, val warnRatio: Double = 0.6)

enum class ScanMode { TURNTABLE, CONTINUOUS }

data class Intrinsics(val fx: Float, val fy: Float, val cx: Float, val cy: Float, val width: Int, val height: Int) {
    fun json(): JSONObject = JSONObject().put("fx", fx.toDouble()).put("fy", fy.toDouble()).put("cx", cx.toDouble()).put("cy", cy.toDouble()).put("width", width).put("height", height)
}

/** All the probe's screen shows of a session. */
data class ProbeState(
    /** Continuous only. */
    val configs: List<CameraChoice> = emptyList(),
    val depthAutomatic: Boolean? = null,
    val depthRawOnly: Boolean? = null,
    val running: Boolean = false,
    val problem: String? = null,
    val cameraFps: Double = 0.0,
    val tracking: String = "",
    val pose: PoseSample? = null,
    val intrinsics: Intrinsics? = null,
    val sharpness: Double = 0.0,
    val sent: Int = 0,
    val dropped: Int = 0,
    val depthSent: Int = 0,
    val sentPerSecond: Double = 0.0,
    val mbit: Double = 0.0,
    val queuedKb: Long = 0,
    val stream: String = "",
    val loopRunning: Boolean = false,
    val loopPathMm: Double = 0.0,
    val drift: Drift? = null,
    val preview: Bitmap? = null,
    val mode: ScanMode = ScanMode.TURNTABLE,
    /** Turntable only. */
    val plan: PlanView? = null,
    val connected: Boolean = false,
    val lost: Boolean = false,
    /** Whether the receiver has confirmed anything: an old receiver never does. */
    val acks: Boolean = false,
    val stored: Int = 0,
    val discardedThere: Int = 0,
    /** A still is waiting for its picture. */
    val capturing: Boolean = false,
    val checking: Boolean = false,
    val summaryWritten: Boolean = false,
    val elapsedMs: Long = 0,
    val message: String? = null,
    val lastFrame: Step? = null,
    val unconfirmedLate: Boolean = false,
    val previewMs: Double = 0.0,
    /** Turntable only: the camera. */
    val source: SourceState = SourceState(),
    /** Turntable only: where the last still's intrinsics came from. */
    val intrinsicsSource: String? = null,
    /** Turntable only: the camera gave another size than the one chosen. */
    val sizeNote: String? = null,
) {
    fun json(): JSONObject = JSONObject().put("cameraFps", cameraFps).put("tracking", tracking).put("pose", pose?.json()).put("intrinsics", intrinsics?.json())
        .put("sharpness", sharpness).put("sent", sent).put("dropped", dropped).put("depthSent", depthSent).put("sentPerSecond", sentPerSecond).put("mbit", mbit)
        .put("queuedKb", queuedKb).put("stream", stream).put("loopRunning", loopRunning).put("loopPathMm", loopPathMm).put("drift", drift?.json()).put("problem", problem)
        .put("mode", mode.name).put("previewMs", previewMs).put("camera", source.phase.name).put("focusLock", source.lock).put("intrinsicsSource", intrinsicsSource)
}
