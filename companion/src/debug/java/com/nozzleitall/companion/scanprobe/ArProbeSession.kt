package com.nozzleitall.companion.scanprobe

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.SystemClock
import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.CameraIntrinsics
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/** Settings that may be changed while the camera runs. */
data class LiveSettings(val gate: GateSettings = GateSettings(), val jpegQuality: Int = 90)

data class Intrinsics(val fx: Float, val fy: Float, val cx: Float, val cy: Float, val width: Int, val height: Int) {
    fun json(): JSONObject = JSONObject().put("fx", fx.toDouble()).put("fy", fy.toDouble()).put("cx", cx.toDouble()).put("cy", cy.toDouble()).put("width", width).put("height", height)
}

/** All the probe's screen shows of a session. */
data class ProbeState(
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
) {
    fun json(): JSONObject = JSONObject().put("cameraFps", cameraFps).put("tracking", tracking).put("pose", pose?.json()).put("intrinsics", intrinsics?.json())
        .put("sharpness", sharpness).put("sent", sent).put("dropped", dropped).put("depthSent", depthSent).put("sentPerSecond", sentPerSecond).put("mbit", mbit)
        .put("queuedKb", queuedKb).put("stream", stream).put("loopRunning", loopRunning).put("loopPathMm", loopPathMm).put("drift", drift?.json()).put("problem", problem)
}

/**
 * The ARCore session, on a thread of its own with an off-screen GL context (ARCore will not update without a camera
 * texture, though only the CPU image is used). Everything that touches the session runs on that thread.
 */
class ArProbeSession(private val context: Context, private val log: ScanLog) {
    private val state = MutableStateFlow(ProbeState())
    val states: StateFlow<ProbeState> = state
    @Volatile var settings = LiveSettings()

    private val commands = ConcurrentLinkedQueue<() -> Unit>()
    @Volatile private var alive = true
    private var session: Session? = null
    private var offered: List<CameraConfig> = emptyList()
    private var texture = 0

    // Of one run.
    private var stream: ScanStream? = null
    private var encoder = Executors.newSingleThreadExecutor()
    private val encoding = AtomicInteger()
    /** Keyframes taken, the dropped ones too: a gap in the numbers the receiver gets is a keyframe that did not go. */
    private var taken = 0
    private val sent = AtomicInteger(); private val dropped = AtomicInteger(); private val depthSent = AtomicInteger()
    private val sentRate = RateMeter(); private val frameRate = RateMeter()
    private val gate = KeyframeGate(); private val loop = LoopMeter()
    private var choice: CameraChoice? = null
    private var sendDepth = false
    private var helloSent = false
    private var lastFrameNs = 0L; private var lastShownMs = 0L; private var lastPreviewMs = 0L; private var lastLoggedMs = 0L
    private var latestPose: PoseSample? = null

    private val thread = Thread({ run() }, "scanprobe-ar").apply { start() }

    /** Opens the session and reads what it offers. The camera permission must have been given. */
    fun open() = post {
        if (session != null) return@post
        if (texture == 0) makeGlContext()
        val s = Session(context)
        try { offered = s.getSupportedCameraConfigs(CameraConfigFilter(s)) } catch (e: Exception) { s.close(); throw e }
        session = s
        val choices = offered.mapIndexed { i, c ->
            CameraChoice(i, c.cameraId, c.imageSize.width, c.imageSize.height, c.textureSize.width, c.textureSize.height, c.fpsRange.lower, c.fpsRange.upper,
                if (c.depthSensorUsage == CameraConfig.DepthSensorUsage.REQUIRE_AND_USE) "used" else "not used")
        }
        val automatic = s.isDepthModeSupported(Config.DepthMode.AUTOMATIC); val raw = s.isDepthModeSupported(Config.DepthMode.RAW_DEPTH_ONLY)
        state.value = state.value.copy(configs = choices, depthAutomatic = automatic, depthRawOnly = raw, problem = null)
        log.write("configs", JSONObject().put("configs", JSONArray(choices.map { it.json() })).put("depthAutomatic", automatic).put("depthRawOnly", raw))
    }

    fun start(configIndex: Int, depth: Boolean, autofocus: Boolean, host: String, port: Int) = post {
        val s = session ?: return@post
        if (state.value.running) return@post
        val chosen = state.value.configs.getOrNull(configIndex) ?: return@post
        s.cameraConfig = offered[configIndex]
        val mode = when {
            !depth -> Config.DepthMode.DISABLED
            s.isDepthModeSupported(Config.DepthMode.RAW_DEPTH_ONLY) -> Config.DepthMode.RAW_DEPTH_ONLY
            s.isDepthModeSupported(Config.DepthMode.AUTOMATIC) -> Config.DepthMode.AUTOMATIC
            else -> Config.DepthMode.DISABLED
        }
        s.configure(Config(s).apply {
            depthMode = mode
            updateMode = Config.UpdateMode.BLOCKING
            focusMode = if (autofocus) Config.FocusMode.AUTO else Config.FocusMode.FIXED
            planeFindingMode = Config.PlaneFindingMode.DISABLED
            lightEstimationMode = Config.LightEstimationMode.DISABLED
        })
        s.setCameraTextureNames(intArrayOf(texture))
        s.resume()
        choice = chosen; sendDepth = mode != Config.DepthMode.DISABLED; helloSent = false
        sent.set(0); dropped.set(0); depthSent.set(0); sentRate.reset(); frameRate.reset(); gate.reset(); latestPose = null; lastFrameNs = 0; taken = 0
        if (encoder.isShutdown) encoder = Executors.newSingleThreadExecutor()
        stream = ScanStream(host, port, log)
        log.write("start", JSONObject().put("config", chosen.json()).put("depthMode", mode.name).put("autofocus", autofocus).put("receiver", "$host:$port")
            .put("gate", settings.gate.json()).put("jpegQuality", settings.jpegQuality))
        state.value = state.value.copy(running = true, problem = null, drift = null, loopRunning = false, loopPathMm = 0.0, sent = 0, dropped = 0, depthSent = 0)
    }

    fun markStart() = post {
        val pose = latestPose ?: return@post
        loop.markStart(pose, lastFrameNs)
        note("mark", JSONObject().put("mark", "start").put("timestampNs", lastFrameNs).put("pose", pose.json()))
        state.value = state.value.copy(loopRunning = true, drift = null, loopPathMm = 0.0)
    }

    fun markEnd() = post {
        val pose = latestPose ?: return@post
        val drift = loop.markEnd(pose, lastFrameNs) ?: return@post
        note("mark", JSONObject().put("mark", "end").put("timestampNs", lastFrameNs).put("pose", pose.json()))
        note("drift", drift.json())
        state.value = state.value.copy(loopRunning = false, loopPathMm = drift.pathMm, drift = drift)
    }

    fun stop() = post { stopRun() }

    /** Ends the run and the session. The object is not used again. */
    fun close() {
        post { stopRun(); session?.close(); session = null; alive = false; log.close() }
    }

    private fun post(work: () -> Unit) { commands.add(work) }

    private fun note(type: String, data: JSONObject) {
        log.write(type, JSONObject(data.toString()))
        stream?.send(data.put("type", type))
    }

    private fun stopRun() {
        if (!state.value.running) return
        try { session?.pause() } catch (e: Exception) { log.write("problem", JSONObject().put("words", words(e))) }
        // The keyframes still being encoded go first, then the last word.
        encoder.shutdown()
        try { encoder.awaitTermination(5, TimeUnit.SECONDS) } catch (_: InterruptedException) { }
        note("end", JSONObject().put("sent", sent.get()).put("dropped", dropped.get()).put("depthSent", depthSent.get()))
        stream?.close(); stream = null
        state.value = state.value.copy(running = false, loopRunning = false, preview = null, sent = sent.get(), dropped = dropped.get())
        log.write("stop", state.value.json())
    }

    private fun run() {
        while (alive) {
            try {
                while (true) { val work = commands.poll() ?: break; work() }
                val s = session
                if (s != null && state.value.running) frame(s.update()) else Thread.sleep(20)
            } catch (e: Exception) {
                log.write("problem", JSONObject().put("words", words(e)))
                try { stopRun() } catch (_: Exception) { }
                state.value = state.value.copy(problem = words(e), running = false)
            }
        }
        dropGlContext()
    }

    private fun words(e: Exception) = e.javaClass.simpleName + (e.message?.let { ": $it" } ?: "")

    private fun intrinsics(i: CameraIntrinsics) = Intrinsics(i.focalLength[0], i.focalLength[1], i.principalPoint[0], i.principalPoint[1], i.imageDimensions[0], i.imageDimensions[1])

    private fun frame(frame: Frame) {
        val ts = frame.timestamp
        // update() may hand back the same frame again; only new camera frames count.
        if (ts == 0L || ts == lastFrameNs) return
        lastFrameNs = ts
        val now = SystemClock.elapsedRealtimeNanos(); val nowMs = SystemClock.elapsedRealtime()
        frameRate.add(now)
        val camera = frame.camera
        val tracking = camera.trackingState
        val pose = if (tracking == TrackingState.TRACKING) camera.pose.let { p ->
            PoseSample(p.tx().toDouble(), p.ty().toDouble(), p.tz().toDouble(), p.qx().toDouble(), p.qy().toDouble(), p.qz().toDouble(), p.qw().toDouble())
        } else null
        latestPose = pose
        loop.add(pose)
        val image = intrinsics(camera.imageIntrinsics)
        val words = if (tracking == TrackingState.TRACKING) "TRACKING" else "${tracking.name} (${camera.trackingFailureReason.name})"

        val link = stream
        if (!helloSent && link != null && link.open) {
            helloSent = link.send(JSONObject().put("type", "hello").put("protocol", 1).put("phone", android.os.Build.MODEL).put("config", choice?.json())
                .put("configs", JSONArray(state.value.configs.map { it.json() })).put("depth", sendDepth).put("gate", settings.gate.json()).put("jpegQuality", settings.jpegQuality)
                .put("poseConvention", "ARCore Camera.getPose: metres, OpenGL camera axes, -Z forward"))
        }

        val now2 = settings
        val due = pose != null && link != null && link.open && gate.due(pose, ts, now2.gate)
        val preview = nowMs - lastPreviewMs >= PREVIEW_MS
        var sharp = state.value.sharpness
        var bitmap = state.value.preview
        if (due || preview) {
            try {
                frame.acquireCameraImage().use { picture ->
                    val w = picture.width; val h = picture.height
                    val y = plane(picture, 0, w, h)
                    if (preview) { bitmap = viewfinder(y, w, h); lastPreviewMs = nowMs }
                    sharp = sharpness(y, w, h)
                    if (due && sharp >= now2.gate.minSharpness) {
                        gate.taken(pose!!, ts)
                        taken++
                        if (encoding.get() >= 2) dropped.incrementAndGet()
                        else keyframe(frame, link!!, y, plane(picture, 1, w / 2, h / 2), plane(picture, 2, w / 2, h / 2), w, h, pose, image, words, sharp, now2.jpegQuality)
                    }
                }
            } catch (_: NotYetAvailableException) {
                // No CPU image for this frame yet.
            }
        }

        if (nowMs - lastShownMs >= SHOW_MS) {
            lastShownMs = nowMs
            val next = state.value.copy(cameraFps = frameRate.perSecond(now), tracking = words, pose = pose, intrinsics = image, sharpness = sharp, sent = sent.get(),
                dropped = dropped.get(), depthSent = depthSent.get(), sentPerSecond = synchronized(sentRate) { sentRate.perSecond(now) }, mbit = synchronized(sentRate) { sentRate.mbitPerSecond(now) },
                queuedKb = (link?.queued() ?: 0) / 1024, stream = link?.state ?: "", loopPathMm = if (loop.running) loop.pathSoFarMm else state.value.loopPathMm, preview = bitmap)
            state.value = next
            if (nowMs - lastLoggedMs >= 1000) { lastLoggedMs = nowMs; log.write("readout", next.json()) }
        }
    }

    private fun plane(image: Image, index: Int, width: Int, height: Int): ByteArray {
        val p = image.planes[index]
        return packPlane(p.buffer, width, height, p.rowStride, p.pixelStride)
    }

    /** Copies what the keyframe needs while the frame is current; encoding and sending happen on another thread. */
    private fun keyframe(frame: Frame, link: ScanStream, y: ByteArray, u: ByteArray, v: ByteArray, width: Int, height: Int, pose: PoseSample, image: Intrinsics,
                         tracking: String, sharp: Double, quality: Int) {
        var depth: ByteArray? = null; var confidence: ByteArray? = null
        var depthInfo: JSONObject? = null
        if (sendDepth) {
            try {
                frame.acquireRawDepthImage16Bits().use { d ->
                    frame.acquireRawDepthConfidenceImage().use { c ->
                        val dp = d.planes[0]; val cp = c.planes[0]
                        // The plane's bytes are kept as the phone orders them (little-endian on this hardware), in millimetres.
                        depth = packPlane(dp.buffer, d.width, d.height, dp.rowStride, dp.pixelStride, 2)
                        confidence = packPlane(cp.buffer, c.width, c.height, cp.rowStride, cp.pixelStride)
                        depthInfo = JSONObject().put("width", d.width).put("height", d.height).put("timestampNs", d.timestamp)
                            .put("confidenceWidth", c.width).put("confidenceHeight", c.height)
                    }
                }
            } catch (_: NotYetAvailableException) {
                // Depth starts a little after the camera does.
            }
        }
        val header = JSONObject().put("type", "keyframe").put("timestampNs", frame.timestamp).put("cameraTimestampNs", frame.androidCameraTimestamp)
            .put("tracking", tracking).put("pose", pose.json()).put("intrinsics", image.json()).put("textureIntrinsics", intrinsics(frame.camera.textureIntrinsics).json())
            .put("configId", choice?.id).put("jpegQuality", quality).put("sharpness", sharp).put("depth", depthInfo)
        val seq = taken - 1
        encoding.incrementAndGet()
        encoder.execute {
            try {
                val jpeg = ByteArrayOutputStream(width * height / 6)
                YuvImage(nv21(y, u, v), ImageFormat.NV21, width, height, null).compressToJpeg(Rect(0, 0, width, height), quality.coerceIn(1, 100), jpeg)
                header.put("seq", seq).put("droppedSoFar", dropped.get()).put("sentNs", SystemClock.elapsedRealtimeNanos())
                val message = keyframeMessage(header, jpeg.toByteArray(), depth?.let(::deflate), confidence?.let(::deflate))
                if (link.send(message)) {
                    sent.incrementAndGet(); if (depth != null) depthSent.incrementAndGet()
                    synchronized(sentRate) { sentRate.add(SystemClock.elapsedRealtimeNanos(), message.size.toLong()) }
                } else dropped.incrementAndGet()
            } catch (e: Exception) {
                dropped.incrementAndGet(); log.write("problem", JSONObject().put("words", words(e)))
            } finally { encoding.decrementAndGet() }
        }
    }

    /** A small grey picture to aim by, turned a quarter turn for a phone held upright. */
    private fun viewfinder(y: ByteArray, width: Int, height: Int): Bitmap {
        val step = maxOf(1, width / 320)
        val w = height / step; val h = width / step
        val pixels = IntArray(w * h)
        for (row in 0 until h) for (col in 0 until w) {
            val g = y[(height - 1 - col * step) * width + row * step].toInt() and 255
            pixels[row * w + col] = (0xFF shl 24) or (g shl 16) or (g shl 8) or g
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun makeGlContext() {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "No GL display." }
        val configs = arrayOfNulls<EGLConfig>(1); val count = IntArray(1)
        val wanted = intArrayOf(EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE)
        check(EGL14.eglChooseConfig(display, wanted, 0, configs, 0, 1, count, 0) && count[0] > 0) { "No GL configuration." }
        val gl = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        val surface = EGL14.eglCreatePbufferSurface(display, configs[0], intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(display, surface, surface, gl)) { "The GL context could not be used." }
        val names = IntArray(1)
        GLES20.glGenTextures(1, names, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, names[0])
        texture = names[0]
    }

    private fun dropGlContext() {
        val display = EGL14.eglGetCurrentDisplay()
        if (display == EGL14.EGL_NO_DISPLAY) return
        val surface = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW); val gl = EGL14.eglGetCurrentContext()
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, surface); EGL14.eglDestroyContext(display, gl)
        EGL14.eglReleaseThread()
    }

    private companion object { const val SHOW_MS = 200L; const val PREVIEW_MS = 200L }
}
