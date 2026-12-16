package com.nozzleitall.companion

import com.nozzleitall.companion.jobs.Blocker
import com.nozzleitall.companion.jobs.GcodeFacts
import com.nozzleitall.companion.jobs.SendThread
import com.nozzleitall.companion.jobs.U1_STATUS_QUERY
import com.nozzleitall.companion.jobs.U1_TOOLHEADS
import com.nozzleitall.companion.jobs.readGcodeFacts
import com.nozzleitall.companion.jobs.u1StartBlocker
import com.nozzleitall.companion.jobs.u1StatusOf
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONObject

/**
 * Choosing a file that is already on the printer and getting it ready to start: the list is read, the chosen file is
 * fetched into the app's own storage, read, and checked against the printer as it is now. Everything here reads. The
 * start itself is the send service's, and only it sends.
 */
data class PrinterFile(val name: String, val bytes: Long, val modifiedSeconds: Double)

/** A file larger than this is not fetched to the phone. */
const val MAX_FETCH_BYTES = 768L * 1024 * 1024
const val MAX_LISTED = 500

/** The printer's own list of G-code files, newest first, all of them: the screen shows the newest [MAX_LISTED] and says so. Names that are not plain, and anything that is not G-code, are left out. */
fun parsePrinterFiles(answer: String): List<PrinterFile>? {
    val list = try { JSONObject(answer).opt("result") as? JSONArray } catch (e: Exception) { null } ?: return null
    val files = ArrayList<PrinterFile>()
    for (i in 0 until list.length()) {
        val o = list.opt(i) as? JSONObject ?: continue
        val name = o.opt("path") as? String ?: continue
        val bytes = (o.opt("size") as? Number)?.toLong() ?: continue
        val modified = (o.opt("modified") as? Number)?.toDouble()?.takeIf { it.isFinite() } ?: 0.0
        if (!plainFileName(name) || !name.lowercase().endsWith(".gcode") || bytes <= 0) continue
        files += PrinterFile(name, bytes, modified)
    }
    return files.sortedWith(compareByDescending<PrinterFile> { it.modifiedSeconds }.thenBy { it.name })
}

/** A name this app will ask the printer for: no control or invisible characters, no climbing, not hidden, not over-long. */
fun plainFileName(name: String): Boolean =
    name.isNotEmpty() && name.length <= 300 && name.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() || it == '\\' } &&
        name.split('/').all { it.isNotEmpty() && it != "." && it != ".." && !it.startsWith(".") && it == it.trim() }

fun sizeWords(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> "%.1f GB".format(java.util.Locale.ENGLISH, bytes / (1024.0 * 1024 * 1024))
    bytes >= 1024 * 1024 -> "%.1f MB".format(java.util.Locale.ENGLISH, bytes / (1024.0 * 1024))
    bytes >= 1024 -> "${bytes / 1024} KB"
    else -> "$bytes bytes"
}

/**
 * Which of the file's filaments the print uses, from the slicer's own lines "; filament used [g] = a,b,c" and
 * "; filament used [mm] = a,b,c". Null, meaning "not known", when the file has neither line or when either of them
 * cannot be read plainly: then nothing is assumed unused. A filament counts as used if either line gives it more than
 * nothing (the weight is 0 where no density is set), and a filament that only one of the lines has is counted as used.
 */
fun filamentsUsed(lines: Sequence<String>): List<Boolean>? {
    var grams: List<Double>? = null; var mm: List<Double>? = null; var unreadable = false
    for (raw in lines) {
        val line = raw.trim()
        if (!line.startsWith("; filament used [", ignoreCase = true)) continue
        val unit = line.substringAfter('[').substringBefore(']').lowercase(); if (unit != "g" && unit != "mm") continue
        val values = line.substringAfter('=', "").split(',').map { it.trim().toDoubleOrNull()?.takeIf { v -> v.isFinite() && v >= 0 } }
        if (values.isEmpty() || values.any { it == null }) { unreadable = true; continue }
        if (unit == "g") grams = values.map { it!! } else mm = values.map { it!! }
    }
    if (unreadable || (grams == null && mm == null)) return null
    val a = grams ?: emptyList(); val b = mm ?: emptyList()
    return List(maxOf(a.size, b.size)) { i ->
        val inBoth = (grams == null || i < a.size) && (mm == null || i < b.size)
        !inBoth || (i < a.size && a[i] > 0) || (i < b.size && b[i] > 0)
    }
}

/**
 * The first offer of which toolhead prints each filament: filament N on toolhead N. A filament the file does not use
 * is -1. A used filament beyond the printer's toolheads has no offer (null) and must be chosen by the person.
 * With [used] unknown, every filament the file was sliced for is taken to be used; so is a filament the file was
 * sliced for that the "used" lines do not reach.
 */
fun offeredToolheads(used: List<Boolean>?, slicedFor: Int): List<Int?> {
    val count = maxOf(used?.size ?: 0, slicedFor)
    return List(count) { i -> val u = used == null || i >= used.size || used[i]; if (!u) -1 else if (i < U1_TOOLHEADS) i else null }
}

/** What was learned about a fetched file. */
/** [sha256] is of the bytes that were read: the send is told it, and refuses any other bytes. */
class PickedFile(val file: File, val name: String, val facts: GcodeFacts, val used: List<Boolean>?, val sha256: String)

fun readPicked(file: File, name: String): PickedFile {
    val facts = file.inputStream().use { readGcodeFacts(it) }
    val used = file.bufferedReader(Charsets.ISO_8859_1).useLines { filamentsUsed(it) }
    val digest = com.nozzleitall.companion.jobs.sha256Hex(file) ?: throw IOException("The fetched file could not be read.")
    return PickedFile(file, name, facts, used, digest)
}

/** Reads from one printer, each call one request that changes nothing on it. */
class PrinterFiles(address: String, private val apiKey: String = "", private val connectMillis: Int = 8_000, private val readMillis: Int = 30_000) {
    private val base = address.trimEnd('/').let { if (it.contains("://")) it else "http://$it" }

    private fun open(path: String): HttpURLConnection {
        check(!SendThread.isScreenThread()) { "A printer is not read on the thread that draws the screen." }
        val http = URL(base + path).openConnection() as HttpURLConnection
        http.requestMethod = "GET"; http.instanceFollowRedirects = false; http.connectTimeout = connectMillis; http.readTimeout = readMillis
        if (apiKey.isNotEmpty()) http.setRequestProperty("X-Api-Key", apiKey)
        return http
    }

    private fun text(path: String, most: Int): String {
        val http = open(path)
        try {
            if (http.responseCode != 200) throw IOException("The printer answered ${http.responseCode}.")
            val out = java.io.ByteArrayOutputStream()
            http.inputStream.use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) { val n = input.read(buffer); if (n < 0) break; out.write(buffer, 0, n); if (out.size() > most) throw IOException("The printer's answer was too long to read.") }
            }
            return String(out.toByteArray(), Charsets.UTF_8)
        } finally { http.disconnect() }
    }

    fun list(): List<PrinterFile> = parsePrinterFiles(text("/server/files/list?root=gcodes", 4 * 1024 * 1024)) ?: throw IOException("The printer's list of files could not be read.")

    /** The printer's state as the start check reads it; null when it gave none. */
    fun status(): JSONObject? = try { u1StatusOf(text(U1_STATUS_QUERY, 1024 * 1024)) } catch (e: IOException) { null }

    /**
     * Fetches [wanted] into [into], which must be in the app's own storage. Written beside it first and moved into
     * place only when every byte the list promised has arrived, so a part of a file is never left under its name.
     * [stopped] is asked between pieces: once it says yes nothing more is written and nothing is left behind.
     */
    fun fetch(wanted: PrinterFile, into: File, stopped: () -> Boolean = { false }, progress: (Long) -> Unit = {}) {
        if (!plainFileName(wanted.name)) throw IOException("That file's name is not one this app asks for.")
        if (wanted.bytes > MAX_FETCH_BYTES) throw IOException("That file is ${sizeWords(wanted.bytes)}, which is more than this phone fetches (${sizeWords(MAX_FETCH_BYTES)}).")
        val path = "/server/files/gcodes/" + wanted.name.split('/').joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
        val part = File(into.parentFile, into.name + ".part")
        val http = open(path)
        try {
            if (http.responseCode != 200) throw IOException("The printer answered ${http.responseCode} for that file.")
            // The printer says how long its answer is: if that is not the size it listed, the file has changed since.
            val announced = http.getHeaderFieldLong("Content-Length", -1)
            if (announced >= 0 && announced != wanted.bytes) throw IOException("The file on the printer is not the size it was listed with. It may have changed; read the list again.")
            var got = 0L
            http.inputStream.use { input -> part.outputStream().use { out ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    if (stopped() || Thread.currentThread().isInterrupted) throw IOException("Stopped.")
                    val n = input.read(buffer); if (n < 0) break
                    got += n; if (got > wanted.bytes) throw IOException("The printer sent more than the file's listed size. It may have changed; look again.")
                    out.write(buffer, 0, n); progress(got)
                }
                out.fd.sync()
            } }
            if (got != wanted.bytes) throw IOException("Only ${sizeWords(got)} of ${sizeWords(wanted.bytes)} arrived.")
            if (stopped()) throw IOException("Stopped.")
            if (!part.renameTo(into)) throw IOException("The file could not be kept on this phone.")
        } finally { http.disconnect(); part.delete() }
    }
}

/** The check the send itself makes, made early so the person sees a refusal before pressing anything. Reads only. */
fun earlyBlocker(picked: PickedFile, status: JSONObject?, toolheads: List<Int>): Blocker = u1StartBlocker(picked.facts, status, toolheads, true)

/** The largest file taken from the phone for upload: larger than any print file seen so far (the biggest about 300 MB). */
const val UPLOAD_MAX_BYTES = 2L * 1024 * 1024 * 1024

/** The picker's name for a file, without any folder part a document provider might give. */
fun uploadName(display: String): String = display.substringAfterLast('/').substringAfterLast('\\').trim()

/** Why a file of this name is not taken for upload, or null. Only G-code goes on the printer. */
fun uploadNameRefusal(name: String): String? = when {
    name.isEmpty() -> "The file has no name this app can read."
    name.length > 200 -> "The file's name is too long."
    !(name.endsWith(".gcode", ignoreCase = true) || name.endsWith(".gco", ignoreCase = true)) -> "Only G-code files (.gcode) are uploaded. This app does not slice."
    name.any { it.isISOControl() } -> "The file's name has characters this app does not send."
    else -> null
}

/** A problem with a file on this phone, said as it is (not as a lost connection to the printer). */
class PhoneFileProblem(message: String) : IOException(message)

/** Copies at most [limit] bytes; a longer stream is refused, not cut short, and nothing past the limit is written. [stopped] ends it early. */
fun copyAtMost(input: java.io.InputStream, output: java.io.OutputStream, limit: Long, stopped: () -> Boolean = { false }) {
    val buffer = ByteArray(256 * 1024); var total = 0L
    while (true) {
        if (stopped()) throw PhoneFileProblem("Stopped.")
        val n = input.read(buffer); if (n < 0) break
        if (total + n > limit) throw PhoneFileProblem("The file is larger than this app uploads.")
        total += n; output.write(buffer, 0, n)
    }
}
