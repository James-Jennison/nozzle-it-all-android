package com.nozzleitall.companion.jobs

import org.json.JSONArray
import org.json.JSONObject

/**
 * The job record, the same on the phone as on NIA Desktop (start-safety contract, rule R3). The desktop's
 * `U1JobJournal.cpp` (`to_json`, `from_json`) is the reference: the names, the types and what makes a record
 * trustworthy are taken from it, and the files in `src/test/resources/job-records` hold both sides to it.
 */
enum class JobState(val wire: String) {
    UPLOADING("UPLOADING"), VERIFYING("VERIFYING"), STARTING("STARTING"), START_UNCONFIRMED("START_UNCONFIRMED"), HELD("HELD"),
    PRINTING("PRINTING"), UPLOADED("UPLOADED"), COMPLETED("COMPLETED"), CANCELLED("CANCELLED"), FAILED("FAILED"),
    /**
     * The Start was sent, this job's file never showed as running, and when the wait for it ended the printer was
     * running another file. The printer has answered what [HELD] leaves to a person: this job did not start. It does
     * not hold the printer, and it is not a print that ran and stopped. The desktop's U1Jobs::State::OtherPrint.
     */
    OTHER_PRINT("OTHER_PRINT_RUNNING");
    companion object { fun named(wire: String): JobState? = entries.firstOrNull { it.wire == wire } }
}

data class Filament(val used: Boolean = false, val name: String = "", val type: String = "", val color: String = "", val grams: Double = 0.0)

/** Where a job came from: the project and plate that were sliced. */
data class Origin(val fileName: String = "", val project: String = "", val projectSavedAt: Long = 0, val projectChanged: Boolean = false,
                  val plate: Int = 0, val plateName: String = "", val reprintOf: String = "", val filaments: List<Filament> = emptyList(),
                  val estimatedTime: String = "",
                  /** The project version the job was sent from (the desktop's ProjectVersions id); empty when none. Kept so a
                   *  record written back still names it. */
                  val version: String = "")

data class JobEvent(val state: String, val at: Long)

data class Job(
    val id: String, val printer: String, val sha256: String, val remotePath: String, val startSent: Boolean, val state: JobState,
    val uploadedSha256: String = "", val sourceSha256: String = "", val message: String = "", val bytes: Long = 0, val start: Boolean = false,
    val recoveredFromLostAck: Boolean = false, val toolheadMap: List<Int> = emptyList(), val spools: List<Int> = emptyList(),
    val createdAt: Long = 0, val progress: Double = 0.0,
    /** The part of the file's filament the printer's history says was fed, 0 to 1; -1 while the printer has not said. */
    val fedPart: Double = -1.0,
    /** From the printer's own history, never from this device's clock. 0 while unknown. */
    val startedAt: Long = 0, val endedAt: Long = 0,
    /** The person's own verdict: "success", "partial", "failed", or empty while not judged. Apart from [state] (R4). */
    val assessment: String = "", val origin: Origin = Origin(), val events: List<JobEvent> = emptyList(),
    /**
     * The print notebook (desktop Phase 9 item 7): the person's notes, tags, and the names of photos kept on the desktop
     * (the photos themselves are not on the phone). They inform and decide nothing, so a malformed entry is dropped, not
     * the record; the bounds are the desktop's (U1JobJournal.hpp).
     */
    val notes: String = "", val tags: List<String> = emptyList(), val photos: List<String> = emptyList(),
    /** The person's AI service's observation of the first-layer photo (desktop Phase 9 item 8), apart from [notes]. */
    val observation: String = ""
) {
    /** True while the start may have run and nothing has settled it. Such a job holds its printer (R6). */
    val unresolved: Boolean get() = startSent && (state == JobState.STARTING || state == JobState.START_UNCONFIRMED || state == JobState.HELD)
}

private val JOB_ID = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
private val SHA256 = Regex("[0-9a-fA-F]{64}")
fun isJobId(s: String): Boolean = JOB_ID.matches(s)

const val MAX_NOTE_BYTES = 4000
const val MAX_TAGS = 16
const val MAX_TAG_CHARS = 40
const val MAX_PHOTOS = 8
private val PHOTO_NAME = Regex("[A-Za-z0-9_-][A-Za-z0-9._-]{0,63}")
/** The desktop's `is_photo_name`: 1-64 of letters, digits, '-', '_' or '.', not starting with a dot, ending .jpg, .jpeg or .png. */
fun isPhotoName(s: String): Boolean = PHOTO_NAME.matches(s) && s.lowercase().let { n -> listOf(".jpg", ".jpeg", ".png").any { n.endsWith(it) } }

/** The desktop keeps at most [MAX_NOTE_BYTES] bytes of UTF-8 (cut where it reads); here no character is cut in half. */
private fun notesOf(any: Any?): String {
    val text = any as? String ?: return ""
    val bytes = text.toByteArray(Charsets.UTF_8)
    if (bytes.size <= MAX_NOTE_BYTES) return text
    var end = MAX_NOTE_BYTES
    while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
    return String(bytes, 0, end, Charsets.UTF_8)
}

private fun stringsOf(any: Any?, keep: (String) -> Boolean, most: Int): List<String> {
    val a = any as? JSONArray ?: return emptyList()
    val out = ArrayList<String>()
    for (i in 0 until a.length()) {
        val s = a.opt(i) as? String ?: continue
        if (keep(s) && out.size < most) out.add(s)
    }
    return out
}

/** Thrown inside [jobFromJson] for a field that is there with the wrong kind of value. */
private class Untrusted : Exception()

private fun JSONObject.text(key: String): String = get(key) as? String ?: throw Untrusted()
private fun JSONObject.textOr(key: String, default: String): String = if (!has(key)) default else text(key)
private fun JSONObject.flag(key: String): Boolean = get(key) as? Boolean ?: throw Untrusted()
private fun JSONObject.flagOr(key: String, default: Boolean): Boolean = if (!has(key)) default else flag(key)
private fun JSONObject.number(key: String): Number = (get(key) as? Number)?.takeIf { it.toDouble().isFinite() } ?: throw Untrusted()
private fun JSONObject.longOr(key: String, default: Long): Long = if (!has(key)) default else number(key).toLong()
private fun JSONObject.doubleOr(key: String, default: Double): Double = if (!has(key)) default else number(key).toDouble()
private fun JSONObject.intsOr(key: String): List<Int> {
    if (!has(key)) return emptyList()
    val a = get(key) as? JSONArray ?: throw Untrusted()
    return (0 until a.length()).map { ((a.get(it) as? Number) ?: throw Untrusted()).toInt() }
}

private fun originOf(any: Any?): Origin {
    val o = any as? JSONObject ?: return Origin()
    val list = o.opt("filaments") as? JSONArray
    val filaments = if (list == null) emptyList() else (0 until list.length()).map { i ->
        val f = list.get(i) as? JSONObject ?: throw Untrusted()
        Filament(f.flagOr("used", false), f.textOr("name", ""), f.textOr("type", ""), f.textOr("color", ""), f.doubleOr("grams", 0.0))
    }
    return Origin(o.textOr("fileName", ""), o.textOr("project", ""), o.longOr("projectSavedAt", 0), o.flagOr("projectChanged", false),
        o.longOr("plate", 0).toInt(), o.textOr("plateName", ""), o.textOr("reprintOf", ""), filaments, o.textOr("estimatedTime", ""),
        o.textOr("version", ""))
}

/**
 * Reads a record, trusting what the desktop's `from_json` trusts, with one difference on the careful side: a record
 * whose size is a negative number is refused here (the desktop reads it as a very large one). Neither side writes one.
 *
 * Null for a record that cannot be trusted: everything a safety decision reads must be there and well
 * formed (the job's id, its printer, the file's digest, its name on the printer, whether the start was sent, and a state
 * this version knows). Such a record is listed as unreadable; it is never repaired or guessed at (R2).
 */
fun jobFromJson(text: String): Job? = try {
    val o = JSONObject(text)
    val state = JobState.named(o.text("state"))
    val job = Job(o.text("jobId"), o.text("printer"), o.text("sha256"), o.text("remotePath"), o.flag("startSent"), state ?: JobState.FAILED,
        o.textOr("uploadedSha256", ""), o.textOr("sourceSha256", ""), o.textOr("message", ""),
        o.longOr("bytes", 0).also { if (it < 0) throw Untrusted() }, o.flagOr("start", false), o.flagOr("recoveredFromLostAck", false),
        o.intsOr("toolheadMap"), o.intsOr("spools"), o.longOr("createdAt", 0), o.doubleOr("progress", 0.0),
        (o.opt("fedPart") as? Number)?.toDouble() ?: -1.0, o.longOr("startedAt", 0), o.longOr("endedAt", 0), o.textOr("assessment", ""),
        if (o.has("origin")) originOf(o.get("origin")) else Origin(),
        if (!o.has("events")) emptyList() else (o.get("events") as? JSONArray ?: throw Untrusted()).let { a ->
            (0 until a.length()).map { i -> (a.get(i) as? JSONObject ?: throw Untrusted()).let { e -> JobEvent(e.textOr("state", ""), e.longOr("at", 0)) } }
        },
        notesOf(o.opt("notes")),
        stringsOf(o.opt("tags"), { it.isNotEmpty() && it.length <= MAX_TAG_CHARS }, MAX_TAGS),
        stringsOf(o.opt("photos"), ::isPhotoName, MAX_PHOTOS),
        notesOf(o.opt("observation")))
    if (state == null || !isJobId(job.id) || job.printer.isEmpty() || job.remotePath.isEmpty() || !SHA256.matches(job.sha256)) null else job
} catch (e: Exception) { null }

fun jobToJson(job: Job): JSONObject = JSONObject()
    .put("format", 1).put("jobId", job.id).put("printer", job.printer).put("sha256", job.sha256).put("uploadedSha256", job.uploadedSha256)
    .put("sourceSha256", job.sourceSha256).put("remotePath", job.remotePath).put("message", job.message).put("bytes", job.bytes)
    .put("start", job.start).put("startSent", job.startSent).put("recoveredFromLostAck", job.recoveredFromLostAck).put("state", job.state.wire)
    .put("toolheadMap", JSONArray(job.toolheadMap)).put("spools", JSONArray(job.spools)).put("createdAt", job.createdAt)
    .put("progress", job.progress).put("fedPart", job.fedPart).put("startedAt", job.startedAt).put("endedAt", job.endedAt)
    .put("assessment", job.assessment)
    .put("origin", JSONObject().put("fileName", job.origin.fileName).put("project", job.origin.project).put("projectSavedAt", job.origin.projectSavedAt)
        .put("projectChanged", job.origin.projectChanged).put("plate", job.origin.plate).put("plateName", job.origin.plateName)
        .put("reprintOf", job.origin.reprintOf).put("estimatedTime", job.origin.estimatedTime)
        .put("filaments", JSONArray(job.origin.filaments.map { JSONObject().put("used", it.used).put("name", it.name).put("type", it.type).put("color", it.color).put("grams", it.grams) }))
        .also { if (job.origin.version.isNotEmpty()) it.put("version", job.origin.version) }) // as the desktop: only when there is one
    .put("events", JSONArray(job.events.map { JSONObject().put("state", it.state).put("at", it.at) }))
    .put("notes", job.notes).put("tags", JSONArray(job.tags)).put("photos", JSONArray(job.photos)).put("observation", job.observation)

/** A printer's address reduced to host and port, lower case: the scheme and any path are dropped. */
fun printerKey(address: String): String {
    var key = address
    key.indexOf("://").let { if (it >= 0) key = key.substring(it + 3) }
    key.indexOf('/').let { if (it >= 0) key = key.substring(0, it) }
    return key.lowercase()
}

internal fun hostOf(key: String): String {
    if (key.startsWith("[")) { val close = key.indexOf(']'); return if (close < 0) key else key.substring(0, close + 1) }
    val colon = key.lastIndexOf(':')
    return if (colon < 0 || key.indexOf(':') != colon) key else key.substring(0, colon)
}
private fun portOf(key: String): String { val host = hostOf(key); return if (key.length > host.length + 1) key.substring(host.length + 1) else "" }

/** Whether two addresses are the same printer. Ports 80 and 7125, and no port, are one U1; any other port is its own. */
fun samePrinter(a: String, b: String): Boolean {
    val ka = printerKey(a); val kb = printerKey(b)
    if (ka.isEmpty() || kb.isEmpty()) return false
    if (ka == kb) return true
    fun u1(port: String) = port.isEmpty() || port == "80" || port == "7125"
    return hostOf(ka) == hostOf(kb) && u1(portOf(ka)) && u1(portOf(kb))
}

/**
 * The file's name on the printer. It carries the digest and the job's id, so no other job can have it.
 *
 * Made as the desktop makes it, byte for byte. The desktop takes the name apart with Boost.Filesystem (version 3) and
 * then works on the name's UTF-8 bytes: a letter outside ASCII becomes one underscore for each of its bytes, the sixty
 * that are kept are sixty bytes, a name that starts with its only dot is all extension, and a path that ends in a slash
 * is the name ".". The cases in JobRecordTest are what the desktop's own function gave when run on 17 November 2026.
 */
fun remoteName(requested: String, sha256: String, jobId: String): String {
    val leaf = if (requested.endsWith("/")) "." else requested.substringAfterLast('/')
    val dot = leaf.lastIndexOf('.')
    val hasExt = dot >= 0 && leaf != "." && leaf != ".."
    var ext = if (hasExt) leaf.substring(dot) else ""
    val stem = if (hasExt) leaf.substring(0, dot) else leaf
    if (ext.isEmpty()) ext = ".gcode"
    val kept = StringBuilder()
    for (byte in stem.toByteArray(Charsets.UTF_8)) {
        val c = byte.toInt() and 0xFF
        val plain = c in 0x30..0x39 || c in 0x41..0x5A || c in 0x61..0x7A || c == '-'.code || c == '_'.code || c == '.'.code || c == ' '.code
        kept.append(if (plain) c.toChar() else '_')
    }
    var base = kept.toString()
    if (base.length > 60) base = base.substring(0, 60)
    if (base.isEmpty()) base = "print"
    return base + "-" + sha256.take(24) + "-" + jobId.take(8) + ext
}

/** Whether a file name the printer reports is this job's own file. The printer may report the leaf only. */
/** How many reads in a row, the last of them the last read of the wait, must show the same other file running. */
const val OTHER_PRINT_READS = 3

/**
 * Kept through the wait that directly follows a Start, one [saw] for each read of the printer in order. It tells what a
 * job whose own file never showed as running is recorded as when that wait ends: [JobState.OTHER_PRINT] only when the
 * last [OTHER_PRINT_READS] reads all showed the printer printing or paused on one and the same file that is not this
 * job's; otherwise [JobState.HELD]. One read is not enough: a printer can name the file of its last print for a moment
 * while a new one takes hold. A read with no answer, with another state, with no file name or with this job's own file
 * starts the count again. It is for that wait only: hours later the same readings would say nothing, because this job
 * could have run and ended in between. And it is for printers that refuse a Start while they print (the Snapmaker U1,
 * Klipper through Moonraker). The desktop's U1Jobs::OtherPrintWatch.
 */
class OtherPrintWatch(private val job: Job) {
    var file = ""; private set
    var reads = 0; private set
    fun saw(state: String, filename: String) {
        val other = (state == "printing" || state == "paused") && filename.isNotEmpty() && !isJobFile(job, filename)
        if (!other) { file = ""; reads = 0 } else if (filename == file) reads++ else { file = filename; reads = 1 }
    }
    val verdict: JobState get() = if (reads >= OTHER_PRINT_READS) JobState.OTHER_PRINT else JobState.HELD
}

/** How a print ended, from the printer's own word for it; null for a word that is not an end. The desktop's outcome_named. */
fun outcomeNamed(state: String): JobState? = when (state) {
    "complete", "completed" -> JobState.COMPLETED
    "cancelled" -> JobState.CANCELLED
    "error", "klippy_shutdown", "klippy_disconnect", "server_exit", "interrupted" -> JobState.FAILED
    else -> null
}

/**
 * How [job]'s print ended, read from the printer's state. Only when the printer shows this job's own file as complete,
 * cancelled or failed. Another file, no file, or a state that is not an end gives nothing: the outcome is then not
 * known, and it is not assumed. The desktop's outcome_from_status.
 */
fun outcomeFromStatus(job: Job, status: org.json.JSONObject?): JobState? {
    val stats = status?.optJSONObject("print_stats") ?: return null
    val file = stats.opt("filename") as? String ?: return null; val state = stats.opt("state") as? String ?: return null
    return if (isJobFile(job, file)) outcomeNamed(state) else null
}

fun isJobFile(job: Job, reported: String): Boolean {
    if (reported.isEmpty() || job.remotePath.isEmpty()) return false
    return reported == job.remotePath || reported.substringAfterLast('/') == job.remotePath.substringAfterLast('/')
}
