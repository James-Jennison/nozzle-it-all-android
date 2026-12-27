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
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/** Settings that may be changed while the camera runs. */
data class LiveSettings(val gate: GateSettings = GateSettings(), val jpegQuality: Int = 90, val delayMs: Long = 500, val warnRatio: Double = 0.6)

enum class ScanMode { TURNTABLE, CONTINUOUS }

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
    val mode: ScanMode = ScanMode.TURNTABLE,
    /** Turntable only. */
    val plan: PlanView? = null,
    val connected: Boolean = false,
    val lost: Boolean = false,
    /** Whether the receiver has confirmed anything: an old receiver never does. */
    val acks: Boolean = false,
    val stored: Int = 0,
    val discardedThere: Int = 0,
    /** A still is waiting for its picture or for the connection. */
    val capturing: Boolean = false,
    val checking: Boolean = false,
    val summaryWritten: Boolean = false,
    val elapsedMs: Long = 0,
    val message: String? = null,
    val lastFrame: Step? = null,
    val unconfirmedLate: Boolean = false,
    val previewMs: Double = 0.0,
    val imagesTracking: Int = 0,
    val imagesNotTracking: Int = 0,
    val failuresNotTracking: Int = 0,
) {
    fun json(): JSONObject = JSONObject().put("cameraFps", cameraFps).put("tracking", tracking).put("pose", pose?.json()).put("intrinsics", intrinsics?.json())
        .put("sharpness", sharpness).put("sent", sent).put("dropped", dropped).put("depthSent", depthSent).put("sentPerSecond", sentPerSecond).put("mbit", mbit)
        .put("queuedKb", queuedKb).put("stream", stream).put("loopRunning", loopRunning).put("loopPathMm", loopPathMm).put("drift", drift?.json()).put("problem", problem)
        .put("mode", mode.name).put("previewMs", previewMs).put("imagesTracking", imagesTracking).put("imagesNotTracking", imagesNotTracking).put("failuresNotTracking", failuresNotTracking)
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

    // Turntable.
    private var mode = ScanMode.TURNTABLE
    private var plan: TurntablePlan? = null
    private var still: Still? = null
    /** A still's picture is being encoded. */
    private var sending = false
    private val results = ConcurrentLinkedQueue<Result>()
    private var returnToCheck = false
    private var runNumber = 0
    private var startedMs = 0L
    private var startedWallMs = 0L
    private var receiver = ""
    private var record: File? = null
    private var ended: String? = null
    private val sentAt = HashMap<Int, Long>()
    private var lastTracking = ""
    private var imagesTracking = 0; private var imagesNotTracking = 0; private var failuresNotTracking = 0
    private val loggedErrors = HashSet<String>()

    /** One press of Capture. */
    private class Still(val window: StillWindow) {
        var attempts = 0; var images = 0; var notYet = 0
        val errors = HashMap<String, Int>()
        val trackingAt = ArrayList<String>()
        var best: Shot? = null
    }

    /** What a keyframe needs of its frame, copied while the frame is current. */
    private class Shot(val y: ByteArray, val u: ByteArray, val v: ByteArray, val width: Int, val height: Int, val depth: ByteArray?, val confidence: ByteArray?,
                       val header: JSONObject, val sharpness: Double)

    private class Result(val run: Int, val seq: Int, val handedOver: Boolean, val sharpness: Double)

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

    fun start(configIndex: Int, depth: Boolean, autofocus: Boolean, host: String, port: Int, scanMode: ScanMode, marks: Int, heights: Int) = post {
        val s = session ?: return@post
        if (state.value.running) return@post
        val chosen = state.value.configs.getOrNull(configIndex) ?: return@post
        s.cameraConfig = offered[configIndex]
        val depthMode = when {
            !depth -> Config.DepthMode.DISABLED
            s.isDepthModeSupported(Config.DepthMode.RAW_DEPTH_ONLY) -> Config.DepthMode.RAW_DEPTH_ONLY
            s.isDepthModeSupported(Config.DepthMode.AUTOMATIC) -> Config.DepthMode.AUTOMATIC
            else -> Config.DepthMode.DISABLED
        }
        s.configure(Config(s).apply {
            this.depthMode = depthMode
            updateMode = Config.UpdateMode.BLOCKING
            focusMode = if (autofocus) Config.FocusMode.AUTO else Config.FocusMode.FIXED
            planeFindingMode = Config.PlaneFindingMode.DISABLED
            lightEstimationMode = Config.LightEstimationMode.DISABLED
        })
        s.setCameraTextureNames(intArrayOf(texture))
        s.resume()
        choice = chosen; sendDepth = depthMode != Config.DepthMode.DISABLED; helloSent = false
        sent.set(0); dropped.set(0); depthSent.set(0); sentRate.reset(); frameRate.reset(); gate.reset(); latestPose = null; lastFrameNs = 0; taken = 0
        if (encoder.isShutdown) encoder = Executors.newSingleThreadExecutor()
        this.mode = scanMode
        plan = if (scanMode == ScanMode.TURNTABLE) TurntablePlan(marks, heights) else null
        still = null; sending = false; results.clear(); returnToCheck = false; sentAt.clear(); ended = null; loggedErrors.clear()
        imagesTracking = 0; imagesNotTracking = 0; failuresNotTracking = 0
        startedMs = SystemClock.elapsedRealtime(); startedWallMs = System.currentTimeMillis(); receiver = "$host:$port"
        record = if (plan == null) null else File(log.file.parentFile, "session-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".json")
        val number = ++runNumber
        // A reply of an earlier run's connection is not this run's.
        stream = ScanStream(host, port, log) { text -> post { if (number == runNumber) reply(text) } }
        log.write("start", JSONObject().put("config", chosen.json()).put("depthMode", depthMode.name).put("autofocus", autofocus).put("receiver", "$host:$port")
            .put("mode", scanMode.name).put("marks", marks).put("heights", heights)
            .put("gate", settings.gate.json()).put("jpegQuality", settings.jpegQuality))
        state.value = state.value.copy(running = true, problem = null, drift = null, loopRunning = false, loopPathMm = 0.0, sent = 0, dropped = 0, depthSent = 0,
            mode = scanMode, connected = false, lost = false, acks = false, stored = 0, discardedThere = 0, checking = false, summaryWritten = false, elapsedMs = 0,
            message = null, lastFrame = null, unconfirmedLate = false, pose = null, tracking = "", sharpness = 0.0)
        publish()
        writeRecord()
    }

    fun capture() = post {
        val p = plan ?: return@post
        if (!ready() || !helloSent || p.target == null || p.awaitingHeight) return@post
        still = Still(StillWindow(SystemClock.elapsedRealtime() + settings.delayMs))
        state.value = state.value.copy(message = null)
        publish()
    }

    fun skip() = post {
        val p = plan ?: return@post
        if (!ready() || !p.skip()) return@post
        state.value = state.value.copy(message = null, lastFrame = null)
        advanced()
    }

    fun undo() = post {
        val p = plan ?: return@post
        if (!ready() || p.retaking) return@post
        p.undo()?.let { discard(it) }
        state.value = state.value.copy(message = null, lastFrame = null)
        publish(); writeRecord()
    }

    /** Captures a step again, or one that was skipped or not reached; from the check screen it comes back there. */
    fun retake(height: Int, step: Int) = post {
        val p = plan ?: return@post
        if (!ready()) return@post
        if (state.value.checking) returnToCheck = true
        p.retake(height, step)
        state.value = state.value.copy(checking = false, message = null, lastFrame = null)
        publish()
    }

    fun cancelRetake() = post {
        val p = plan ?: return@post
        if (!ready()) return@post
        p.cancelRetake()
        if (returnToCheck) showCheck() else publish()
    }

    fun confirmHeight() = post { plan?.confirmHeight(); publish() }

    /** The check screen. The session and the connection stay open. */
    fun finishCheck() = post { if (plan != null && state.value.running && still == null && !sending) showCheck() }

    /** From the check screen back to capturing. */
    fun resumeCapture() = post { state.value = state.value.copy(checking = false); publish() }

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

    /** Ends the session. [reason] goes into the record: "done", "left" or "left-app". */
    fun end(reason: String) = post { stopRun(reason) }

    /** Ends the run and the session. The object is not used again. */
    fun close() {
        post { stopRun("left"); session?.close(); session = null; alive = false; log.close() }
    }

    private fun post(work: () -> Unit) { commands.add(work) }

    private fun note(type: String, data: JSONObject) {
        log.write(type, JSONObject(data.toString()))
        stream?.send(data.put("type", type))
    }

    /** Whether the plan may be changed: a run, its connection alive, and no still on its way. */
    private fun ready() = state.value.running && !state.value.lost && still == null && !sending

    private fun publish() {
        val now = SystemClock.elapsedRealtime()
        val view = plan?.view()
        state.value = state.value.copy(plan = view, capturing = still != null || sending,
            unconfirmedLate = view != null && view.steps.any { s -> s.seq != null && s.seq !in view.acked && now - (sentAt[s.seq] ?: now) > CONFIRM_LATE_MS })
    }

    /** After a frame or a skip: the check screen opens by itself once every step is done, or returns after a retake. */
    private fun advanced() {
        val p = plan ?: return
        if (returnToCheck || p.complete) showCheck() else { publish(); writeRecord() }
    }

    private fun showCheck() {
        val p = plan ?: return
        p.cancelRetake(); returnToCheck = false
        state.value = state.value.copy(checking = true, summaryWritten = false, elapsedMs = SystemClock.elapsedRealtime() - startedMs)
        note("finish", p.toJson())
        publish(); writeRecord()
    }

    private fun discard(seq: Int) { note("discard", JSONObject().put("seq", seq)) }

    private fun reply(text: String) {
        if (!state.value.running) return
        when (val r = parseReply(text) ?: return) {
            is Reply.Ack -> { plan?.ack(r.seq); state.value = state.value.copy(acks = true, stored = r.stored, discardedThere = r.discarded) }
            is Reply.Finished -> state.value = state.value.copy(summaryWritten = true, stored = r.stored, discardedThere = r.discarded)
        }
        publish(); writeRecord()
    }

    /** The phone's own record of a turntable session: what was taken, never the pictures. */
    private fun writeRecord() {
        val p = plan ?: return
        val file = record ?: return
        try {
            writeAtomically(file, p.toJson().put("session", file.nameWithoutExtension).put("startedWallMs", startedWallMs)
                .put("mode", "turntable").put("receiver", receiver).put("stored", state.value.stored).put("ended", ended ?: JSONObject.NULL).toString())
        } catch (e: Exception) {
            log.write("problem", JSONObject().put("words", "The session record: " + words(e)))
        }
    }

    private fun drainResults() {
        while (true) {
            val r = results.poll() ?: return
            val p = plan ?: continue
            if (r.run != runNumber) continue
            sending = false
            if (!r.handedOver) {
                state.value = state.value.copy(message = "That picture did not reach the computer. The step stays open.")
                publish()
                continue
            }
            val target = p.target
            val replaced = p.captured(r.seq, r.sharpness)
            sentAt[r.seq] = SystemClock.elapsedRealtime()
            replaced?.let { discard(it) }
            state.value = state.value.copy(lastFrame = target?.let { p.view().at(it.height, it.step) }, message = null)
            advanced()
        }
    }

    private fun watchLink() {
        val link = stream ?: return
        if (!state.value.running) return
        if (link.open && !state.value.connected) state.value = state.value.copy(connected = true)
        if (link.lost && !state.value.lost) {
            still = null
            state.value = state.value.copy(lost = true, connected = false)
            ended = "receiver-lost"
            publish(); writeRecord()
        }
    }

    private fun stillTick(nowMs: Long) {
        val s = still ?: return
        val link = stream ?: return
        when (s.window.decide(nowMs)) {
            StillWindow.Decision.WAIT -> return
            StillWindow.Decision.TAKE -> {
                still = null
                val shot = s.best ?: return
                logStill(s, true, nowMs, shot)
                sending = true
                val number = runNumber
                val seq = taken++
                send(link, shot, seq, settings.jpegQuality) { ok -> results.add(Result(number, seq, ok, shot.sharpness)) }
            }
            StillWindow.Decision.FAIL -> {
                still = null
                logStill(s, false, nowMs, null)
                state.value = state.value.copy(message = "No camera image from ARCore (tracking $lastTracking)")
            }
        }
        publish()
    }

    private fun logStill(s: Still, ok: Boolean, nowMs: Long, shot: Shot?) {
        val i = shot?.header?.optJSONObject("intrinsics")
        note("still", JSONObject().put("ok", ok).put("attempts", s.attempts).put("images", s.images).put("notYetAvailable", s.notYet)
            .put("otherErrors", JSONObject(s.errors)).put("trackingAtEachAttempt", JSONArray(s.trackingAt)).put("waitedMs", nowMs - s.window.dueMs)
            .put("fx", i?.opt("fx")).put("fy", i?.opt("fy")).put("width", i?.opt("width")).put("height", i?.opt("height")))
    }

    private fun stopRun(reason: String = "error") {
        if (!state.value.running) return
        still = null
        try { session?.pause() } catch (e: Exception) { log.write("problem", JSONObject().put("words", words(e))) }
        // The keyframes still being encoded go first, then the last word.
        encoder.shutdown()
        try { encoder.awaitTermination(5, TimeUnit.SECONDS) } catch (_: InterruptedException) { }
        // A still that was on its way goes into the record.
        drainResults()
        ended = if (state.value.lost) "receiver-lost" else reason
        note("end", JSONObject().put("sent", sent.get()).put("dropped", dropped.get()).put("depthSent", depthSent.get()).put("reason", ended))
        writeRecord()
        stream?.close(); stream = null
        plan = null; sending = false
        state.value = state.value.copy(running = false, loopRunning = false, preview = null, sent = sent.get(), dropped = dropped.get(),
            plan = null, connected = false, lost = false, capturing = false, checking = false, message = null, lastFrame = null)
        log.write("stop", state.value.json())
    }

    private fun run() {
        while (alive) {
            try {
                while (true) { val work = commands.poll() ?: break; work() }
                drainResults()
                watchLink()
                val s = session
                if (s != null && state.value.running) frame(s.update()) else Thread.sleep(20)
            } catch (e: Exception) {
                log.write("problem", JSONObject().put("words", words(e)))
                try { stopRun("error") } catch (_: Exception) { }
                state.value = state.value.copy(problem = words(e), running = false)
            }
        }
        dropGlContext()
    }

    private fun words(e: Exception) = e.javaClass.simpleName + (e.message?.let { ": $it" } ?: "")

    private fun intrinsics(i: CameraIntrinsics) = Intrinsics(i.focalLength[0], i.focalLength[1], i.principalPoint[0], i.principalPoint[1], i.imageDimensions[0], i.imageDimensions[1])

    private fun frame(frame: Frame) {
        // Before the frame is looked at: a camera that gives nothing new must still time a still out.
        stillTick(SystemClock.elapsedRealtime())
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
        lastTracking = words

        val link = stream
        if (!helloSent && link != null && link.open) {
            helloSent = link.send(JSONObject().put("type", "hello").put("protocol", 2).put("phone", android.os.Build.MODEL).put("config", choice?.json())
                .put("configs", JSONArray(state.value.configs.map { it.json() })).put("depth", sendDepth).put("gate", settings.gate.json()).put("jpegQuality", settings.jpegQuality)
                .put("mode", mode.name.lowercase())
                .put("poseConvention", "ARCore Camera.getPose: metres, OpenGL camera axes, -Z forward"))
        }

        val now2 = settings
        val turntable = mode == ScanMode.TURNTABLE
        // Continuous takes frames by movement. A turntable still is taken on a press, whatever the tracking says.
        val due = !turntable && pose != null && link != null && link.open && gate.due(pose, ts, now2.gate)
        val preview = nowMs - lastPreviewMs >= PREVIEW_MS
        val wanted = still?.takeIf { it.window.isOpen(nowMs) }
        var sharp = state.value.sharpness
        var bitmap = state.value.preview
        var previewMs = state.value.previewMs
        if (due || preview || wanted != null) {
            wanted?.let { it.attempts++; it.trackingAt.add(tracking.name) }
            try {
                frame.acquireCameraImage().use { picture ->
                    if (tracking == TrackingState.TRACKING) imagesTracking++ else imagesNotTracking++
                    val w = picture.width; val h = picture.height
                    val y = plane(picture, 0, w, h)
                    val u by lazy { plane(picture, 1, w / 2, h / 2) }
                    val v by lazy { plane(picture, 2, w / 2, h / 2) }
                    if (preview) {
                        val from = SystemClock.elapsedRealtimeNanos()
                        val small = previewArgb(y, u, v, w, h)
                        bitmap = Bitmap.createBitmap(small.pixels, small.width, small.height, Bitmap.Config.ARGB_8888)
                        previewMs = (SystemClock.elapsedRealtimeNanos() - from) / 1e6
                        lastPreviewMs = nowMs
                    }
                    if (turntable) { if (preview) sharp = centerSharpness(y, w, h) }
                    else sharp = sharpness(y, w, h)
                    wanted?.let { s ->
                        s.images++
                        val score = centerSharpness(y, w, h)
                        // The next step is the plan's: it cannot change while a still is waiting.
                        val target = plan?.target
                        if (target != null && s.window.offer(score))
                            s.best = shot(frame, y, u, v, w, h, pose, image, words, score).also { it.header.put("mode", "turntable").put("height", target.height).put("step", target.step) }
                    }
                    if (due && sharp >= now2.gate.minSharpness) {
                        gate.taken(pose!!, ts)
                        val seq = taken++
                        if (encoding.get() >= 2) dropped.incrementAndGet()
                        else send(link!!, shot(frame, y, u, v, w, h, pose, image, words, sharp), seq, now2.jpegQuality)
                    }
                }
            } catch (e: NotYetAvailableException) {
                // No CPU image for this frame yet.
                wanted?.let { it.notYet++ }
                if (tracking != TrackingState.TRACKING) failuresNotTracking++
            } catch (e: Exception) {
                // One failed frame does not end the session. Each kind is logged once.
                val kind = e.javaClass.simpleName
                wanted?.let { it.errors[kind] = (it.errors[kind] ?: 0) + 1 }
                if (tracking != TrackingState.TRACKING) failuresNotTracking++
                if (loggedErrors.add(kind)) log.write("problem", JSONObject().put("words", words(e)))
            }
        }

        if (nowMs - lastShownMs >= SHOW_MS) {
            lastShownMs = nowMs
            publish()
            val next = state.value.copy(cameraFps = frameRate.perSecond(now), tracking = words, pose = pose, intrinsics = image, sharpness = sharp, sent = sent.get(),
                dropped = dropped.get(), depthSent = depthSent.get(), sentPerSecond = synchronized(sentRate) { sentRate.perSecond(now) }, mbit = synchronized(sentRate) { sentRate.mbitPerSecond(now) },
                queuedKb = (link?.queued() ?: 0) / 1024, stream = link?.state ?: "", loopPathMm = if (loop.running) loop.pathSoFarMm else state.value.loopPathMm, preview = bitmap,
                previewMs = previewMs, imagesTracking = imagesTracking, imagesNotTracking = imagesNotTracking, failuresNotTracking = failuresNotTracking)
            state.value = next
            if (nowMs - lastLoggedMs >= 1000) { lastLoggedMs = nowMs; log.write("readout", next.json()) }
        }
    }

    private fun plane(image: Image, index: Int, width: Int, height: Int): ByteArray {
        val p = image.planes[index]
        return packPlane(p.buffer, width, height, p.rowStride, p.pixelStride)
    }

    /** Copies what the keyframe needs while the frame is current. The pose is left out when the camera is not tracking. */
    private fun shot(frame: Frame, y: ByteArray, u: ByteArray, v: ByteArray, width: Int, height: Int, pose: PoseSample?, image: Intrinsics,
                     tracking: String, sharp: Double): Shot {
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
            } catch (e: Exception) {
                if (loggedErrors.add("depth " + e.javaClass.simpleName)) log.write("problem", JSONObject().put("words", words(e)))
            }
        }
        val header = JSONObject().put("type", "keyframe").put("timestampNs", frame.timestamp).put("cameraTimestampNs", frame.androidCameraTimestamp)
            .put("tracking", tracking).put("pose", pose?.json()).put("intrinsics", image.json()).put("textureIntrinsics", intrinsics(frame.camera.textureIntrinsics).json())
            .put("configId", choice?.id).put("sharpness", sharp).put("depth", depthInfo)
        return Shot(y, u, v, width, height, depth, confidence, header, sharp)
    }

    /** Encodes and sends on another thread; [result] hears there whether the connection took it. */
    private fun send(link: ScanStream, shot: Shot, seq: Int, quality: Int, result: (Boolean) -> Unit = {}) {
        encoding.incrementAndGet()
        encoder.execute {
            var ok = false
            try {
                val jpeg = ByteArrayOutputStream(shot.width * shot.height / 6)
                YuvImage(nv21(shot.y, shot.u, shot.v), ImageFormat.NV21, shot.width, shot.height, null).compressToJpeg(Rect(0, 0, shot.width, shot.height), quality.coerceIn(1, 100), jpeg)
                shot.header.put("seq", seq).put("jpegQuality", quality).put("droppedSoFar", dropped.get()).put("sentNs", SystemClock.elapsedRealtimeNanos())
                val message = keyframeMessage(shot.header, jpeg.toByteArray(), shot.depth?.let(::deflate), shot.confidence?.let(::deflate))
                ok = link.send(message)
                if (ok) {
                    sent.incrementAndGet(); if (shot.depth != null) depthSent.incrementAndGet()
                    synchronized(sentRate) { sentRate.add(SystemClock.elapsedRealtimeNanos(), message.size.toLong()) }
                } else dropped.incrementAndGet()
            } catch (e: Exception) {
                dropped.incrementAndGet(); log.write("problem", JSONObject().put("words", words(e)))
            } finally { encoding.decrementAndGet(); result(ok) }
        }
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
