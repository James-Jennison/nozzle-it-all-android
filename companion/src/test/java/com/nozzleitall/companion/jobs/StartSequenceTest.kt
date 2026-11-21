package com.nozzleitall.companion.jobs

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Contract section 4 against a printer that fails in a chosen way at a chosen step. */
class StartSequenceTest {
    private class Died : RuntimeException("the app was killed here")

    /** A U1 as the sequence sees it. What it holds and runs changes only through upload and start. */
    private inner class FakePrinter(override val address: String = "192.168.1.50") : PrinterLink {
        var state = "standby"; var running = ""
        var loaded = "[true,true,false,true]"
        var statusOverride: String? = null
        var uploadError: String? = null
        var corruptOnDisk = false; var readBackFails = false
        var onStart: (String) -> StartOutcome = { name -> state = "printing"; running = name; StartOutcome.Accepted }
        var beforeUpload: () -> Unit = {}; var beforeReadBack: () -> Unit = {}; var beforeStart: () -> Unit = {}
        var afterUpload: () -> Unit = {}
        val files = HashMap<String, ByteArray>()
        var uploads = 0; var starts = 0; var statusReads = 0
        val log = mutableListOf<String>()

        override fun statusText(): String? {
            statusReads++
            statusOverride?.let { return if (it == "none") null else it }
            return """{"result":{"eventtime":1.5,"status":{"print_stats":{"state":"$state","filename":"$running"},"print_task_config":{"filament_exist":$loaded},
                "extruder":{"nozzle_diameter":0.4},"extruder1":{"nozzle_diameter":0.4},"extruder2":{"nozzle_diameter":0.4},"extruder3":{"nozzle_diameter":0.6}}}}"""
        }
        override fun upload(remoteName: String, file: File): String? {
            beforeUpload(); uploads++; log += "upload"
            uploadError?.let { return it }
            files[remoteName] = file.readBytes().let { if (corruptOnDisk) it.copyOf(it.size).also { b -> b[0] = (b[0] + 1).toByte() } else it }
            afterUpload()
            return null
        }
        override fun readBackSha256(remoteName: String, expectedBytes: Long): String? {
            beforeReadBack(); log += "readBack"
            val bytes = files[remoteName] ?: return null
            if (readBackFails || bytes.size.toLong() != expectedBytes) return null
            return java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        }
        override fun start(remoteName: String, options: StartOptions): StartOutcome {
            beforeStart(); starts++; log += "start"
            return onStart(remoteName)
        }
    }

    private val dir: File = Files.createTempDirectory("jobs").toFile()
    private var syncOk: () -> Boolean = { true }
    private val journal = JobJournal(dir, { syncOk() })
    private val locks = PrinterLocks()
    private var slept = 0L
    private var clock = 0L
    private fun sequence() = StartSequence(journal, locks, sleep = { slept += it; clock += it }, elapsed = { clock }, confirmSeconds = 3, reconcileSeconds = 4)
    private val gcode: File = File(Files.createTempDirectory("prepared").toFile(), "cube.gcode").also {
        it.writeText("G28\nG1 X1\n; printer_model = Snapmaker U1\n; nozzle_diameter = 0.4,0.4,0.4,0.4\n")
    }
    private fun request(start: Boolean = true, map: List<Int> = listOf(0, 1)) = SendRequest("cube.gcode", gcode, start, StartOptions(toolheadMap = map))
    private fun onDisk(): List<Job> = journal.loadAll().jobs
    private fun states(job: Job) = job.events.map { it.state }

    @Test fun aPreparedFileIsSentCheckedAndStartedOnce() {
        val printer = FakePrinter()
        var recordWhenStartWasSent: Job? = null
        printer.beforeStart = { recordWhenStartWasSent = onDisk().single() }
        val result = sequence().send(printer, request())
        assertTrue(result.sentence, result.ok)
        val job = onDisk().single()
        assertEquals(JobState.PRINTING, job.state); assertTrue(job.startSent); assertFalse(job.unresolved)
        assertEquals(listOf("UPLOADING", "VERIFYING", "STARTING", "PRINTING"), states(job))
        assertEquals(listOf("upload", "readBack", "start"), printer.log)
        assertEquals(job.sha256, job.uploadedSha256)
        assertEquals("the record said so before the start left", JobState.STARTING, recordWhenStartWasSent!!.state)
        assertTrue(recordWhenStartWasSent!!.startSent)
        assertEquals(job.remotePath, printer.running)
        assertFalse(locks.sendingNow(printer.address))
    }

    @Test fun sendingWithoutStartingEndsAsUploaded() {
        val printer = FakePrinter(); printer.state = "printing"; printer.running = "someone-elses.gcode"
        val result = sequence().send(printer, request(start = false))
        assertTrue(result.ok); assertEquals(JobState.UPLOADED, onDisk().single().state); assertEquals(0, printer.starts)
    }

    @Test fun aPrinterThatIsNotReadyIsSentNothing() {
        val cases: List<Pair<(FakePrinter) -> Unit, String>> = listOf(
            { p: FakePrinter -> p.state = "printing" } to "The printer is printing",
            { p: FakePrinter -> p.state = "paused" } to "The printer is paused",
            { p: FakePrinter -> p.statusOverride = "none" } to "did not report its state",
            { p: FakePrinter -> p.statusOverride = "<html>busy</html>" } to "did not report its state",
            // What Android's own reader would have taken for an idle printer.
            { p: FakePrinter -> p.statusOverride = "{'result':{'status':{'print_stats':{'state':'standby'},'print_task_config':{'filament_exist':[true,true]},'extruder':{'nozzle_diameter':0.4},'extruder1':{'nozzle_diameter':0.4}}}}" } to "did not report its state",
            { p: FakePrinter -> p.loaded = "[true,false,false,true]" } to "Toolhead 2 has no filament",
            { p: FakePrinter -> p.loaded = "[1,1,0,1]" } to "did not report whether toolhead 1",
        )
        for ((arrange, expected) in cases) {
            val printer = FakePrinter(); arrange(printer)
            val result = sequence().send(printer, request())
            assertFalse(result.ok); assertTrue(result.sentence, result.sentence.contains(expected)); assertTrue(result.sentence.endsWith("Nothing was sent to the printer."))
            assertEquals(0, printer.uploads); assertEquals(0, printer.starts); assertTrue("no record for a job that never began", onDisk().isEmpty())
        }
    }

    @Test fun aFileForAnotherPrinterOrWithAnotherNozzleIsSentNothing() {
        val printer = FakePrinter()
        gcode.writeText("G28\n; printer_model = Bambu Lab X1 Carbon\n")
        assertTrue(sequence().send(printer, request(start = false)).sentence.contains("sliced for Bambu Lab X1 Carbon"))
        gcode.writeText("G28\n; printer_model = Snapmaker U1\n; nozzle_diameter = 0.4,0.4,0.4,0.4\n")
        assertTrue(sequence().send(printer, request(map = listOf(3))).sentence.contains("0.6 mm nozzle"))
        gcode.writeText("G28\n; printer_model = Snapmaker U1\n; nozzle_diameter = 0.4mm\n")
        assertTrue(sequence().send(printer, request(map = listOf(0))).sentence.contains("does not say plainly"))
        assertEquals(0, printer.uploads); assertEquals(0, printer.starts)
    }

    @Test fun aFileThatIsNotTheOneHandedOverIsRefused() {
        val printer = FakePrinter()
        val wrong = SendRequest("cube.gcode", gcode, true, StartOptions(listOf(0)), expectedSha256 = "0".repeat(64))
        assertTrue(sequence().send(printer, wrong).sentence.contains("not the file that was prepared"))
        val right = SendRequest("cube.gcode", gcode, true, StartOptions(listOf(0)), expectedSha256 = sha256Hex(gcode)!!.uppercase())
        assertTrue(sequence().send(printer, right).ok)
        val empty = File(gcode.parentFile, "empty.gcode").also { it.writeText("") }
        assertTrue(sequence().send(FakePrinter("192.168.1.51"), SendRequest("empty.gcode", empty, true)).sentence.contains("could not be read"))
        assertTrue(sequence().send(FakePrinter("192.168.1.51"), SendRequest("gone.gcode", File(gcode.parentFile, "gone.gcode"), true)).sentence.contains("could not be read"))
    }

    @Test fun optionsThePrinterWouldRefuseAreNotSent() {
        val printer = FakePrinter()
        assertTrue(sequence().send(printer, request(map = listOf(0, 4))).sentence.contains("toolheads 1-4"))
        assertTrue(sequence().send(printer, request(map = List(33) { -1 })).sentence.contains("at most 32"))
        assertEquals(0, printer.statusReads)
    }

    @Test fun nothingIsDoneForAJobWhoseRecordCannotBeWritten() {
        val printer = FakePrinter(); syncOk = { false }
        val result = sequence().send(printer, request())
        assertFalse(result.ok); assertTrue(result.sentence.contains("record could not be written")); assertEquals(0, printer.uploads); assertEquals(0, printer.starts)
    }

    @Test fun theStartIsNotSentWhenItsRecordCannotBeWritten() {
        val printer = FakePrinter()
        printer.beforeReadBack = { syncOk = { false } }   // from here on nothing reaches storage
        val result = sequence().send(printer, request())
        assertFalse(result.ok); assertTrue(result.sentence, result.sentence.contains("so the Start was not sent")); assertEquals(0, printer.starts)
        syncOk = { true }
        // The file may have reached its place before the folder failed to reach storage. Then the record claims a start
        // that was never sent, which errs on the safe side: it holds the printer until a person settles it.
        val left = onDisk().single()
        assertTrue(!left.startSent || journal.mayHold(printer.address) != null)
    }

    @Test fun aFailedUploadStartsNothing() {
        val printer = FakePrinter(); printer.uploadError = "connection reset"
        val result = sequence().send(printer, request())
        assertFalse(result.ok); assertEquals(JobState.FAILED, onDisk().single().state); assertEquals(0, printer.starts)
        assertTrue(onDisk().single().message.contains("connection reset"))
    }

    @Test fun aFileThatDoesNotReadBackTheSameIsNotStarted() {
        for (arrange in listOf<(FakePrinter) -> Unit>({ it.corruptOnDisk = true }, { it.readBackFails = true })) {
            dir.listFiles()!!.forEach { it.delete() }
            val printer = FakePrinter(); arrange(printer)
            val result = sequence().send(printer, request())
            assertFalse(result.ok); assertEquals(JobState.FAILED, onDisk().single().state); assertEquals(0, printer.starts)
            assertTrue(result.sentence.contains("not started"))
        }
    }

    @Test fun aPrinterThatChangedSinceTheFirstCheckIsNotStarted() {
        val printer = FakePrinter()
        printer.afterUpload = { printer.state = "printing"; printer.running = "from-the-desktop.gcode" }   // another device got there first
        val result = sequence().send(printer, request())
        assertFalse(result.ok); assertEquals(0, printer.starts)
        val job = onDisk().single()
        assertEquals(JobState.FAILED, job.state); assertFalse(job.startSent); assertTrue(job.message.contains("changed before the Start"))
        assertTrue(result.sentence.contains("The file is on the printer; nothing was started."))
    }

    @Test fun aRefusedStartIsFailedAndDoesNotHoldThePrinter() {
        val printer = FakePrinter()
        printer.onStart = { StartOutcome.Rejected("Failed to start print: SD busy") }   // the real U1's words for two starts at once
        val result = sequence().send(printer, request())
        assertFalse(result.ok); assertTrue(result.sentence.contains("SD busy"))
        assertEquals(JobState.FAILED, onDisk().single().state); assertFalse(onDisk().single().unresolved); assertEquals(1, printer.starts)
        assertNull(journal.mayHold(printer.address))
    }

    @Test fun aStartThatNeverLeftThePhoneIsFailedAndRecordedAsNotSent() {
        val printer = FakePrinter()
        printer.onStart = { StartOutcome.NotSent("no route to host") }
        val result = sequence().send(printer, request())
        assertFalse(result.ok)
        val job = onDisk().single()
        assertEquals(JobState.FAILED, job.state); assertFalse(job.startSent); assertNull(journal.mayHold(printer.address))
    }

    @Test fun aLostAnswerIsSettledFromThePrinterAndTheStartIsNotSentAgain() {
        val printer = FakePrinter()
        printer.onStart = { name -> printer.state = "printing"; printer.running = name; StartOutcome.Unknown("timed out waiting for the reply") }
        val result = sequence().send(printer, request())
        assertTrue(result.sentence, result.ok)
        val job = onDisk().single()
        assertEquals(JobState.PRINTING, job.state); assertTrue(job.recoveredFromLostAck); assertEquals(1, printer.starts)
        assertEquals(listOf("UPLOADING", "VERIFYING", "STARTING", "START_UNCONFIRMED", "BOUND_FROM_PRINTER_STATE", "PRINTING"), states(job))
    }

    @Test fun aLostAnswerThePrinterDoesNotBearOutIsHeldAndHoldsThePrinter() {
        val printer = FakePrinter()
        printer.onStart = { StartOutcome.Unknown("timed out waiting for the reply") }   // the printer stays idle
        val first = sequence().send(printer, request())
        assertFalse(first.ok); assertTrue(first.sentence.contains("was not sent again"))
        assertEquals(JobState.HELD, onDisk().single().state); assertTrue(onDisk().single().unresolved); assertEquals(1, printer.starts)
        // R12: pressing again sends nothing, however ready the printer looks.
        printer.onStart = { StartOutcome.Accepted }
        val second = sequence().send(printer, request())
        assertFalse(second.ok); assertTrue(second.sentence.contains("never confirmed")); assertTrue(second.sentence.endsWith("Nothing was sent to the printer."))
        assertEquals(1, printer.starts); assertEquals(1, printer.uploads); assertEquals(1, onDisk().size)
        // Another printer is not held by it.
        assertTrue(sequence().send(FakePrinter("192.168.1.77"), request()).ok)
    }

    @Test fun anAcceptedStartThePrinterDoesNotShowIsHeld() {
        val printer = FakePrinter()
        printer.onStart = { StartOutcome.Accepted }   // says yes, runs nothing
        val result = sequence().send(printer, request())
        assertFalse(result.ok); assertEquals(JobState.HELD, onDisk().single().state); assertEquals(1, printer.starts)
        assertTrue(result.sentence.contains("The printer reports: standby"))
        assertEquals("read once a second for the time allowed", 3000L, slept)
    }

    @Test fun anAcceptedStartIsNotTakenForAnotherDevicesPrint() {
        val printer = FakePrinter()
        printer.onStart = { printer.state = "printing"; printer.running = "from-the-desktop-aaaa-bbbb.gcode"; StartOutcome.Accepted }
        val result = sequence().send(printer, request())
        // Never taken for its own. Since 20 November 2026 it is also not put on hold: the printer shows another file
        // running at the end of the wait, which answers the question a held job leaves to a person.
        assertFalse(result.ok); val job = onDisk().single()
        assertEquals(JobState.OTHER_PRINT, job.state); assertFalse(job.unresolved); assertTrue(job.startSent)
        assertTrue(result.sentence, result.sentence.contains("from-the-desktop-aaaa-bbbb.gcode") && result.sentence.contains("did not start"))
        assertEquals(1, printer.starts)
    }

    @Test fun aLostAnswerWhileAnotherPrintRunsIsNotStartedAndDoesNotHoldThePrinter() {
        val printer = FakePrinter()
        // The answer is lost, and another device's print is what the printer is running.
        printer.onStart = { printer.state = "printing"; printer.running = "gcodes/someone-elses-benchy.gcode"; StartOutcome.Unknown("timed out waiting for the reply") }
        val first = sequence().send(printer, request())
        assertFalse(first.ok); val job = onDisk().single()
        assertEquals(JobState.OTHER_PRINT, job.state); assertFalse(job.unresolved)
        assertTrue(first.sentence, first.sentence.contains("someone-elses-benchy.gcode") && !first.sentence.contains("gcodes/"))
        assertEquals(listOf("UPLOADING", "VERIFYING", "STARTING", "START_UNCONFIRMED", "OTHER_PRINT_RUNNING"), states(job))
        // While that print runs, a new send is refused because the printer is busy, not because of this job.
        printer.onStart = { StartOutcome.Accepted }
        val busy = sequence().send(printer, request())
        assertFalse(busy.ok); assertTrue(busy.sentence, busy.sentence.contains("The printer is printing")); assertEquals(1, printer.starts)
        // Once the printer is free, the next send goes through: nothing is held.
        printer.state = "standby"; printer.running = ""
        printer.onStart = { name -> printer.state = "printing"; printer.running = name; StartOutcome.Accepted }
        assertTrue(sequence().send(printer, request()).ok); assertEquals(2, printer.starts)
    }

    @Test fun onlyTheLastReadOfTheWaitDecidesAndOnlyAnotherFileRunning() {
        val job = Job("id", "192.168.1.50", "a".repeat(64), "cube-aaaa-bbbb.gcode", true, JobState.START_UNCONFIRMED)
        fun verdict(vararg reads: Pair<String, String>) = OtherPrintWatch(job).also { w -> reads.forEach { w.saw(it.first, it.second) } }.verdict
        val other = "gcodes/other.gcode"; val own = "gcodes/cube-aaaa-bbbb.gcode"
        assertEquals(JobState.OTHER_PRINT, verdict("printing" to other, "printing" to other, "printing" to other))
        assertEquals(JobState.OTHER_PRINT, verdict("standby" to "", "" to "", "printing" to other, "paused" to other, "printing" to other))
        assertEquals("too few", JobState.HELD, verdict("printing" to other, "printing" to other))
        assertEquals("not the last reads", JobState.HELD, verdict("printing" to other, "printing" to other, "printing" to other, "complete" to other))
        assertEquals("no answer at the end", JobState.HELD, verdict("printing" to other, "printing" to other, "printing" to other, "" to ""))
        assertEquals("broken in between", JobState.HELD, verdict("printing" to other, "printing" to other, "standby" to other, "printing" to other, "printing" to other))
        assertEquals("two other files", JobState.HELD, verdict("printing" to other, "printing" to other, "printing" to "gcodes/third.gcode"))
        assertEquals("its own file", JobState.HELD, verdict("printing" to own, "printing" to own, "printing" to own))
        assertEquals(JobState.HELD, verdict("printing" to own, "printing" to other, "printing" to other))
        assertEquals("no file name", JobState.HELD, verdict("printing" to "", "printing" to "", "printing" to ""))
        assertEquals("the printer's words, as it spells them", JobState.HELD, verdict("PRINTING" to other, "PRINTING" to other, "PRINTING" to other))
        assertEquals(JobState.HELD, verdict())
        // Another print that ended before the wait did: the printer is idle at the last read, so it is a person's to say.
        val printer = FakePrinter(); var reads = 0
        printer.onStart = { printer.state = "printing"; printer.running = "other.gcode"; StartOutcome.Unknown("lost") }
        val watched = object : PrinterLink by printer {
            override fun statusText(): String? { if (++reads > 3) { printer.state = "complete"; printer.running = "other.gcode" }; return printer.statusText() }
        }
        assertFalse(sequence().send(watched, request()).ok); assertEquals(JobState.HELD, onDisk().single().state)
    }

    @Test fun aPrintThatWasStartedIsCarriedToTheEndThePrinterReports() {
        // Found by the Owner's own print on 20 November 2026: it was cancelled, and the record went on saying Printing.
        for ((word, ended) in listOf("cancelled" to JobState.CANCELLED, "complete" to JobState.COMPLETED, "error" to JobState.FAILED)) {
            dir.listFiles()?.forEach { it.deleteRecursively() }
            val printer = FakePrinter()
            assertTrue(sequence().send(printer, request()).ok); assertEquals(JobState.PRINTING, onDisk().single().state)
            val starts = printer.starts; val uploads = printer.uploads
            // Still printing, or paused: nothing is changed.
            assertEquals(emptyList<Job>(), sequence().settle(printer)); printer.state = "paused"; assertEquals(emptyList<Job>(), sequence().settle(printer))
            printer.state = word
            assertEquals(listOf(ended), sequence().settle(printer)!!.map { it.state }); assertEquals(ended, onDisk().single().state)
            assertEquals("Outcome reported by the printer.", onDisk().single().message)
            // Asked again, nothing more is changed; and nothing was ever sent to find out.
            assertEquals(emptyList<Job>(), sequence().settle(printer)); assertEquals(starts, printer.starts); assertEquals(uploads, printer.uploads)
        }
    }

    @Test fun anEndThatThePrinterDoesNotShowForThisJobsOwnFileIsNotAssumed() {
        val printer = FakePrinter()
        assertTrue(sequence().send(printer, request()).ok)
        val own = printer.running
        // Another file has ended, or is running; or the printer shows no file; or gives no state: the record stays Printing.
        for ((state, file) in listOf("complete" to "gcodes/someone-elses.gcode", "printing" to "gcodes/someone-elses.gcode", "standby" to "", "cancelled" to "")) {
            printer.state = state; printer.running = file
            assertEquals("$state $file", emptyList<Job>(), sequence().settle(printer)); assertEquals(JobState.PRINTING, onDisk().single().state)
        }
        printer.statusOverride = "none"; assertEquals(emptyList<Job>(), sequence().settle(printer))
        printer.statusOverride = "{'result':{}}"; assertEquals(emptyList<Job>(), sequence().settle(printer)); assertEquals(JobState.PRINTING, onDisk().single().state)
        // A state that is not an end, on its own file.
        printer.statusOverride = null; printer.running = own; printer.state = "weird"; assertEquals(emptyList<Job>(), sequence().settle(printer))
    }

    @Test fun aSettleLaterNeverSaysAnotherPrintWasRunning() {
        // The app stopped after the Start was sent. At the next launch another file is running: by then this job could
        // have run and ended, so the later reading proves nothing and the job goes on hold, as before.
        val printer = FakePrinter()
        printer.onStart = { throw Died() }
        try { sequence().send(printer, request()) } catch (e: Died) { }
        assertEquals(JobState.STARTING, onDisk().single().state)
        printer.state = "printing"; printer.running = "gcodes/someone-elses-benchy.gcode"
        sequence().settle(printer)
        assertEquals(JobState.HELD, onDisk().single().state)
    }

    @Test fun onlyOneSendToAPrinterAtATime() {
        val printer = FakePrinter()
        var inner: SendResult? = null
        printer.beforeUpload = { if (inner == null) inner = sequence().send(printer, request()) }
        assertTrue(sequence().send(printer, request()).ok)
        assertTrue(inner!!.sentence.contains("Another job is already being sent"))
        assertEquals(1, printer.uploads); assertEquals(1, printer.starts); assertEquals(1, onDisk().size)
        // The same printer under its other address is the same printer.
        var other: SendResult? = null
        val again = FakePrinter(); again.beforeUpload = { if (other == null) other = sequence().send(FakePrinter("http://192.168.1.50:7125"), request()) }
        again.state = "standby"
        sequence().send(again, request())
        assertTrue(other!!.sentence.contains("Another job is already being sent"))
    }

    @Test fun aRecordThatCannotBeReadStopsEverySend() {
        File(dir, "broken.json").writeText("{ not a record")
        val printer = FakePrinter()
        val result = sequence().send(printer, request())
        assertFalse(result.ok); assertTrue(result.sentence.contains("cannot be read")); assertEquals(0, printer.uploads); assertEquals(0, printer.statusReads)
        assertNotNull(journal.setAside("broken.json"))
        assertTrue(sequence().send(printer, request()).ok)
    }

    /** The app killed at each step, then started again: the printer is read, and nothing is sent a second time. */
    @Test fun killedAtAnyStepTheNextLaunchSettlesFromThePrinterAndSendsNothing() {
        data class Kill(val name: String, val arrange: (FakePrinter) -> Unit, val expected: JobState?, val startSentOnRecord: Boolean)
        val kills = listOf(
            Kill("before the upload", { it.beforeUpload = { throw Died() } }, JobState.FAILED, false),
            Kill("after the upload", { it.beforeReadBack = { throw Died() } }, JobState.FAILED, false),
            Kill("before the start request, its record written", { it.beforeStart = { throw Died() } }, JobState.HELD, true),
            Kill("after the start reached the printer", { p -> p.onStart = { name -> p.state = "printing"; p.running = name; throw Died() } }, JobState.PRINTING, true),
            Kill("after a start the printer did not take", { p -> p.onStart = { throw Died() } }, JobState.HELD, true),
        )
        for (kill in kills) {
            dir.listFiles()!!.forEach { it.delete() }
            val printer = FakePrinter(); kill.arrange(printer)
            try { sequence().send(printer, request()); throw AssertionError("${kill.name}: not killed") } catch (e: Died) {}
            val startsBefore = printer.starts; val uploadsBefore = printer.uploads
            // A new launch: a new owner of sends, the same journal folder, the same printer.
            printer.beforeUpload = {}; printer.beforeReadBack = {}; printer.beforeStart = {}; printer.onStart = { throw AssertionError("${kill.name}: a start was sent again") }
            val relaunched = StartSequence(JobJournal(dir, { true }), PrinterLocks(), sleep = { clock += it }, elapsed = { clock }, confirmSeconds = 1, reconcileSeconds = 1)
            assertNotNull(relaunched.settle(printer))
            val job = onDisk().single()
            assertEquals(kill.name, kill.expected, job.state); assertEquals(kill.name, kill.startSentOnRecord, job.startSent)
            assertEquals(kill.name, startsBefore, printer.starts); assertEquals(kill.name, uploadsBefore, printer.uploads)
            if (kill.expected == JobState.PRINTING) assertTrue(job.recoveredFromLostAck)
            // And a new send: allowed only where no start can have run.
            if (kill.expected == JobState.FAILED) printer.onStart = { name -> printer.state = "printing"; printer.running = name; StartOutcome.Accepted }
            val next = relaunched.send(printer, request())
            if (kill.expected == JobState.FAILED) { assertTrue(kill.name + ": " + next.sentence, next.ok); assertEquals(kill.name, startsBefore + 1, printer.starts) }
            if (kill.expected == JobState.HELD) { assertTrue(kill.name, next.sentence.contains("never confirmed")); assertEquals(kill.name, startsBefore, printer.starts) }
            if (kill.expected == JobState.PRINTING) assertTrue(kill.name, next.sentence.contains("The printer is printing"))
        }
    }

    @Test fun settlingLeavesFinishedAndOtherPrintersJobsAlone() {
        val printer = FakePrinter()
        assertTrue(sequence().send(printer, request()).ok)
        val other = FakePrinter("192.168.1.77"); other.onStart = { StartOutcome.Unknown("lost") }
        sequence().send(other, request())
        val before = onDisk().map { it.id to it.state }
        assertTrue(sequence().settle(printer)!!.isEmpty())
        assertEquals(before, onDisk().map { it.id to it.state })
        assertEquals(0, printer.starts - 1)
    }

    @Test fun settlingDoesNotRunWhileASendIsUnderWay() {
        val printer = FakePrinter()
        var during: List<Job>? = emptyList()
        printer.beforeReadBack = { during = sequence().settle(printer) }
        assertTrue(sequence().send(printer, request()).ok)
        assertNull("it says it did not run", during)
        assertEquals(JobState.PRINTING, onDisk().single().state)
    }

    /** A printer that answers slowly cannot stretch the wait: it ends by the clock. */
    @Test fun theWaitsEndByTheClock() {
        val printer = FakePrinter()
        printer.onStart = { StartOutcome.Unknown("lost") }
        val slow = StartSequence(journal, locks, sleep = { clock += it }, elapsed = { clock }, confirmSeconds = 3, reconcileSeconds = 4)
        val base = printer.statusReads
        // Every status read from now on costs five seconds.
        val link = object : PrinterLink by printer { override fun statusText(): String? { clock += 5000; return printer.statusText() } }
        slow.send(link, request())
        assertTrue("few reads, not one per second: ${printer.statusReads - base}", printer.statusReads - base <= 6)
        assertEquals(JobState.HELD, onDisk().single().state)
    }

    @Test fun thereIsOneOwnerOfSendsAndItHasOneJournal() {
        val folder = Files.createTempDirectory("owner").toFile()
        val owner = SendOwner.get(folder, { true })
        assertTrue(owner === SendOwner.get(folder, { true }))
        try { SendOwner.get(dir, { true }); throw AssertionError("a second journal was allowed") } catch (e: IllegalStateException) {}
        val printer = FakePrinter()
        var inner: SendResult? = null
        printer.beforeUpload = { if (inner == null) inner = SendOwner.get(folder, { true }).send(printer, request()) }
        assertTrue(owner.send(printer, request()).ok)
        assertTrue(inner!!.sentence.contains("Another job is already being sent"))
        assertEquals(1, printer.starts); assertFalse(owner.sendingNow(printer.address))
        // The same owner (there is one per process, so this is tested here): it refuses the thread that draws the screen,
        // for a send and for a settle, and sends nothing when it does.
        SendThread.isScreenThread = { true }
        try {
            try { owner.send(printer, request()); throw AssertionError("a send ran on the screen's thread") } catch (e: IllegalStateException) {}
            try { owner.settle(printer); throw AssertionError("a settle ran on the screen's thread") } catch (e: IllegalStateException) {}
            assertEquals(1, printer.starts)
        } finally { SendThread.isScreenThread = { false } }
    }
}
