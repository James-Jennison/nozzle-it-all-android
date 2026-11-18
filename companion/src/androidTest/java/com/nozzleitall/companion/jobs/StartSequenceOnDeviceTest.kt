package com.nozzleitall.companion.jobs

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * The send-and-start sequence on a real phone, with this phone's own network code, JSON reader and storage, against
 * the U1 simulator. Runs only when the simulator's address is given (-e sim http://127.0.0.1:7341); never against a
 * real printer.
 */
class StartSequenceOnDeviceTest {
    private val sim: String = InstrumentationRegistry.getArguments().getString("sim") ?: ""
    private val files: File get() = InstrumentationRegistry.getInstrumentation().targetContext.filesDir
    private fun post(path: String, body: String = "{}") {
        val http = URL(sim + path).openConnection() as HttpURLConnection
        http.requestMethod = "POST"; http.doOutput = true; http.setRequestProperty("Content-Type", "application/json")
        http.outputStream.use { it.write(body.toByteArray()) }
        assertTrue("$path: ${http.responseCode}", http.responseCode in 200..299); http.disconnect()
    }
    private fun state(): JSONObject = JSONObject(URL("$sim/sim/state").readText())
    private lateinit var dir: File
    private lateinit var gcode: File
    private fun journal() = JobJournal(dir, androidDirectorySync)
    private fun sequence(journal: JobJournal) = StartSequence(journal, PrinterLocks(), sleep = { Thread.sleep(200) }, confirmSeconds = 10, reconcileSeconds = 10)
    private fun request() = SendRequest("cube.gcode", gcode, true, StartOptions(listOf(0), bedLevel = false))

    @Before fun fresh() {
        assumeTrue("no simulator given", sim.isNotEmpty())
        post("/sim/reset")
        dir = File(files, "jobs-test-" + System.nanoTime()).also { it.mkdirs() }
        gcode = File(dir.parentFile, "cube-" + System.nanoTime() + ".gcode").also { it.writeText("; printer_model = Snapmaker U1\n; nozzle_diameter = 0.4,0.4,0.4,0.4\nG28\n" + "G1 X1\n".repeat(200000)) }
    }

    /** What a test made on this phone it takes away again. */
    @org.junit.After fun tidy() { if (this::dir.isInitialized) { dir.deleteRecursively(); gcode.delete(); extra?.deleteRecursively() } }
    private var extra: File? = null

    @Test fun aFileIsSentCheckedAndStartedOnceFromThisPhone() {
        val journal = journal()
        val result = sequence(journal).send(U1HttpLink(sim, readBackChunk = 256 * 1024), request())
        assertTrue(result.sentence, result.ok)
        val job = journal.loadAll().jobs.single()
        assertEquals(JobState.PRINTING, job.state); assertEquals(job.sha256, job.uploadedSha256)
        assertEquals(1, state().getInt("startRequests")); assertEquals(1, state().getInt("startsExecuted"))
        assertEquals(job.remotePath, state().getJSONObject("printStats").getString("filename"))
    }

    @Test fun aLostAnswerIsSettledFromThePrinterOnThisPhone() {
        post("/sim/fault", """{"silent_start":1}""")
        val journal = journal()
        val result = sequence(journal).send(U1HttpLink(sim, replyMillis = 3_000), request())
        assertTrue(result.sentence, result.ok)
        assertTrue(journal.loadAll().jobs.single().recoveredFromLostAck)
        assertEquals(1, state().getInt("startRequests"))
    }

    @Test fun aStartThatNeverArrivedIsHeldAndANewLaunchSendsNothing() {
        post("/sim/fault", """{"lose_start":1}""")
        val first = sequence(journal()).send(U1HttpLink(sim, replyMillis = 3_000), request())
        assertFalse(first.ok)
        // A new launch: new objects over the same folder on this phone's storage.
        val relaunched = journal()
        assertEquals(JobState.HELD, relaunched.loadAll().jobs.single().state)
        val again = sequence(relaunched)
        again.settle(U1HttpLink(sim))
        val second = again.send(U1HttpLink(sim), request())
        assertFalse(second.ok); assertTrue(second.sentence.contains("never confirmed"))
        assertEquals(0, state().getInt("startRequests")); assertEquals(0, state().getInt("startsExecuted"))
    }

    @Test fun aBusyPrinterIsSentNothingFromThisPhone() {
        assertTrue(sequence(journal()).send(U1HttpLink(sim), request()).ok)
        extra = File(files, "jobs-test-" + System.nanoTime()).also { it.mkdirs() }
        val other = JobJournal(extra!!, androidDirectorySync)
        val result = sequence(other).send(U1HttpLink(sim), request())
        assertFalse(result.ok); assertTrue(result.sentence, result.sentence.contains("The printer is printing")); assertTrue(other.loadAll().jobs.isEmpty())
    }
}
