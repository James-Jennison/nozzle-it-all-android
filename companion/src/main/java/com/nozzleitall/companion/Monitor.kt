package com.nozzleitall.companion

import net.jamesjennison.klippercompanion.PrinterSnapshot

/** What the background monitor last knew of one printer. */
data class Watched(val phase: String, val file: String, val misses: Int = 0, val toldOffline: Boolean = false)

data class Notice(val title: String, val text: String)

/** Readings in a row that must fail, while a print was running, before the person is told the printer stopped answering. */
const val MISSES_BEFORE_OFFLINE = 3

private fun phaseOf(s: PrinterSnapshot): String = if (!s.ready) "not ready" else s.state

/**
 * One step of the monitor for one printer: what to remember next and what, if anything, to tell the person. Nothing is
 * told on the first reading (there is nothing to compare it with), and an outcome is only ever told for the file that
 * was seen printing.
 */
fun watchStep(name: String, before: Watched?, snapshot: PrinterSnapshot?): Pair<Watched?, Notice?> {
    if (snapshot == null) {
        if (before == null) return null to null
        val misses = before.misses + 1
        val active = before.phase == "printing" || before.phase == "paused"
        return if (active && misses >= MISSES_BEFORE_OFFLINE && !before.toldOffline)
            before.copy(misses = misses, toldOffline = true) to Notice("$name stopped answering", "It was ${before.phase} ${before.file.ifBlank { "a print" }} when last heard from. Its state is not known.")
        else before.copy(misses = misses) to null
    }
    val phase = phaseOf(snapshot)
    val file = snapshot.activeFilename.substringAfterLast('/')
    val next = Watched(phase, if (file.isNotBlank()) file else before?.file.orEmpty().takeIf { phase in setOf("complete", "cancelled", "error") }.orEmpty())
    if (before == null) return next to null
    val wasActive = before.phase == "printing" || before.phase == "paused"
    val what = before.file.ifBlank { "The print" }
    val notice = when {
        before.toldOffline && (phase == "printing" || phase == "paused") -> Notice("$name is answering again", "It is $phase ${file.ifBlank { "a print" }}.")
        phase == before.phase -> null
        phase == "printing" && before.phase == "paused" -> null
        phase == "printing" -> Notice("$name started printing", file.ifBlank { "The printer does not name the file." })
        phase == "paused" && before.phase == "printing" -> Notice("$name is paused", what)
        wasActive && phase == "complete" -> Notice("$name finished", what)
        wasActive && phase == "cancelled" -> Notice("$name: print cancelled", what)
        wasActive && phase == "error" -> Notice("$name reports an error", "$what did not finish.")
        wasActive && phase == "not ready" -> Notice("$name is not ready", "Its firmware reports ${snapshot.state}. $what may have stopped.")
        else -> null
    }
    return next to notice
}

/** A print under way, for the notice that stays on the lock screen and in the notification shade while it runs. */
data class PrintProgress(val title: String, val text: String, val percent: Int, val paused: Boolean)

/**
 * The progress to show for one printer, or null when it has no print under way that it names. A printer that is not
 * ready, or printing without saying which file, shows none: a progress bar with nothing known behind it says too much.
 */
fun progressOf(name: String, snapshot: PrinterSnapshot?): PrintProgress? {
    val s = snapshot ?: return null
    if (!s.ready || (s.state != "printing" && s.state != "paused")) return null
    val file = s.activeFilename.substringAfterLast('/').ifBlank { return null }
    val percent = Math.round(s.activeProgress * 100f).coerceIn(0, 100)
    val paused = s.state == "paused"
    return PrintProgress(if (paused) "$name: paused at $percent%" else "$name: $percent% printed", file, percent, paused)
}
