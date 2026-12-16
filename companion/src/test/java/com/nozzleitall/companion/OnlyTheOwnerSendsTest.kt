package com.nozzleitall.companion

import com.nozzleitall.companion.jobs.JobState
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * One owner of every send (contract R5, gate item 3 of section 8a). These tests read the app's own source and fail
 * when anything but the send service could put a file on a printer or start a print. They are meant to be in the way:
 * a change that trips one is a change to how a print is started, and is reviewed as that.
 */
class OnlyTheOwnerSendsTest {
    private val root = File("src/main").also { check(it.isDirectory) { "run from the companion module: ${it.absolutePath}" } }
    /** Every Kotlin and Java source of the app itself, by its path under src/main. Tests are not the app. */
    private val sources: Map<String, String> = root.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
        .associate { it.relativeTo(root).invariantSeparatorsPath to it.readText() }
    private val jobs = "java/com/nozzleitall/companion/jobs/"
    private val sequence = jobs + "StartSequence.kt"; private val link = jobs + "U1HttpLink.kt"
    private val service = "java/com/nozzleitall/companion/SendService.kt"

    /** The code of a source without its comments, so that writing about a rule does not trip it. */
    private fun code(text: String): String = text.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), " ").lines().joinToString("\n") { it.substringBefore("//") }

    /** The sources, by path, whose code matches [pattern]. */
    private fun where(pattern: String, among: Map<String, String> = sources): List<String> = among.filter { Regex(pattern).containsMatchIn(code(it.value)) }.keys.sorted()

    // What is looked for. Spaces and line breaks around the dot and the bracket do not hide a call.
    private val makesASequence = "\\bStartSequence\\s*\\("; private val makesLocks = "\\bPrinterLocks\\s*\\("
    private val asksForTheOwner = "\\bSendOwner\\s*\\.\\s*get\\b"; private val makesALink = "\\bU1HttpLink\\s*\\("
    private val callsUpload = "\\.\\s*upload\\s*\\("; private val callsStart = "\\.\\s*start\\s*\\(\\s*[A-Za-z_]"
    private val namesTheService = "\\bSendService\\b"
    private val startsOrUploadsThroughAClient = listOf("print/start", "files/upload", "PrintRequest", "uploadAndPrint", "startPrint", "SDCARD_PRINT_FILE", "\\bM23\\b", "\\bM24\\b", "\\bM32\\b")

    @Test fun thereAreSourcesToRead() { assertTrue(sources.size >= 14); for (known in listOf(sequence, link, service)) assertTrue(known, known in sources) }

    @Test fun onlyTheSequenceFileMakesASequenceOrItsLocks() {
        assertEquals(listOf(sequence), where(makesASequence)); assertEquals(listOf(sequence), where(makesLocks))
    }

    @Test fun onlyTheSendServiceAsksForTheOwner() { assertEquals(listOf(service), where(asksForTheOwner)) }

    @Test fun onlyTheSendServiceMakesALinkThatCanUploadAndStart() { assertEquals(listOf(service), where(makesALink) - link) }

    @Test fun onlyTheSequenceCallsUploadAndStart() {
        // Any call of something named upload, or of start with an argument, on anything at all: not only on a value
        // that happens to be called "link".
        assertEquals(listOf(sequence), where(callsUpload)); assertEquals(listOf(sequence), where(callsStart))
    }

    @Test fun nothingReachesThePrintersOwnStartOrUploadThroughTheCarriedClients() {
        // The carried printer clients take any path as a command. These are the paths, types and G-code that start a
        // print or put a file on a printer; the companion's controls are pause, resume, stop and emergency stop only.
        // MoreControls.kt names the G-code that starts a print only in order to refuse it (STARTS_A_PRINT, tested in
        // MoreControlsTest); nothing else of it may name them.
        val more = "java/com/nozzleitall/companion/MoreControls.kt"
        for (pattern in startsOrUploadsThroughAClient) assertEquals("$pattern in the companion's own source", emptyList<String>(), where(pattern) - link - more)
        val moreCode = code(sources.getValue(more))
        for (word in listOf("SDCARD_PRINT_FILE", "M23", "M24", "M32")) assertEquals("$word in $more outside the refusal list", 1, Regex("\\b$word\\b").findAll(moreCode).count())
        for (pattern in listOf("print/start", "files/upload", "PrintRequest", "uploadAndPrint", "startPrint")) assertEquals(emptyList<String>(), where(pattern, mapOf(more to sources.getValue(more))))
        // Commands are made in four places only: pause, resume, stop and emergency stop; the temperature controls; print
        // speed; and the rest of the controls (move, home, macros, typed commands, bed mesh, toolhead, lights).
        assertEquals(listOf("java/com/nozzleitall/companion/Controls.kt", "java/com/nozzleitall/companion/HeatControls.kt", more, "java/com/nozzleitall/companion/SpeedControl.kt"), where("\\bPrinterCommand\\s*\\("))
    }

    @Test fun onlyTheStartScreenAsksTheSendServiceToSendAndInOnePlace() {
        // The gate for starting from the phone (contract section 8a) was opened for the phone by the Owner on
        // 20 November 2026. One screen asks, in one place, after one question; this is changed only on purpose and
        // with a review at the highest tier. Settling at launch sends nothing.
        val activity = "java/com/nozzleitall/companion/MainActivity.kt"
        assertEquals(listOf(activity, service), where(namesTheService))
        val asksToSend = "\\bSendService\\s*\\.\\s*send\\b"
        assertEquals(listOf(activity), where(asksToSend))
        assertEquals(1, Regex(asksToSend).findAll(code(sources.getValue(activity))).count())
        assertEquals(listOf(activity), where("\\bSendService\\s*\\.\\s*settle\\b"))
    }

    @Test fun theSendServiceCannotBeAskedFromOutsideTheApp() {
        val manifest = File(root, "AndroidManifest.xml").readText()
        val entry = Regex("<service[^>]*android:name=\"\\.SendService\"[^>]*>").find(manifest)?.value ?: ""
        assertTrue(entry, entry.contains("android:exported=\"false\"")); assertTrue(!entry.contains("android:permission"))
    }

    @Test fun noClassSharesItsNameWithAFunctionOfTheSamePackage() {
        // CompanionApp was once both the screen's root function and the app class: `CompanionApp()` then made the class,
        // and the screen drew nothing. The compiler allows it, so this does not.
        val classes = HashSet<String>(); val functions = HashSet<String>()
        for ((path, text) in sources) {
            val pkg = Regex("^package\\s+([\\w.]+)", RegexOption.MULTILINE).find(text)?.groupValues?.get(1) ?: path
            Regex("^(?:internal |private |public |open |abstract |data |sealed |enum )*(?:class|object|interface)\\s+(\\w+)", RegexOption.MULTILINE).findAll(code(text)).forEach { classes += pkg + "." + it.groupValues[1] }
            Regex("^(?:@\\w+\\s+)*(?:internal |private |public |suspend |inline )*fun\\s+(\\w+)\\s*\\(", RegexOption.MULTILINE).findAll(code(text)).forEach { functions += pkg + "." + it.groupValues[1] }
        }
        assertTrue(classes.size > 20 && functions.size > 20)
        assertEquals(emptySet<String>(), classes intersect functions)
    }

    @Test fun theseChecksDoSeeWhatTheyAreFor() {
        // A tripwire, not a proof: it reads text, so code that hides what it does (reflection, a name built from pieces)
        // would pass. What it is shown to catch is each ordinary way of writing a send in a screen.
        fun planted(text: String) = mapOf("java/com/nozzleitall/companion/SomeScreen.kt" to text)
        val caught = listOf(
            makesASequence to "val s = StartSequence (journal, locks)", makesLocks to "PrinterLocks()", asksForTheOwner to "SendOwner\n    .get(dir, sync)",
            makesALink to "val l = U1HttpLink(address)", callsUpload to "printer .upload (name, file)", callsUpload to "run { it.upload(name, file) }",
            callsStart to "p.start(name, options)", callsStart to "p\n  .start( remoteName, o)", namesTheService to "SendService.send(context, a, b, c, d, true, o)",
            "\\bM24\\b" to "service.command(PrinterCommand(\"go\", \"/printer/gcode/script\", mapOf(\"script\" to \"M24\\n\")))",
            "\\bM23\\b" to "val g = \"M23\" + name", "print/start" to "post(\"/printer/print/start\")")
        for ((pattern, text) in caught) assertEquals("$pattern should catch: $text", 1, where(pattern, planted(text)).size)
        // And what must not trip it: words in comments, and the things the app does do.
        for (text in listOf("// SendService.send( is the only way", "/* link.upload(x) */ val a = 1", "scope.launch { watch() }", "worker.start()", "val uploadName = \"x\""))
            for (pattern in listOf(callsUpload, callsStart, namesTheService)) assertEquals("$pattern on: $text", 0, where(pattern, planted(text)).size)
    }

    @Test fun onlyAFileInTheAppsOwnStorageIsSent() {
        val own = Files.createTempDirectory("own").toFile(); val other = Files.createTempDirectory("other").toFile()
        try {
            val inside = File(own, "cube.gcode").also { it.writeText("G28\n") }
            val outside = File(other, "cube.gcode").also { it.writeText("G28\n") }
            assertNull(fileRefusal(inside.path, listOf(own)))
            assertNotNull(fileRefusal(outside.path, listOf(own)))
            assertNotNull(fileRefusal(File(own, "../${other.name}/cube.gcode").path, listOf(own)))
            assertNotNull(fileRefusal(File(own, "missing.gcode").path, listOf(own)))
            assertNotNull(fileRefusal(own.path, listOf(own)))
            // A link inside the app's storage is refused, whether it points outside or at a file of the app's own.
            val out = File(own, "link-out.gcode"); Files.createSymbolicLink(out.toPath(), outside.toPath()); assertNotNull(fileRefusal(out.path, listOf(own)))
            val within = File(own, "link-in.gcode"); Files.createSymbolicLink(within.toPath(), inside.toPath()); assertNotNull(fileRefusal(within.path, listOf(own)))
            // A folder whose name only begins like the app's own is not the app's own.
            val alike = File(own.parentFile, own.name + "x").also { it.mkdirs() }
            try { assertNotNull(fileRefusal(File(alike, "a.gcode").also { it.writeText("G28\n") }.path, listOf(own))) } finally { alike.deleteRecursively() }
        } finally { own.deleteRecursively(); other.deleteRecursively() }
    }

    @Test fun onlyAnAddressThePrinterClientsWouldUseIsSentTo() {
        for (ok in listOf("http://192.168.1.50", "http://192.168.1.50:7125", "http://127.0.0.1:7341", "http://100.64.0.9", "https://printer.example.com"))
            assertNull(ok, addressRefusal(ok))
        for (bad in listOf("http://printer.example.com", "http://8.8.8.8", "ftp://192.168.1.50", "", "192.168.1.50", "http://user:pw@192.168.1.50", "http://192.168.1.50/?x=1"))
            assertNotNull(bad, addressRefusal(bad))
    }

    @Test fun aPieceOfWorkIsEitherTakenUpOrDroppedNeverBoth() {
        val works = WorkList<String>()
        assertTrue(works.add(1, "a")); assertTrue(works.add(2, "b")); assertTrue(works.add(3, "c")); assertTrue(!works.add(2, "again"))
        assertTrue(works.take(1)); assertTrue("taken once only", !works.take(1))
        // The service is taken down while 1 is under way: 2 and 3 are dropped, 1 is not.
        assertEquals(listOf("b", "c"), works.dropWaiting())
        assertTrue("a dropped piece is not taken up afterwards", !works.take(2)); assertTrue(!works.take(3))
        assertTrue("a piece under way cannot be dropped", !works.drop(1))
        var idle = false; works.whenIdle { idle = true }; assertTrue("not idle while a piece is under way", !idle)
        works.done(1); works.whenIdle { idle = true }; assertTrue(idle)
        assertTrue("an unknown piece is not taken up", !works.take(99))
        // A piece is waiting: not idle, and dropping it by number works once.
        assertTrue(works.add(4, "d")); idle = false; works.whenIdle { idle = true }; assertTrue(!idle)
        assertTrue(works.drop(4)); assertTrue(!works.drop(4)); assertTrue(!works.take(4))
    }

    @Test fun twoThreadsNeverBothGetAPiece() {
        // The worker's claim against the service being taken down, many times over: each piece ends on exactly one side.
        repeat(2000) { round ->
            val works = WorkList<Int>(); works.add(1L, round)
            var taken = false; var dropped = emptyList<Int>()
            val start = java.util.concurrent.CountDownLatch(1)
            val a = Thread { start.await(); taken = works.take(1L) }; val b = Thread { start.await(); dropped = works.dropWaiting() }
            a.start(); b.start(); start.countDown(); a.join(); b.join()
            assertTrue("round $round: taken=$taken dropped=$dropped", taken != dropped.isNotEmpty())
        }
    }

    @Test fun aRecordLeftByAnInterruptedSendIsFoundForItsPrinterOnly() {
        fun job(printer: String, state: JobState, startSent: Boolean) =
            com.nozzleitall.companion.jobs.Job("id-$printer-$state", printer, "a".repeat(64), "x.gcode", startSent, state)
        val jobs = listOf(job("192.168.1.50", JobState.STARTING, true), job("192.168.1.51", JobState.PRINTING, true), job("192.168.1.52", JobState.UPLOADING, false),
            job("192.168.1.53", JobState.HELD, true), job("192.168.1.54", JobState.COMPLETED, true), job("192.168.1.55", JobState.FAILED, false))
        val all = (50..56).map { "http://192.168.1.$it" }
        // .51 has a print whose end is not recorded yet: its printer is asked how it ended.
        assertEquals(listOf("http://192.168.1.50", "http://192.168.1.51", "http://192.168.1.52"), com.nozzleitall.companion.jobs.printersToSettle(jobs, all))
        assertEquals(listOf("http://192.168.1.50:7125"), com.nozzleitall.companion.jobs.printersToSettle(jobs, listOf("http://192.168.1.50:7125", "http://192.168.1.54")))
        assertEquals(emptyList<String>(), com.nozzleitall.companion.jobs.printersToSettle(emptyList(), all))
    }

    @Test fun aRequestTheSystemRefusesHasItsReportAndDoesNotThrow() {
        for ((id, thrown) in listOf(901L to IllegalStateException("not allowed"), 902L to SecurityException("no"), 903L to RuntimeException("a maker's own"))) {
            assertEquals(id, SendService.handOver(id, " cube.gcode was not taken up, so nothing of it was sent to the printer.") { throw thrown })
            val report = SendService.reportFor(id)!!
            assertTrue(!report.ok); assertTrue(report.sentence, report.sentence.contains("did not let the app work in the background") && report.sentence.contains("nothing of it was sent"))
        }
        assertEquals(904L, SendService.handOver(904L, "") { }); assertNull(SendService.reportFor(904L))
    }
}
