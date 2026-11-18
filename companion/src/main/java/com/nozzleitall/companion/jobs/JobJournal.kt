package com.nozzleitall.companion.jobs

import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID

/** Forces a folder's own entry to storage, so that a rename in it survives a power loss. False when it could not. */
fun interface DirectorySync { fun sync(dir: File): Boolean }

/**
 * The plain way, for tests on a computer. The phone must be given androidDirectorySync: there is no default, so that the
 * wrong one cannot be picked by leaving it out.
 */
val channelDirectorySync = DirectorySync { dir ->
    try { FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }; true } catch (e: Exception) { false }
}

class Records(val jobs: List<Job>, val unreadable: List<String>)

/** A job record is a few kilobytes. A file far beyond that is not read into memory; it counts as unreadable. */
const val MAX_RECORD_BYTES = 4L * 1024 * 1024

/**
 * The job records, one file per job, in one folder (start-safety contract, rules R1, R2 and R6; the desktop's
 * `U1JobJournal.cpp` is the reference).
 *
 * R1: [save] returns the saved job only when the record has reached storage: written to a file of its own, forced to
 * storage, renamed over the record, and the folder forced too. On anything else it returns null and the caller must
 * not take the action the state describes. The record may then be newer on storage than the caller believes; that is
 * the safe side, since a record that says a start was sent holds the printer.
 *
 * One journal object per folder per process, and every call under its lock. Other processes are kept out by the
 * rule that a single component owns every send (contract section 8, point 6), not by this class.
 */
class JobJournal(private val dir: File, private val directorySync: DirectorySync, private val now: () -> Long = System::currentTimeMillis) {
    private val lock = Any()

    /**
     * Records [job] as being in [state]. An [event] is a decision or a finding noted in the job's history; a state is
     * listed when it is entered, not again each time something else is noted.
     */
    fun save(job: Job, state: JobState, message: String = "", event: String = ""): Job? = synchronized(lock) {
        if (!isJobId(job.id)) return null
        val events = job.events.toMutableList()
        if (event.isNotEmpty()) events += JobEvent(event, now())
        if (job.events.isEmpty() || job.state != state || (event.isEmpty() && job.events.last().state != state.wire)) events += JobEvent(state.wire, now())
        val next = job.copy(state = state, message = message.ifEmpty { job.message }, events = events)
        if (writeDurably(File(dir, next.id + ".json"), jobToJson(next).toString(2))) next else null
    }

    /**
     * Re-reads the record before changing it, so that two writers cannot overwrite each other, all under the journal's
     * lock. [change] is given the record as it is on storage and returns it with fields changed, and the state it is now
     * in; null from [change] means "leave it", and the record as read is returned without a write. The history and the
     * state are the journal's to keep: whatever [change] did to `events` or `state` on the job itself is not used.
     * Null: the record could not be read, or the write failed. Nothing may be sent on a null.
     */
    fun update(id: String, message: String = "", event: String = "", change: (Job) -> Pair<Job, JobState>?): Job? = synchronized(lock) {
        if (!isJobId(id)) return null
        val current = read(File(dir, "$id.json")) ?: return null
        val (changed, state) = change(current) ?: return current
        save(changed.copy(events = current.events, state = current.state), state, message, event)
    }

    fun loadAll(): Records = synchronized(lock) {
        val jobs = mutableListOf<Job>(); val unreadable = mutableListOf<String>()
        for (file in dir.listFiles().orEmpty().sortedBy { it.name }) {
            if (!file.isFile || !file.name.endsWith(".json") || file.name.startsWith(".")) continue
            val job = read(file)
            if (job != null && job.id + ".json" == file.name) jobs += job else unreadable += file.name
        }
        Records(jobs.sortedBy { it.createdAt }, unreadable)
    }

    /**
     * The job that holds [printer], if any: one whose start was recorded as sent and has not been settled. While
     * there is one, nothing is sent to that printer (R6). A record that cannot be read may be such a job, so
     * [mayHold] has to be asked as well.
     */
    fun unresolved(printer: String): Job? = loadAll().jobs.firstOrNull { it.unresolved && samePrinter(it.printer, printer) }

    /**
     * Whether a start to [printer] must be refused because of the records: an unresolved job on it, or any record
     * that cannot be read (it cannot be shown not to be one). The sentence says which.
     */
    fun mayHold(printer: String): String? {
        val records = loadAll()
        records.jobs.firstOrNull { it.unresolved && samePrinter(it.printer, printer) }?.let {
            return "An earlier print to this printer (${it.origin.fileName.ifBlank { it.remotePath }}) was started and its outcome is not settled. Settle that one first."
        }
        // Stricter than the desktop, which looks only at the records it can read. A record that cannot be read may be the
        // record of a start that was sent, so it is not passed over; [setAside] is the person's way out.
        if (records.unreadable.isNotEmpty()) return "A job record on this phone cannot be read (${records.unreadable.first()}), so it cannot be shown that no earlier start is still unsettled. Nothing was sent. You can set that record aside in the job list."
        return null
    }

    /**
     * The way out when a record cannot be read: it is moved, unchanged, into the folder `unreadable` beside the
     * records, where it no longer holds any printer and can still be looked at. Only ever on the person's own word,
     * after being shown what the file says and told that a print started earlier may be the one it recorded.
     *
     * Refused (null, nothing moved) for a record that can be read, and for a file whose bytes could not be read at
     * all: that may pass, and a record must not be set aside because storage hiccuped. Once the file has been moved
     * the place it went to is returned, whether or not the folders could then be forced to storage: if they could not,
     * a power loss may bring the record back, and it then holds the printers again, which is the safe side.
     */
    fun setAside(fileName: String): File? = synchronized(lock) {
        if (fileName.contains('/') || fileName.contains('\\') || !fileName.endsWith(".json") || fileName.startsWith(".")) return null
        val file = File(dir, fileName)
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) return null
        // A file too large to be a record is not read: it is unreadable as it stands.
        if (file.length() <= MAX_RECORD_BYTES) {
            val text = try { file.readText(Charsets.UTF_8) } catch (e: Exception) { return null }
            jobFromJson(text)?.let { if (it.id + ".json" == fileName) return null }
        }
        val kept = File(dir, "unreadable")
        // The place records are kept in is a real folder inside the journal's own, never a link to somewhere else.
        if (Files.isSymbolicLink(kept.toPath())) return null
        if (!kept.isDirectory && !kept.mkdirs()) return null
        val to = File(kept, fileName.removeSuffix(".json") + "." + now() + "." + UUID.randomUUID().toString().take(8) + ".json")
        try { Files.move(file.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE) } catch (e: Exception) { return null }
        directorySync.sync(dir); directorySync.sync(kept)
        to
    }

    private fun read(file: File): Job? = if (file.length() > MAX_RECORD_BYTES) null else try { jobFromJson(file.readText(Charsets.UTF_8)) } catch (e: Exception) { null }

    private fun writeDurably(target: File, text: String): Boolean {
        val parent = target.parentFile ?: return false
        if (!parent.isDirectory && !parent.mkdirs()) return false
        // A name of its own for every write: two writers can never share one.
        val tmp = File(parent, "." + target.name + "." + UUID.randomUUID() + ".tmp")
        try {
            FileOutputStream(tmp).use { out -> out.write(text.toByteArray(Charsets.UTF_8)); out.flush(); out.fd.sync() }
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: Exception) {
            tmp.delete()
            return false
        }
        return directorySync.sync(parent)
    }
}
