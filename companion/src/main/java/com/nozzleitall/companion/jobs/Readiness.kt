package com.nozzleitall.companion.jobs

import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject

/*
 * The readiness rules for a Snapmaker U1 (start-and-job contract, section 5), written to give the same answer as
 * NIA Desktop's read_gcode_facts() and start_blocker() in U1JobJournal.cpp for the same file and the same printer
 * status. The cases both must pass are data, under src/test/resources/readiness-cases.
 *
 * Not here: a printer fed from lanes (the desktop's afc_start_blocker). The phone does not offer that printer yet.
 */

/** What the prepared G-code says it was sliced for, and which commands it runs. */
data class GcodeFacts(
    val printerModel: String = "",
    /** One per extruder the file was sliced for. */
    val nozzles: List<Double> = emptyList(),
    /** The first word of each line that is not a comment, upper case. */
    val commands: Set<String> = emptySet(),
    /** False when the file ran more different commands than are kept. */
    val commandsComplete: Boolean = true,
    /**
     * False when the file's nozzle line holds anything but plain numbers ("0.4,0.4"). The desktop reads what it can
     * of such a line with the system's own number reader; the phone does not start a file it would have to
     * guess at. Not a desktop fact: the phone's own.
     */
    val nozzlesPlain: Boolean = true,
)

const val MAX_COMMANDS = 4096

/** The names are the desktop's own (Blocker::Kind), so that one set of cases serves both. */
enum class BlockerKind {
    None, WrongModel, PrinterUnreachable, PrinterNotIdle, ToolheadUnknown, ToolheadEmpty, NozzleUnknown, NozzleMismatch,
    ChangerNotReady, LaneUnknown, LaneEmpty, FileNotChecked, RefusedCommand
}

data class Blocker(
    val kind: BlockerKind = BlockerKind.None,
    val detail: String = "",
    /** 0-based, -1 when the refusal is not about one filament. */
    val filament: Int = -1,
    val toolhead: Int = -1,
    val sliced: Double = 0.0,
    val fitted: Double = 0.0,
)

private fun asciiUpper(text: String) = buildString(text.length) { for (c in text) append(if (c in 'a'..'z') c - 32 else c) }

/** As boost::iequals in the classic locale: letters A to Z only. Kotlin's own comparison also folds other alphabets. */
private fun asciiEqualsIgnoreCase(a: String, b: String) = asciiUpper(a) == asciiUpper(b)

private fun isSpace(c: Char) = c == ' ' || c in '\t'..'\r'

private fun trimClassic(text: String): String {
    var from = 0
    var to = text.length
    while (from < to && isSpace(text[from])) ++from
    while (to > from && isSpace(text[to - 1])) --to
    return text.substring(from, to)
}

private val DECIMAL = Regex("""^[+-]?(?:(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?|[iI][nN][fF](?:[iI][nN][iI][tT][yY])?|[nN][aA][nN])""")
private val HEXADECIMAL = Regex("""^([+-]?0[xX])([0-9a-fA-F]+\.?[0-9a-fA-F]*|\.[0-9a-fA-F]+)([pP][+-]?\d+)?""")

/**
 * As std::stod: the number a text begins with, null when it begins with none. Like std::stod it reads hexadecimal
 * forms, and leaves out a number too large to hold or too small to hold at full precision.
 */
internal fun leadingNumber(text: String): Double? {
    val from = text.trimStart { isSpace(it) }
    val hex = HEXADECIMAL.find(from)
    val (word, mantissa) = when {
        hex != null -> hex.groupValues[1] + hex.groupValues[2] + hex.groupValues[3].ifEmpty { "p0" } to hex.groupValues[2]
        else -> (DECIMAL.find(from)?.value ?: return null).let { it to it.substringBefore('e').substringBefore('E') }
    }
    val lower = word.lowercase()
    if (hex == null && lower.endsWith("nan")) return Double.NaN
    if (hex == null && lower.contains("inf")) return if (lower.startsWith("-")) Double.NEGATIVE_INFINITY else Double.POSITIVE_INFINITY
    val value = word.toDoubleOrNull() ?: return null
    val written = mantissa.any { it != '0' && it != '.' && it != '+' && it != '-' }
    return when {
        !value.isFinite() -> null                                   // too large
        value == 0.0 -> if (written) null else value                // too small to hold at all
        kotlin.math.abs(value) < java.lang.Double.MIN_NORMAL -> null // too small to hold at full precision
        else -> value
    }
}

private val PLAIN = Regex("""[+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?""")

/** A number written in full in everyday decimal form, which every system reads to the same value. */
internal fun isPlainNumber(text: String): Boolean {
    val word = trimClassic(text)
    if (!PLAIN.matches(word)) return false
    val value = word.toDoubleOrNull() ?: return false
    return value.isFinite() && (value == 0.0 && word.substringBefore('e').substringBefore('E').none { it in '1'..'9' } || kotlin.math.abs(value) >= java.lang.Double.MIN_NORMAL)
}

/**
 * Reads the facts from the file's bytes. Lines are taken byte for byte, as the desktop takes them, so a file in any
 * encoding gives the same commands on both sides.
 */
fun readGcodeFacts(bytes: ByteArray): GcodeFacts = readGcodeFacts(bytes.inputStream())

/** No more of one line than this is looked at. Every fact stands at the beginning of its line. */
const val MAX_LINE_BYTES = 64 * 1024

/**
 * The same from a stream, so that a file of any size is read without being held in memory. The stream is read to its
 * end and not closed.
 */
fun readGcodeFacts(input: java.io.InputStream): GcodeFacts {
    fun utf8(piece: String) = String(piece.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
    var model = ""
    var nozzles = emptyList<Double>()
    var plain = true
    val commands = sortedSetOf<String>()
    var complete = true
    val ends = charArrayOf(' ', '\t', ';', '\r')
    val source = if (input is java.io.BufferedInputStream) input else java.io.BufferedInputStream(input, 256 * 1024)
    val kept = java.io.ByteArrayOutputStream(256)
    var ended = false
    while (!ended) {
        // One line: its bytes up to the line end, of which no more than MAX_LINE_BYTES are kept.
        kept.reset()
        var cut = false
        var any = false
        while (true) {
            val b = source.read()
            if (b < 0) { ended = true; break }
            any = true
            if (b == '\n'.code) break
            if (kept.size() < MAX_LINE_BYTES) kept.write(b) else cut = true
        }
        if (ended && !any) break
        val line = kept.toString("ISO-8859-1")
        if (line.isEmpty() || line[0] != ';') {
            val first = line.indexOfFirst { it != ' ' && it != '\t' }
            if (first < 0) { if (cut) complete = false; continue }
            if (line[first] == ';') continue
            if (commands.size >= MAX_COMMANDS) { complete = false; continue }
            var from = first
            var end = line.indexOfAny(ends, from)
            // A command longer than what is kept of a line is not a command that can be named.
            if (cut && end < 0) { complete = false; continue }
            var command = if (end < 0) line.substring(from) else line.substring(from, end)
            // A line number ("N12 G1 ...") stands before the command.
            if (command.length > 1 && (command[0] == 'N' || command[0] == 'n') && command.drop(1).all { it in '0'..'9' }) {
                if (end < 0) continue
                val next = (end until line.length).firstOrNull { line[it] != ' ' && line[it] != '\t' }
                if (next == null) { if (cut) complete = false; continue }
                from = next
                if (line[from] == ';' || line[from] == '\r') continue
                end = line.indexOfAny(ends, from)
                if (cut && end < 0) { complete = false; continue }
                command = if (end < 0) line.substring(from) else line.substring(from, end)
            }
            commands.add(utf8(asciiUpper(command)))
            continue
        }
        if (line.length < 4) continue
        if (line.startsWith("; printer_model = ")) model = utf8(trimClassic(line.substring(18)))
        else if (line.startsWith("; nozzle_diameter = ")) {
            val parts = line.substring(20).split(',')
            nozzles = parts.mapNotNull { leadingNumber(it) }
            plain = !cut && parts.all { isPlainNumber(it) }
        }
    }
    return GcodeFacts(model, nozzles, commands, complete, plain)
}

/**
 * Why this file must not be sent to (and, with [start], started on) the U1 whose Moonraker status is [status]
 * (print_stats, print_task_config, extruder to extruder3). Anything a start depends on that the printer does not
 * report is a refusal, never a pass.
 */
fun u1StartBlocker(facts: GcodeFacts, status: JSONObject?, filamentToToolhead: List<Int>, start: Boolean): Blocker {
    // A file that names another machine never goes to a U1. A file that names none is the person's own G-code.
    if (facts.printerModel.isNotEmpty() && !asciiEqualsIgnoreCase(facts.printerModel, "Snapmaker U1"))
        return Blocker(BlockerKind.WrongModel, detail = facts.printerModel)
    if (!start) return Blocker()

    val state = status?.optJSONObject("print_stats")?.opt("state") as? String ?: return Blocker(BlockerKind.PrinterUnreachable)
    if (state != "standby" && state != "complete" && state != "cancelled") return Blocker(BlockerKind.PrinterNotIdle, detail = state)

    // The phone's own refusal, before any nozzle is compared: a nozzle line it cannot read plainly.
    if (!facts.nozzlesPlain && filamentToToolhead.any { it >= 0 }) return Blocker(BlockerKind.FileNotChecked, detail = "nozzle_diameter")

    val loaded: JSONArray? = status.optJSONObject("print_task_config")?.opt("filament_exist") as? JSONArray
    for ((filament, toolhead) in filamentToToolhead.withIndex()) {
        if (toolhead < 0) continue
        val present = if (loaded != null && toolhead < loaded.length()) loaded.opt(toolhead) as? Boolean else null
        if (present == null) return Blocker(BlockerKind.ToolheadUnknown, filament = filament, toolhead = toolhead)
        if (!present) return Blocker(BlockerKind.ToolheadEmpty, filament = filament, toolhead = toolhead)
        // Filament N was sliced for extruder N. A filament beyond the file's nozzle list has none of its own to compare.
        if (filament >= facts.nozzles.size) continue
        val fitted = (status.optJSONObject(if (toolhead == 0) "extruder" else "extruder$toolhead")?.opt("nozzle_diameter") as? Number)?.toDouble()
            ?: return Blocker(BlockerKind.NozzleUnknown, filament = filament, toolhead = toolhead)
        val sliced = facts.nozzles[filament]
        // Written so that a value that is not a number refuses. The desktop's comparison lets one through; see the cases' README.
        if (!(abs(fitted - sliced) <= 0.01)) return Blocker(BlockerKind.NozzleMismatch, filament = filament, toolhead = toolhead, sliced = sliced, fitted = fitted)
    }
    return Blocker()
}

private fun millimetres(value: Double): String =
    if (!value.isFinite()) "unreadable" else java.math.BigDecimal(value).setScale(2, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()

/** The sentence the person reads for a refusal on a U1; the desktop's wording. Empty when there is no refusal. */
fun u1BlockerSentence(blocker: Blocker): String = when (blocker.kind) {
    BlockerKind.None -> ""
    BlockerKind.WrongModel -> "This file was sliced for ${blocker.detail}, but the selected printer is a Snapmaker U1."
    BlockerKind.PrinterUnreachable -> "The printer did not report its state, so a print cannot be started now."
    BlockerKind.PrinterNotIdle -> "The printer is ${blocker.detail.ifEmpty { "in an unnamed state" }}, so a print cannot be started now."
    BlockerKind.ToolheadUnknown -> "The printer did not report whether toolhead ${blocker.toolhead + 1} has filament loaded (needed for filament ${blocker.filament + 1})."
    BlockerKind.ToolheadEmpty -> "Toolhead ${blocker.toolhead + 1} has no filament loaded (needed for filament ${blocker.filament + 1})."
    BlockerKind.NozzleUnknown -> "The printer did not report the nozzle fitted to toolhead ${blocker.toolhead + 1}."
    BlockerKind.NozzleMismatch -> "Filament ${blocker.filament + 1} was sliced for a ${millimetres(blocker.sliced)} mm nozzle, but toolhead ${blocker.toolhead + 1} has a ${millimetres(blocker.fitted)} mm nozzle."
    // Refusals of a printer fed from lanes. The U1 rules never give them; a sentence all the same, so none can be shown blank.
    BlockerKind.ChangerNotReady, BlockerKind.LaneUnknown, BlockerKind.LaneEmpty -> "The printer's filament changer is not ready, so a print cannot be started now."
    BlockerKind.FileNotChecked ->
        if (blocker.detail == "nozzle_diameter") "This file does not say plainly which nozzles it was sliced for, so it is not started."
        else "This file could not be checked in full, so it is not sent."
    BlockerKind.RefusedCommand -> "This file runs a command this printer refuses, so it is not sent."
}

/**
 * A printer's answer read as JSON only when it is JSON as the standard writes it; null otherwise.
 *
 * Android's own reader also takes single quotes, comments, words without quotes and NaN. The desktop's reader takes
 * none of those, and an answer it cannot read is "no usable status", a refusal. The phone must not read more than
 * the desktop does, so the text is checked first and only then handed to the reader.
 */
fun parseStandardJson(text: String): JSONObject? =
    if (!StandardJson(text).isOneObject()) null else try { JSONObject(text) } catch (e: Exception) { null }

private class StandardJson(private val s: String) {
    private var i = 0
    fun isOneObject(): Boolean { ws(); if (i >= s.length || s[i] != '{') return false; if (!value(0)) return false; ws(); return i == s.length }
    private fun ws() { while (i < s.length && (s[i] == ' ' || s[i] == '\t' || s[i] == '\n' || s[i] == '\r')) ++i }
    private fun word(w: String): Boolean = if (s.startsWith(w, i)) { i += w.length; true } else false
    private fun value(depth: Int): Boolean {
        if (depth > 128 || i >= s.length) return false
        return when (s[i]) {
            '{' -> members(depth, '}', keyed = true)
            '[' -> members(depth, ']', keyed = false)
            '"' -> string()
            't' -> word("true")
            'f' -> word("false")
            'n' -> word("null")
            else -> number()
        }
    }
    /** The inside of an object or a list, from its opening bracket to its closing one. */
    private fun members(depth: Int, close: Char, keyed: Boolean): Boolean {
        ++i; ws()
        if (i < s.length && s[i] == close) { ++i; return true }
        while (true) {
            ws()
            if (keyed) {
                if (!string()) return false
                ws(); if (i >= s.length || s[i] != ':') return false
                ++i; ws()
            }
            if (!value(depth + 1)) return false
            ws(); if (i >= s.length) return false
            if (s[i] == close) { ++i; return true }
            if (s[i] != ',') return false
            ++i
        }
    }
    private fun string(): Boolean {
        if (i >= s.length || s[i] != '"') return false
        ++i
        while (i < s.length) {
            val c = s[i]
            when {
                c == '"' -> { ++i; return true }
                c < ' ' -> return false
                c == '\\' -> {
                    if (i + 1 >= s.length) return false
                    when (s[i + 1]) {
                        '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> i += 2
                        'u' -> { val unit = unit(i) ?: return false
                            i += 6
                            if (unit in 0xDC00..0xDFFF) return false
                            if (unit in 0xD800..0xDBFF) { val low = unit(i) ?: return false; if (low !in 0xDC00..0xDFFF) return false; i += 6 } }
                        else -> return false
                    }
                }
                else -> ++i
            }
        }
        return false
    }
    /** The value of a \uXXXX at [at], null when there is none. */
    private fun unit(at: Int): Int? {
        if (at + 6 > s.length || s[at] != '\\' || s[at + 1] != 'u') return null
        val hex = s.substring(at + 2, at + 6)
        return if (hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) hex.toInt(16) else null
    }
    private fun number(): Boolean {
        val from = i
        if (i < s.length && s[i] == '-') ++i
        if (i >= s.length) return false
        if (s[i] == '0') ++i else if (s[i] in '1'..'9') { while (i < s.length && s[i] in '0'..'9') ++i } else return false
        if (i < s.length && s[i] == '.') { ++i; val d = i; while (i < s.length && s[i] in '0'..'9') ++i; if (i == d) return false }
        if (i < s.length && (s[i] == 'e' || s[i] == 'E')) { ++i; if (i < s.length && (s[i] == '+' || s[i] == '-')) ++i
            val d = i; while (i < s.length && s[i] in '0'..'9') ++i; if (i == d) return false }
        // A number too large to hold is an answer the desktop cannot read either.
        return s.substring(from, i).toDoubleOrNull()?.isFinite() == true
    }
}
