package com.nozzleitall.companion

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.OpenWith
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.jamesjennison.klippercompanion.ConsoleBatch
import net.jamesjennison.klippercompanion.ConsoleLog
import net.jamesjennison.klippercompanion.MotionStatus
import net.jamesjennison.klippercompanion.PrinterService
import net.jamesjennison.klippercompanion.ToolStatus

/** What one read of the printer gave for this screen. A part the printer would not give is null, with its reason. */
private data class MoreFacts(
    val motion: MotionStatus? = null, val tools: ToolStatus? = null, val lights: List<LightView>? = null,
    val mesh: MeshView? = null, val macros: List<String>? = null, val console: ConsoleBatch? = null,
    val trouble: Map<String, String> = emptyMap(),
) {
    /** The print state as this read saw it, from whichever part reported one. */
    val printState: String? get() = motion?.printState ?: tools?.printState
    val ready: Boolean get() = motion?.ready ?: tools?.ready ?: false
    val idle: Boolean get() = ready && printState in IDLE_STATES
}

private fun readMore(service: PrinterService): MoreFacts {
    val trouble = mutableMapOf<String, String>()
    fun <T> part(key: String, read: () -> T): T? = try { read() } catch (e: Exception) { trouble[key] = plainError(e); null }
    return MoreFacts(
        part("move") { service.motionStatus() }, part("tool") { service.toolStatus() }, part("lights") { readLights(service) },
        part("mesh") { readMesh(service) }, part("macros") { offeredMacros(service.catalog().macros) }, part("console") { readConsole(service) },
        trouble)
}

/** One question before a control is sent. */
private class Ask(val title: String, val text: String, val confirm: String, val run: (PrinterService) -> ControlResult)

/** How often the screen reads the printer while it is shown. */
private const val MORE_READ_MS = 5000L
/** How many macros are listed before "Show more". */
private const val MACROS_FIRST = 8
private const val CONSOLE_LIMIT = 256

/** The controls beyond temperatures and speed, by the Owner's rules of 16 December 2026 (see MoreControls.kt). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MoreControlsScreen(printer: SavedPrinter, back: () -> Unit) {
    val scope = rememberCoroutineScope()
    val owner = LocalLifecycleOwner.current
    var facts by remember(printer.id) { mutableStateOf<MoreFacts?>(null) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<ControlResult?>(null) }
    var ask by remember { mutableStateOf<Ask?>(null) }
    var step by rememberSaveable { mutableStateOf("1") }
    var filter by rememberSaveable { mutableStateOf("") }
    var typed by rememberSaveable { mutableStateOf("") }
    var macrosShown by rememberSaveable { mutableIntStateOf(MACROS_FIRST) }
    suspend fun read() {
        facts = withContext(Dispatchers.IO) {
            val service = try { serviceFor(printer) } catch (e: IllegalArgumentException) { return@withContext MoreFacts(trouble = mapOf("all" to plainError(e))) }
            try { readMore(service) } finally { service.close() }
        }
    }
    LaunchedEffect(printer, owner) { owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { while (true) { read(); delay(MORE_READ_MS) } } }
    fun act(run: (PrinterService) -> ControlResult) {
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                val service = try { serviceFor(printer) } catch (e: IllegalArgumentException) { return@withContext ControlResult.NotSent(plainError(e)) }
                try { run(service) } finally { service.close() }
            }
            // An acceptance is said in the banner at the top; anything else is put in front of the person.
            notice = result; busy = false; read()
        }
    }
    notice?.takeIf { it !is ControlResult.Done }?.let { r ->
        AlertDialog(onDismissRequest = { notice = null }, confirmButton = { TextButton(onClick = { notice = null }) { Text("OK") } },
            title = { Text(if (r is ControlResult.NotSent) "Not sent" else "Check the printer") },
            text = { Text(r.sentence, Modifier.verticalScroll(rememberScrollState())) })
    }
    ask?.let { a ->
        AlertDialog(onDismissRequest = { ask = null }, title = { Text(a.title) },
            text = { Text(a.text, Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = { ask = null; act(a.run) }, modifier = Modifier.testTag("more-confirm")) { Text(a.confirm) } },
            dismissButton = { TextButton(onClick = { ask = null }) { Text("Cancel") } })
    }
    Page("Controls: ${printer.label}", back) {
        val f = facts
        if (f == null) { Text("Reading the printer.", color = MaterialTheme.colorScheme.onSurfaceVariant); return@Page }
        f.trouble["all"]?.let { Text(it, color = MaterialTheme.colorScheme.error); return@Page }

        StatusBanner(f, busy, notice as? ControlResult.Done)

        Section(Icons.Filled.OpenWith, "Move", "more-move") {
            val m = f.motion
            if (m == null) Muted(f.trouble["move"] ?: "Not reported.")
            else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    for (axis in listOf("x", "y", "z")) Readout(axis.uppercase(), m.position[axis]?.let { String.format(java.util.Locale.ROOT, "%.1f", it) } ?: "?", homed = axis in m.homed, modifier = Modifier.weight(1f))
                }
                Muted("Step")
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    JOG_STEPS.forEachIndexed { i, s ->
                        SegmentedButton(selected = step == s, onClick = { step = s }, shape = SegmentedButtonDefaults.itemShape(i, JOG_STEPS.size),
                            modifier = Modifier.testTag("more-step-$s"), label = { Text("$s mm", maxLines = 1, softWrap = false) })
                    }
                }
                val homeOk = judgeHome(m) is Judged.Allowed
                fun ok(axis: String, down: Boolean) = !busy && judgeMove(m, axis, step, down) is Judged.Allowed
                fun go(axis: String, down: Boolean) = act { runMove(it, axis, step, down) }
                // A pad for X and Y with Home in the middle, and Z beside it: the layout printers' own screens use.
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        PadKey(Icons.Filled.KeyboardArrowUp, "Y+", ok("y", false), "more-move-y-plus") { go("y", false) }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            PadKey(Icons.AutoMirrored.Filled.KeyboardArrowLeft, "X−", ok("x", true), "more-move-x-minus") { go("x", true) }
                            PadKey(Icons.Filled.Home, "Home", !busy && homeOk, "more-home", accent = true) {
                                ask = Ask("Home ${printer.label}?", "All three axes move to their end stops. The toolhead and the bed move.", "Home") { runHome(it) } }
                            PadKey(Icons.AutoMirrored.Filled.KeyboardArrowRight, "X+", ok("x", false), "more-move-x-plus") { go("x", false) }
                        }
                        PadKey(Icons.Filled.KeyboardArrowDown, "Y−", ok("y", true), "more-move-y-minus") { go("y", true) }
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        PadKey(Icons.Filled.ArrowUpward, "Z+", ok("z", false), "more-move-z-plus") { go("z", false) }
                        Text("Z", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        PadKey(Icons.Filled.ArrowDownward, "Z−", ok("z", true), "more-move-z-minus") { go("z", true) }
                    }
                }
                if (homeOk && !m.homed.containsAll(listOf("x", "y", "z"))) Muted("An axis that is not homed is not moved. Home first.")
            }
        }

        val tools = f.tools
        if (tools != null && tools.tools.size > 1) Section(Icons.Filled.SwapHoriz, "Toolhead", "more-tool") {
            Muted("The one in use is marked. Choosing another asks first.")
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                tools.tools.forEachIndexed { i, t ->
                    val active = t == tools.activeTool
                    SegmentedButton(selected = active, enabled = active || (!busy && judgeTool(tools, t) is Judged.Allowed),
                        onClick = { if (!active) ask = Ask("Change to toolhead ${toolNumber(t)}?", "${printer.label} puts away the toolhead in use and picks up toolhead ${toolNumber(t)}. The toolhead moves.", "Change") { runTool(it, t) } },
                        shape = SegmentedButtonDefaults.itemShape(i, tools.tools.size), modifier = Modifier.testTag("more-tool-$t"),
                        label = { Text("${toolNumber(t)}", maxLines = 1) })
                }
            }
        }

        val lights = f.lights
        if (lights != null && lights.isNotEmpty()) Section(Icons.Filled.Lightbulb, "Lights", "more-lights") {
            for (l in lights) LightRow(l, enabled = !busy) { p -> act { runLight(it, l.name, p) } }
        }

        Section(Icons.Filled.GridOn, "Bed mesh", "more-mesh") {
            val mv = f.mesh
            if (mv == null) Muted(f.trouble["mesh"] ?: "Not reported.")
            else {
                val spread = meshSpread(mv.mesh)
                if (spread == null) Muted("No mesh is loaded on the printer.")
                else {
                    val rows = mv.mesh.probedMatrix
                    Muted("Profile \"${mv.mesh.profileName.ifBlank { "unnamed" }}\" · ${rows.size} × ${rows.first().size} points · millimetres")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        Stat("Lowest", mm(spread.first), Modifier.weight(1f)); Stat("Highest", mm(spread.second), Modifier.weight(1f))
                        Stat("Spread", String.format(java.util.Locale.ROOT, "%.3f", spread.third), Modifier.weight(1f))
                    }
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { MeshMap(rows, spread.first, spread.second) }
                }
                if (mv.canMeasure) OutlinedButton(enabled = !busy && f.idle, modifier = Modifier.fillMaxWidth().testTag("more-mesh-measure"), onClick = {
                    ask = Ask("Measure the bed on ${printer.label}?", "The printer probes the bed point by point and keeps the new mesh. It takes a few minutes and the toolhead moves.", "Measure") { runMeasureBed(it) } }) {
                    Text("Measure the bed") }
            }
        }

        Section(Icons.Filled.Code, "Macros", "more-macros") {
            val all = f.macros
            if (all == null) Muted(f.trouble["macros"] ?: "Not reported.")
            else if (all.isEmpty()) Muted("The printer offers no macros.")
            else {
                OutlinedTextField(filter, { filter = it.take(40); macrosShown = MACROS_FIRST }, placeholder = { Text("Search ${all.size} macros") }, singleLine = true,
                    leadingIcon = { Icon(Icons.Filled.Search, null) }, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth().testTag("more-macro-filter"))
                val shown = all.filter { it.contains(filter.trim(), ignoreCase = true) }
                val enabled = !busy && f.idle
                val faded = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest, modifier = Modifier.fillMaxWidth()) {
                    Column {
                        shown.take(macrosShown).forEachIndexed { i, name ->
                            if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                            Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(enabled = enabled, onClickLabel = "Run $name") {
                                ask = Ask("Run $name?", "This runs $name, the printer's own macro, on ${printer.label}. What it does is written in the printer's configuration: it can heat, move or change settings, and it can even start a print, which then gets none of this app's start checks.", "Run") { runMacro(it, name) }
                            }.padding(horizontal = 14.dp, vertical = 10.dp).testTag("more-macro-$name"), verticalAlignment = Alignment.CenterVertically) {
                                Text(name, Modifier.weight(1f), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium,
                                    color = if (enabled) MaterialTheme.colorScheme.onSurface else faded)
                                Icon(Icons.Filled.PlayArrow, null, tint = if (enabled) MaterialTheme.colorScheme.primary else faded)
                            }
                        }
                        if (shown.isEmpty()) Text("None match.", Modifier.padding(14.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (shown.size > macrosShown) TextButton(onClick = { macrosShown += 20 }) { Text("Show more (${shown.size - macrosShown} left)") }
            }
        }

        Section(Icons.Filled.Terminal, "Console", "more-console") {
            val c = f.console
            if (c == null) Muted(f.trouble["console"] ?: "Not reported.")
            else {
                val last = c.entries.takeLast(30)
                val log = rememberScrollState()
                LaunchedEffect(last.size) { log.scrollTo(log.maxValue) }
                // A terminal is dark in either theme, in the brand's own charcoal and text colours.
                Surface(shape = RoundedCornerShape(14.dp), color = Color(0xFF0D1114), modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp)) {
                    Column(Modifier.verticalScroll(log).padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (last.isEmpty()) Text("Nothing in the console yet.", color = Color(0xFF9AA5AA), style = MaterialTheme.typography.bodySmall)
                        for (e in last) Text(ConsoleLog.line(e), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                            color = when { e.error -> Color(0xFFFB7185); e.type == "command" -> Color(0xFFA78BFA); else -> Color(0xFFEEF2F4) })
                    }
                }
                val problem = if (typed.isBlank()) null else typedProblem(typed)
                val canSend = !busy && f.idle && typed.isNotBlank() && problem == null
                fun send() { val text = typed.trim(); if (canSend) ask = Ask("Send this command?", "\"$text\" is sent to ${printer.label} as typed. The printer does what it says. A command that starts a print this way gets none of this app's start checks: start prints from Files on the printer.", "Send") { runTyped(it, text) } }
                OutlinedTextField(typed, { typed = it.take(CONSOLE_LIMIT) }, placeholder = { Text("Type a command") }, singleLine = true, shape = RoundedCornerShape(14.dp),
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace), isError = problem != null,
                    supportingText = when {
                        problem != null -> { { Text(problem) } }
                        !f.idle -> { { Text("Reading works at any time. Commands are sent only when no print is running or paused.") } }
                        else -> null
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send), keyboardActions = KeyboardActions(onSend = { send() }),
                    trailingIcon = { IconButton(enabled = canSend, onClick = { send() }, modifier = Modifier.testTag("more-console-send")) { Icon(Icons.AutoMirrored.Filled.Send, "Send") } },
                    modifier = Modifier.fillMaxWidth().testTag("more-console-field"))
            }
        }
    }
}

private fun mm(v: Double): String = (if (v >= 0) "+" else "") + String.format(java.util.Locale.ROOT, "%.3f", v)

/** One line at the top: whether the controls that move or change the printer are open, and what was last done. */
@Composable
private fun StatusBanner(f: MoreFacts, busy: Boolean, done: ControlResult.Done?) {
    val locked = !f.idle
    val color = if (locked) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer
    val onColor = if (locked) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer
    Surface(shape = RoundedCornerShape(16.dp), color = color, modifier = Modifier.fillMaxWidth().testTag("more-status")) {
        Row(Modifier.padding(14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (locked) Icon(Icons.Filled.Lock, null, tint = onColor)
            else Box(Modifier.size(12.dp).clip(CircleShape).background(Color(0xFF2BB5A0)))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(when {
                    !f.ready -> "The printer is not ready"
                    f.printState == "printing" -> "A print is running"
                    f.printState == "paused" -> "A print is paused"
                    locked -> "The printer is not idle"
                    else -> "Idle"
                }, style = MaterialTheme.typography.titleSmall, color = onColor)
                Text(when {
                    busy -> "Sending…"
                    done != null -> done.sentence
                    locked -> "Moving, homing, macros, commands, the bed measure and the toolhead wait until it is idle. The lights still work."
                    else -> "Home, macros, commands, the bed measure and the toolhead each ask once before anything is sent."
                }, style = MaterialTheme.typography.bodySmall, color = onColor)
            }
        }
    }
}

@Composable
private fun Section(icon: ImageVector, title: String, tag: String, content: @Composable () -> Unit) {
    Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth().testTag(tag)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.size(32.dp).clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
                    Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
                }
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }
            content()
        }
    }
}

@Composable
private fun Muted(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

/** One axis's position, with whether it is homed. */
@Composable
private fun Readout(axis: String, value: String, homed: Boolean, modifier: Modifier) {
    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest, modifier = modifier) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(axis, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                Box(Modifier.size(7.dp).clip(CircleShape).background(if (homed) Color(0xFF2BB5A0) else MaterialTheme.colorScheme.outline)
                    .semantics { contentDescription = if (homed) "$axis homed" else "$axis not homed" })
            }
            Text(value, style = MaterialTheme.typography.titleMedium, fontFamily = FontFamily.Monospace, maxLines = 1, softWrap = false)
        }
    }
}

@Composable
private fun Stat(label: String, value: String, modifier: Modifier) {
    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest, modifier = modifier) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(value, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace, maxLines = 1, softWrap = false)
        }
    }
}

/** A square key of the jog pad: an arrow and its axis under it. Sized in dp, so it stays square at any text size. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PadKey(icon: ImageVector, label: String, enabled: Boolean, tag: String, accent: Boolean = false, onClick: () -> Unit) {
    val container = if (accent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondaryContainer
    val content = if (accent) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSecondaryContainer
    Surface(onClick = onClick, enabled = enabled, shape = RoundedCornerShape(16.dp),
        color = if (enabled) container else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f),
        contentColor = if (enabled) content else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
        modifier = Modifier.size(64.dp).testTag(tag).semantics { contentDescription = label }) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Icon(icon, null, Modifier.size(24.dp))
            Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
        }
    }
}

/** A light: a switch for on and off, and a slider in steps of a quarter, sent when the slider is let go. */
@Composable
private fun LightRow(l: LightView, enabled: Boolean, set: (Int) -> Unit) {
    val now = lightPercent(l.status)
    var dragging by remember(l.name) { mutableStateOf<Float?>(null) }
    val shown = dragging ?: (now ?: 0).toFloat()
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(lightName(l.name), style = MaterialTheme.typography.bodyLarge)
                Text(when (now) { null -> "Not reported"; 0 -> "Off"; else -> "$now%" }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = (now ?: 0) > 0, enabled = enabled && now != null, onCheckedChange = { on -> set(if (on) 100 else 0) },
                modifier = Modifier.testTag("more-light-${l.name}-switch"))
        }
        Slider(value = shown, onValueChange = { dragging = it }, enabled = enabled && now != null, valueRange = 0f..100f, steps = LIGHT_STEPS.size - 2,
            onValueChangeFinished = { val p = dragging?.let { d -> LIGHT_STEPS.minBy { s -> kotlin.math.abs(s - d) } }; dragging = null; if (p != null && p != now) set(p) },
            modifier = Modifier.testTag("more-light-${l.name}-slider").semantics { contentDescription = "${lightName(l.name)} brightness" })
    }
}

/**
 * The mesh as a heat map, back at the top as the bed is seen from the front: blue below level, teal near it, orange
 * above, scaled to the larger of the two extremes so that level is always the same colour; each cell with its height.
 */
@Composable
private fun MeshMap(rows: List<List<Double>>, low: Double, high: Double) {
    val cols = rows.maxOf { it.size }
    val reach = maxOf(kotlin.math.abs(low), kotlin.math.abs(high), 1e-6)
    val below = Color(0xFF3B82F6); val level = Color(0xFF2BB5A0); val above = Color(0xFFF2754E)
    fun colour(v: Double): Color { val t = (v / reach).toFloat().coerceIn(-1f, 1f); return if (t < 0) lerp(level, below, -t) else lerp(level, above, t) }
    // At most about a phone's width: on a wide or turned screen the cells would otherwise grow to the size of buttons.
    Column(Modifier.fillMaxWidth().widthIn(max = 440.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Back", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.align(Alignment.CenterHorizontally))
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).testTag("more-mesh-grid")
            .semantics { contentDescription = "Bed mesh, ${rows.size} rows of $cols points, from ${mm(low)} to ${mm(high)} millimetres" }) {
            for (row in rows.asReversed()) Row(Modifier.fillMaxWidth()) {
                for (v in row) Box(Modifier.weight(1f).aspectRatio(1.6f).background(colour(v)).border(0.5.dp, Color.Black.copy(alpha = 0.15f)), contentAlignment = Alignment.Center) {
                    Text(String.format(java.util.Locale.ROOT, "%.2f", v), style = MaterialTheme.typography.labelSmall, color = Color(0xFF0D1114), maxLines = 1, softWrap = false, overflow = TextOverflow.Clip)
                }
            }
        }
        Text("Front", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.align(Alignment.CenterHorizontally))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Low", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Box(Modifier.weight(1f).height(8.dp).clip(CircleShape).background(Brush.horizontalGradient(listOf(below, level, above))))
            Text("High", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
