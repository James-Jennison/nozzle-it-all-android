package com.nozzleitall.companion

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
    private val main = File("src/main/java").also { check(it.isDirectory) { "run from the companion module: ${it.absolutePath}" } }
    private val sources: List<File> = main.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    /** The files in which [text] appears outside comments, by name. */
    private fun filesWith(text: String): List<String> = sources.filter { file ->
        file.readLines().any { line -> line.substringBefore("//").let { code -> !code.trimStart().startsWith("*") && !code.trimStart().startsWith("/*") && code.contains(text) } }
    }.map { it.name }.sorted()

    @Test fun thereAreSourcesToRead() { assertTrue(sources.size >= 14); assertTrue(sources.any { it.name == "SendService.kt" }) }

    @Test fun onlyTheSequenceFileMakesASequenceOrItsLocks() {
        assertEquals(listOf("StartSequence.kt"), filesWith("StartSequence("))
        assertEquals(listOf("StartSequence.kt"), filesWith("PrinterLocks("))
    }

    @Test fun onlyTheSendServiceAsksForTheOwner() {
        assertEquals(listOf("SendService.kt"), filesWith("SendOwner.get("))
    }

    @Test fun onlyTheSendServiceMakesALinkThatCanUploadAndStart() {
        assertEquals(listOf("SendService.kt"), filesWith("U1HttpLink(").filter { it != "U1HttpLink.kt" })
    }

    @Test fun onlyTheSequenceCallsUploadAndStartOnALink() {
        assertEquals(listOf("StartSequence.kt"), filesWith("link.upload("))
        assertEquals(listOf("StartSequence.kt"), filesWith("link.start("))
    }

    @Test fun nothingReachesThePrintersOwnStartOrUploadThroughTheCarriedClients() {
        // The carried printer clients take any path as a command. These are the paths and types that start a print or
        // put a file on a printer; the companion's controls are pause, resume, stop and emergency stop only.
        for (text in listOf("print/start", "files/upload", "PrintRequest", "uploadAndPrint", "startPrint", "SDCARD_PRINT_FILE", "M23 ", "M24"))
            assertEquals("\"$text\" in the companion's own source", emptyList<String>(), filesWith(text).filter { it != "U1HttpLink.kt" })
        assertEquals(listOf("Controls.kt"), filesWith("PrinterCommand("))
    }

    @Test fun noScreenAsksTheSendServiceYet() {
        // The gate for starting from the phone (contract section 8a) is not closed. Until it is, nothing on a screen
        // may ask for a send; the day a screen does, this list is changed on purpose and reviewed.
        assertEquals(emptyList<String>(), filesWith("SendService.send("))
        assertEquals(emptyList<String>(), filesWith("SendService.settle("))
        assertEquals(listOf("SendService.kt"), filesWith("SendService::class"))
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
            // A folder whose name only begins like the app's own is not the app's own.
            val alike = File(own.parentFile, own.name + "x").also { it.mkdirs() }
            try { assertNotNull(fileRefusal(File(alike, "a.gcode").also { it.writeText("G28\n") }.path, listOf(own))) } finally { alike.deleteRecursively() }
        } finally { own.deleteRecursively(); other.deleteRecursively() }
    }
}
