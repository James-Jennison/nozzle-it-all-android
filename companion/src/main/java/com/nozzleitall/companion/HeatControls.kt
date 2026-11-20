package com.nozzleitall.companion

import kotlin.math.ceil
import kotlin.math.floor
import net.jamesjennison.klippercompanion.ApiFailure
import net.jamesjennison.klippercompanion.HeaterControls
import net.jamesjennison.klippercompanion.HeaterStatus
import net.jamesjennison.klippercompanion.PrinterCommand
import net.jamesjennison.klippercompanion.PrinterService
import net.jamesjennison.klippercompanion.PrinterSnapshot

/**
 * The temperature controls, judged as NIA Desktop judges them (U1Controls::judge in the desktop's source):
 * - a heater may be set while a print runs or is paused, after one question that names the print it changes;
 * - on an idle printer, setting a temperature above zero takes one question, switching a heater off takes none;
 * - "heaters off" is not offered during a print: it would end the print without saying so, and Stop is the control
 *   for that.
 * Kept from the printer clients' own rules: only the nozzle of the toolhead in use is set; the temperature is zero or
 * within the limits the printer itself reports; and nothing is sent to a printer that has changed what the standard
 * heater command does. Each command is sent once and never again by the app, as the other controls are.
 */
enum class HeatAction(val label: String) { SET_NOZZLE("Set nozzle"), SET_BED("Set bed"), HEATERS_OFF("Heaters off") }

/** How much is asked before a control is sent. */
enum class HeatRisk { LIGHT, CONFIRM, CONFIRM_DURING_PRINT }

/** What the printer says about its heaters, read in one go. [nozzle] is the toolhead in use. A heater it does not report is null. */
data class HeatFacts(val ready: Boolean, val printState: String, val nozzle: HeaterStatus?, val bed: HeaterStatus?) {
    val inPrint: Boolean get() = printState == "printing" || printState == "paused"
    fun of(action: HeatAction): HeaterStatus? = when (action) { HeatAction.SET_NOZZLE -> nozzle; HeatAction.SET_BED -> bed; HeatAction.HEATERS_OFF -> null }
}

sealed interface HeatJudgement {
    data class Allowed(val risk: HeatRisk) : HeatJudgement
    /** Not sent, and why, in words for the person. */
    data class No(val sentence: String) : HeatJudgement
}

/** The whole degrees a heater may be set to, besides 0 for off; null when the printer does not report usable limits. */
fun heatRange(status: HeaterStatus): IntRange? {
    val min = status.minimum; val max = status.maximum
    if (min == null || max == null || !min.isFinite() || !max.isFinite() || min >= max || max !in 1.0..500.0) return null
    val low = maxOf(1, ceil(min).toInt()); val high = floor(max).toInt()
    return if (low <= high) low..high else null
}

/** Whether [action] may be sent to a printer in this state, and how much to ask first. [target] is in whole degrees; 0 is off. */
fun judgeHeat(action: HeatAction, facts: HeatFacts, target: Int = 0): HeatJudgement {
    if (!facts.ready) return HeatJudgement.No("The printer says it is not ready.")
    if (action == HeatAction.HEATERS_OFF)
        return if (facts.inPrint) HeatJudgement.No("Not while a print is running or paused: it would end the print without saying so. Use Stop print.")
        else HeatJudgement.Allowed(HeatRisk.LIGHT)
    val heater = facts.of(action)
    if (heater == null || heater.temperature == null)
        return HeatJudgement.No(if (action == HeatAction.SET_BED) "This printer reports no heated bed." else "The printer does not say which nozzle is in use.")
    if (action == HeatAction.SET_NOZZLE && heater.heater != heater.activeTool) return HeatJudgement.No("The nozzle in use has changed. Look again.")
    if (!heater.standardCommand) return HeatJudgement.No("This printer has changed what the standard heater command does, so it is not sent from here.")
    val range = heatRange(heater) ?: return HeatJudgement.No("The printer does not report this heater's limits.")
    if (target != 0 && target !in range) return HeatJudgement.No("Enter 0 to switch it off, or a temperature from ${range.first} to ${range.last} °C.")
    return HeatJudgement.Allowed(if (facts.inPrint) HeatRisk.CONFIRM_DURING_PRINT else if (target > 0) HeatRisk.CONFIRM else HeatRisk.LIGHT)
}

/** The one line sent for an allowed action. The heater's name comes from the printer's own report and is checked again here. */
fun heatScript(action: HeatAction, facts: HeatFacts, target: Int): String = when (action) {
    HeatAction.HEATERS_OFF -> "TURN_OFF_HEATERS"
    else -> {
        val name = facts.of(action)!!.heater
        require(HeaterControls.validHeater(name)) { "not a heater: $name" }
        "SET_HEATER_TEMPERATURE HEATER=$name TARGET=$target"
    }
}

/** Reads the heaters. Blocking; several questions to the printer, none of which changes anything. */
fun readHeat(service: PrinterService): HeatFacts {
    val first = service.heaterStatus("extruder")
    val active = first.activeTool
    val nozzle = when {
        active == first.heater -> first
        HeaterControls.validHeater(active) && active != "heater_bed" -> try { service.heaterStatus(active) } catch (e: ApiFailure) { null }
        else -> null
    }
    val bed = try { service.heaterStatus("heater_bed").takeIf { it.temperature != null } } catch (e: ApiFailure) { null } catch (e: org.json.JSONException) { null }
    return HeatFacts(first.ready, first.printState, nozzle, bed)
}

/**
 * Whether [now] is still the print that [shown] was when the person was asked. The file's name alone is not enough: the
 * same file can be printed again. The printer's count of seconds printed only goes up within one print and starts again
 * with the next, so a count that has gone down is another print. A printer that gives no count on either reading cannot
 * be shown to be on the same print, and that is a "no": as with Resume, a control that changes a print is not sent on
 * the strength of a name. The allowance is for rounding; Klipper's count stands still while a print is paused.
 */
fun samePrintStill(shown: PrinterSnapshot?, now: PrinterSnapshot): Boolean {
    if (shown == null || shown.filename.isBlank() || shown.filename != now.filename) return false
    val before = shown.printDuration?.takeIf { it.isFinite() }; val after = now.printDuration?.takeIf { it.isFinite() }
    return before != null && after != null && after >= before - SAME_PRINT_SECONDS
}

/**
 * Runs one temperature control, blocking. It is judged against a reading taken now, not the one on screen, and the
 * printer's state is read once more just before the command, so that the question that was asked is the question
 * that applies: during a print it is sent only if the printer is still on [shown], the print the question named; and
 * what was allowed on an idle printer is not sent into a print that has begun since.
 */
fun runHeat(service: PrinterService, action: HeatAction, target: Int, shown: PrinterSnapshot?): ControlResult {
    val facts = try { readHeat(service) } catch (e: Exception) { return ControlResult.NotSent("${plainError(e)} Nothing was sent.") }
    val judged = when (val j = judgeHeat(action, facts, target)) {
        is HeatJudgement.No -> return ControlResult.NotSent("${j.sentence} Nothing was sent.")
        is HeatJudgement.Allowed -> j
    }
    val now = try { service.snapshot() } catch (e: Exception) { return ControlResult.NotSent("${plainError(e)} Nothing was sent.") }
    val printingNow = now.state == "printing" || now.state == "paused"
    if (judged.risk == HeatRisk.CONFIRM_DURING_PRINT) {
        if (!printingNow || !samePrintStill(shown?.takeIf { it.state == "printing" || it.state == "paused" }, now))
            return ControlResult.NotSent("The printer is no longer on the print you were asked about, so nothing was sent. Look again.")
    } else if (printingNow) return ControlResult.NotSent("A print has begun on the printer since, so nothing was sent. Look again.")
    // The heaters are read again last, so that what is sent goes to the nozzle in use now. A printer with several
    // toolheads changes the one in use during a print, and the reading above is older by the question just asked.
    val fresh = try { readHeat(service) } catch (e: Exception) { return ControlResult.NotSent("${plainError(e)} Nothing was sent.") }
    when (val again = judgeHeat(action, fresh, target)) {
        is HeatJudgement.No -> return ControlResult.NotSent("${again.sentence} Nothing was sent.")
        is HeatJudgement.Allowed -> if (again.risk != judged.risk || heatScript(action, fresh, target) != heatScript(action, facts, target))
            return ControlResult.NotSent("The nozzle in use changed while this was being checked, so nothing was sent. Look again.")
    }
    val what = when (action) {
        HeatAction.HEATERS_OFF -> "Heaters off"
        HeatAction.SET_NOZZLE -> if (target == 0) "Nozzle off" else "Nozzle to $target °C"
        HeatAction.SET_BED -> if (target == 0) "Bed off" else "Bed to $target °C"
    }
    try {
        service.command(PrinterCommand(what, "printer/gcode/script", mapOf("script" to heatScript(action, fresh, target))))
        return ControlResult.Done("The printer accepted: $what.")
    } catch (e: ApiFailure) {
        return ControlResult.ErrorAnswer("The printer answered \"$what\" with an error, not an acceptance: ${plainError(e)} It was sent once and not sent again. The temperatures on screen show what the printer did.")
    } catch (e: Exception) {
        return ControlResult.Unknown("\"$what\" was sent once and no reply came back (${plainError(e)}) It was not sent again. The temperatures on screen show what the printer did.")
    }
}
