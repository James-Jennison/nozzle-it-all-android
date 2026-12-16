package com.nozzleitall.companion

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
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
)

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

/** The controls beyond temperatures and speed, by the Owner's rules of 16 December 2026 (see MoreControls.kt). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MoreControlsScreen(printer: SavedPrinter, back: () -> Unit) {
    val scope = rememberCoroutineScope()
    val owner = LocalLifecycleOwner.current
    var facts by remember(printer.id) { mutableStateOf<MoreFacts?>(null) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var ask by remember { mutableStateOf<Ask?>(null) }
    var step by rememberSaveable { mutableStateOf("1") }
    var filter by rememberSaveable { mutableStateOf("") }
    var typed by rememberSaveable { mutableStateOf("") }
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
            notice = result.sentence; busy = false; read()
        }
    }
    notice?.let { AlertDialog(onDismissRequest = { notice = null }, confirmButton = { TextButton(onClick = { notice = null }) { Text("OK") } },
        text = { Text(it, Modifier.verticalScroll(rememberScrollState())) }) }
    ask?.let { a ->
        AlertDialog(onDismissRequest = { ask = null }, title = { Text(a.title) },
            text = { Text(a.text, Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = { ask = null; act(a.run) }, modifier = Modifier.testTag("more-confirm")) { Text(a.confirm) } },
            dismissButton = { TextButton(onClick = { ask = null }) { Text("Cancel") } })
    }
    Page("Controls: ${printer.label}", back) {
        val f = facts
        if (f == null) { Text("Reading the printer."); return@Page }
        f.trouble["all"]?.let { Text(it, color = MaterialTheme.colorScheme.error); return@Page }
        val idleWords = "Only when no print is running or paused."

        Card("Move", "more-move") {
            val m = f.motion
            if (m == null) Text(f.trouble["move"] ?: "Not reported.", style = MaterialTheme.typography.bodySmall)
            else {
                Text(listOf("x", "y", "z").joinToString(" · ") { a -> "${a.uppercase()} ${m.position[a]?.let { String.format(java.util.Locale.ROOT, "%.1f", it) } ?: "?"}" } + " mm")
                Text(if (m.homed.containsAll(listOf("x", "y", "z"))) "Homed" else "Not homed: ${listOf("x", "y", "z").filter { it !in m.homed }.joinToString(", ") { it.uppercase() }}",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                val homeOk = judgeHome(m) is Judged.Allowed
                if (!homeOk) Text(idleWords, style = MaterialTheme.typography.bodySmall)
                OutlinedButton(enabled = !busy && homeOk, modifier = Modifier.testTag("more-home"), onClick = {
                    ask = Ask("Home ${printer.label}?", "All three axes move to their end stops. The toolhead and the bed move.", "Home") { runHome(it) } }) { Text("Home all axes") }
                Text("Step", style = MaterialTheme.typography.bodySmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (s in JOG_STEPS) FilterChip(selected = step == s, onClick = { step = s }, label = { Text("$s mm") }, modifier = Modifier.testTag("more-step-$s"))
                }
                for (axis in listOf("x", "y", "z")) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (down in listOf(true, false)) {
                        val ok = judgeMove(m, axis, step, down) is Judged.Allowed
                        OutlinedButton(enabled = !busy && ok, modifier = Modifier.testTag("more-move-$axis-${if (down) "minus" else "plus"}"),
                            onClick = { act { runMove(it, axis, step, down) } }) { Text("${axis.uppercase()} ${if (down) "−" else "+"}$step") }
                    }
                }
                if (homeOk && !m.homed.containsAll(listOf("x", "y", "z"))) Text("An axis that is not homed is not moved. Home first.", style = MaterialTheme.typography.bodySmall)
            }
        }

        val tools = f.tools
        if (tools != null && tools.tools.size > 1) Card("Toolhead", "more-tool") {
            Text("In use: toolhead ${tools.activeTool.takeIf { it.isNotBlank() }?.let { toolNumber(it).toString() } ?: "not reported"}")
            if (judgeTool(tools, tools.tools.first { it != tools.activeTool }) is Judged.No && (tools.printState == "printing" || tools.printState == "paused"))
                Text(idleWords, style = MaterialTheme.typography.bodySmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (t in tools.tools) if (t != tools.activeTool) OutlinedButton(enabled = !busy && judgeTool(tools, t) is Judged.Allowed, modifier = Modifier.testTag("more-tool-$t"),
                    onClick = { ask = Ask("Change to toolhead ${toolNumber(t)}?", "${printer.label} puts away the toolhead in use and picks up toolhead ${toolNumber(t)}. The toolhead moves.", "Change") { runTool(it, t) } }) {
                    Text("Toolhead ${toolNumber(t)}") }
            }
        }

        val lights = f.lights
        if (lights != null && lights.isNotEmpty()) Card("Lights", "more-lights") {
            for (l in lights) {
                val now = lightPercent(l.status)
                Text("${lightName(l.name)}: ${when (now) { null -> "not reported"; 0 -> "off"; else -> "$now%" }}")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (p in LIGHT_STEPS) FilterChip(selected = now == p, enabled = !busy && now != null, onClick = { act { runLight(it, l.name, p) } },
                        label = { Text(if (p == 0) "Off" else "$p%") }, modifier = Modifier.testTag("more-light-${l.name}-$p"))
                }
            }
        }

        Card("Bed mesh", "more-mesh") {
            val mv = f.mesh
            if (mv == null) Text(f.trouble["mesh"] ?: "Not reported.", style = MaterialTheme.typography.bodySmall)
            else {
                val spread = meshSpread(mv.mesh)
                if (spread == null) Text("No mesh is loaded on the printer.")
                else {
                    val rows = mv.mesh.probedMatrix
                    Text("Profile \"${mv.mesh.profileName.ifBlank { "unnamed" }}\", ${rows.size} × ${rows.first().size} points")
                    Text("Lowest ${mm(spread.first)}, highest ${mm(spread.second)}, spread ${String.format(java.util.Locale.ROOT, "%.3f", spread.third)} mm")
                    Text("Back", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    // The printer lists its rows from the front; the back is drawn at the top, as the bed is seen from the front.
                    // One line per row, whatever the text size: a row that wraps no longer reads as a grid, so a wide one scrolls sideways.
                    Column(Modifier.horizontalScroll(rememberScrollState()).testTag("more-mesh-grid")) {
                        for (row in rows.asReversed()) Text(row.joinToString("  ") { mm(it).padStart(6) }, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, softWrap = false, maxLines = 1)
                    }
                    Text("Front", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (mv.canMeasure) {
                    val idle = f.motion?.let { it.ready && it.printState in IDLE_STATES } == true
                    if (!idle) Text(idleWords, style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(enabled = !busy && idle, modifier = Modifier.testTag("more-mesh-measure"), onClick = {
                        ask = Ask("Measure the bed on ${printer.label}?", "The printer probes the bed point by point and keeps the new mesh. It takes a few minutes and the toolhead moves.", "Measure") { runMeasureBed(it) } }) {
                        Text("Measure the bed") }
                }
            }
        }

        Card("Macros", "more-macros") {
            val all = f.macros
            if (all == null) Text(f.trouble["macros"] ?: "Not reported.", style = MaterialTheme.typography.bodySmall)
            else if (all.isEmpty()) Text("The printer offers no macros.")
            else {
                val idle = f.motion?.let { it.ready && it.printState in IDLE_STATES } == true
                if (!idle) Text(idleWords, style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(filter, { filter = it.take(40) }, label = { Text("Find a macro (${all.size})") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("more-macro-filter"))
                val shown = all.filter { it.contains(filter.trim(), ignoreCase = true) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (name in shown.take(12)) OutlinedButton(enabled = !busy && idle, modifier = Modifier.testTag("more-macro-$name"), onClick = {
                        ask = Ask("Run $name?", "This runs $name, the printer's own macro, on ${printer.label}. What it does is written in the printer's configuration: it can heat, move or change settings, and it can even start a print, which then gets none of this app's start checks.", "Run") { runMacro(it, name) } }) { Text(name) }
                }
                if (shown.size > 12) Text("${shown.size - 12} more. Type to narrow the list.", style = MaterialTheme.typography.bodySmall)
                if (shown.isEmpty()) Text("None match.", style = MaterialTheme.typography.bodySmall)
            }
        }

        Card("Console", "more-console") {
            val c = f.console
            if (c == null) Text(f.trouble["console"] ?: "Not reported.", style = MaterialTheme.typography.bodySmall)
            else {
                val last = c.entries.takeLast(15)
                if (last.isEmpty()) Text("Nothing in the console yet.", style = MaterialTheme.typography.bodySmall)
                for (e in last) Text(ConsoleLog.line(e), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                    color = if (e.error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                val idle = f.motion?.let { it.ready && it.printState in IDLE_STATES } == true
                OutlinedTextField(typed, { typed = it.take(ConsoleCommandLimit) }, label = { Text("Command") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), modifier = Modifier.fillMaxWidth().testTag("more-console-field"))
                val problem = if (typed.isBlank()) null else typedProblem(typed)
                problem?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                if (!idle) Text("Reading works at any time. A typed command is sent only when no print is running or paused.", style = MaterialTheme.typography.bodySmall)
                OutlinedButton(enabled = !busy && idle && typed.isNotBlank() && problem == null, modifier = Modifier.testTag("more-console-send"), onClick = {
                    val text = typed.trim()
                    ask = Ask("Send this command?", "\"$text\" is sent to ${printer.label} as typed. The printer does what it says. A command that starts a print this way gets none of this app's start checks: start prints from Files on the printer.", "Send") { runTyped(it, text) } }) { Text("Send") }
            }
        }
    }
}

private const val ConsoleCommandLimit = 256

private fun mm(v: Double): String = (if (v >= 0) "+" else "") + String.format(java.util.Locale.ROOT, "%.3f", v)

@Composable
private fun Card(title: String, tag: String, content: @Composable () -> Unit) {
    Surface(shape = RoundedCornerShape(20.dp), tonalElevation = 1.dp, modifier = Modifier.fillMaxWidth().testTag(tag)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            content()
        }
    }
}
