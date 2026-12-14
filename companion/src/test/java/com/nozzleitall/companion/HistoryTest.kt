package com.nozzleitall.companion

import com.nozzleitall.companion.jobs.Filament
import com.nozzleitall.companion.jobs.Job
import com.nozzleitall.companion.jobs.JobState
import com.nozzleitall.companion.jobs.Origin
import com.nozzleitall.companion.jobs.jobFromJson
import java.io.File
import java.util.TimeZone
import net.jamesjennison.klippercompanion.PrinterKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryTest {
    private val utc = TimeZone.getTimeZone("UTC")
    private fun job(id: String, state: JobState, created: Long, printer: String = "192.168.1.243", sent: Boolean = true, origin: Origin = Origin(fileName = "$id.gcode"), started: Long = 0, ended: Long = 0, message: String = "") =
        Job(id, printer, "a".repeat(64), "remote-$id.gcode", sent, state, message = message, createdAt = created, startedAt = started, endedAt = ended, origin = origin)
    private val u1 = SavedPrinter("p1", "Snapmaker U1", "http://192.168.1.243/", PrinterKind.SNAPMAKER_U1)

    @Test fun theNewestRecordIsFirstAndAPrinterIsCalledByItsSavedName() {
        val lines = historyLines(listOf(job("old", JobState.COMPLETED, 1_000_000), job("new", JobState.PRINTING, 2_000_000, printer = "192.168.1.243:7125"), job("gone", JobState.FAILED, 1_500_000, printer = "10.0.0.9:8080")), listOf(u1), utc)
        assertEquals(listOf("new", "gone", "old"), lines.map { it.id })
        assertEquals("Snapmaker U1", lines[0].printer); assertEquals("10.0.0.9:8080", lines[1].printer); assertEquals("new.gcode", lines[0].file)
        assertEquals("1 Jan 1970, 00:33", lines[0].whenText)
    }

    @Test fun everyStateIsSaidInTheDesktopsWordsAndNoneIsSoftened() {
        val words = JobState.entries.associateWith { historyState(job("x", it, 1)) }
        assertEquals(JobState.entries.size, words.values.toSet().size)
        assertEquals("Held: Start not confirmed", words[JobState.HELD]); assertEquals("Not started: another print was running", words[JobState.OTHER_PRINT])
        for (s in listOf(JobState.HELD, JobState.START_UNCONFIRMED, JobState.FAILED, JobState.OTHER_PRINT)) assertEquals(Tone.PROBLEM, historyTone(job("x", s, 1)))
        assertEquals(Tone.QUIET, historyTone(job("x", JobState.COMPLETED, 1)))
    }

    @Test fun theDetailsSayWhatTheRecordKnowsAndNothingItDoesNot() {
        val origin = Origin(fileName = "boat.3mf", plateName = "Plate 2", estimatedTime = "1h 20m", filaments = listOf(Filament(true, "Generic PLA", "PLA", "#FF0000", 12.34), Filament(false, "unused", "PETG"), Filament(true, "", "", "", 0.0)))
        val done = historyLines(listOf(job("a", JobState.COMPLETED, 3_600_000, origin = origin, started = 3_600_000, ended = 3_600_000 + 65 * 60_000, message = "Finished.")), emptyList(), utc).single()
        assertEquals(listOf("Finished.", "Plate: Plate 2", "Started 1 Jan 1970, 01:00", "Ended 1 Jan 1970, 02:05, after 1 h 5 min", "Estimated: 1h 20m", "Toolhead 1: Generic PLA, PLA, 12.3 g", "Toolhead 3: filament"), done.details)
        val bare = historyLines(listOf(job("b", JobState.UPLOADED, 1, sent = false, origin = Origin())), emptyList(), utc).single()
        assertEquals("remote-b.gcode", bare.file); assertEquals(listOf("No Start was sent for this job."), bare.details)
    }

    @Test fun aLengthThatIsNotKnownIsNotMadeUp() {
        assertEquals("", historyLength(0, 5)); assertEquals("", historyLength(10, 5)); assertEquals("under a minute", historyLength(1, 59_000)); assertEquals("12 min", historyLength(1, 12 * 60_000 + 1)); assertEquals("2 h", historyLength(1, 120 * 60_000 + 1))
    }

    @Test fun wordsFromARecordArePlainAndBounded() {
        val line = historyLines(listOf(job("c", JobState.FAILED, 1, origin = Origin(fileName = "a\u0000b\n\u202Egnp.exe" + "x".repeat(300)), message = "m".repeat(2000))), emptyList(), utc).single()
        assertTrue(line.file.length <= 120 && line.file.none { it.isISOControl() }); assertTrue(line.file.startsWith("abgnp.exe")); assertTrue(line.details.first().length <= 600)
    }

    @Test fun unreadableRecordsAreCountedInWords() {
        assertNull(historyUnreadable(0)); assertTrue(historyUnreadable(1)!!.startsWith("One job record")); assertTrue(historyUnreadable(3)!!.startsWith("3 job records"))
    }

    @Test fun theRecordsTheDesktopAndThisAppWriteAllMakeALine() {
        for (folder in listOf("desktop-written", "derived")) {
            val files = File(javaClass.classLoader!!.getResource("job-records/$folder")!!.toURI()).listFiles()!!.filter { it.name.endsWith(".json") }
            assertTrue(files.isNotEmpty())
            val jobs = files.mapNotNull { jobFromJson(it.readText()) }
            assertEquals(jobs.size, historyLines(jobs, listOf(u1), utc).size)
        }
        val other = jobFromJson(File(javaClass.classLoader!!.getResource("job-records/derived/other-print-running.json")!!.toURI()).readText())!!
        val line = historyLines(listOf(other), emptyList(), utc).single()
        assertEquals("Not started: another print was running", line.state); assertTrue(line.details.first().contains("someone-elses-benchy.gcode"))
    }

    @Test fun theNotebookWrittenOnTheDesktopIsShownWithItsPhotosCounted() {
        val base = jobFromJson(File(javaClass.classLoader!!.getResource("job-records/desktop-written/failed-with-notebook.json")!!.toURI()).readText())!!
        val job = base.copy(notes = "Retraction up\nnext time", tags = listOf("stringing", "hair"), photos = listOf("a.jpg", "b.png"))
        val details = historyLines(listOf(job), emptyList(), utc).single().details
        assertTrue(details.contains("Tags: stringing, hair"))
        assertTrue(details.contains("Notes: Retraction up next time"))
        assertTrue(details.contains("2 photos, kept on the desktop"))
        val plainJob = base.copy(notes = "", tags = emptyList(), photos = emptyList())
        assertTrue(historyLines(listOf(plainJob), emptyList(), utc).single().details.none { it.startsWith("Tags") || it.startsWith("Notes") || it.contains("photo") })
    }
}
