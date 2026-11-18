package com.nozzleitall.companion.jobs

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Rule R1 on a real phone: a save counts only when the record and its folder have reached storage. */
class JobJournalOnDeviceTest {
    private val sha = "0123456789abcdef".repeat(4)
    private fun fresh(): File = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "jobs-test-" + System.nanoTime()).also { it.mkdirs() }

    @Test fun theFolderCanBeForcedToStorageOnThisPhone() {
        val d = fresh()
        try { assertTrue("the system call route", androidDirectorySync.sync(d)) } finally { d.deleteRecursively() }
    }

    @Test fun whatThePlainRouteDoesOnThisPhoneIsRecorded() {
        val d = fresh()
        try { android.util.Log.i("JobJournalOnDeviceTest", "channelDirectorySync on this phone: " + channelDirectorySync.sync(d)) } finally { d.deleteRecursively() }
    }

    @Test fun aJobIsSavedReadBackAndHoldsItsPrinter() {
        val d = fresh()
        try {
            val journal = JobJournal(d, androidDirectorySync)
            val id = "11111111-2222-3333-4444-555555555555"
            var job = journal.save(Job(id, "192.168.1.50", sha, remoteName("cube.gcode", sha, id), false, JobState.UPLOADING, bytes = 10, start = true), JobState.UPLOADING)
            assertNotNull("saved", job)
            job = journal.save(job!!.copy(startSent = true), JobState.STARTING); assertNotNull(job)
            val again = JobJournal(d, androidDirectorySync)
            assertEquals(job, again.loadAll().jobs.single()); assertNotNull(again.mayHold("192.168.1.50"))
            assertTrue(d.listFiles()!!.none { it.name.endsWith(".tmp") })
        } finally { d.deleteRecursively() }
    }

    @Test fun aFolderThatIsNotThereCannotBeSynced() {
        val d = fresh()
        try { assertTrue(!androidDirectorySync.sync(File(d, "missing"))) } finally { d.deleteRecursively() }
    }

    @Test fun aPlainFileIsNotTakenForAFolder() {
        val d = fresh()
        try { val f = File(d, "file"); f.writeText("x"); assertTrue(!androidDirectorySync.sync(f)) } finally { d.deleteRecursively() }
    }
}
