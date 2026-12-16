package com.nozzleitall.companion

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
import net.jamesjennison.klippercompanion.PrinterKind
import net.jamesjennison.klippercompanion.PrinterService
import net.jamesjennison.klippercompanion.PrinterSnapshot
import net.jamesjennison.klippercompanion.ToolStatus

/** What one read of the printer gave for this screen. A part the printer would not give is null, with its reason. */
private data class MoreFacts(
    val snapshot: PrinterSnapshot? = null, val motion: MotionStatus? = null, val tools: ToolStatus? = null,
    val filaments: List<LoadedFilament> = emptyList(), val lights: List<LightView>? = null,
    val mesh: MeshView? = null, val macros: List<String>? = null, val console: ConsoleBatch? = null,
    val trouble: Map<String, String> = emptyMap(),
) {
    val printState: String? get() = motion?.printState ?: tools?.printState ?: snapshot?.state
    val ready: Boolean get() = motion?.ready ?: tools?.ready ?: snapshot?.ready ?: false
    val idle: Boolean get() = ready && printState in IDLE_STATES
}

private fun readMore(printer: SavedPrinter, service: PrinterService): MoreFacts {
    val trouble = mutableMapOf<String, String>()
    fun <T> part(key: String, read: () -> T): T? = try { read() } catch (e: Exception) { trouble[key] = plainError(e); null }
    // The U1 reports which filament is in each toolhead; other printers are not asked.
    val filaments = if (printer.kind == PrinterKind.SNAPMAKER_U1) part("filaments") { loadedFilaments(PrinterFiles(printer.address, printer.apiKey).status()) } ?: emptyList() else emptyList()
    return MoreFacts(
        part("snapshot") { service.snapshot() }, part("move") { service.motionStatus() }, part("tool") { service.toolStatus() }, filaments,
        part("lights") { readLights(service) }, part("mesh") { readMesh(service) }, part("macros") { offeredMacros(service.catalog().macros) },
        part("console") { readConsole(service) }, trouble)
}

/** One question before a control is sent. */
private class Ask(val title: String, val text: String, val confirm: String, val run: (PrinterService) -> ControlResult)

private const val MORE_READ_MS = 5000L
private const val MACROS_FIRST = 8
private const val CONSOLE_LIMIT = 256
private val TABS = listOf("Machine", "Bed mesh", "Macros", "Console")

/** The controls beyond temperatures and speed, by the Owner's rules of 16 December 2026 (see MoreControls.kt). */
@Composable
internal fun MoreControlsScreen(printer: SavedPrinter, back: () -> Unit) {
    val scope = rememberCoroutineScope()
    val owner = LocalLifecycleOwner.current
    var facts by remember(printer.id) { mutableStateOf<MoreFacts?>(null) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<ControlResult?>(null) }
    var ask by remember { mutableStateOf<Ask?>(null) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var step by rememberSaveable { mutableStateOf("1") }
    var filter by rememberSaveable { mutableStateOf("") }
    var typed by rememberSaveable { mutableStateOf("") }
    var macrosShown by rememberSaveable { mutableIntStateOf(MACROS_FIRST) }
    suspend fun read() {
        facts = withContext(Dispatchers.IO) {
            val service = try { serviceFor(printer) } catch (e: IllegalArgumentException) { return@withContext MoreFacts(trouble = mapOf("all" to plainError(e))) }
            try { readMore(printer, service) } finally { service.close() }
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
    val f = facts
    val look = LocalNia.current
    val status = when {
        f == null -> null
        !f.ready -> PageStatus(look.status.error, "Not ready")
        f.printState == "printing" || f.printState == "paused" -> PageStatus(if (f.printState == "paused") look.status.paused else look.status.printing,
            listOfNotNull(if (f.printState == "paused") "Paused" else "Printing", f.snapshot?.activeFilename?.substringAfterLast('/')?.takeIf { it.isNotBlank() },
                f.snapshot?.let { "${Math.round(it.activeProgress * 100)}%" }).joinToString(" · "))
        f.idle -> PageStatus(look.status.ready, if (busy) "Idle · sending…" else "Idle · ready to move")
        else -> PageStatus(look.status.unknown, f.printState ?: "Not known")
    }
    Page(printer.label, back, status = status, top = { NiaTabs(TABS, tab, { tab = it }) }) {
        if (f == null) { Muted("Reading the printer."); return@Page }
        f.trouble["all"]?.let { NiaNote(Tone2.BAD, null, it); return@Page }
        (notice as? ControlResult.Done)?.let { NiaNote(Tone2.GOOD, null, it.sentence, icon = Icons.Filled.Check) }
        val lockedWords = when {
            !f.ready -> "The printer is not ready."
            f.printState == "printing" -> "A print is running."
            f.printState == "paused" -> "A print is paused."
            else -> "The printer is not idle."
        }
        when (tab) {
            0 -> MachineTab(printer, f, busy, step, { step = it }, ::act) { ask = it }
            1 -> MeshTab(printer, f, busy, lockedWords) { ask = it }
            2 -> {
                if (!f.idle) NiaNote(Tone2.WARN, null, "$lockedWords Macros run only when the printer is idle.")
                val all = f.macros
                when {
                    all == null -> Muted(f.trouble["macros"] ?: "Not reported.")
                    all.isEmpty() -> Muted("The printer offers no macros.")
                    else -> {
                        OutlinedTextField(filter, { filter = it.take(40); macrosShown = MACROS_FIRST }, placeholder = { Text("Search ${all.size} macros") }, singleLine = true,
                            leadingIcon = { Icon(Icons.Filled.Search, null) }, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth().testTag("more-macro-filter"))
                        val shown = all.filter { it.contains(filter.trim(), ignoreCase = true) }
                        val enabled = !busy && f.idle
                        val faded = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                        NiaCard(label = if (filter.isBlank()) "The printer's own macros" else "${shown.size} found") {
                            shown.take(macrosShown).forEachIndexed { i, name ->
                                if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(8.dp)).clickable(enabled = enabled, onClickLabel = "Run $name") {
                                    ask = Ask("Run $name?", "This runs $name, the printer's own macro, on ${printer.label}. What it does is written in the printer's configuration: it can heat, move or change settings, and it can even start a print, which then gets none of this app's start checks.", "Run") { runMacro(it, name) }
                                }.padding(vertical = 8.dp).testTag("more-macro-$name"), verticalAlignment = Alignment.CenterVertically) {
                                    Text(name, Modifier.weight(1f), fontFamily = Numeric, style = MaterialTheme.typography.bodyMedium, color = if (enabled) MaterialTheme.colorScheme.onSurface else faded)
                                    Box(Modifier.size(30.dp).clip(CircleShape).background(if (enabled) MaterialTheme.colorScheme.primaryContainer else Color.Transparent), contentAlignment = Alignment.Center) {
                                        Icon(Icons.Filled.PlayArrow, null, Modifier.size(18.dp), tint = if (enabled) MaterialTheme.colorScheme.primary else faded) }
                                }
                            }
                            if (shown.isEmpty()) Muted("None match.")
                            if (shown.size > macrosShown) TextButton(onClick = { macrosShown += 20 }) { Text("Show more (${shown.size - macrosShown} left)") }
                        }
                    }
                }
            }
            else -> {
                val c = f.console
                if (c == null) Muted(f.trouble["console"] ?: "Not reported.")
                else {
                    val last = c.entries.takeLast(40)
                    val log = rememberScrollState()
                    LaunchedEffect(last.size) { log.scrollTo(log.maxValue) }
                    // A terminal stays dark in either theme: the brand's charcoal, its text and violet.
                    Surface(shape = RoundedCornerShape(16.dp), color = Color(0xFF0A0D0F), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 180.dp, max = 360.dp)) {
                        Column(Modifier.verticalScroll(log).padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (last.isEmpty()) Text("Nothing in the console yet.", color = Color(0xFF9AA5AA), style = MaterialTheme.typography.bodySmall, fontFamily = Numeric)
                            for (e in last) Text(ConsoleLog.line(e), fontFamily = Numeric, style = MaterialTheme.typography.bodySmall,
                                color = when { e.error -> Color(0xFFFB7185); e.type == "command" -> Color(0xFFA78BFA); else -> Color(0xFFEEF2F4) })
                        }
                    }
                    val problem = if (typed.isBlank()) null else typedProblem(typed)
                    val canSend = !busy && f.idle && typed.isNotBlank() && problem == null
                    fun send() { val text = typed.trim(); if (canSend) ask = Ask("Send this command?", "\"$text\" is sent to ${printer.label} as typed. The printer does what it says. A command that starts a print this way gets none of this app's start checks: start prints from Files on the printer.", "Send") { runTyped(it, text) } }
                    OutlinedTextField(typed, { typed = it.take(CONSOLE_LIMIT) }, placeholder = { Text("Type a command") }, singleLine = true, shape = RoundedCornerShape(14.dp),
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = Numeric), isError = problem != null,
                        supportingText = when {
                            problem != null -> { { Text(problem) } }
                            !f.idle -> { { Text("$lockedWords Reading works at any time; commands are sent only when the printer is idle.") } }
                            else -> null
                        },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send), keyboardActions = KeyboardActions(onSend = { send() }),
                        trailingIcon = { IconButton(enabled = canSend, onClick = { send() }, modifier = Modifier.testTag("more-console-send")) { Icon(Icons.AutoMirrored.Filled.Send, "Send") } },
                        modifier = Modifier.fillMaxWidth().testTag("more-console-field"))
                }
            }
        }
    }
}

@Composable
private fun MachineTab(printer: SavedPrinter, f: MoreFacts, busy: Boolean, step: String, setStep: (String) -> Unit, act: ((PrinterService) -> ControlResult) -> Unit, ask: (Ask) -> Unit) {
    val m = f.motion
    if (!f.idle) NiaNote(Tone2.WARN, null, "Moving, homing and changing the toolhead wait until the printer is idle. The light still works.")
    NiaCard(label = "Position", note = "mm", modifier = Modifier.testTag("more-move")) {
        if (m == null) Muted(f.trouble["move"] ?: "Not reported.")
        else {
            Row(Modifier.fillMaxWidth()) {
                for (axis in listOf("x", "y", "z")) Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(axis.uppercase(), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (axis in m.homed) Box(Modifier.size(14.dp).clip(CircleShape).background(LocalNia.current.status.ready.copy(alpha = 0.18f)).semantics { contentDescription = "${axis.uppercase()} homed" }, contentAlignment = Alignment.Center) {
                            Icon(Icons.Filled.Check, null, Modifier.size(10.dp), tint = LocalNia.current.status.ready) }
                    }
                    Text(m.position[axis]?.let { String.format(java.util.Locale.ROOT, if (axis == "z") "%.2f" else "%.1f", it) } ?: "—",
                        fontFamily = Numeric, fontSize = 24.sp, fontWeight = FontWeight.Medium, maxLines = 1, softWrap = false)
                }
            }
            val homeOk = judgeHome(m) is Judged.Allowed
            fun ok(axis: String, down: Boolean) = !busy && judgeMove(m, axis, step, down) is Judged.Allowed
            fun go(axis: String, down: Boolean) = act { runMove(it, axis, step, down) }
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(22.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
                // The X/Y ring, Home in its middle; the same layout printers' own screens use.
                Box(Modifier.size(204.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHighest).border(1.dp, MaterialTheme.colorScheme.outline, CircleShape)) {
                    RingKey(Icons.Filled.KeyboardArrowUp, "Y+", ok("y", false), "more-move-y-plus", Modifier.align(Alignment.TopCenter)) { go("y", false) }
                    RingKey(Icons.Filled.KeyboardArrowDown, "Y−", ok("y", true), "more-move-y-minus", Modifier.align(Alignment.BottomCenter)) { go("y", true) }
                    RingKey(Icons.Filled.KeyboardArrowLeft, "X−", ok("x", true), "more-move-x-minus", Modifier.align(Alignment.CenterStart)) { go("x", true) }
                    RingKey(Icons.Filled.KeyboardArrowRight, "X+", ok("x", false), "more-move-x-plus", Modifier.align(Alignment.CenterEnd)) { go("x", false) }
                    val homeOn = !busy && homeOk
                    Box(Modifier.align(Alignment.Center).size(76.dp).clip(CircleShape)
                        .background(if (homeOn) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f))
                        .clickable(enabled = homeOn, onClickLabel = "Home all axes") { ask(Ask("Home ${printer.label}?", "All three axes move to their end stops. The toolhead and the bed move.", "Home") { runHome(it) }) }
                        .testTag("more-home"), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            val tint = if (homeOn) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                            Icon(Icons.Filled.Home, null, Modifier.size(24.dp), tint = tint)
                            Text("HOME", fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp, color = tint, maxLines = 1, softWrap = false)
                        }
                    }
                }
                // Z on its own bar.
                Column(Modifier.width(68.dp).height(204.dp).clip(RoundedCornerShape(34.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest)
                    .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(34.dp)), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.SpaceBetween) {
                    RingKey(Icons.Filled.KeyboardArrowUp, "Z+", ok("z", false), "more-move-z-plus", Modifier) { go("z", false) }
                    Text("Z", style = MaterialTheme.typography.titleSmall)
                    RingKey(Icons.Filled.KeyboardArrowDown, "Z−", ok("z", true), "more-move-z-minus", Modifier) { go("z", true) }
                }
            }
            // The step, as one bar under the pad.
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerLowest)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp)).padding(3.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                for (s in JOG_STEPS) {
                    val on = s == step
                    Box(Modifier.weight(1f).heightIn(min = 38.dp).clip(RoundedCornerShape(9.dp)).background(if (on) MaterialTheme.colorScheme.surfaceContainerHighest else Color.Transparent)
                        .let { if (on) it.border(1.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(9.dp)) else it }
                        .clickable(onClickLabel = "Step $s millimetres") { setStep(s) }.testTag("more-step-$s"), contentAlignment = Alignment.Center) {
                        Text("$s mm", fontFamily = Numeric, style = MaterialTheme.typography.bodyMedium, color = if (on) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, softWrap = false)
                    }
                }
            }
            if (homeOk && !m.homed.containsAll(listOf("x", "y", "z"))) Muted("An axis that is not homed is not moved. Home first.")
        }
    }

    val tools = f.tools
    if (tools != null && tools.tools.size > 1) NiaCard(label = "Toolhead", note = "Tap another to change", modifier = Modifier.testTag("more-tool")) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            tools.tools.forEachIndexed { i, t ->
                val active = t == tools.activeTool
                val allowed = !active && !busy && judgeTool(tools, t) is Judged.Allowed
                val fil = f.filaments.getOrNull(i)
                Column(Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest)
                    .border(if (active) 2.dp else 1.dp, if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(14.dp))
                    .clickable(enabled = allowed, onClickLabel = "Change to toolhead ${toolNumber(t)}") {
                        ask(Ask("Change to toolhead ${toolNumber(t)}?", "${printer.label} puts away the toolhead in use and picks up toolhead ${toolNumber(t)}. The toolhead moves.", "Change") { runTool(it, t) }) }
                    .padding(vertical = 10.dp, horizontal = 4.dp).testTag("more-tool-$t"), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    val swatch = fil?.color?.let { Color(it) }
                    Box(Modifier.size(22.dp).clip(CircleShape).background(swatch ?: Color.Transparent)
                        .border(if (swatch == null) 1.dp else 2.dp, if (swatch == null) MaterialTheme.colorScheme.outline else Color.White.copy(alpha = 0.15f), CircleShape)
                        .semantics { contentDescription = if (swatch == null) "No colour reported" else "Filament colour" })
                    Text("T${toolNumber(t)}", style = MaterialTheme.typography.titleSmall, color = if (active || allowed) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(when { fil == null -> " "; fil.loaded == false -> "Empty"; else -> fil.material.ifBlank { " " } }, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    if (active) Text("IN USE", fontSize = 9.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.6.sp, color = MaterialTheme.colorScheme.primary, maxLines = 1, softWrap = false)
                }
            }
        }
    }

    val lights = f.lights
    if (lights != null && lights.isNotEmpty()) NiaCard(label = if (lights.size == 1) "Light" else "Lights", modifier = Modifier.testTag("more-lights")) {
        for (l in lights) LightRow(l, enabled = !busy) { p -> act { runLight(it, l.name, p) } }
    }
}

/** A key of the jog pad: an arrow over its axis. Sized in dp so the pad keeps its shape at any text size. */
@Composable
private fun RingKey(icon: ImageVector, label: String, enabled: Boolean, tag: String, modifier: Modifier, onClick: () -> Unit) {
    val tint = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.30f)
    Box(modifier.size(64.dp).clip(CircleShape).clickable(enabled = enabled, onClickLabel = "Move $label", onClick = onClick).testTag(tag).semantics { contentDescription = label },
        contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(icon, null, Modifier.size(26.dp), tint = tint)
            Text(label, fontSize = 11.sp, color = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else tint, maxLines = 1, softWrap = false)
        }
    }
}

@Composable
private fun MeshTab(printer: SavedPrinter, f: MoreFacts, busy: Boolean, lockedWords: String, ask: (Ask) -> Unit) {
    val mv = f.mesh
    if (mv == null) { Muted(f.trouble["mesh"] ?: "Not reported."); return }
    val spread = meshSpread(mv.mesh)
    if (spread == null) NiaCard(label = "Flatness") { Muted("No mesh is loaded on the printer.") }
    else {
        val rows = mv.mesh.probedMatrix
        NiaCard(label = "Flatness", note = "Profile \"${mv.mesh.profileName.ifBlank { "unnamed" }}\" · ${rows.size} × ${rows.first().size}", modifier = Modifier.testTag("more-mesh")) {
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(String.format(java.util.Locale.ROOT, "%.3f", spread.third), fontFamily = Numeric, fontSize = 32.sp, fontWeight = FontWeight.Medium, maxLines = 1, softWrap = false)
                Muted("mm spread", Modifier.padding(bottom = 6.dp))
            }
            val mean = mv.mesh.flatValues.average()
            Row(horizontalArrangement = Arrangement.spacedBy(22.dp)) {
                Stat("Lowest", mm(spread.first)); Stat("Highest", mm(spread.second)); Stat("Mean", mm(mean))
            }
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { MeshMap(rows, spread.first, spread.second) }
        }
    }
    if (mv.canMeasure) {
        if (!f.idle) NiaNote(Tone2.WARN, null, "$lockedWords Measuring the bed waits until the printer is idle.")
        OutlinedButton(enabled = !busy && f.idle, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("more-mesh-measure"), shape = RoundedCornerShape(14.dp), onClick = {
            ask(Ask("Measure the bed on ${printer.label}?", "The printer probes the bed point by point and keeps the new mesh. It takes a few minutes and the toolhead moves.", "Measure") { runMeasureBed(it) }) }) {
            Text("Measure the bed") }
    }
}

private fun mm(v: Double): String = (if (v > 0) "+" else if (v < 0) "−" else "") + String.format(java.util.Locale.ROOT, "%.3f", kotlin.math.abs(v))

@Composable
private fun Stat(label: String, value: String) {
    Column {
        Muted(label)
        Text(value, fontFamily = Numeric, style = MaterialTheme.typography.titleSmall, maxLines = 1, softWrap = false)
    }
}

/** A light: an icon, its name, a slider in quarter steps (sent when let go), the level, and a switch. */
@Composable
private fun LightRow(l: LightView, enabled: Boolean, set: (Int) -> Unit) {
    val now = lightPercent(l.status)
    var dragging by remember(l.name) { mutableStateOf<Float?>(null) }
    val shown = dragging ?: (now ?: 0).toFloat()
    val heat = MaterialTheme.colorScheme.tertiary
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(38.dp).clip(RoundedCornerShape(11.dp)).background(heat.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
            Icon(Icons.Filled.Lightbulb, null, Modifier.size(20.dp), tint = heat) }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(lightName(l.name), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                Text(when (now) { null -> "—"; 0 -> "Off"; else -> "${Math.round(shown)}%" }, fontFamily = Numeric, style = MaterialTheme.typography.bodyMedium)
            }
            Slider(value = shown, onValueChange = { dragging = it }, enabled = enabled && now != null, valueRange = 0f..100f, steps = LIGHT_STEPS.size - 2,
                onValueChangeFinished = { val p = dragging?.let { d -> LIGHT_STEPS.minBy { s -> kotlin.math.abs(s - d) } }; dragging = null; if (p != null && p != now) set(p) },
                colors = SliderDefaults.colors(inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerLowest),
                modifier = Modifier.testTag("more-light-${l.name}-slider").semantics { contentDescription = "${lightName(l.name)} brightness" })
        }
        Switch(checked = (now ?: 0) > 0, enabled = enabled && now != null, onCheckedChange = { on -> set(if (on) 100 else 0) },
            modifier = Modifier.testTag("more-light-${l.name}-switch"))
    }
}

/**
 * The mesh as a heat map, back at the top as the bed is seen from the front: blue below level, the card's grey at
 * level, orange above, scaled to the larger extreme so that level always looks the same; each cell with its height.
 */
@Composable
private fun MeshMap(rows: List<List<Double>>, low: Double, high: Double) {
    val cols = rows.maxOf { it.size }
    val reach = maxOf(kotlin.math.abs(low), kotlin.math.abs(high), 1e-6)
    val below = Color(0xFF3B82F6); val level = MaterialTheme.colorScheme.surfaceContainerHighest; val above = Color(0xFFF2754E)
    fun colour(v: Double): Color { val t = (v / reach).toFloat().coerceIn(-1f, 1f); return if (t < 0) lerp(level, below, -t * 0.85f) else lerp(level, above, t * 0.85f) }
    Column(Modifier.fillMaxWidth().widthIn(max = 440.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SectionLabel("Back")
        Column(Modifier.fillMaxWidth().testTag("more-mesh-grid")
            .semantics { contentDescription = "Bed mesh, ${rows.size} rows of $cols points, from ${mm(low)} to ${mm(high)} millimetres" }, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for (row in rows.asReversed()) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (v in row) Box(Modifier.weight(1f).heightIn(min = 42.dp).clip(RoundedCornerShape(9.dp)).background(colour(v)), contentAlignment = Alignment.Center) {
                    Text(String.format(java.util.Locale.ROOT, "%+.2f", v).replace("+0.00", "0.00").replace("-", "−"), fontFamily = Numeric, style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface, maxLines = 1, softWrap = false, textAlign = TextAlign.Center)
                }
            }
        }
        Row(Modifier.fillMaxWidth()) { SectionLabel("Front", Modifier.weight(1f)); Muted("heights in mm") }
        Spacer(Modifier.height(6.dp))
        Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(Brush.horizontalGradient(listOf(below, level, above))))
        Row(Modifier.fillMaxWidth()) { Muted("low"); Spacer(Modifier.weight(1f)); Muted("level"); Spacer(Modifier.weight(1f)); Muted("high") }
    }
}
