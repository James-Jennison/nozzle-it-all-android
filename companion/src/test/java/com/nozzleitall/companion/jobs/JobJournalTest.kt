package com.nozzleitall.companion.jobs

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JobJournalTest {
    private val sha = "0123456789abcdef".repeat(4)
    private fun dir(): File = Files.createTempDirectory("jobs").toFile()
    private fun job(id: String = "11111111-2222-3333-4444-555555555555", printer: String = "192.168.1.50") =
        Job(id, printer, sha, remoteName("cube.gcode", sha, id), false, JobState.UPLOADING, bytes = 10, start = true, createdAt = 5)
    private var clock = 1000L
    private fun journal(d: File, sync: DirectorySync = channelDirectorySync) = JobJournal(d, sync, now = { clock++ })

    @Test fun aSavedJobReadsBackAsItWasWritten() {
        val d = dir(); val j = journal(d)
        val saved = j.save(job(), JobState.UPLOADING)!!
        assertEquals(listOf(saved), j.loadAll().jobs); assertTrue(j.loadAll().unreadable.isEmpty())
        assertEquals(listOf("UPLOADING"), saved.events.map { it.state })
        assertTrue("no half-written file is left", d.listFiles()!!.none { it.name.endsWith(".tmp") })
    }

    @Test fun theFolderOnAPlainFileSystemCanBeForcedToStorage() { assertTrue(channelDirectorySync.sync(dir())) }

    @Test fun aStateIsListedWhenEnteredAndDecisionsAreNoted() {
        val j = journal(dir())
        var x = j.save(job(), JobState.UPLOADING)!!
        x = j.save(x, JobState.VERIFYING)!!
        x = j.save(x, JobState.VERIFYING, event = "read back matched")!!
        x = j.save(x.copy(startSent = true), JobState.STARTING)!!
        x = j.save(x, JobState.PRINTING, message = "The printer reports this file running.")!!
        assertEquals(listOf("UPLOADING", "VERIFYING", "read back matched", "STARTING", "PRINTING"), x.events.map { it.state })
        assertEquals("The printer reports this file running.", x.message)
        assertEquals(x, j.loadAll().jobs.single())
    }

    @Test fun whenTheWriteFailsNothingIsReturnedSoNothingMayBeSent() {
        val d = dir(); val file = File(d, "not-a-folder"); file.writeText("x")
        assertNull(journal(file).save(job(), JobState.UPLOADING))
    }

    @Test fun whenTheFolderCannotBeForcedToStorageTheSaveCountsAsFailed() {
        assertNull(journal(dir(), DirectorySync { false }).save(job(), JobState.UPLOADING))
    }

    @Test fun aJobWhoseStartWasSentAndNotSettledHoldsItsPrinter() {
        val j = journal(dir())
        var x = j.save(job(), JobState.UPLOADING)!!
        assertNull(j.unresolved("192.168.1.50")); assertNull(j.mayHold("192.168.1.50"))
        x = j.save(x.copy(startSent = true), JobState.STARTING)!!
        assertEquals(x.id, j.unresolved("http://192.168.1.50:7125")!!.id); assertNotNull(j.mayHold("192.168.1.50"))
        assertNull("another printer is not held", j.unresolved("192.168.1.51"))
        x = j.save(x, JobState.START_UNCONFIRMED)!!; assertNotNull(j.unresolved("192.168.1.50"))
        x = j.save(x, JobState.HELD)!!; assertNotNull(j.unresolved("192.168.1.50"))
        j.save(x, JobState.PRINTING)!!; assertNull(j.unresolved("192.168.1.50")); assertNull(j.mayHold("192.168.1.50"))
    }

    @Test fun recordsThatCannotBeTrustedAreListedNotGuessedAtAndHoldEveryPrinter() {
        val d = dir(); val j = journal(d)
        j.save(job(), JobState.UPLOADING)!!
        File(d, "22222222-2222-3333-4444-555555555555.json").writeText("{\"jobId\":")
        File(d, "33333333-2222-3333-4444-555555555555.json").writeText(File(d, "11111111-2222-3333-4444-555555555555.json").readText())
        File(d, ".hidden.json").writeText("x"); File(d, "notes.txt").writeText("x")
        val r = j.loadAll()
        assertEquals(1, r.jobs.size)
        assertEquals(listOf("22222222-2222-3333-4444-555555555555.json", "33333333-2222-3333-4444-555555555555.json"), r.unreadable)
        assertNotNull(j.mayHold("192.168.1.50")); assertNotNull(j.mayHold("10.0.0.9"))
        assertEquals("{\"jobId\":", File(d, "22222222-2222-3333-4444-555555555555.json").readText())
    }

    @Test fun anUnreadableRecordCanBeSetAsideKeptAndThenHoldsNothing() {
        val d = dir(); val j = journal(d)
        val good = j.save(job(), JobState.UPLOADING)!!
        File(d, "22222222-2222-3333-4444-555555555555.json").writeText("{\"jobId\":")
        assertNotNull(j.mayHold("192.168.1.50"))
        assertNull("a record that can be read is not set aside", j.setAside(good.id + ".json"))
        assertNull(j.setAside("../outside.json")); assertNull(j.setAside("missing.json")); assertNull(j.setAside(".hidden.json"))
        val kept = j.setAside("22222222-2222-3333-4444-555555555555.json")!!
        assertEquals("{\"jobId\":", kept.readText()); assertEquals("unreadable", kept.parentFile!!.name)
        assertNull(j.mayHold("192.168.1.50")); assertTrue(j.loadAll().unreadable.isEmpty()); assertEquals(1, j.loadAll().jobs.size)
    }

    @Test fun onceMovedTheRecordIsReportedMovedEvenIfTheFoldersCouldNotBeForcedToStorage() {
        val d = dir(); File(d, "22222222-2222-3333-4444-555555555555.json").writeText("junk")
        val kept = JobJournal(d, DirectorySync { false }, now = { 7 }).setAside("22222222-2222-3333-4444-555555555555.json")
        assertNotNull(kept); assertEquals("junk", kept!!.readText()); assertTrue(!File(d, "22222222-2222-3333-4444-555555555555.json").exists())
    }

    @Test fun twoRecordsSetAsideAtTheSameMomentAreBothKept() {
        val d = dir(); val j = JobJournal(d, channelDirectorySync, now = { 7 })
        File(d, "22222222-2222-3333-4444-555555555555.json").writeText("one"); val a = j.setAside("22222222-2222-3333-4444-555555555555.json")!!
        File(d, "22222222-2222-3333-4444-555555555555.json").writeText("two"); val b = j.setAside("22222222-2222-3333-4444-555555555555.json")!!
        assertEquals("one", a.readText()); assertEquals("two", b.readText())
    }

    @Test fun leftoverWritesAndOtherFilesHoldNothing() {
        val d = dir(); val j = journal(d)
        j.save(job(), JobState.UPLOADING)!!
        File(d, ".11111111-2222-3333-4444-555555555555.json.abc.tmp").writeText("{"); File(d, "notes.txt").writeText("x"); File(d, "unreadable").mkdirs()
        assertNull(j.mayHold("192.168.1.50"))
    }

    @Test fun updatesReReadTheRecordSoTwoWritersCannotOverwriteEachOther() {
        val j = journal(dir())
        val stale = j.save(job(), JobState.UPLOADING)!!
        j.update(stale.id) { it.copy(assessment = "success") to it.state }
        val after = j.update(stale.id) { it.copy(progress = 0.5) to JobState.VERIFYING }!!
        assertEquals("success", after.assessment); assertEquals(0.5, after.progress, 0.0); assertEquals(JobState.VERIFYING, after.state)
        assertNull(j.update("44444444-2222-3333-4444-555555555555") { it to it.state })
        assertNull(j.update("../../etc") { it to it.state })
    }

    @Test fun aRecordIsNeverSetAsideThroughALinkToSomewhereElse() {
        val d = dir(); val j = journal(d); val elsewhere = dir()
        File(d, "broken.json").writeText("{ not a record")
        Files.createSymbolicLink(File(d, "unreadable").toPath(), elsewhere.toPath())
        assertNull(j.setAside("broken.json"))
        assertTrue(File(d, "broken.json").isFile); assertTrue(elsewhere.listFiles()!!.isEmpty())
        assertNotNull("it still holds the printers", j.mayHold("192.168.1.50"))
    }

    @Test fun aFileFarTooLargeToBeARecordIsNotReadAndCanBeSetAside() {
        val d = dir(); val j = journal(d)
        java.io.RandomAccessFile(File(d, "huge.json"), "rw").use { it.setLength(MAX_RECORD_BYTES + 1) }
        assertEquals(listOf("huge.json"), j.loadAll().unreadable)
        assertNotNull(j.mayHold("192.168.1.50"))
        assertNotNull(j.setAside("huge.json"))
        assertNull(j.mayHold("192.168.1.50"))
    }
}
