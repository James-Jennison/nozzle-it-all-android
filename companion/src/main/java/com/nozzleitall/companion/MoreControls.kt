package com.nozzleitall.companion

import java.math.BigDecimal
import net.jamesjennison.klippercompanion.ApiFailure
import net.jamesjennison.klippercompanion.BedMeshStatus
import net.jamesjennison.klippercompanion.ConsoleBatch
import net.jamesjennison.klippercompanion.ConsoleCommand
import net.jamesjennison.klippercompanion.ConsoleReader
import net.jamesjennison.klippercompanion.LedControls
import net.jamesjennison.klippercompanion.LedRequest
import net.jamesjennison.klippercompanion.LedStatus
import net.jamesjennison.klippercompanion.MacroTools
import net.jamesjennison.klippercompanion.MeshReader
import net.jamesjennison.klippercompanion.MotionReading
import net.jamesjennison.klippercompanion.MotionStatus
import net.jamesjennison.klippercompanion.PrinterCommand
import net.jamesjennison.klippercompanion.PrinterService
import net.jamesjennison.klippercompanion.ToolControls
import net.jamesjennison.klippercompanion.ToolRequest
import net.jamesjennison.klippercompanion.ToolStatus

/**
 * The rest of the controls, by the Owner's rules of 16 December 2026 ("Yes, these rules"):
 * - Jog and home: only when no print is running or paused. Home after one question; moves in steps of 0.1, 1 or 10 mm.
 * - Macros: the printer's own, without names that start with "_"; only on an idle printer, after one question that names it.
 * - Console: read at any time; a typed command only on an idle printer, after one question.
 * - Bed mesh: viewed at any time; measured only on an idle printer, after one question.
 * - Tool change: only on an idle printer, after one question.
 * - Lights: on, off and brightness at any time, with no question.
 * Fans and flow are not changed from the phone.
 *
 * As every control: judged against a reading taken at the press, not the one on screen; sent once and never again by the
 * app; an error answer and a lost answer are said as what they are.
 */

/** States in which no print is running or paused. */
val IDLE_STATES = setOf("standby", "complete", "cancelled", "error")

sealed interface Judged {
    object Allowed : Judged
    /** Not sent, and why, in words for the person. */
    data class No(val sentence: String) : Judged
}

private fun idleJudgement(ready: Boolean, printState: String, what: String): Judged? = when {
    !ready -> Judged.No("The printer says it is not ready.")
    printState == "printing" || printState == "paused" -> Judged.No("$what only when no print is running or paused.")
    printState !in IDLE_STATES -> Judged.No("The printer does not say clearly that it is idle (it says \"$printState\").")
    else -> null
}

/**
 * Sends one already-judged command once. [long] is for commands that can take longer than the app waits for an answer
 * (homing, measuring the bed, a macro): no answer then does not mean nothing happened.
 */
fun sendOnce(service: PrinterService, what: String, script: String, long: Boolean = false, look: String = "Look at the printer to see what it did."): ControlResult {
    try {
        service.command(PrinterCommand(what, "printer/gcode/script", mapOf("script" to script)))
        return ControlResult.Done("The printer accepted: $what.")
    } catch (e: ApiFailure) {
        return ControlResult.ErrorAnswer("The printer answered \"$what\" with an error, not an acceptance: ${plainError(e)} It was sent once and not sent again. $look")
    } catch (e: Exception) {
        val wait = if (long) " This can take longer than the app waits for an answer, so the printer may still be at it." else ""
        return ControlResult.Unknown("\"$what\" was sent once and no reply came back (${plainError(e)}) It was not sent again.$wait $look")
    }
}

// ---- Jog and home ----

/** The steps offered, in millimetres. */
val JOG_STEPS = listOf("0.1", "1", "10")
/** Feed rates for a jog, in mm per minute: 50 mm/s across, 10 mm/s up and down. */
const val JOG_FEED_XY = 3000
const val JOG_FEED_Z = 600

/**
 * Homing sends G28 whether or not the printer has replaced it with a macro: a printer that has (often for sensorless
 * homing, or to home in its own order) defines what homing is on that machine, and Home here is meant to do what the
 * printer's own Home does. Moves are different: they are refused on a printer that replaced a move command.
 */
fun judgeHome(m: MotionStatus): Judged = idleJudgement(m.ready, m.printState, "Homing is done") ?: Judged.Allowed

fun judgeMove(m: MotionStatus, axis: String, step: String, down: Boolean): Judged {
    idleJudgement(m.ready, m.printState, "Moving is done")?.let { return it }
    if (axis !in MotionReading.AXES || step !in JOG_STEPS) return Judged.No("That move is not one this app offers.")
    if (axis !in m.homed) return Judged.No("${axis.uppercase()} is not homed. Home first.")
    val changed = m.changedCommands - "G28"
    if (changed.isNotEmpty()) return Judged.No("This printer has changed what ${changed.sorted().joinToString(", ")} does, so moves are not sent from here.")
    val at = m.position[axis]; val low = m.minimum[axis]; val high = m.maximum[axis]
    if (at == null || low == null || high == null || low >= high) return Judged.No("The printer does not say where ${axis.uppercase()} is or how far it may go.")
    val to = BigDecimal.valueOf(at).add(BigDecimal(step).let { if (down) it.negate() else it })
    if (to < BigDecimal.valueOf(low) || to > BigDecimal.valueOf(high))
        return Judged.No("That would take ${axis.uppercase()} past its limit (${fmt(low)} to ${fmt(high)} mm; it is at ${fmt(at)}).")
    return Judged.Allowed
}

private fun fmt(v: Double) = BigDecimal.valueOf(v).setScale(1, java.math.RoundingMode.HALF_UP).toPlainString()

/** The one script a move sends: relative for this move only, the printer's own mode put back after it. */
fun moveScript(axis: String, step: String, down: Boolean): String {
    require(axis in MotionReading.AXES && step in JOG_STEPS)
    val feed = if (axis == "z") JOG_FEED_Z else JOG_FEED_XY
    return "SAVE_GCODE_STATE NAME=NIA_JOG\nG91\nG1 ${axis.uppercase()}${if (down) "-" else ""}$step F$feed\nRESTORE_GCODE_STATE NAME=NIA_JOG"
}

fun runHome(service: PrinterService): ControlResult {
    val m = try { service.motionStatus() } catch (e: Exception) { return ControlResult.NotSent("${plainError(e)} Nothing was sent.") }
    (judgeHome(m) as? Judged.No)?.let { return ControlResult.NotSent("${it.sentence} Nothing was sent.") }
    return sendOnce(service, "Home all axes", "G28", long = true)
}

fun runMove(service: PrinterService, axis: String, step: String, down: Boolean): ControlResult {
    val m = try { service.motionStatus() } catch (e: Exception) { return ControlResult.NotSent("${plainError(e)} Nothing was sent.") }
    (judgeMove(m, axis, step, down) as? Judged.No)?.let { return ControlResult.NotSent("${it.sentence} Nothing was sent.") }
    return sendOnce(service, "Move ${axis.uppercase()} ${if (down) "-" else "+"}$step mm", moveScript(axis, step, down))
}

// ---- Macros ----

/** The printer's own macros the phone offers: none whose name starts with "_", and only names that are plain words. */
fun offeredMacros(names: List<String>): List<String> =
    names.filter { !it.startsWith("_") && Regex("[A-Za-z][A-Za-z0-9_]{0,63}").matches(it) && !startsAPrint(it) }.distinct().sortedBy { it.uppercase() }

fun runMacro(service: PrinterService, name: String): ControlResult {
    if (name !in offeredMacros(listOf(name)) || startsAPrint(name)) return ControlResult.NotSent("That macro is not one this app runs. Nothing was sent.")
    val status = try { service.macroStatus(name) } catch (e: Exception) { return ControlResult.NotSent("${plainError(e)} Nothing was sent.") }
    idleJudgement(status.ready, status.printState, "Macros are run")?.let { return ControlResult.NotSent("${(it as Judged.No).sentence} Nothing was sent.") }
    if (!status.available) return ControlResult.NotSent("The printer no longer has a macro called $name. Nothing was sent.")
    val command = MacroTools.command(name, emptyList(), emptyMap())
    return sendOnce(service, "Run $name", command.arguments.getValue("script"), long = true)
}

// ---- What these controls never send ----

/**
 * Commands that pick a file and print it. A print is started from the phone only by the start screen, through the send
 * service that owns every start (contract R5); a typed command or a macro of one of these names is refused here.
 */
val STARTS_A_PRINT = setOf("SDCARD_PRINT_FILE", "M23", "M24", "M32")

/** Whether a typed line or a macro name starts a print, judged by its first word as Klipper reads it. */
fun startsAPrint(text: String): Boolean {
    val first = text.trim().split(Regex("\\s+")).firstOrNull()?.uppercase() ?: return false
    // Klipper takes "M23" and "M023" alike, and a line number in front ("N12 M24") is read past.
    val word = if (Regex("N[0-9]+").matches(first)) text.trim().split(Regex("\\s+")).getOrNull(1)?.uppercase() ?: "" else first
    val normal = Regex("([GMT])0*([0-9]+)(.*)").matchEntire(word)?.let { it.groupValues[1] + it.groupValues[2] + it.groupValues[3] } ?: word
    return normal in STARTS_A_PRINT || STARTS_A_PRINT.any { normal.startsWith(it) && it.startsWith("M") && normal.length > it.length && !normal[it.length].isDigit() }
}

// ---- Console ----

/** The printer's console, newest last. Reading changes nothing. */
fun readConsole(service: PrinterService): ConsoleBatch =
    (service as? ConsoleReader)?.console() ?: throw ApiFailure("This printer's console cannot be read.")

/** Whether typed text can be sent at all, before the printer is asked; null when it can. */
fun typedProblem(text: String): String? = try {
    ConsoleCommand.prepare(text)
    if (startsAPrint(text)) "A print is started from Files on the printer, not from the console." else null
} catch (e: IllegalArgumentException) { e.message }

fun runTyped(service: PrinterService, text: String): ControlResult {
    typedProblem(text)?.let { return ControlResult.NotSent("$it Nothing was sent.") }
    val command = try { ConsoleCommand.prepare(text) } catch (e: IllegalArgumentException) { return ControlResult.NotSent("${e.message} Nothing was sent.") }
    val now = try { service.snapshot() } catch (e: Exception) { return ControlResult.NotSent("${plainError(e)} Nothing was sent.") }
    idleJudgement(now.ready, now.state, "Typed commands are sent")?.let { return ControlResult.NotSent("${(it as Judged.No).sentence} Nothing was sent.") }
    return sendOnce(service, command.arguments.getValue("script"), command.arguments.getValue("script"), long = true, look = "The console shows what the printer answered.")
}

// ---- Bed mesh ----

data class MeshView(val mesh: BedMeshStatus, val canMeasure: Boolean)

fun readMesh(service: PrinterService): MeshView =
    MeshView(service.meshStatus(), (service as? MeshReader)?.supportsBedMeshCalibration() == true)

/** Lowest, highest and the spread between them, in millimetres; null without a mesh. */
fun meshSpread(mesh: BedMeshStatus): Triple<Double, Double, Double>? {
    val values = mesh.flatValues.takeIf { mesh.hasMesh && it.isNotEmpty() } ?: return null
    val low = values.min(); val high = values.max()
    return Triple(low, high, high - low)
}

fun runMeasureBed(service: PrinterService): ControlResult {
    val can = try { (service as? MeshReader)?.supportsBedMeshCalibration() == true } catch (e: Exception) { return ControlResult.NotSent("${plainError(e)} Nothing was sent.") }
    if (!can) return ControlResult.NotSent("This printer is not set up to measure its bed. Nothing was sent.")
    val now = try { service.snapshot() } catch (e: Exception) { return ControlResult.NotSent("${plainError(e)} Nothing was sent.") }
    idleJudgement(now.ready, now.state, "The bed is measured")?.let { return ControlResult.NotSent("${(it as Judged.No).sentence} Nothing was sent.") }
    return sendOnce(service, "Measure the bed", "BED_MESH_CALIBRATE", long = true)
}

// ---- Toolhead ----

/** The toolhead's number as the printer's own screen counts it, from one. */
fun toolNumber(tool: String): Int = ToolControls.toolIndex(tool) + 1

fun judgeTool(status: ToolStatus, tool: String): Judged {
    idleJudgement(status.ready, status.printState, "The toolhead is changed")?.let { return it }
    // The carried tool rule (ToolControls) is stricter than IDLE_STATES: it does not change toolheads on a printer that
    // reports an error. Judged here with the same states, so that what is offered is what can be sent.
    if (status.printState !in ToolControls.idleStates) return Judged.No("The printer reports an error. Clear it on the printer first.")
    if (tool !in status.tools || !ToolControls.validTool(tool)) return Judged.No("The printer does not report that toolhead.")
    if (tool == status.activeTool) return Judged.No("Toolhead ${toolNumber(tool)} is already in use.")
    return Judged.Allowed
}

fun runTool(service: PrinterService, tool: String): ControlResult {
    val status = try { service.toolStatus() } catch (e: Exception) { return ControlResult.NotSent("${plainError(e)} Nothing was sent.") }
    (judgeTool(status, tool) as? Judged.No)?.let { return ControlResult.NotSent("${it.sentence} Nothing was sent.") }
    val command = try { ToolControls.prepare(ToolRequest(tool), status) } catch (e: IllegalArgumentException) { return ControlResult.NotSent("${e.message} Nothing was sent.") }
    return sendOnce(service, "Change to toolhead ${toolNumber(tool)}", command.arguments.getValue("script"), long = true)
}

// ---- Lights ----

/** The brightness steps offered, in percent. */
val LIGHT_STEPS = listOf(0, 25, 50, 75, 100)

data class LightView(val name: String, val status: LedStatus?)

fun readLights(service: PrinterService): List<LightView> =
    service.leds().map { name -> LightView(name, try { service.ledStatus(name) } catch (e: Exception) { null }) }

fun lightPercent(status: LedStatus?): Int? = status?.brightness?.let { Math.round(it * 100).toInt() }

/** Lights at any print state, no question; the printer must be ready and say how bright the light is now. */
fun runLight(service: PrinterService, name: String, percent: Int): ControlResult {
    if (percent !in LIGHT_STEPS) return ControlResult.NotSent("That brightness is not one this app offers. Nothing was sent.")
    val status = try { service.ledStatus(name) } catch (e: Exception) { return ControlResult.NotSent("${plainError(e)} Nothing was sent.") }
    val command = try { LedControls.prepare(LedRequest(name, percent.toString()), status) } catch (e: IllegalArgumentException) {
        return ControlResult.NotSent("${e.message} Nothing was sent.") }
    return sendOnce(service, "${lightName(name)} ${if (percent == 0) "off" else "to $percent%"}", command.arguments.getValue("script"))
}

/** A light's name as a person reads it: "cavity_led" is "Cavity light". */
fun lightName(name: String): String =
    name.removeSuffix("_led").removeSuffix("_light").replace('_', ' ').trim().replaceFirstChar { it.uppercase() }.ifBlank { name } + " light"

// ---- What is loaded in each toolhead (U1) ----

/** One toolhead's filament as the printer reports it: colour (0xAARRGGBB, or null), material, and whether it is loaded. */
data class LoadedFilament(val color: Long?, val material: String, val loaded: Boolean?)

/**
 * The U1's report of its four filaments (print_task_config), by toolhead, for the toolhead tiles. Reading only; a part
 * the printer leaves out is null or empty, never made up.
 */
fun loadedFilaments(status: org.json.JSONObject?): List<LoadedFilament> {
    val cfg = status?.optJSONObject("print_task_config") ?: return emptyList()
    val colours = cfg.optJSONArray("filament_color_rgba"); val types = cfg.optJSONArray("filament_type"); val exist = cfg.optJSONArray("filament_exist")
    val n = listOfNotNull(colours?.length(), types?.length(), exist?.length()).maxOrNull() ?: 0
    return (0 until minOf(n, 32)).map { i ->
        val rgba = colours?.optString(i, "")?.takeIf { Regex("[0-9A-Fa-f]{8}").matches(it) }
        val argb = rgba?.let { (it.substring(6, 8) + it.substring(0, 6)).toLong(16) }
        LoadedFilament(argb, types?.optString(i, "")?.take(16)?.filter { c -> !c.isISOControl() } ?: "", exist?.opt(i) as? Boolean)
    }
}
