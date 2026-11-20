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
        for (bad in listOf("", "/a.gcode", "a//b.gcode", "../a.gcode", "a/../b.gcode", "a/./b.gcode", ".a.gcode", "a\nb.gcode", "a\\b.gcode", "x".repeat(301))) assertFalse(bad, plainFileName(bad))
    }

    @Test fun theFilamentsAPrintUsesAreReadFromTheSlicersOwnLines() {
        assertEquals(listOf(true, false, true, false), filamentsUsed(sequenceOf("G1 X1", "; filament used [mm] = 120.5, 0.00, 3, 0", "; filament used [cm3] = 1,1,1,1")))
        // Either line saying "used" is enough: the weight is 0 where no density is set.
        assertEquals(listOf(true, true), filamentsUsed(sequenceOf("; filament used [g] = 0.00,4.2", "; filament used [mm] = 15,900")))
        assertNull(filamentsUsed(sequenceOf("G1 X1", "; total filament used [g] = 5")))
        assertNull(filamentsUsed(sequenceOf("; filament used [g] = 1,abc")))
        assertNull(filamentsUsed(sequenceOf("; filament used [g] = 1,-2")))
        assertNull(filamentsUsed(sequenceOf("; filament used [g] = NaN")))
    }

    @Test fun theFirstOfferIsFilamentNOnToolheadNAndNothingIsGuessed() {
        assertEquals(listOf(0, -1, 2, -1), offeredToolheads(listOf(true, false, true, false), 4))
        // Not known which are used: every filament the file was sliced for is taken to be used.
        assertEquals(listOf(0, 1, 2, 3), offeredToolheads(null, 4)); assertEquals(emptyList<Int?>(), offeredToolheads(null, 0))
        // A used filament beyond the four toolheads has no offer: the person chooses.
        assertEquals(listOf(0, -1, -1, -1, null, -1), offeredToolheads(listOf(true, false, false, false, true, false), 6))
    }

    @Test fun aFetchedFileIsReadAndCheckedAsTheSendWillCheckIt() {
        val f = File.createTempFile("pick", ".gcode")
        try {
            f.writeText("; printer_model = Snapmaker U1\n; nozzle_diameter = 0.4,0.4,0.4,0.4\nG28\nG1 X1\n; filament used [g] = 3.1,0,0,0\n")
            val picked = readPicked(f, "a.gcode")
            assertEquals(listOf(true, false, false, false), picked.used); assertEquals(4, picked.facts.nozzles.size)
            val map = offeredToolheads(picked.used, picked.facts.nozzles.size).map { it!! }
            fun status(state: String, loaded: String) = JSONObject("""{"print_stats":{"state":"$state"},"print_task_config":{"filament_exist":$loaded},"extruder":{"nozzle_diameter":0.4}}""")
            assertEquals(BlockerKind.None, earlyBlocker(picked, status("standby", "[true,false,false,false]"), map).kind)
            assertEquals(BlockerKind.PrinterNotIdle, earlyBlocker(picked, status("printing", "[true,false,false,false]"), map).kind)
            assertEquals(BlockerKind.ToolheadEmpty, earlyBlocker(picked, status("standby", "[false,true,true,true]"), map).kind)
            assertEquals(BlockerKind.PrinterUnreachable, earlyBlocker(picked, null, map).kind)
        } finally { f.delete() }
    }

    @Test fun sizesAreSaidPlainly() {
        assertEquals("900 bytes", sizeWords(900)); assertEquals("2 KB", sizeWords(2048)); assertEquals("1.5 MB", sizeWords(1024 * 1024 * 3 / 2)); assertEquals("2.0 GB", sizeWords(2L * 1024 * 1024 * 1024))
    }
}
