package com.nozzleitall.companion

import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import net.jamesjennison.klippercompanion.ApiFailure
import net.jamesjennison.klippercompanion.PrinterSnapshot

/** What was last heard from one printer. [error] set means the last read failed and nothing in [snapshot] is current. */
data class Reading(val snapshot: PrinterSnapshot? = null, val error: String? = null)

enum class Tone { QUIET, ACTIVE, PROBLEM }

/** What a tile shows, in words. Nothing here is shown as live unless the last read succeeded. */
data class TileView(val state: String, val tone: Tone, val detail: String, val filename: String? = null, val percent: Int? = null,
                    val nozzle: String? = null, val bed: String? = null)

fun tileOf(reading: Reading?): TileView {
    if (reading == null) return TileView("Connecting", Tone.QUIET, "Waiting for the printer's first answer.")
    if (reading.error != null) return TileView("No answer", Tone.PROBLEM, reading.error)
    val s = reading.snapshot ?: return TileView("Connecting", Tone.QUIET, "Waiting for the printer's first answer.")
    if (!s.ready) return TileView("Not ready", Tone.PROBLEM, "The printer's firmware reports: ${s.state.ifBlank { "nothing" }}.")
    fun degrees(v: Double?) = v?.takeIf { it.isFinite() }?.let { String.format(Locale.ROOT, "%.0f °C", it) }
    val file = s.activeFilename.substringAfterLast('/').takeIf { it.isNotBlank() }
    val percent = if (file != null) (s.activeProgress * 100).toInt() else null
    val (state, tone) = when (s.state) {
        "printing" -> "Printing" to Tone.ACTIVE
        "paused" -> "Paused" to Tone.ACTIVE
        "standby", "complete", "cancelled" -> "Idle" to Tone.QUIET
        "error" -> "Error" to Tone.PROBLEM
        else -> "State not recognised" to Tone.PROBLEM
    }
    val detail = when (s.state) {
        "printing", "paused" -> file ?: "The printer does not name the file."
        "standby" -> "Nothing is printing."
        "complete" -> "The last print finished."
        "cancelled" -> "The last print was cancelled."
        "error" -> "The printer reports an error."
        else -> "The printer reports: ${s.state.ifBlank { "nothing" }}."
    }
    return TileView(state, tone, detail, file, percent, degrees(s.nozzle), degrees(s.bed))
}

/** Turns what was typed into a printer address the clients accept: a bare host gets http:// in front. */
fun normalAddress(typed: String): String {
    val t = typed.trim()
    return if (t.isEmpty() || t.startsWith("http://", true) || t.startsWith("https://", true)) t else "http://$t"
}

/** A failed read or command, as a sentence for the person. The printer clients' own failures already are sentences. */
fun plainError(e: Throwable): String = when (e) {
    is ApiFailure -> e.message?.trim()?.let { if (it.endsWith(".") || it.endsWith("!") || it.endsWith("?")) it else "$it." } ?: "The printer gave an answer that could not be understood."
    is SocketTimeoutException -> "The printer did not answer in time."
    is java.io.InterruptedIOException -> "The printer did not answer in time."
    is ConnectException, is NoRouteToHostException -> "The printer could not be reached at its address. Is this phone on the same network?"
    is UnknownHostException -> "The printer's name could not be found on this network."
    is IllegalArgumentException -> e.message ?: "The printer's address cannot be used."
    is java.io.IOException -> "The connection to the printer was lost."
    else -> "The printer could not be read (${e.javaClass.simpleName})."
}
