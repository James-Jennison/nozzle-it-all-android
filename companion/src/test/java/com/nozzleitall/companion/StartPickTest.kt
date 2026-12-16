package com.nozzleitall.companion

import com.nozzleitall.companion.jobs.BlockerKind
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StartPickTest {
    @Test fun theListIsNewestFirstAndLeavesOutWhatIsNotAPlainGcodeFile() {
        val answer = """{"result":[{"path":"old.gcode","modified":10,"size":5},{"path":"new.gcode","modified":20.5,"size":7},{"path":"notes.txt","modified":30,"size":1},
            {"path":"../climb.gcode","modified":40,"size":1},{"path":".hidden.gcode","modified":41,"size":1},{"path":"sub/dir/ok.GCODE","modified":15,"size":9},
            {"path":"empty.gcode","modified":50,"size":0},{"path":"a‮b.gcode","modified":60,"size":3},{"path":42,"size":1},{"size":1},"x"]}"""
        assertEquals(listOf("new.gcode", "sub/dir/ok.GCODE", "old.gcode"), parsePrinterFiles(answer)!!.map { it.name })
        assertNull(parsePrinterFiles("not json")); assertNull(parsePrinterFiles("""{"result":{"a":1}}"""))
        assertEquals(emptyList<PrinterFile>(), parsePrinterFiles("""{"result":[]}"""))
    }

    @Test fun onlyAPlainNameIsAskedFor() {
        for (ok in listOf("a.gcode", "dir/a b (1).gcode", "ünï.gcode")) assertTrue(ok, plainFileName(ok))
        for (bad in listOf("", "/a.gcode", "a//b.gcode", "../a.gcode", "a/../b.gcode", "a/./b.gcode", ".a.gcode", "a\nb.gcode", "a\\b.gcode", " a.gcode", "a.gcode ", "d /a.gcode", "x".repeat(301))) assertFalse(bad, plainFileName(bad))
    }

    @Test fun theFilamentsAPrintUsesAreReadFromTheSlicersOwnLines() {
        assertEquals(listOf(true, false, true, false), filamentsUsed(sequenceOf("G1 X1", "; filament used [mm] = 120.5, 0.00, 3, 0", "; filament used [cm3] = 1,1,1,1")))
        // Either line saying "used" is enough: the weight is 0 where no density is set.
        assertEquals(listOf(true, true), filamentsUsed(sequenceOf("; filament used [g] = 0.00,4.2", "; filament used [mm] = 15,900")))
        assertNull(filamentsUsed(sequenceOf("G1 X1", "; total filament used [g] = 5")))
        assertNull(filamentsUsed(sequenceOf("; filament used [g] = 1,abc")))
        assertNull(filamentsUsed(sequenceOf("; filament used [g] = 1,-2")))
        assertNull(filamentsUsed(sequenceOf("; filament used [g] = NaN")))
        // One line that cannot be read makes the whole answer "not known", even beside one that can.
        assertNull(filamentsUsed(sequenceOf("; filament used [g] = 1,abc", "; filament used [mm] = 5,0")))
        // The two lines disagree about how many filaments there are: a filament only one of them has counts as used.
        assertEquals(listOf(true, false, true, true), filamentsUsed(sequenceOf("; filament used [g] = 1,0", "; filament used [mm] = 9,0,0,0")))
        // Spelling of the line: leading spaces and capitals do not hide it.
        assertEquals(listOf(false, true), filamentsUsed(sequenceOf("  ; Filament Used [MM] = 0, 12")))
    }

    @Test fun theFirstOfferIsFilamentNOnToolheadNAndNothingIsGuessed() {
        assertEquals(listOf(0, -1, 2, -1), offeredToolheads(listOf(true, false, true, false), 4))
        // Not known which are used: every filament the file was sliced for is taken to be used.
        assertEquals(listOf(0, 1, 2, 3), offeredToolheads(null, 4)); assertEquals(emptyList<Int?>(), offeredToolheads(null, 0))
        // Sliced for four, and the "used" lines reach only two: the two they do not reach are counted as used.
        assertEquals(listOf(0, -1, 2, 3), offeredToolheads(listOf(true, false), 4))
        // A used filament beyond the four toolheads has no offer: the person chooses.
        assertEquals(listOf(0, -1, -1, -1, null, -1), offeredToolheads(listOf(true, false, false, false, true, false), 6))
    }

    @Test fun aFetchedFileIsReadAndCheckedAsTheSendWillCheckIt() {
        val f = File.createTempFile("pick", ".gcode")
        try {
            f.writeText("; printer_model = Snapmaker U1\n; nozzle_diameter = 0.4,0.4,0.4,0.4\nG28\nG1 X1\n; filament used [g] = 3.1,0,0,0\n")
            val picked = readPicked(f, "a.gcode")
            assertEquals(listOf(true, false, false, false), picked.used); assertEquals(4, picked.facts.nozzles.size)
            assertEquals(com.nozzleitall.companion.jobs.sha256Hex(f), picked.sha256); assertEquals(64, picked.sha256.length)
            val map = offeredToolheads(picked.used, picked.facts.nozzles.size).map { it!! }
            fun status(state: String, loaded: String) = JSONObject("""{"print_stats":{"state":"$state"},"print_task_config":{"filament_exist":$loaded},"extruder":{"nozzle_diameter":0.4}}""")
            assertEquals(BlockerKind.None, earlyBlocker(picked, status("standby", "[true,false,false,false]"), map).kind)
            assertEquals(BlockerKind.PrinterNotIdle, earlyBlocker(picked, status("printing", "[true,false,false,false]"), map).kind)
            assertEquals(BlockerKind.ToolheadEmpty, earlyBlocker(picked, status("standby", "[false,true,true,true]"), map).kind)
            assertEquals(BlockerKind.PrinterUnreachable, earlyBlocker(picked, null, map).kind)
        } finally { f.delete() }
    }

    /** A printer made of one plain socket, for the fetch: each connection is answered once and closed. */
    private fun withPrinter(body: ByteArray, announce: Long? = null, code: Int = 200, then: (PrinterFiles, List<String>) -> Unit) {
        val asked = java.util.Collections.synchronizedList(ArrayList<String>())
        val listener = java.net.ServerSocket(0, 8, java.net.InetAddress.getLoopbackAddress())
        kotlin.concurrent.thread(isDaemon = true) { try { while (true) listener.accept().use { s ->
            val input = s.getInputStream(); val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) { val b = input.read(); if (b < 0) break; head.append(b.toChar()) }
            asked += head.lineSequence().first().substringBeforeLast(" HTTP/")
            val out = s.getOutputStream()
            try {
                if (code != 200) out.write("HTTP/1.1 $code Other\r\nContent-Length: 0\r\nLocation: http://127.0.0.1:1/\r\nConnection: close\r\n\r\n".toByteArray())
                else { out.write("HTTP/1.1 200 OK\r\nContent-Length: ${announce ?: body.size}\r\nConnection: close\r\n\r\n".toByteArray()); out.write(body) }
                out.flush()
            } catch (_: Exception) { }
        } } catch (_: Exception) { } }
        try { then(PrinterFiles("http://127.0.0.1:${listener.localPort}", connectMillis = 2000, readMillis = 2000), asked) } finally { listener.close() }
    }
    private fun folder() = java.nio.file.Files.createTempDirectory("fetch").toFile()

    @Test fun aFileIsFetchedWholeOrNotKeptAtAll() {
        val bytes = ByteArray(700_000) { (it % 251).toByte() }
        val dir = folder()
        try {
            withPrinter(bytes) { printer, asked ->
                val into = File(dir, "a.gcode"); var last = 0L
                printer.fetch(PrinterFile("sub dir/a b.gcode", bytes.size.toLong(), 0.0), into) { last = it }
                assertTrue(bytes.contentEquals(into.readBytes())); assertEquals(bytes.size.toLong(), last)
                assertEquals(listOf("GET /server/files/gcodes/sub%20dir/a%20b.gcode"), asked)
            }
            fun refused(listed: Long, body: ByteArray = bytes, code: Int = 200, name: String = "a.gcode", stopped: () -> Boolean = { false }): String {
                var said = ""
                withPrinter(body, code = code) { printer, _ ->
                    val into = File(dir, "x.gcode")
                    try { printer.fetch(PrinterFile(name, listed, 0.0), into, stopped); said = "fetched" } catch (e: java.io.IOException) { said = e.message ?: "?" }
                    assertFalse(into.exists()); assertFalse(File(dir, "x.gcode.part").exists())
                }
                return said
            }
            // The printer's file is not the size it was listed with: it has changed, and it is not kept.
            assertTrue(refused(bytes.size + 1L).contains("not the size it was listed with"))
            assertTrue(refused(bytes.size - 1L).contains("not the size it was listed with"))
            assertTrue(refused(bytes.size.toLong(), code = 302).contains("302")); assertTrue(refused(bytes.size.toLong(), code = 404).contains("404"))
            assertTrue(refused(MAX_FETCH_BYTES + 1).contains("more than this phone fetches"))
            assertTrue(refused(bytes.size.toLong(), name = "../a.gcode").contains("not one this app asks for"))
            // The screen was left while it was coming: nothing is kept.
            assertEquals("Stopped.", refused(bytes.size.toLong(), stopped = { true }))
        } finally { dir.deleteRecursively() }
    }

    @Test fun theListAndTheStateAreReadWithGetsOnly() {
        withPrinter("""{"result":[{"path":"a.gcode","modified":5,"size":9}]}""".toByteArray()) { printer, asked ->
            assertEquals(listOf(PrinterFile("a.gcode", 9, 5.0)), printer.list()); printer.status()
            assertTrue(asked.toString(), asked.all { it.startsWith("GET ") }); assertEquals(2, asked.size)
        }
    }

    @Test fun sizesAreSaidPlainly() {
        assertEquals("900 bytes", sizeWords(900)); assertEquals("2 KB", sizeWords(2048)); assertEquals("1.5 MB", sizeWords(1024 * 1024 * 3 / 2)); assertEquals("2.0 GB", sizeWords(2L * 1024 * 1024 * 1024))
    }

    @Test fun onlyAGcodeFileOfAPlainNameIsTakenForUploadAndNoLongerThanTheLimit() {
        assertEquals("cube.gcode", uploadName("primary:Download/cube.gcode")); assertEquals("cube.gcode", uploadName(" cube.gcode "))
        for (ok in listOf("cube.gcode", "Cube.GCODE", "a.gco")) assertEquals(ok, null, uploadNameRefusal(ok))
        for (bad in listOf("", "a.g", "cube.3mf", "cube.stl", "cube.gcode.zip", "a\u0007.gcode", "x".repeat(201) + ".gcode")) assertTrue(bad, uploadNameRefusal(bad) != null)
        val out = java.io.ByteArrayOutputStream(); copyAtMost(java.io.ByteArrayInputStream(ByteArray(10)), out, 10); assertEquals(10, out.size())
        try { copyAtMost(java.io.ByteArrayInputStream(ByteArray(11)), java.io.ByteArrayOutputStream(), 10); org.junit.Assert.fail("longer than the limit was taken") } catch (e: PhoneFileProblem) { }
        // Nothing past the limit is written, and a stop ends the copy.
        val cut = java.io.ByteArrayOutputStream(); try { copyAtMost(java.io.ByteArrayInputStream(ByteArray(11)), cut, 10) } catch (e: PhoneFileProblem) { }; assertEquals(0, cut.size())
        try { copyAtMost(java.io.ByteArrayInputStream(ByteArray(5)), java.io.ByteArrayOutputStream(), 10, stopped = { true }); org.junit.Assert.fail("a stopped copy went on") } catch (e: PhoneFileProblem) { }
    }
}
