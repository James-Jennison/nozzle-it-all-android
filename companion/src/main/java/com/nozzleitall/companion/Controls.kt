package com.nozzleitall.companion

import net.jamesjennison.klippercompanion.PrinterCommand
import net.jamesjennison.klippercompanion.PrinterService
import net.jamesjennison.klippercompanion.PrinterSnapshot

/**
 * Pause, resume, stop and emergency stop, under the start-safety contract (report/COMPANION_C0_START_AND_JOB_CONTRACT.md):
 * R13 resume is guarded as a start is: sent only when the printer itself says it is paused on the very print the button
 *     was shown for, sent once, never repeated. Until the phone keeps job records (phase C2) "the very print" is told by
 *     the printer's file name together with its count of seconds printed, which stands still while a print is paused: a
 *     later print of a file with the same name has another count. A print whose count the printer does not give is
 *     never resumed from here.
 * R14 pause and stop stay light, and nothing stands in the way of a stop.
 * A reply that does not come back leaves the outcome unknown: the printer is read and what it shows is reported. Nothing
 * here ever sends a command a second time.
 */
enum class Control(val label: String, val path: String) {
    PAUSE("Pause", "printer/print/pause"),
    RESUME("Resume", "printer/print/resume"),
    STOP("Stop print", "printer/print/cancel"),
    EMERGENCY_STOP("Emergency stop", "printer/emergency_stop")
}

sealed interface ControlResult {
    val sentence: String
    /** The printer acknowledged the command. */
    data class Done(override val sentence: String) : ControlResult
    /** Nothing was sent. */
    data class NotSent(override val sentence: String) : ControlResult
    /**
     * It was sent once and the printer answered with an error instead of an acceptance. That is usually a refusal, but an
     * error answer does not prove the printer did nothing, so it is never worded as "nothing happened".
     */
    data class ErrorAnswer(override val sentence: String) : ControlResult
    /** It was sent once and no reply came back. */
    data class Unknown(override val sentence: String) : ControlResult
}

/**
 * The controls a reading allows to be shown. An emergency stop is always offered (R14), whether or not the printer has
 * been heard from: it is sent without a reading being taken first.
 */
fun offeredControls(reading: Reading?): List<Control> {
    val s = reading?.snapshot?.takeIf { reading.error == null } ?: return listOf(Control.EMERGENCY_STOP)
    if (!s.ready) return listOf(Control.EMERGENCY_STOP)
    return when (s.state) {
        "printing" -> listOf(Control.PAUSE, Control.STOP, Control.EMERGENCY_STOP)
        "paused" -> listOf(Control.RESUME, Control.STOP, Control.EMERGENCY_STOP)
        else -> listOf(Control.EMERGENCY_STOP)
    }
}

private fun describe(s: PrinterSnapshot): String = when {
    !s.ready -> "not ready (${s.state})"
    s.state == "printing" || s.state == "paused" -> "${s.state}, ${s.activeFilename.substringAfterLast('/').ifBlank { "file not named" }}"
    else -> s.state
}

/**
 * Seconds the printed-time count may differ between the reading a Resume button was shown for and the one taken at the
 * press. Klipper's count leaves out paused time, so for one paused print the two are the same number; the allowance is
 * for rounding only. A firmware whose count moves while paused gets a refusal here, never a wrong Resume. Not yet read
 * on a real paused print.
 */
const val SAME_PRINT_SECONDS = 0.5

/** Whether [now] is the paused print that [shown] was. Anything that cannot be told is "no". */
fun samePausedPrint(shown: PrinterSnapshot?, now: PrinterSnapshot): Boolean {
    if (shown == null || !shown.ready || !now.ready || shown.state != "paused" || now.state != "paused") return false
    if (shown.filename.isBlank() || shown.filename != now.filename) return false
    val a = shown.printDuration?.takeIf { it.isFinite() } ?: return false
    val b = now.printDuration?.takeIf { it.isFinite() } ?: return false
    return kotlin.math.abs(a - b) <= SAME_PRINT_SECONDS
}

/**
 * Runs one control, blocking. [shown] is the reading the button was shown for; resume is refused when the printer is
 * no longer paused on exactly that print.
 */
fun runControl(service: PrinterService, control: Control, shown: PrinterSnapshot?): ControlResult {
    if (control != Control.EMERGENCY_STOP) {
        // Pause, resume and stop are judged against a reading taken now, not the one on screen.
        val fresh = try { service.snapshot() } catch (e: Exception) {
            return ControlResult.NotSent("${plainError(e)} Nothing was sent.")
        }
        val allowed = when (control) {
            Control.PAUSE -> fresh.ready && fresh.state == "printing"
            Control.STOP -> fresh.ready && fresh.state in setOf("printing", "paused")
            Control.RESUME -> samePausedPrint(shown, fresh)
            Control.EMERGENCY_STOP -> true
        }
        if (!allowed) return ControlResult.NotSent(
            if (control == Control.RESUME && fresh.ready && fresh.state == "paused")
                "The printer is paused, but it could not be shown to be the same print as the one on screen, so Resume was not sent. Look at the printer's screen again and press Resume there or here."
            else "The printer is now ${describe(fresh)}, so ${control.label} was not sent.")
    }
    try {
        service.command(PrinterCommand(control.label, control.path))
        return ControlResult.Done(when (control) {
            Control.PAUSE -> "The printer accepted Pause."
            Control.RESUME -> "The printer accepted Resume."
            Control.STOP -> "The printer accepted Stop."
            Control.EMERGENCY_STOP -> "The printer accepted the emergency stop. It needs a firmware restart before it can be used again."
        })
    } catch (e: net.jamesjennison.klippercompanion.ApiFailure) {
        // The printer answered, and the answer was not an acceptance.
        val now = try { "The printer now shows: ${describe(service.snapshot())}." } catch (e2: Exception) { "The printer cannot be read at the moment." }
        return ControlResult.ErrorAnswer("The printer answered ${control.label} with an error, not an acceptance: ${plainError(e)} It was sent once and not sent again. Whether the printer acted on it is told by what it shows. $now")
    } catch (e: Exception) {
        val now = try { "The printer now shows: ${describe(service.snapshot())}." } catch (e2: Exception) { "The printer cannot be read at the moment." }
        return ControlResult.Unknown("${control.label} was sent once and no reply came back (${plainError(e)}) It was not sent again. $now")
    }
}
