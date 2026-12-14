package com.nozzleitall.companion

import com.nozzleitall.companion.jobs.Job
import com.nozzleitall.companion.jobs.JobState
import com.nozzleitall.companion.jobs.samePrinter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The history screen: what this phone's own job records say, newest first. It reads; it sends nothing and changes no
 * record. The records are the phone's, so the history is there on the home network with no service and no account.
 *
 * Every word shown that came from a record (a file's name, a message, a filament's name) was written by this app or by
 * the desktop, and is still shown as plain text only.
 */
data class HistoryLine(val id: String, val file: String, val printer: String, val state: String, val tone: Tone, val whenText: String, val details: List<String>)

/** A record's state in the desktop's words (U1JobHistoryPanel), so the two apps say the same thing about the same record. */
fun historyState(job: Job): String = when (job.state) {
    JobState.UPLOADING -> "Uploading"
    JobState.VERIFYING -> "Checking the uploaded file"
    JobState.STARTING -> "Start sent"
    JobState.START_UNCONFIRMED -> "Start not confirmed"
    JobState.HELD -> "Held: Start not confirmed"
    JobState.PRINTING -> "Printing"
    JobState.UPLOADED -> "Uploaded, not started"
    JobState.COMPLETED -> "Finished"
    JobState.CANCELLED -> "Cancelled"
    JobState.FAILED -> "Failed"
    JobState.OTHER_PRINT -> "Not started: another print was running"
}

fun historyTone(job: Job): Tone = when (job.state) {
    JobState.UPLOADING, JobState.VERIFYING, JobState.STARTING, JobState.PRINTING -> Tone.ACTIVE
    JobState.START_UNCONFIRMED, JobState.HELD, JobState.FAILED, JobState.OTHER_PRINT -> Tone.PROBLEM
    JobState.UPLOADED, JobState.COMPLETED, JobState.CANCELLED -> Tone.QUIET
}

/** "1 h 5 min", "12 min", "under a minute". Empty for a time that is not known or runs backwards. */
fun historyLength(fromMillis: Long, toMillis: Long): String {
    if (fromMillis <= 0 || toMillis < fromMillis) return ""
    val minutes = (toMillis - fromMillis) / 60_000
    return when { minutes < 1 -> "under a minute"; minutes < 60 -> "$minutes min"; minutes % 60 == 0L -> "${minutes / 60} h"; else -> "${minutes / 60} h ${minutes % 60} min" }
}

/** Control characters and the invisible ones that change the direction or joining of text are dropped. */
private fun plain(text: String, most: Int): String = text.filter { !it.isISOControl() && Character.getType(it) != Character.FORMAT.toInt() }.trim().let { if (it.length > most) it.take(most - 1) + "…" else it }

/**
 * The records as lines, newest first. [saved] gives a printer its name; a record whose printer is no longer saved is
 * shown by the address it was sent to. A record in a state that a start is still open on is not hidden or softened.
 */
fun historyLines(jobs: List<Job>, saved: List<SavedPrinter>, zone: TimeZone = TimeZone.getDefault()): List<HistoryLine> {
    val stamp = SimpleDateFormat("d MMM yyyy, HH:mm", Locale.ENGLISH).apply { timeZone = zone }
    fun at(millis: Long) = if (millis > 0) stamp.format(Date(millis)) else ""
    return jobs.sortedWith(compareByDescending<Job> { it.createdAt }.thenBy { it.id }).map { job ->
        val file = plain(job.origin.fileName.ifBlank { job.remotePath }, 120)
        val printer = saved.firstOrNull { samePrinter(job.printer, it.address) }?.label ?: plain(job.printer, 80)
        val details = buildList {
            if (job.message.isNotBlank()) add(plain(job.message, 600))
            if (job.origin.plateName.isNotBlank() || job.origin.plate > 0) add("Plate: " + plain(job.origin.plateName.ifBlank { job.origin.plate.toString() }, 60))
            if (job.startedAt > 0) add("Started ${at(job.startedAt)}")
            if (job.endedAt > 0) add("Ended ${at(job.endedAt)}" + historyLength(job.startedAt, job.endedAt).let { if (it.isEmpty()) "" else ", after $it" })
            if (job.state == JobState.PRINTING && job.progress > 0) add("${(job.progress * 100).toInt().coerceIn(0, 100)}% when last read")
            if (job.origin.estimatedTime.isNotBlank()) add("Estimated: " + plain(job.origin.estimatedTime, 40))
            val used = job.origin.filaments.withIndex().filter { it.value.used }
            for ((slot, f) in used) add("Toolhead ${slot + 1}: " + plain(listOf(f.name, f.type).filter { it.isNotBlank() }.distinct().joinToString(", ").ifBlank { "filament" }, 60) +
                if (f.grams > 0 && f.grams.isFinite()) ", %.1f g".format(Locale.ENGLISH, f.grams) else "")
            if (!job.startSent) add("No Start was sent for this job.")
            // The print notebook, written on the desktop. Its photos stay there; the phone says they exist.
            if (job.tags.isNotEmpty()) add("Tags: " + plain(job.tags.joinToString(", "), 200))
            if (job.notes.isNotBlank()) add("Notes: " + plain(job.notes.replace('\n', ' '), 600))
            if (job.observation.isNotBlank()) add("First layer, the AI service: " + plain(job.observation.replace('\n', ' '), 600))
            if (job.photos.isNotEmpty()) add(if (job.photos.size == 1) "1 photo, kept on the desktop" else "${job.photos.size} photos, kept on the desktop")
        }
        HistoryLine(job.id, file, printer, historyState(job), historyTone(job), at(job.createdAt), details)
    }
}

/** What is said above the list about records that could not be read. Null when there are none. */
fun historyUnreadable(count: Int): String? = when (count) {
    0 -> null
    1 -> "One job record on this phone could not be read and is not shown."
    else -> "$count job records on this phone could not be read and are not shown."
}
