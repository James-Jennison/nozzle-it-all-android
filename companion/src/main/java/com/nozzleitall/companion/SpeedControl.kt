package com.nozzleitall.companion

import net.jamesjennison.klippercompanion.ApiFailure
import net.jamesjennison.klippercompanion.PrinterCommand
import net.jamesjennison.klippercompanion.PrinterService
import net.jamesjennison.klippercompanion.PrinterSnapshot
import net.jamesjennison.klippercompanion.SpeedFlowStatus

/**
 * Print speed during a print. NIA Desktop has no rule for this one, so the rule is the Owner's of 20 November 2026:
 * it may be changed from the phone while a print runs or is paused, from 50 to 150 percent, after one question that
 * names the print. It is not offered on an idle printer, where it would be left standing for the next print without
 * anyone having asked for that. Flow and the fans are not changed from the phone.
 *
 * Kept from the printer clients' own rules: nothing is sent to a printer that has changed what the standard speed
 * command does, or that does not say what its speed is now. Sent once and never again by the app, as every control.
 */
const val SPEED_LOWEST = 50
const val SPEED_HIGHEST = 150

sealed interface SpeedJudgement {
    object Allowed : SpeedJudgement
    /** Not sent, and why, in words for the person. */
    data class No(val sentence: String) : SpeedJudgement
}

/** The printer's speed now, in whole percent, or null when it does not say. */
fun speedPercent(status: SpeedFlowStatus?): Int? = status?.speedFactor?.takeIf { it.isFinite() && it > 0 }?.let { Math.round(it * 100).toInt() }

fun judgeSpeed(status: SpeedFlowStatus, percent: Int): SpeedJudgement = when {
    !status.ready -> SpeedJudgement.No("The printer says it is not ready.")
    status.printState != "printing" && status.printState != "paused" -> SpeedJudgement.No("Print speed is changed only while a print is running or paused.")
    !status.noMacroOverride -> SpeedJudgement.No("This printer has changed what the standard speed command does, so it is not sent from here.")
    speedPercent(status) == null -> SpeedJudgement.No("The printer does not say what its print speed is now.")
    percent !in SPEED_LOWEST..SPEED_HIGHEST -> SpeedJudgement.No("Enter a percentage from $SPEED_LOWEST to $SPEED_HIGHEST.")
    else -> SpeedJudgement.Allowed
}

/**
 * Sets the print speed, blocking. Judged against a reading taken now; sent only if the printer is still on [shown],
 * the print the question named. Between that last reading and the command there is a moment in which the print could
 * end; the printer gives no way to ask and act in one step, so that moment is accepted, and the command is harmless to
 * a printer that has just finished. It sets Klipper's speed factor and nothing else, from the next move planned.
 */
fun runSpeed(service: PrinterService, percent: Int, shown: PrinterSnapshot?): ControlResult {
    val status = try { service.speedFlowStatus() } catch (e: Exception) { return ControlResult.NotSent("${plainError(e)} Nothing was sent.") }
    (judgeSpeed(status, percent) as? SpeedJudgement.No)?.let { return ControlResult.NotSent("${it.sentence} Nothing was sent.") }
    val now = try { service.snapshot() } catch (e: Exception) { return ControlResult.NotSent("${plainError(e)} Nothing was sent.") }
    if ((now.state != "printing" && now.state != "paused") || !samePrintStill(shown?.takeIf { it.state == "printing" || it.state == "paused" }, now))
        return ControlResult.NotSent("The printer is no longer on the print you were asked about, so nothing was sent. Look again.")
    val what = "Print speed to $percent%"
    try {
        service.command(PrinterCommand(what, "printer/gcode/script", mapOf("script" to "M220 S$percent")))
        return ControlResult.Done("The printer accepted: $what.")
    } catch (e: ApiFailure) {
        return ControlResult.ErrorAnswer("The printer answered \"$what\" with an error, not an acceptance: ${plainError(e)} It was sent once and not sent again. The speed on screen shows what the printer did.")
    } catch (e: Exception) {
        return ControlResult.Unknown("\"$what\" was sent once and no reply came back (${plainError(e)}) It was not sent again. The speed on screen shows what the printer did.")
    }
}
