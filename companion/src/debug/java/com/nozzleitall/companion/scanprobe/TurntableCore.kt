package com.nozzleitall.companion.scanprobe

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.json.JSONArray
import org.json.JSONObject

// Turntable capture: the object turns by numbered marks in front of a still phone, at two or three heights. Nothing here
// needs Android or ARCore, so that the JVM tests run it.

const val CAPTURE_DISTANCE = "30-40 cm"

/** From the due time of a still, how long each new camera frame is tried for a sharper picture. */
const val STILL_WINDOW_MS = 300L
/** With no camera image at all by this long after the due time, the step stays open. */
const val STILL_TIMEOUT_MS = 2000L
/** A frame the computer has not confirmed by this long is pointed out. */
const val CONFIRM_LATE_MS = 5000L

private val HEIGHT_NAMES = listOf("level", "30-45° above", "near the top")
private val HEIGHT_GUIDES = listOf("Phone level with the middle of the object", "Phone about 30-45° above, looking down at it", "Phone near the top, looking down")

/** Heights are numbered from 1. */
fun heightName(height: Int): String = HEIGHT_NAMES[(height - 1).coerceIn(0, HEIGHT_NAMES.lastIndex)]
fun heightGuide(height: Int): String = HEIGHT_GUIDES[(height - 1).coerceIn(0, HEIGHT_GUIDES.lastIndex)]

enum class StepState { OPEN, TAKEN, SKIPPED }

/** One mark at one height. [softRatio] is its sharpness against the usual of its height, from the third frame on. */
data class Step(val height: Int, val step: Int, val state: StepState = StepState.OPEN, val seq: Int? = null, val sharpness: Double = 0.0, val softRatio: Double? = null)

/** Steps of one height that were never reached, one after the other. */
data class StepRange(val height: Int, val first: Int, val last: Int)

/** The words of the card that asks for the phone to be moved: up to the next height, or to the height of a step chosen again. */
fun heightPrompt(plan: PlanView): String {
    val height = plan.target?.height ?: return ""
    return if (!plan.retaking && height == plan.confirmedHeight + 1) "Height ${plan.confirmedHeight} done. Raise the phone." else "Move the phone to height $height."
}

/** A copy of the plan for the screen. */
data class PlanView(
    val marks: Int, val heights: Int, val steps: List<Step>, val target: Step?, val retaking: Boolean, val confirmedHeight: Int,
    val acked: Set<Int>, val discarded: List<Int>, val canUndo: Boolean,
) {
    val total: Int get() = marks * heights
    val taken: Int get() = steps.count { it.state == StepState.TAKEN }
    val confirmed: Int get() = steps.count { it.state == StepState.TAKEN && it.seq in acked }
    val awaitingHeight: Boolean get() = target != null && target.height != confirmedHeight
    val complete: Boolean get() = !retaking && steps.none { it.state == StepState.OPEN }
    fun at(height: Int, step: Int): Step = steps[(height - 1) * marks + step - 1]
    fun takenAt(height: Int): Int = steps.count { it.height == height && it.state == StepState.TAKEN }
    fun skipped(): List<Step> = steps.filter { it.state == StepState.SKIPPED }
    fun soft(warnRatio: Double): List<Step> = steps.filter { it.state == StepState.TAKEN && it.softRatio != null && it.softRatio < warnRatio }
    fun notTaken(): List<StepRange> {
        val out = ArrayList<StepRange>()
        for (s in steps) if (s.state == StepState.OPEN) {
            val last = out.lastOrNull()
            if (last != null && last.height == s.height && last.last == s.step - 1) out[out.lastIndex] = last.copy(last = s.step)
            else out.add(StepRange(s.height, s.step, s.step))
        }
        return out
    }
}

/**
 * The largest width and height of shape [ratio] (width over height) that stays inside [maxWidth] by [maxHeight]. One of
 * the two bounds may be infinite.
 */
fun fitInside(maxWidth: Float, maxHeight: Float, ratio: Float): Pair<Float, Float> =
    if (maxHeight * ratio <= maxWidth) maxHeight * ratio to maxHeight else maxWidth to maxWidth / ratio

fun median(values: List<Double>): Double {
    if (values.isEmpty()) return 0.0
    val sorted = values.sorted(); val half = sorted.size / 2
    return if (sorted.size % 2 == 1) sorted[half] else (sorted[half - 1] + sorted[half]) / 2
}

/**
 * Which step is next, and what was done to each. The next step is the one chosen to be captured again, else the first
 * open one. The phone is at [confirmedHeight]; a step at another height waits for [confirmHeight].
 */
class TurntablePlan(val marks: Int, val heights: Int) {
    private val steps = MutableList(marks * heights) { Step(it / marks + 1, it % marks + 1) }
    /** The steps acted on, the latest last, for [undo]. */
    private val history = ArrayList<Int>()
    private val acked = HashSet<Int>()
    /** Frames undone or replaced. */
    private val dropped = ArrayList<Int>()
    private var again: Int? = null
    private var confirmedHeight = 1

    private fun index(): Int? = again ?: steps.indexOfFirst { it.state == StepState.OPEN }.takeIf { it >= 0 }

    val target: Step? get() = index()?.let { steps[it] }
    val retaking: Boolean get() = again != null
    val awaitingHeight: Boolean get() = target.let { it != null && it.height != confirmedHeight }
    val complete: Boolean get() = !retaking && steps.none { it.state == StepState.OPEN }

    /**
     * The target's frame. Only one that was handed to the connection counts. Returns the number of the frame it replaces,
     * which is to be discarded.
     */
    fun captured(seq: Int, sharpness: Double, handedOver: Boolean = true): Int? {
        if (!handedOver) return null
        val i = index() ?: return null
        val before = steps[i]
        val others = steps.filterIndexed { j, s -> j != i && s.height == before.height && s.state == StepState.TAKEN }.map { it.sharpness }
        val usual = median(others)
        val ratio = if (others.size >= 2 && usual > 0) sharpness / usual else null
        steps[i] = before.copy(state = StepState.TAKEN, seq = seq, sharpness = sharpness, softRatio = ratio)
        history.remove(i); history.add(i)
        again = null
        val old = if (before.state == StepState.TAKEN) before.seq else null
        old?.let { dropped.add(it) }
        return old
    }

    /** Leaves the target out and goes on. Not while a step is being captured again or the height is not confirmed. */
    fun skip(): Boolean {
        val i = index() ?: return false
        if (retaking || awaitingHeight) return false
        steps[i] = Step(steps[i].height, steps[i].step, StepState.SKIPPED)
        history.remove(i); history.add(i)
        return true
    }

    /** Opens the step acted on last. Returns the number of its frame, which is to be discarded. */
    fun undo(): Int? {
        again = null
        val i = history.removeLastOrNull() ?: return null
        val before = steps[i]
        steps[i] = Step(before.height, before.step)
        val old = if (before.state == StepState.TAKEN) before.seq else null
        old?.let { dropped.add(it) }
        return old
    }

    fun retake(height: Int, step: Int) {
        if (height in 1..heights && step in 1..marks) again = (height - 1) * marks + step - 1
    }

    fun cancelRetake() { again = null }
    fun confirmHeight() { target?.let { confirmedHeight = it.height } }
    fun ack(seq: Int) { acked.add(seq) }

    fun view() = PlanView(marks, heights, steps.toList(), target, retaking, confirmedHeight, acked.toSet(), dropped.toList(), history.isNotEmpty())

    /** For the phone's record and the "finish" message. */
    fun toJson(): JSONObject = JSONObject().put("marks", marks).put("heights", heights)
        .put("steps", JSONArray(steps.map {
            JSONObject().put("height", it.height).put("step", it.step).put("state", it.state.name.lowercase()).put("seq", it.seq ?: JSONObject.NULL)
                .put("sharpness", it.sharpness).put("confirmed", it.seq != null && it.seq in acked)
        }))
        .put("discarded", JSONArray(dropped))
}

/** What is said when a still ends with no picture: the camera gave none, or none of them could be prepared. */
fun stillFailure(images: Int, errors: Set<String>, tracking: String): String =
    if (images == 0) "No camera image from ARCore (tracking $tracking)"
    else "The picture could not be prepared" + (if (errors.isEmpty()) "" else " (${errors.joinToString()})") + ". The step stays open."

/** The choice of a still among the camera frames around the press: the sharpest within the window. */
class StillWindow(val dueMs: Long) {
    enum class Decision { WAIT, TAKE, FAIL }
    private var best = -1.0

    fun isOpen(nowMs: Long): Boolean = nowMs >= dueMs

    /**
     * The result of [make] when this picture is the sharpest so far, and so the one to keep; else null. The score counts
     * only once [make] has returned: a picture that could not be copied is not the best.
     */
    fun <T : Any> offer(score: Double, make: () -> T): T? = if (score > best) make().also { best = score } else null

    fun decide(nowMs: Long): Decision = when {
        best >= 0 && nowMs >= dueMs + STILL_WINDOW_MS -> Decision.TAKE
        best < 0 && nowMs >= dueMs + STILL_TIMEOUT_MS -> Decision.FAIL
        else -> Decision.WAIT
    }
}

/** A text message of the receiver. [stored] counts every frame it wrote, [discarded] those it moved aside since. */
sealed interface Reply {
    data class Ack(val seq: Int, val stored: Int, val discarded: Int) : Reply
    data class Finished(val stored: Int, val discarded: Int) : Reply
}

fun parseReply(text: String): Reply? = try {
    val data = JSONObject(text)
    val stored = data.getInt("stored"); val discarded = data.optInt("discarded", 0)
    when (data.getString("type")) {
        "ack" -> Reply.Ack(data.getInt("seq"), stored, discarded)
        "finished" -> Reply.Finished(stored, discarded)
        else -> null
    }
} catch (_: Exception) {
    null
}

/** Writes beside the file and renames over it, so that the file is whole or as it was. */
fun writeAtomically(file: File, text: String) {
    val temp = File(file.parentFile, file.name + ".tmp")
    temp.writeText(text)
    Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
}
