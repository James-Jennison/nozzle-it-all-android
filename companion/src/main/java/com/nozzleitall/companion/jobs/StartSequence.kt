package com.nozzleitall.companion.jobs

import java.io.Closeable
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONObject

/*
 * Sending a prepared file to a Snapmaker U1 and starting it: start-and-job contract, section 4, in the order NIA
 * Desktop's U1LanPrintHost::upload() keeps. This file knows nothing of Android or of the network; the printer is
 * reached through [PrinterLink], so every step can be tried against a printer that fails in a chosen way.
 *
 * The rules it is built on: the record is written before anything is done (R1); one send per printer at a time (R5);
 * an unsettled start holds its printer (R6); the file is read back and compared before a start (R9); the printer is
 * checked again immediately before the start (R10); the start is sent once (R11) and never again (R12).
 */

/** What became of the one start request. */
sealed interface StartOutcome {
    /** The printer answered and took the start. */
    object Accepted : StartOutcome
    /** The printer answered and refused. */
    data class Rejected(val detail: String) : StartOutcome
    /** Provably nothing left this device: no byte of the request was written. */
    data class NotSent(val detail: String) : StartOutcome
    /** The request was at least begun and no answer came back. The printer may or may not have started. */
    data class Unknown(val detail: String) : StartOutcome
}

data class StartOptions(
    /** Index = the file's filament, value = toolhead 0 to 3, or -1 for a filament the print does not use. */
    val toolheadMap: List<Int> = emptyList(),
    /** Unset options are left out, so the printer keeps its own setting. */
    val bedLevel: Boolean? = null, val flowCalibrate: Boolean? = null, val shaperCalibrate: Boolean? = null, val timeLapse: Boolean? = null,
)

const val U1_FILAMENTS = 32
const val U1_TOOLHEADS = 4

/** Why the printer would refuse these options, or null. The desktop's U1PrintTask::validate, without flow calibration lists. */
fun optionsRefusal(options: StartOptions): String? {
    if (options.toolheadMap.size > U1_FILAMENTS) return "The U1 supports at most $U1_FILAMENTS filaments per print."
    options.toolheadMap.forEachIndexed { i, toolhead ->
        if (toolhead != -1 && toolhead !in 0 until U1_TOOLHEADS)
            return "Filament ${i + 1} is mapped to ${if (toolhead >= 0) "toolhead ${toolhead + 1}" else "a toolhead that does not exist"}, but the U1 has toolheads 1-$U1_TOOLHEADS."
    }
    return null
}

/** The printer, as far as the sequence needs it. Each call is one attempt; nothing in here repeats anything. */
interface PrinterLink {
    val address: String
    /** The body of the printer's status answer, or null when there was none. */
    fun statusText(): String?
    /** Puts the file on the printer under [remoteName] without starting it. Null when done, otherwise why not. */
    fun upload(remoteName: String, file: File): String?
    /** The SHA-256, lower-case hex, of what the printer now holds under [remoteName], or null when it could not be read back whole. */
    fun readBackSha256(remoteName: String, expectedBytes: Long): String?
    /** Sends the start, once. */
    fun start(remoteName: String, options: StartOptions): StartOutcome
}

/** The objects the status answer must hold; the same the desktop asks for. */
const val U1_STATUS_QUERY = "/printer/objects/query?print_stats&print_task_config&extruder&extruder1&extruder2&extruder3"

/** The status inside a printer's answer, read only when the answer is standard JSON. */
fun u1StatusOf(answer: String?): JSONObject? = answer?.let { parseStandardJson(it) }?.optJSONObject("result")?.optJSONObject("status")

private fun statsText(status: JSONObject?, key: String): String = status?.optJSONObject("print_stats")?.opt(key) as? String ?: ""

/** One send per printer at a time, within the one process that owns every send. Made only by [SendOwner], and by tests. */
class PrinterLocks internal constructor() {
    private val held = HashSet<String>()
    /** Null when a send to that printer is already under way. Closing gives the printer back. */
    fun tryHold(printer: String): Closeable? {
        val key = hostOf(printerKey(printer))
        synchronized(held) { if (!held.add(key)) return null }
        return Closeable { synchronized(held) { held.remove(key) } }
    }
    fun sendingNow(printer: String): Boolean = synchronized(held) { hostOf(printerKey(printer)) in held }
}

class SendRequest(
    /** The name the file is to be known by; its job's own name on the printer is made from it. */
    val fileName: String,
    val file: File,
    /** False to send and verify only. */
    val start: Boolean,
    val options: StartOptions = StartOptions(),
    /** Where the file was handed over with a digest (a job prepared on the desktop): any other bytes are refused (R7). */
    val expectedSha256: String = "",
    val origin: Origin = Origin(),
)

/** [ok] is true only for a job that ended as Printing or Uploaded. [sentence] is for the person. */
class SendResult(val ok: Boolean, val job: Job?, val sentence: String)

fun sha256Hex(file: File): String? = try {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input -> val buffer = ByteArray(256 * 1024); while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) } }
    digest.digest().joinToString("") { "%02x".format(it) }
} catch (e: Exception) { null }

/** Made only by [SendOwner], and by tests: two of these with two sets of locks could send to one printer at once. */
class StartSequence internal constructor(
    private val journal: JobJournal,
    private val locks: PrinterLocks,
    private val now: () -> Long = System::currentTimeMillis,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    /** Milliseconds on a clock that only runs forward, for the two waits. */
    private val elapsed: () -> Long = { System.nanoTime() / 1_000_000 },
    private val newId: () -> String = { UUID.randomUUID().toString() },
    /** How long the printer is read after an accepted start for this job's file to show as running. */
    private val confirmSeconds: Int = 30,
    /** How long it is read after a start whose answer was lost. */
    private val reconcileSeconds: Int = 60,
) {
    private val nothingSent = " Nothing was sent to the printer."

    fun send(link: PrinterLink, request: SendRequest): SendResult {
        optionsRefusal(request.options)?.let { return SendResult(false, null, it + nothingSent) }
        val hold = locks.tryHold(link.address) ?: return SendResult(false, null, "Another job is already being sent to this printer.$nothingSent")
        return hold.use { holding(link, request) }
    }

    /**
     * After a launch, and before anything else is sent to this printer: every record that an interrupted send left
     * behind is settled from the printer's own state. Nothing is sent. Returns the jobs it changed, or null when it
     * did not run because a send to that printer is under way.
     */
    fun settle(link: PrinterLink): List<Job>? {
        val hold = locks.tryHold(link.address) ?: return null
        return hold.use {
            val changed = mutableListOf<Job>()
            // Read once, and only if a job that is recorded as printing needs it.
            val shown by lazy { status(link) }
            for (job in journal.loadAll().jobs.filter { samePrinter(it.printer, link.address) }) {
                if (job.state == JobState.PRINTING) {
                    // A print that was started is carried to its end: when the printer shows this job's own file as
                    // finished, cancelled or failed, the record says so. Anything else, and it stays as it is.
                    outcomeFromStatus(job, shown)?.let { ended ->
                        journal.update(job.id, "Outcome reported by the printer.") { if (it.state == JobState.PRINTING) it to ended else null }?.let { changed += it }
                    }
                } else if (job.unresolved) {
                    if (job.state == JobState.HELD) continue
                    val after = reconcile(link, job)
                    if (after.state == JobState.PRINTING) { changed += after; continue }
                    journal.update(job.id, "The app stopped after the Start was sent, and the printer does not show this job. The Start was not sent again.") {
                        if (it.unresolved && it.state != JobState.HELD) it to JobState.HELD else null
                    }?.let { changed += it }
                } else if (!job.startSent && (job.state == JobState.UPLOADING || job.state == JobState.VERIFYING)) {
                    // The record is written as Starting before a start is sent, so a record still at an earlier step shows none was.
                    journal.update(job.id, "The app stopped during the send. No Start was sent.") {
                        if (!it.startSent && (it.state == JobState.UPLOADING || it.state == JobState.VERIFYING)) it to JobState.FAILED else null
                    }?.let { changed += it }
                }
            }
            changed
        }
    }

    private fun status(link: PrinterLink): JSONObject? = u1StatusOf(link.statusText())

    /** Binds an unsettled job to the printer's running print when that print is this job's own file. Sends nothing. */
    private fun reconcile(link: PrinterLink, job: Job, saw: (state: String, file: String) -> Unit = { _, _ -> }): Job {
        val status = status(link)
        val state = statsText(status, "state")
        saw(state, statsText(status, "filename"))
        if ((state == "printing" || state == "paused") && isJobFile(job, statsText(status, "filename"))) {
            return journal.update(job.id,
                "The Start reply was lost. The printer reports it is printing this job's own file, so the job was bound to it without sending the Start again.",
                "BOUND_FROM_PRINTER_STATE") { if (!it.unresolved) null else it.copy(recoveredFromLostAck = true) to JobState.PRINTING } ?: job
        }
        return job
    }

    /**
     * At the end of the wait after a Start: when the printer's last answers show another file running, the job is
     * recorded as not started, and that is the result. Null when it does not, and the job goes on hold as before.
     */
    private fun otherPrint(job: Job, watch: OtherPrintWatch, record: (Job, JobState, String) -> Job): SendResult? {
        if (watch.verdict != JobState.OTHER_PRINT) return null
        val other = watch.file.substringAfterLast('/')
        val after = record(job, JobState.OTHER_PRINT, "The Start was sent, and the printer is running another file ($other), not this job's. This job did not start. The Start was not sent again.")
        return SendResult(false, after, "This job did not start: the printer is running another print ($other). The Start was not sent again. The file is on the printer; send it again when the printer is free.")
    }

    private fun holding(link: PrinterLink, request: SendRequest): SendResult {
        val printer = printerKey(link.address)
        val map = request.options.toolheadMap

        // R6, and stricter than the desktop for records that cannot be read.
        journal.loadAll().unreadable.firstOrNull()?.let {
            return SendResult(false, null, "A job record on this phone cannot be read ($it), so it is not known whether an earlier print is unsettled. Check the printer, then set that record aside in the job list.$nothingSent")
        }
        journal.unresolved(printer)?.let { reconcile(link, it) }
        journal.unresolved(printer)?.let { open ->
            journal.update(open.id, "The Start was sent and was never confirmed.") { if (it.unresolved && it.state != JobState.HELD) it to JobState.HELD else null }
            return SendResult(false, open, "An earlier Start on this printer was never confirmed. Check the printer, then say in the job list whether it started.$nothingSent")
        }

        // R7: the file is the file.
        val bytes = try { request.file.length() } catch (e: Exception) { 0L }
        val digest = sha256Hex(request.file)
        if (digest == null || bytes == 0L) return SendResult(false, null, "The prepared file could not be read.$nothingSent")
        if (request.expectedSha256.isNotEmpty() && !request.expectedSha256.equals(digest, ignoreCase = true))
            return SendResult(false, null, "The file is not the file that was prepared any more.$nothingSent")
        val facts = try { request.file.inputStream().use { readGcodeFacts(it) } } catch (e: Exception) { return SendResult(false, null, "The prepared file could not be read.$nothingSent") }

        // R8.
        u1StartBlocker(facts, status(link), map, request.start).let { if (it.kind != BlockerKind.None) return SendResult(false, null, u1BlockerSentence(it) + nothingSent) }

        val id = newId()
        val leaf = request.fileName.substringAfterLast('/')
        var job = Job(
            id = id, printer = printer, sha256 = digest, remotePath = remoteName(leaf, digest, id), startSent = false, state = JobState.UPLOADING,
            bytes = bytes, start = request.start, toolheadMap = map, createdAt = now(),
            origin = if (request.origin.fileName.isEmpty()) request.origin.copy(fileName = leaf) else request.origin,
        )
        // R1: nothing is done for a job whose record could not be written.
        job = journal.save(job, JobState.UPLOADING) ?: return SendResult(false, null, "The job record could not be written, so the job was not sent.")
        /** A later step's record. If it cannot be written the earlier one stands, which never says less than is true. */
        fun record(next: Job, state: JobState, message: String): Job = journal.save(next, state, message) ?: next.copy(state = state, message = message)

        link.upload(job.remotePath, request.file)?.let { why ->
            job = record(job, JobState.FAILED, "The upload failed: $why. Nothing was started.")
            return SendResult(false, job, "The file could not be sent to the printer: $why. Nothing was started.")
        }

        // R9.
        job = record(job, JobState.VERIFYING, "")
        val readBack = link.readBackSha256(job.remotePath, bytes)
        if (readBack == null) {
            job = record(job, JobState.FAILED, "The uploaded file could not be read back from the printer. Nothing was started.")
            return SendResult(false, job, "The uploaded file could not be read back from the printer to check it, so the print was not started.")
        }
        job = job.copy(uploadedSha256 = readBack)
        if (readBack != digest) {
            job = record(job, JobState.FAILED, "The file on the printer does not match the prepared file. Nothing was started.")
            return SendResult(false, job, "The file on the printer does not match the prepared file, so the print was not started.")
        }
        if (!request.start) {
            job = record(job, JobState.UPLOADED, "Uploaded and verified. No Start was requested.")
            return SendResult(true, job, "The file is on the printer and matches. No print was started.")
        }

        // R10.
        u1StartBlocker(facts, status(link), map, true).let {
            if (it.kind != BlockerKind.None) {
                job = record(job, JobState.FAILED, "The printer changed before the Start. The file is on the printer; nothing was started.")
                return SendResult(false, job, u1BlockerSentence(it) + " The file is on the printer; nothing was started.")
            }
        }

        // R1 and R11: the record says "start sent" before the start is sent, and then it is sent once.
        job = journal.save(job.copy(startSent = true), JobState.STARTING)
            ?: return SendResult(false, job, "The job record could not be written, so the Start was not sent. The file is on the printer.")
        return when (val outcome = link.start(job.remotePath, request.options)) {
            is StartOutcome.Accepted -> {
                var seen = "no answer"; val other = OtherPrintWatch(job)
                // Bounded by the clock, not by a count of reads: a printer that stops answering makes each read slow.
                val until = elapsed() + confirmSeconds * 1000L
                while (true) {
                    val now = status(link)
                    val state = statsText(now, "state")
                    other.saw(state, statsText(now, "filename"))
                    if ((state == "printing" || state == "paused") && isJobFile(job, statsText(now, "filename"))) {
                        job = record(job, JobState.PRINTING, "The printer accepted the Start and reports it is printing this job's file.")
                        return SendResult(true, job, "The print has started.")
                    }
                    seen = state.ifEmpty { "no answer" }
                    if (elapsed() >= until) break
                    sleep(1000)
                }
                otherPrint(job, other, ::record)?.let { return it }
                job = record(job, JobState.HELD, "The printer accepted the Start but did not report this job's file as running (it reported: $seen). The Start was not sent again.")
                SendResult(false, job, "The printer accepted the Start, but it does not report that it is printing this file, and the Start was not sent again. The printer reports: $seen. Check the printer, then say in the job list whether it started.")
            }
            is StartOutcome.NotSent -> {
                job = record(job.copy(startSent = false), JobState.FAILED, "The Start request never left this phone. The file is on the printer; nothing was started.")
                SendResult(false, job, "The file was uploaded, but the printer could not be reached to start it: ${outcome.detail}")
            }
            is StartOutcome.Rejected -> {
                job = record(job, JobState.FAILED, "The printer refused the Start. The file is on the printer; nothing was started.")
                SendResult(false, job, "The printer refused to start the print: ${outcome.detail}")
            }
            is StartOutcome.Unknown -> {
                job = record(job, JobState.START_UNCONFIRMED, "The Start was sent and no reply came back: ${outcome.detail}")
                var seen = ""; val other = OtherPrintWatch(job)
                val until = elapsed() + reconcileSeconds * 1000L
                while (true) {
                    val after = reconcile(link, job) { state, file -> other.saw(state, file); if (state.isNotEmpty()) seen = state }
                    if (after.state == JobState.PRINTING) return SendResult(true, after, "The print has started. The printer's answer was lost, and the printer shows this file running.")
                    if (elapsed() >= until) break
                    sleep(1000)
                }
                otherPrint(job, other, ::record)?.let { return it }
                job = record(job, JobState.HELD, "The Start reply was lost and the printer does not show this job. The Start was not sent again.")
                SendResult(false, job, "The printer did not confirm the Start, and it was not sent again (${outcome.detail}). The printer reports: ${seen.ifEmpty { "no answer" }}. Check the printer, then say in the job list whether it started.")
            }
        }
    }
}

/** True for a record that an interrupted send left behind and that a settle would change: see [StartSequence.settle]. */
fun leftBehind(job: Job): Boolean =
    (job.unresolved && job.state != JobState.HELD) || (!job.startSent && (job.state == JobState.UPLOADING || job.state == JobState.VERIFYING))

/** True for a record of a print that was started and whose end is not recorded yet. */
fun awaitsItsEnd(job: Job): Boolean = job.state == JobState.PRINTING

/** Of [addresses], those whose printer has a record an interrupted send left behind, or a print whose end is not recorded. Reads only. */
fun printersToSettle(jobs: List<Job>, addresses: List<String>): List<String> = addresses.filter { address -> jobs.any { samePrinter(it.printer, address) && (leftBehind(it) || awaitsItsEnd(it)) } }

/**
 * Whether the calling thread is the one that draws the screen. The app sets it once, at its start; on a computer, in
 * tests, there is no such thread. [SendOwner] refuses to work on that thread.
 */
object SendThread { @Volatile var isScreenThread: () -> Boolean = { false } }

/**
 * The one owner of every send in this app. There is one per process, the app runs as one process, and nothing else
 * can make a [StartSequence]: so there is one set of printer locks, and "one send per printer at a time" (R5) holds
 * for the screens, the background monitor and the widget alike. They ask here and never send themselves.
 *
 * The calls block until the job is settled; run them off the main thread.
 */
class SendOwner private constructor(private val folder: File, directorySync: DirectorySync) {
    val journal = JobJournal(folder, directorySync)
    private val locks = PrinterLocks()
    private val sequence = StartSequence(journal, locks)

    fun send(link: PrinterLink, request: SendRequest): SendResult { offTheScreenThread(); return sequence.send(link, request) }
    /** Null when it did not run because a send to that printer is under way. */
    fun settle(link: PrinterLink): List<Job>? { offTheScreenThread(); return sequence.settle(link) }
    private fun offTheScreenThread() = check(!SendThread.isScreenThread()) { "A send waits on the printer for up to minutes, so it never runs on the thread that draws the screen." }
    fun sendingNow(printer: String): Boolean = locks.sendingNow(printer)

    companion object {
        @Volatile private var only: SendOwner? = null
        /** The owner, made on first use. Asking for it with another folder is a mistake in the program and fails loudly. */
        fun get(folder: File, directorySync: DirectorySync): SendOwner = synchronized(this) {
            only?.let { check(it.folder.absoluteFile == folder.absoluteFile) { "one job journal per app" }; return it }
            SendOwner(folder, directorySync).also { only = it }
        }
    }
}
