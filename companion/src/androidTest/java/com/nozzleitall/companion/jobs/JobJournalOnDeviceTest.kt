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

    /** On this phone's own JSON reader, which is not the one the unit tests run on. */
    @Test fun aPrintersAnswerIsReadOnThisPhoneAsTheDesktopReadsIt() {
        // A name written twice: the last one counts, as on the desktop.
        val twice = parseStandardJson("{\"print_stats\":{\"state\":\"printing\"},\"print_stats\":{\"state\":\"standby\"}}")
        assertEquals("standby", twice!!.getJSONObject("print_stats").getString("state"))
        // What this phone's reader would take and the desktop's would not.
        for (text in listOf("{'print_stats':{'state':'standby'}}", "{\"a\":NaN}", "{\"a\":1} // note", "{a:1}", "{\"a\":1e999}"))
            assertEquals(text, null, parseStandardJson(text))
        val status = parseStandardJson("{\"print_stats\":{\"state\":\"standby\"},\"print_task_config\":{\"filament_exist\":[true,1]},\"extruder\":{\"nozzle_diameter\":0.4}}")!!
        assertEquals(BlockerKind.None, u1StartBlocker(GcodeFacts("Snapmaker U1", listOf(0.4)), status, listOf(0), true).kind)
        assertEquals(BlockerKind.ToolheadUnknown, u1StartBlocker(GcodeFacts("Snapmaker U1", listOf(0.4)), status, listOf(1), true).kind)
    }
}
