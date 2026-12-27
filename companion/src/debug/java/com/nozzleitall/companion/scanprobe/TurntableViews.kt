package com.nozzleitall.companion.scanprobe

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.nozzleitall.companion.LocalNia
import com.nozzleitall.companion.Muted
import com.nozzleitall.companion.NiaCard
import com.nozzleitall.companion.Numeric
import java.util.Locale

/** The colors a step has in the rings, the grid and the check bars. */
@Composable
private fun stepColor(s: Step, warnRatio: Double): Color = when {
    s.state == StepState.TAKEN && s.softRatio != null && s.softRatio < warnRatio -> LocalNia.current.status.paused
    s.state == StepState.TAKEN -> LocalNia.current.status.ready
    s.state == StepState.SKIPPED -> MaterialTheme.colorScheme.onSurfaceVariant
    else -> MaterialTheme.colorScheme.outlineVariant
}

/** One ring a height, the first inside; a segment a mark. */
@Composable
private fun Rings(plan: PlanView, warnRatio: Double) {
    val colors = plan.steps.map { if (it.height == plan.target?.height && it.step == plan.target.step) MaterialTheme.colorScheme.primary else stepColor(it, warnRatio) }
    Box(Modifier.size(92.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val width = size.minDimension * 0.065f
            val sweep = 360f / plan.marks
            plan.steps.forEachIndexed { i, s ->
                val radius = size.minDimension / 2 - width / 2 - (plan.heights - s.height) * width * 1.45f
                drawArc(colors[i], -90f + (s.step - 1) * sweep + 1.2f, sweep - 2.4f, false, Offset(center.x - radius, center.y - radius), Size(radius * 2, radius * 2), style = Stroke(width))
            }
        }
        Text("${plan.taken}", fontFamily = Numeric)
    }
}

/** Where the capture stands. A tap opens the steps, to capture one again. */
@Composable
internal fun TurntableInfo(plan: PlanView, warnRatio: Double, open: () -> Unit) {
    val at = plan.target
    NiaCard(Modifier.testTag("scan-steps"), onClick = open) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Rings(plan, warnRatio)
            Column(Modifier.weight(1f)) {
                if (at != null) {
                    Text("${at.step} of ${plan.marks} · tap for steps", fontFamily = Numeric, style = MaterialTheme.typography.titleMedium)
                    Text((if (plan.retaking) "Capturing again, height " else "Height ") + "${at.height} of ${plan.heights}", style = MaterialTheme.typography.titleSmall)
                    Muted(heightGuide(at.height))
                } else Text("All steps done · tap for steps")
            }
        }
    }
}

/**
 * The preview, as large as the room left, in the shape of the camera's picture turned upright. [guide] draws where the
 * object should stand; [overlay] lies over the picture.
 */
@Composable
internal fun Viewfinder(state: ProbeState, guide: Boolean, warnRatio: Double, modifier: Modifier = Modifier, overlay: @Composable BoxScope.() -> Unit = {}) {
    val picture = state.preview
    val shape = if (picture == null) 9f / 16f else picture.width.toFloat() / picture.height
    BoxWithConstraints(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        // Fitted to both bounds: a 4:3 picture turned upright is wider than a tall, narrow room allows at its full height.
        val (width, height) = fitInside(maxWidth.value, maxHeight.value, shape)
        Box(Modifier.size(width.dp, height.dp).clip(RoundedCornerShape(18.dp)).background(MaterialTheme.colorScheme.surfaceContainerLowest)) {
            picture?.let { Image(it.asImageBitmap(), "What the camera sees", Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
            if (guide) {
                val line = MaterialTheme.colorScheme.primary.copy(alpha = 0.9f)
                Canvas(Modifier.fillMaxSize()) {
                    drawRoundRect(line, Offset(size.width * 0.18f, size.height * 0.09f), Size(size.width * 0.64f, size.height * 0.79f), CornerRadius(12.dp.toPx()),
                        style = Stroke(1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(8.dp.toPx(), 6.dp.toPx()))))
                }
            }
            Chip("Sharpness", String.format(Locale.US, "%.0f", state.sharpness), false, Modifier.align(Alignment.TopStart))
            state.lastFrame?.softRatio?.let { r -> Chip("Last frame", "${(r * 100).toInt()}%", r < warnRatio, Modifier.align(Alignment.TopEnd)) }
            overlay()
        }
    }
}

@Composable
private fun Chip(label: String, value: String, warn: Boolean, modifier: Modifier) {
    Surface(modifier.padding(8.dp), shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.92f)) {
        Column(Modifier.padding(horizontal = 9.dp, vertical = 5.dp)) {
            Text(label, style = MaterialTheme.typography.labelSmall)
            Text(value, fontFamily = Numeric, fontWeight = FontWeight.Bold, color = if (warn) LocalNia.current.status.paused else LocalNia.current.status.ready)
        }
    }
}

/** A card over the middle of the preview: the phone is to be moved, or the receiver is gone. */
@Composable
private fun BoxScope.OverCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.align(Alignment.Center).padding(12.dp), shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.95f)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
internal fun BoxScope.RaisePhoneCard(plan: PlanView, confirm: () -> Unit) {
    val at = plan.target ?: return
    OverCard {
        Text(heightPrompt(plan), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        Text("${heightGuide(at.height)}. Keep it $CAPTURE_DISTANCE away, whole object in view.", style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
        Button(onClick = confirm, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("scan-height-confirm")) { Text("Phone is in place") }
    }
}

@Composable
internal fun BoxScope.LostCard(state: ProbeState) {
    OverCard {
        Text("Receiver lost", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.error)
        lostWords(state).forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
    }
}

/** What the lost-receiver card says. */
internal fun lostWords(state: ProbeState): List<String> {
    val plan = state.plan
    return listOf(if (plan != null) "${plan.confirmed} of ${plan.taken} frames are confirmed on the computer. ${plan.taken - plan.confirmed} not confirmed. " +
        "The list of steps is saved on this phone; the pictures are not." else "${state.sent} frames were handed to the connection.",
        "This session cannot be joined again. End it, check the receiver, and start a new one.")
}

/** Whether the check screen may offer a step again: the session refuses it once the receiver is lost. */
internal fun canRetake(state: ProbeState): Boolean = !state.lost && !state.capturing

/** The last words of the check screen. */
internal fun checkClosing(state: ProbeState): String =
    if (state.lost) "The receiver is lost, so no step can be captured again. End session closes it."
    else "The session is still open, so you can capture again. Done ends it."

/** The one line under the preview, and whether it is a warning. */
internal fun turntableMessage(state: ProbeState, warnRatio: Double): Pair<String, Boolean> {
    val plan = state.plan ?: return "" to false
    val at = plan.target
    val last = state.lastFrame
    val ratio = last?.softRatio
    val line = when {
        state.lost -> "Capture is off." to true
        state.source.phase == SourcePhase.FAILED -> (state.source.problem ?: "The camera is not available.") to true
        state.message != null -> state.message to true
        state.capturing -> "Taking the picture. Keep still." to false
        last != null && ratio != null && ratio < warnRatio -> "Frame ${plan.taken} (height ${last.height}, step ${last.step}) looks soft: ${(ratio * 100).toInt()}% of this height's usual.\nPress Undo, turn back one mark, capture again." to true
        !state.connected -> "Connecting to the receiver." to false
        state.source.phase == SourcePhase.OPENING -> "Opening the camera." to false
        plan.awaitingHeight -> "Capture is off until the phone is in place." to false
        at != null -> "Turn the paper to mark ${at.step}, take your hand away, then Capture.\nKeep the phone $CAPTURE_DISTANCE from the object." to false
        else -> "" to false
    }
    // Added to the instruction, never in its place: a receiver that confirms nothing would hide it for good.
    if (state.lost || state.message != null || state.capturing) return line
    val more = buildList {
        if (state.source.lockMissed) add("Focus or exposure was not held for the last picture. The next Capture tries again.")
        state.sizeNote?.let { add(it) }
        if (state.unconfirmedLate && !(ratio != null && ratio < warnRatio)) add("A frame is not confirmed yet by the computer.")
    }
    return if (more.isEmpty()) line else (listOf(line.first) + more).filter { it.isNotEmpty() }.joinToString("\n") to true
}

/** Said when the camera permission is refused. */
internal const val CAMERA_DENIED = "The camera was not allowed. It can be allowed in the phone's settings for this app."

/** What is left of the screen's problem when the page is come back to: a refusal is over once the camera is allowed. */
internal fun problemOnReturn(problem: String?, allowed: Boolean): String? = if (allowed && problem == CAMERA_DENIED) null else problem

/** Undo, the large Capture button, and Skip (Cancel while a step is captured again). */
@Composable
internal fun CaptureRow(state: ProbeState, undo: () -> Unit, capture: () -> Unit, skip: () -> Unit, cancel: () -> Unit) {
    val plan = state.plan ?: return
    val free = !state.lost && !state.capturing
    val ready = free && state.connected && !plan.awaitingHeight && plan.target != null &&
        state.source.phase != SourcePhase.OPENING && state.source.phase != SourcePhase.FAILED
    Row(Modifier.fillMaxWidth().heightIn(min = 100.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(onClick = undo, enabled = free && plan.canUndo && !plan.retaking, modifier = Modifier.width(104.dp).heightIn(min = 56.dp).testTag("scan-undo")) {
            Icon(Icons.AutoMirrored.Filled.Undo, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("Undo")
        }
        Button(onClick = capture, enabled = ready, shape = CircleShape, modifier = Modifier.size(96.dp).testTag("scan-capture"), contentPadding = ButtonDefaults.TextButtonContentPadding) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Filled.PhotoCamera, null, Modifier.size(28.dp))
                Text("Capture", style = MaterialTheme.typography.labelMedium, maxLines = 1)
            }
        }
        OutlinedButton(onClick = if (plan.retaking) cancel else skip, enabled = free && (plan.retaking || (plan.target != null && !plan.awaitingHeight)),
            modifier = Modifier.width(104.dp).heightIn(min = 56.dp).testTag("scan-skip")) { Text(if (plan.retaking) "Cancel" else "Skip") }
    }
}

/** The sheet that picks a step to capture again. */
@Composable
internal fun StepsContent(plan: PlanView, warnRatio: Double, retake: (Int, Int) -> Unit) {
    var height by remember { mutableIntStateOf(plan.target?.height ?: 1) }
    var chosen by remember { mutableStateOf<Int?>(null) }
    Choice((1..plan.heights).map { it to "Height $it" }, height, true) { height = it; chosen = null }
    for (row in (1..plan.marks).chunked(6)) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (n in row) {
            val s = plan.at(height, n)
            Box(Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .border(if (chosen == n) 2.dp else 1.dp, if (chosen == n) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp))
                .clickable { chosen = n }.testTag("scan-step-$n"), contentAlignment = Alignment.Center) {
                Text(if (s.state == StepState.SKIPPED) "$n –" else "$n", fontFamily = Numeric,
                    color = if (s.state == StepState.OPEN) MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f) else stepColor(s, warnRatio))
            }
        }
    }
    Muted("Green: taken. Gray with a dash: skipped. Yellow: soft. Faint: not taken yet. Move the phone to that height and turn the paper to that mark.")
    val n = chosen
    Button(onClick = { if (n != null) retake(height, n) }, enabled = n != null, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("scan-retake")) {
        Text(if (n == null) "Choose a step" else "Retake height $height, step $n")
    }
}

@Composable
private fun CheckLine(words: String, action: String, enabled: Boolean, act: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(words, Modifier.weight(1f))
        TextButton(onClick = act, enabled = enabled) { Text(action) }
    }
}

@Composable
private fun RecordLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, Modifier.weight(1f))
        Text(value, fontFamily = Numeric)
    }
}

/** What was kept and what is missing. While the receiver is there, a step can still be captured. */
@Composable
internal fun CheckScreen(state: ProbeState, warnRatio: Double, retake: (Int, Int) -> Unit, resume: () -> Unit, modifier: Modifier = Modifier) {
    val plan = state.plan ?: return
    Column(modifier.fillMaxWidth().verticalScroll(rememberScrollState()).testTag("scan-check"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val open = canRetake(state)
        if (state.lost) NiaCard(Modifier.testTag("scan-check-lost")) {
            Text("Receiver lost", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.error)
            lostWords(state).forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
        NiaCard(label = "Frames kept") {
            Text("${plan.taken} of ${plan.total} steps", fontFamily = Numeric, style = MaterialTheme.typography.headlineSmall)
            for (h in 1..plan.heights) {
                RecordLine("Height $h (${heightName(h)})", "${plan.takenAt(h)} / ${plan.marks}")
                val colors = (1..plan.marks).map { stepColor(plan.at(h, it), warnRatio) }
                Canvas(Modifier.fillMaxWidth().height(18.dp)) {
                    val cell = size.width / colors.size
                    colors.forEachIndexed { i, c -> drawRect(c, Offset(i * cell, 0f), Size(cell - 1.dp.toPx(), size.height)) }
                }
            }
        }
        val skipped = plan.skipped(); val soft = plan.soft(warnRatio); val missing = plan.notTaken()
        if (skipped.isNotEmpty() || soft.isNotEmpty() || missing.isNotEmpty()) NiaCard(label = "Check before you take the setup down") {
            skipped.forEach { s -> CheckLine("Skipped: height ${s.height}, step ${s.step}", "Capture it", open) { retake(s.height, s.step) } }
            soft.forEach { s -> CheckLine("Soft: height ${s.height}, step ${s.step}", "Retake", open) { retake(s.height, s.step) } }
            missing.forEach { r ->
                CheckLine("Not taken: height ${r.height}, " + if (r.first == r.last) "step ${r.first}" else "steps ${r.first}-${r.last}", "Capture it", open) { retake(r.height, r.first) }
            }
            if (missing.isNotEmpty() && !state.lost) OutlinedButton(onClick = resume, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("scan-resume")) { Text("Keep capturing") }
        }
        NiaCard(label = "Record") {
            RecordLine("Confirmed by the computer", if (state.acks) "${plan.confirmed} of ${plan.taken}" else "?")
            RecordLine("Undone or replaced (kept apart)", "${plan.discarded.size}")
            val seconds = state.elapsedMs / 1000
            RecordLine("Time", "${seconds / 60} min ${seconds % 60} s")
            RecordLine("summary.json on the computer", if (state.summaryWritten) "written" else "not confirmed")
            Muted(checkClosing(state))
        }
    }
}
