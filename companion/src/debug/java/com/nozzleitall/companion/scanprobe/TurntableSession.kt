package com.nozzleitall.companion.scanprobe

import android.graphics.Bitmap
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/** With no picture by this long after it was asked for, the step stays open. Generous: a full-size still is slow. */
const val STILL_CAPTURE_TIMEOUT_MS = 10_000L

/** The largest message a Turntable still may be: the WebSocket client's own queue holds 16 MiB and closes beyond it. */
const val STILL_MESSAGE_LIMIT = 16L * 1024 * 1024

data class TurntableStart(val host: String, val port: Int, val marks: Int, val heights: Int, val resolutionId: String, val lockFocus: Boolean, val jpegQuality: Int)

/** One thread on which the session does everything, with a regular [every] tick. */
class SessionThread(name: String) {
    private val thread = Executors.newSingleThreadScheduledExecutor { Thread(it, name) }
    fun post(work: () -> Unit) { try { thread.execute(work) } catch (_: RejectedExecutionException) { } }
    fun every(ms: Long, work: () -> Unit) { thread.scheduleWithFixedDelay(work, ms, ms, TimeUnit.MILLISECONDS) }
    /** What was posted before this still runs. */
    fun shutdown() { thread.shutdown() }
}

/**
 * A Turntable session: the plan, the camera and the connection to the computer. One press of Capture asks the camera
 * for one still; the step advances only when it was handed to the connection. [post] runs work on the one thread this
 * object lives on, and [tick] is to be called there about twenty times a second.
 */
class TurntableSession(
    private val source: FrameSource,
    private val log: ScanLog,
    private val connect: (host: String, port: Int, reply: (String) -> Unit) -> ScanLink,
    private val post: (() -> Unit) -> Unit,
    private val clock: () -> Long,
    private val phone: String = "",
    private val picture: (Preview) -> Bitmap? = { null },
) {
    private val state = MutableStateFlow(ProbeState(mode = ScanMode.TURNTABLE))
    val states: StateFlow<ProbeState> = state
    @Volatile var settings = LiveSettings()

    private var plan: TurntablePlan? = null
    private var link: ScanLink? = null
    private var options: TurntableStart? = null
    private var still: Still? = null
    private var tokens = 0
    private var helloSent = false
    private var returnToCheck = false
    private var runNumber = 0
    private var taken = 0
    private var sent = 0
    private var startedMs = 0L
    private var lastLoggedMs = 0L
    private var record: File? = null
    private var ended: String? = null
    private val sentAt = HashMap<Int, Long>()

    /** One press of Capture, for the step that was next then. */
    private class Still(val token: Int, val dueMs: Long, val height: Int, val step: Int) { var askedMs: Long? = null }

    init { source.onPreview { frame -> post { preview(frame) } } }

    fun prepare() = act { source.prepare() }

    fun start(wanted: TurntableStart) = act {
        if (state.value.running) return@act
        val sizes = source.states.value.resolutions
        val size = chooseResolution(sizes, wanted.resolutionId) ?: return@act
        val use = wanted.copy(resolutionId = size.id)
        options = use
        plan = TurntablePlan(use.marks, use.heights)
        still = null; helloSent = false; returnToCheck = false; taken = 0; sent = 0; sentAt.clear(); ended = null
        startedMs = clock(); lastLoggedMs = startedMs
        record = File(log.file.parentFile, "session-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".json")
        val number = ++runNumber
        // A reply of an earlier run's connection is not this run's.
        link = connect(use.host, use.port) { text -> act { if (number == runNumber) reply(text) } }
        source.start(SourceOptions(use.resolutionId, use.jpegQuality, use.lockFocus))
        log.write("start", JSONObject().put("source", source.kind).put("resolution", use.resolutionId).put("receiver", "${use.host}:${use.port}")
            .put("mode", "TURNTABLE").put("marks", use.marks).put("heights", use.heights).put("jpegQuality", use.jpegQuality).put("lockFocus", use.lockFocus))
        state.value = state.value.copy(running = true, problem = null, sent = 0, dropped = 0, connected = false, lost = false, acks = false, stored = 0, discardedThere = 0,
            checking = false, summaryWritten = false, elapsedMs = 0, message = null, lastFrame = null, unconfirmedLate = false, sharpness = 0.0, intrinsics = null, intrinsicsSource = null, sizeNote = null)
        publish()
        writeRecord()
    }

    fun capture() = act {
        val p = plan ?: return@act
        val target = p.target ?: return@act
        if (!ready() || !helloSent || p.awaitingHeight || source.states.value.phase != SourcePhase.OPEN) return@act
        still = Still(++tokens, clock() + settings.delayMs, target.height, target.step)
        state.value = state.value.copy(message = null)
        publish()
        stillTick()
    }

    fun skip() = act {
        val p = plan ?: return@act
        if (!ready() || !p.skip()) return@act
        state.value = state.value.copy(message = null, lastFrame = null)
        advanced()
    }

    fun undo() = act {
        val p = plan ?: return@act
        if (!ready() || p.retaking) return@act
        p.undo()?.let { discard(it) }
        state.value = state.value.copy(message = null, lastFrame = null)
        publish(); writeRecord()
    }

    /** Captures a step again, or one that was skipped or not reached; from the check screen it comes back there. */
    fun retake(height: Int, step: Int) = act {
        val p = plan ?: return@act
        if (!ready()) return@act
        if (state.value.checking) returnToCheck = true
        p.retake(height, step)
        state.value = state.value.copy(checking = false, message = null, lastFrame = null)
        publish()
    }

    fun cancelRetake() = act {
        val p = plan ?: return@act
        if (!ready()) return@act
        p.cancelRetake()
        if (returnToCheck) showCheck() else publish()
    }

    /** The phone was moved: focus and exposure are found again at the next still. */
    fun confirmHeight() = act {
        val p = plan ?: return@act
        if (!p.awaitingHeight) return@act
        p.confirmHeight()
        source.unlock()
        publish()
    }

    /** The check screen. The session and the connection stay open. */
    fun finishCheck() = act { if (plan != null && state.value.running && still == null) showCheck() }

    /** From the check screen back to capturing. */
    fun resumeCapture() = act { state.value = state.value.copy(checking = false); publish() }

    /** Ends the session. [reason] goes into the record. */
    fun end(reason: String) = act { stopRun(reason) }

    /** Ends the run and releases the camera. The object is not used again. */
    fun close() = act { stopRun("left"); source.close(); log.close() }

    fun tick() = act {
        val camera = source.states.value
        if (camera !== state.value.source) {
            val before = state.value.source
            state.value = state.value.copy(source = camera)
            if (camera.phase != before.phase || camera.problem != before.problem)
                log.write("camera", JSONObject().put("phase", camera.phase.name).put("problem", camera.problem))
        }
        if (!state.value.running) return@act
        watchLink()
        hello()
        stillTick()
        publish()
        val now = clock()
        state.value = state.value.copy(queuedKb = (link?.queued() ?: 0) / 1024, stream = link?.state ?: "", sent = sent)
        if (now - lastLoggedMs >= 1000) { lastLoggedMs = now; log.write("readout", state.value.json()) }
    }

    /** Everything runs on the one thread, and a failure ends the session with a word instead of vanishing. */
    private fun act(work: () -> Unit) = post {
        try { work() } catch (e: Exception) {
            val words = e.javaClass.simpleName + (e.message?.let { ": $it" } ?: "")
            log.write("problem", JSONObject().put("words", words))
            try { stopRun("error") } catch (_: Exception) { }
            state.value = state.value.copy(problem = words, running = false)
        }
    }

    private fun preview(frame: PreviewFrame) {
        if (!state.value.running) return
        state.value = state.value.copy(preview = picture(frame.preview), sharpness = frame.sharpness, previewMs = frame.convertMs)
    }

    private fun hello() {
        val to = link ?: return
        val o = options ?: return
        val camera = source.states.value
        if (helloSent || !to.open || camera.phase != SourcePhase.OPEN) return
        helloSent = to.send(JSONObject().put("type", "hello").put("protocol", 2).put("phone", phone).put("mode", "turntable").put("source", source.kind)
            .put("config", JSONObject().put("id", configId()).put("cameraId", camera.cameraId).put("resolution", o.resolutionId))
            .put("configs", JSONArray(camera.resolutions.map { it.id })).put("depth", false).put("jpegQuality", o.jpegQuality).put("lockFocus", o.lockFocus)
            .put("camera", camera.description).put("poseConvention", "none: no pose is sent, the computer solves the cameras"))
    }

    private fun configId(size: String? = options?.resolutionId) = "${source.kind}:${source.states.value.cameraId}:$size"

    private fun note(type: String, data: JSONObject) {
        log.write(type, JSONObject(data.toString()))
        link?.send(data.put("type", type))
    }

    /** Whether the plan may be changed: a run, its connection alive, and no still on its way. */
    private fun ready() = state.value.running && !state.value.lost && still == null

    private fun publish() {
        val now = clock()
        val view = plan?.view()
        state.value = state.value.copy(plan = view, capturing = still != null,
            unconfirmedLate = view != null && view.steps.any { s -> s.seq != null && s.seq !in view.acked && now - (sentAt[s.seq] ?: now) > CONFIRM_LATE_MS })
    }

    private fun advanced() {
        val p = plan ?: return
        if (returnToCheck || p.complete) showCheck() else { publish(); writeRecord() }
    }

    private fun showCheck() {
        val p = plan ?: return
        p.cancelRetake(); returnToCheck = false
        state.value = state.value.copy(checking = true, summaryWritten = false, elapsedMs = clock() - startedMs)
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

    /** The phone's own record of the session: what was taken, never the pictures. */
    private fun writeRecord() {
        val p = plan ?: return
        val file = record ?: return
        try {
            writeAtomically(file, p.toJson().put("session", file.nameWithoutExtension).put("mode", "turntable").put("source", source.kind)
                .put("receiver", options?.let { "${it.host}:${it.port}" }).put("askedResolution", options?.resolutionId)
                .put("otherSize", state.value.sizeNote ?: JSONObject.NULL).put("stored", state.value.stored).put("ended", ended ?: JSONObject.NULL).toString())
        } catch (e: Exception) {
            log.write("problem", JSONObject().put("words", "The session record: ${e.javaClass.simpleName}: ${e.message}"))
        }
    }

    private fun watchLink() {
        val to = link ?: return
        if (to.open && !state.value.connected) state.value = state.value.copy(connected = true)
        if (to.lost && !state.value.lost) {
            still = null
            state.value = state.value.copy(lost = true, connected = false)
            ended = "receiver-lost"
            publish(); writeRecord()
        }
    }

    private fun stillTick() {
        val s = still ?: return
        val now = clock()
        val asked = s.askedMs
        if (asked == null) {
            if (now < s.dueMs) return
            s.askedMs = now
            source.capture { result -> act { picked(s.token, result) } }
        } else if (now - asked >= STILL_CAPTURE_TIMEOUT_MS) {
            still = null
            failed("The camera gave no picture within ${STILL_CAPTURE_TIMEOUT_MS / 1000} s. The step stays open.", now - asked)
        }
    }

    private fun failed(words: String, waitedMs: Long) {
        note("still", JSONObject().put("ok", false).put("waitedMs", waitedMs).put("words", words))
        state.value = state.value.copy(message = words)
        publish()
    }

    private fun picked(token: Int, result: Result<CapturedStill>) {
        val s = still
        // Too late: given up on, the session ended, or the computer was lost.
        if (s == null || s.token != token) return
        still = null
        val p = plan ?: return
        val to = link ?: return
        val waited = clock() - (s.askedMs ?: clock())
        val shot = result.getOrElse { e ->
            failed("The camera gave no picture (${e.message ?: e.javaClass.simpleName}). The step stays open.", waited)
            return
        }
        val quality = options?.jpegQuality ?: return
        // The camera may give another size than the one chosen; a phone that turns the pixels itself only swaps them.
        val asked = options?.resolutionId ?: return
        val got = "${shot.width}x${shot.height}"
        val other = asked != got && asked != "${shot.height}x${shot.width}"
        val seq = taken++
        val message = keyframeMessage(stillHeader(shot, source.kind, configId(if (other) got else asked), s.height, s.step, seq, quality, clock() * 1_000_000), shot.jpeg)
        if (message.size > STILL_MESSAGE_LIMIT) {
            failed("The picture is too large to send (${message.size / 1_000_000} MB). Size and JPEG quality are fixed while a session runs: " +
                "end this session, choose a smaller size or a lower quality, and start a new one.", waited)
            return
        }
        if (!to.send(message)) {
            failed("That picture did not reach the computer. The step stays open.", waited)
            return
        }
        sent++
        note("still", JSONObject().put("ok", true).put("waitedMs", waited).put("seq", seq).put("jpegBytes", shot.jpeg.size).put("width", shot.width).put("height", shot.height)
            .put("rotationDegrees", shot.rotationDegrees).put("askedResolution", asked).put("fx", shot.intrinsics?.fx?.toDouble()).put("intrinsicsSource", shot.intrinsicsSource))
        val replaced = p.captured(seq, shot.sharpness)
        sentAt[seq] = clock()
        replaced?.let { discard(it) }
        state.value = state.value.copy(lastFrame = p.view().at(s.height, s.step), message = null, sent = sent, intrinsics = shot.intrinsics, intrinsicsSource = shot.intrinsicsSource,
            sizeNote = if (other) "The camera gave $got, not the chosen $asked." else null)
        advanced()
    }

    private fun stopRun(reason: String) {
        if (!state.value.running) return
        still = null
        source.stop()
        ended = if (state.value.lost) "receiver-lost" else reason
        note("end", JSONObject().put("sent", sent).put("dropped", 0).put("depthSent", 0).put("reason", ended))
        writeRecord()
        link?.close(); link = null
        plan = null
        state.value = state.value.copy(running = false, preview = null, sent = sent, plan = null, connected = false, lost = false, capturing = false,
            checking = false, message = null, lastFrame = null, source = source.states.value)
        log.write("stop", state.value.json())
    }
}
