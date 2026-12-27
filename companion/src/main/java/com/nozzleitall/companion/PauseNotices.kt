package com.nozzleitall.companion

import net.jamesjennison.klippercompanion.PauseReason
import net.jamesjennison.klippercompanion.PrinterKind
import net.jamesjennison.klippercompanion.PrinterSnapshot

/*
 * Why a printer paused a print (PLAN G2-a): the words, and telling each pause once. It only reads; nothing here sends a
 * printer anything.
 */

private const val DEFECT_DETECTION = 532

/** The printer kinds here that are known to have more than one toolhead. */
fun multiTool(kind: PrinterKind): Boolean = kind == PrinterKind.SNAPMAKER_U1 || kind == PrinterKind.SNAPMAKER_U1_PAXX

/** The reason as a sentence, in the desktop's words. [state] is the printer's print state, "paused" or "error". */
fun pauseReasonText(reason: PauseReason, state: String): String {
    val who = if (reason.id == DEFECT_DETECTION) "The printer's defect detection" else "The printer"
    val did = if (state == "error") "stopped this print with an error" else "paused this print"
    return "$who $did: ${reason.message}"
}

/**
 * The sentence, then the layer and the toolhead where the printer gives them; null without a reason. The toolhead is
 * named on a printer known to have several ([multiTool]), or when the active one is not the first.
 */
fun pauseBlockText(snapshot: PrinterSnapshot, multiTool: Boolean): String? {
    val reason = snapshot.pauseReason ?: return null
    val lines = mutableListOf(pauseReasonText(reason, snapshot.state))
    val layer = snapshot.currentLayer; val total = snapshot.totalLayers
    if (layer != null && total != null) lines += "Layer $layer of $total."
    val extruder = snapshot.activeExtruder
    if (extruder.startsWith("extruder") && (multiTool || extruder != "extruder")) {
        val number = extruder.removePrefix("extruder").let { if (it.isEmpty()) 0 else it.toIntOrNull() }
        if (number != null) lines += "Active toolhead: T${number + 1}."
    }
    return lines.joinToString("\n")
}

/**
 * The desktop's rule (NIANotices::PauseEvents). A pause is told once: a repeated reading, or a reason that changes
 * during the same pause, is the same event; a resume and then a pause is a new one; so is another file.
 */
class PauseEvents {
    private data class Told(val file: String, val atMs: Long)
    private val told = HashMap<String, Told>()

    /** One reading of [printer]: whether it is stopped (paused, or ended with an error). True when this pause is to be told now. */
    @Synchronized
    fun saw(printer: String, stopped: Boolean, file: String, reason: String, nowMs: Long): Boolean {
        if (printer.isEmpty()) return false
        val before = told[printer]
        if (!stopped) {
            if (before != null && nowMs - before.atMs >= SETTLE_MS) told.remove(printer)
            return false
        }
        if (reason.isEmpty() || before?.file == file) return false
        told[printer] = Told(file, nowMs)
        return true
    }

    companion object {
        /** A reading that says "not stopped" this soon after a pause was told is an older answer arriving late. */
        const val SETTLE_MS = 2000L
    }
}

/**
 * What the monitor posts for one reading. [isReason]: [notice] says why the printer stopped. [isPlainPause]: it is the
 * ordinary "is paused" notice. [resumed]: the print is no longer stopped, so a reason still showing is out of date.
 */
data class Alerting(val notice: Notice?, val isReason: Boolean = false, val isPlainPause: Boolean = false, val resumed: Boolean = false)

/**
 * One notification for a pause: the reason's takes the place of the monitor's own ([plain], from [watchStep]) when the
 * printer gives a reason and the person wants it ([tellReason]). With that off, the ordinary notices are as before.
 */
fun alertStep(events: PauseEvents, printerId: String, name: String, snapshot: PrinterSnapshot?, plain: Notice?,
              tellReason: Boolean, multiTool: Boolean, nowMs: Long): Alerting {
    // A printer that does not answer, or whose firmware is not ready, says nothing about the pause either way.
    if (snapshot == null || !snapshot.ready) return Alerting(plain)
    val stopped = snapshot.state == "paused" || snapshot.state == "error"
    val reason = snapshot.pauseReason
    val new = events.saw(printerId, stopped, snapshot.filename, reason?.message.orEmpty(), nowMs)
    if (tellReason && new) pauseBlockText(snapshot, multiTool)?.let {
        return Alerting(Notice(if (snapshot.state == "error") "$name reports an error" else "$name is paused", it), isReason = true)
    }
    val plainPause = plain != null && snapshot.state == "paused"
    // Already told with its reason: the ordinary "is paused" would be a second notification for the same pause.
    if (tellReason && plainPause && reason != null) return Alerting(null)
    return Alerting(plain, isPlainPause = plainPause, resumed = !stopped)
}

/**
 * What each printer's one alert notification holds, and so what may be posted to it and what is taken down. The posting
 * and the removal of a printer take turns, so that a reading under way cannot put back what removing just took down.
 */
class PauseSlots {
    private enum class Slot { REASON, PLAIN_PAUSE, OTHER }
    private val slot = HashMap<String, Slot>()

    /**
     * One reading's [told]. [removed]: the printer has been removed meanwhile, so nothing about a pause is posted. A
     * print that is no longer stopped takes down either kind of pause notice, so the next pause is a new notification.
     */
    @Synchronized
    fun publish(printer: String, told: Alerting, removed: () -> Boolean, post: (Notice, quiet: Boolean) -> Unit, cancel: () -> Unit) {
        val say = told.notice
        if (say != null) {
            if ((told.isReason || told.isPlainPause) && removed()) return
            // The reason arriving after the plain "is paused" updates it without sounding a second time.
            post(say, told.isReason && slot[printer] == Slot.PLAIN_PAUSE)
            slot[printer] = if (told.isReason) Slot.REASON else if (told.isPlainPause) Slot.PLAIN_PAUSE else Slot.OTHER
        } else if (told.resumed && (slot[printer] == Slot.REASON || slot[printer] == Slot.PLAIN_PAUSE)) { cancel(); slot.remove(printer) }
    }

    /**
     * The printer was removed: a pause notice goes with it. Also when nothing is known of the slot, as a notice posted
     * before the app's process restarted may still be showing. A notice known to be of another kind stays.
     */
    @Synchronized
    fun forget(printer: String, cancel: () -> Unit) {
        if (slot[printer] != Slot.OTHER) { cancel(); slot.remove(printer) }
    }
}

/** A printer's own link, from its whole id: what tells one printer's notification tap apart from another's. */
fun printerLink(printerId: String): String = "nia://printer/" + java.net.URLEncoder.encode(printerId, "UTF-8").replace("+", "%20")
