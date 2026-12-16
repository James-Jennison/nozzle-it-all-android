package com.nozzleitall.companion

import java.io.IOException
import net.jamesjennison.klippercompanion.ApiFailure
import net.jamesjennison.klippercompanion.BedMeshStatus
import net.jamesjennison.klippercompanion.Camera
import net.jamesjennison.klippercompanion.Catalog
import net.jamesjennison.klippercompanion.ConsoleBatch
import net.jamesjennison.klippercompanion.ConsoleEntry
import net.jamesjennison.klippercompanion.ConsoleReader
import net.jamesjennison.klippercompanion.LedStatus
import net.jamesjennison.klippercompanion.MacroStatus
import net.jamesjennison.klippercompanion.MeshReader
import net.jamesjennison.klippercompanion.MotionReading
import net.jamesjennison.klippercompanion.MotionStatus
import net.jamesjennison.klippercompanion.PrinterCommand
import net.jamesjennison.klippercompanion.PrinterService
import net.jamesjennison.klippercompanion.PrinterSnapshot
import net.jamesjennison.klippercompanion.ToolStatus
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rest of the controls, by the Owner's rules of 16 December 2026. */
class MoreControlsTest {
    private val busyStates = listOf("printing", "paused")
    private val idleStates = listOf("standby", "complete", "cancelled", "error")

    private fun motion(state: String = "standby", homed: String = "xyz", at: Double = 100.0, changed: Set<String> = emptySet(), ready: Boolean = true) =
        MotionStatus(ready, state, homed.map { it.toString() }.toSet(), mapOf("x" to at, "y" to at, "z" to at),
            mapOf("x" to 0.0, "y" to 0.0, "z" to -6.0), mapOf("x" to 271.0, "y" to 335.0, "z" to 275.0), changed)

    private class Fake(var state: String = "standby", var homed: String = "xyz", var at: Double = 100.0, var changed: Set<String> = emptySet(),
        val refuse: Boolean = false, val lose: Boolean = false, var down: Boolean = false, var canMeasure: Boolean = true,
        var macros: List<String> = listOf("CLEAN_NOZZLE", "_HIDDEN", "PRINT_END"), var active: String = "extruder", var light: Double? = 1.0,
    ) : PrinterService, ConsoleReader, MeshReader {
        val sent = mutableListOf<String>()
        override val address = "http://127.0.0.1/"
        private fun up() { if (down) throw IOException("down") }
        override fun snapshot(): PrinterSnapshot { up(); return PrinterSnapshot(true, state) }
        override fun catalog() = Catalog(emptyList(), macros, emptyList(), emptyList())
        override fun image(camera: Camera) = ByteArray(0)
        override fun motionStatus(): MotionStatus { up(); return MotionStatus(true, state, homed.map { it.toString() }.toSet(), mapOf("x" to at, "y" to at, "z" to at),
            mapOf("x" to 0.0, "y" to 0.0, "z" to -6.0), mapOf("x" to 271.0, "y" to 335.0, "z" to 275.0), changed) }
        override fun macroStatus(name: String): MacroStatus { up(); return MacroStatus(true, state, name in macros) }
        override fun toolStatus(): ToolStatus { up(); return ToolStatus(listOf("extruder", "extruder1", "extruder2", "extruder3"), active, true, state) }
        override fun leds() = listOf("cavity_led")
        override fun ledStatus(led: String): LedStatus { up(); return LedStatus(led, true, light) }
        override fun meshStatus() = BedMeshStatus("default", listOf(0.0, 0.0), listOf(1.0, 1.0), listOf(listOf(0.02, -0.03), listOf(0.05, 0.0)))
        override fun supportsBedMeshCalibration(): Boolean { up(); return canMeasure }
        override fun console() = ConsoleBatch(listOf(ConsoleEntry(1.0, "response", "ok")))
        override fun command(command: PrinterCommand) { sent += command.arguments["script"] ?: command.path; if (refuse) throw ApiFailure("Printer request failed (HTTP 400)."); if (lose) throw IOException("lost") }
        override fun close() {}
    }

    @Test fun homingAndMovingAreOnlyForAPrinterWithNoPrintUnderWay() {
        for (s in idleStates) { assertEquals(s, Judged.Allowed, judgeHome(motion(s))); assertEquals(s, Judged.Allowed, judgeMove(motion(s), "x", "1", false)) }
        for (s in busyStates + listOf("unknown", "")) {
            assertTrue(s, judgeHome(motion(s)) is Judged.No); assertTrue(s, judgeMove(motion(s), "z", "0.1", true) is Judged.No)
            val f = Fake(state = s); assertTrue(runHome(f) is ControlResult.NotSent); assertTrue(runMove(f, "x", "1", false) is ControlResult.NotSent); assertTrue(f.sent.isEmpty())
        }
        assertTrue((judgeHome(motion(ready = false)) as Judged.No).sentence.contains("not ready"))
    }

    @Test fun aMoveIsOneOfTheOfferedStepsOnAHomedAxisWithinItsLimits() {
        for (step in JOG_STEPS) for (axis in MotionReading.AXES) for (down in listOf(true, false)) assertEquals("$axis $step $down", Judged.Allowed, judgeMove(motion(), axis, step, down))
        for (step in listOf("5", "100", "-1", "0", "")) assertTrue(step, judgeMove(motion(), "x", step, false) is Judged.No)
        assertTrue(judgeMove(motion(), "e", "1", false) is Judged.No)
        assertTrue((judgeMove(motion(homed = "xy"), "z", "1", false) as Judged.No).sentence.contains("Z is not homed"))
        assertEquals(Judged.Allowed, judgeMove(motion(homed = "xy"), "x", "1", false))
        // Past a limit: at 5 mm, 10 down is refused and 1 down is not; at the top, up is refused.
        assertTrue((judgeMove(motion(at = 5.0), "x", "10", true) as Judged.No).sentence.contains("past its limit"))
        assertEquals(Judged.Allowed, judgeMove(motion(at = 5.0), "x", "1", true))
        assertTrue(judgeMove(motion(at = 271.0), "x", "0.1", false) is Judged.No)
        assertEquals(Judged.Allowed, judgeMove(motion(at = 0.0), "z", "1", true))   // Z may go to -6 on the U1
        // A printer that has replaced a move command with a macro gets no moves; one that replaced homing still moves.
        assertTrue((judgeMove(motion(changed = setOf("G1")), "x", "1", false) as Judged.No).sentence.contains("G1"))
        assertEquals(Judged.Allowed, judgeMove(motion(changed = setOf("G28")), "x", "1", false))
        val noPosition = MotionStatus(true, "standby", setOf("x", "y", "z"), emptyMap(), emptyMap(), emptyMap(), emptySet())
        assertTrue(judgeMove(noPosition, "x", "1", false) is Judged.No)
    }

    @Test fun aMoveIsRelativeForItselfOnlyAndSentOnce() {
        assertEquals("SAVE_GCODE_STATE NAME=NIA_JOG\nG91\nG1 X-0.1 F3000\nRESTORE_GCODE_STATE NAME=NIA_JOG", moveScript("x", "0.1", true))
        assertEquals("SAVE_GCODE_STATE NAME=NIA_JOG\nG91\nG1 Z10 F600\nRESTORE_GCODE_STATE NAME=NIA_JOG", moveScript("z", "10", false))
        val f = Fake(); assertTrue(runMove(f, "y", "1", false) is ControlResult.Done); assertEquals(listOf(moveScript("y", "1", false)), f.sent)
        val h = Fake(); assertTrue(runHome(h) is ControlResult.Done); assertEquals(listOf("G28"), h.sent)
        // A printer that replaced G28 with its own macro is homed its own way (review-cycle-48b7aa5a0a02, decided, not missed).
        assertEquals(Judged.Allowed, judgeHome(motion(changed = setOf("G28"))))
        val own = Fake(changed = setOf("G28")); assertTrue(runHome(own) is ControlResult.Done); assertEquals(listOf("G28"), own.sent)
        val lost = Fake(lose = true); val r = runHome(lost); assertTrue(r is ControlResult.Unknown && r.sentence.contains("may still be at it")); assertEquals(1, lost.sent.size)
        val refused = Fake(refuse = true); assertTrue(runMove(refused, "x", "1", false) is ControlResult.ErrorAnswer); assertEquals(1, refused.sent.size)
        val gone = Fake(down = true); assertTrue(runMove(gone, "x", "1", false) is ControlResult.NotSent); assertTrue(gone.sent.isEmpty())
    }

    @Test fun macrosAreThePrintersOwnWithoutHiddenOnesOrOnesThatStartAPrint() {
        assertEquals(listOf("CLEAN_NOZZLE", "PRINT_END", "T1"), offeredMacros(listOf("T1", "_PL_SAVE", "PRINT_END", "CLEAN_NOZZLE", "M24", "SDCARD_PRINT_FILE", "bad name", "PRINT_END")))
        val f = Fake(); assertTrue(runMacro(f, "CLEAN_NOZZLE") is ControlResult.Done); assertEquals(listOf("CLEAN_NOZZLE"), f.sent)
        for (name in listOf("_HIDDEN", "M24", "with space", "")) { val g = Fake(macros = listOf(name)); assertTrue(name, runMacro(g, name) is ControlResult.NotSent); assertTrue(g.sent.isEmpty()) }
        val missing = Fake(); assertTrue(runMacro(missing, "NOT_THERE") is ControlResult.NotSent); assertTrue(missing.sent.isEmpty())
        for (s in busyStates) { val p = Fake(state = s); val r = runMacro(p, "CLEAN_NOZZLE"); assertTrue(r is ControlResult.NotSent && r.sentence.contains("no print is running")); assertTrue(p.sent.isEmpty()) }
    }

    @Test fun theConsoleIsReadAnyTimeAndATypedCommandGoesOnlyToAnIdlePrinter() {
        assertEquals(1, readConsole(Fake(state = "printing")).entries.size)
        val f = Fake(); assertTrue(runTyped(f, "  QUERY_PROBE ") is ControlResult.Done); assertEquals(listOf("QUERY_PROBE"), f.sent)
        for (s in busyStates) { val p = Fake(state = s); assertTrue(runTyped(p, "QUERY_PROBE") is ControlResult.NotSent); assertTrue(p.sent.isEmpty()) }
        for (text in listOf("", "  ", "G28\nM24", "x".repeat(300))) { val g = Fake(); assertTrue(text, runTyped(g, text) is ControlResult.NotSent); assertTrue(g.sent.isEmpty()) }
    }

    @Test fun nothingTypedOrRunHereStartsAPrint() {
        for (text in listOf("M24", "m24", "M024", "M23 cube.gcode", "M32 cube.gcode", "SDCARD_PRINT_FILE FILENAME=cube.gcode", "sdcard_print_file filename=a", "N10 M24", "M23cube.gcode")) {
            assertTrue(text, startsAPrint(text)); assertNotNull(text, typedProblem(text))
            val f = Fake(); assertTrue(text, runTyped(f, text) is ControlResult.NotSent); assertTrue(text, f.sent.isEmpty())
        }
        for (text in listOf("M240", "M114", "G28", "M104 S200", "SDCARD_RESET_FILE", "PRINT_END", "STATUS")) { assertFalse(text, startsAPrint(text)); assertNull(text, typedProblem(text)) }
    }

    @Test fun theBedIsMeasuredOnlyOnAnIdlePrinterThatCanMeasureIt() {
        val f = Fake(); assertTrue(runMeasureBed(f) is ControlResult.Done); assertEquals(listOf("BED_MESH_CALIBRATE"), f.sent)
        val cannot = Fake(canMeasure = false); assertTrue(runMeasureBed(cannot) is ControlResult.NotSent); assertTrue(cannot.sent.isEmpty())
        for (s in busyStates) { val p = Fake(state = s); assertTrue(runMeasureBed(p) is ControlResult.NotSent); assertTrue(p.sent.isEmpty()) }
        val spread = meshSpread(Fake().meshStatus())!!; assertEquals(-0.03, spread.first, 1e-9); assertEquals(0.05, spread.second, 1e-9); assertEquals(0.08, spread.third, 1e-9)
        assertNull(meshSpread(BedMeshStatus("", emptyList(), emptyList(), emptyList())))
        val view = readMesh(Fake(state = "printing")); assertTrue(view.canMeasure && view.mesh.hasMesh)
    }

    @Test fun theToolheadIsChangedOnlyOnAnIdlePrinterAndCountedFromOne() {
        val f = Fake(); val r = runTool(f, "extruder2"); assertTrue(r is ControlResult.Done && r.sentence.contains("toolhead 3")); assertEquals(listOf("T2"), f.sent)
        val same = Fake(); assertTrue(runTool(same, "extruder") is ControlResult.NotSent); assertTrue(same.sent.isEmpty())
        val unknown = Fake(); assertTrue(runTool(unknown, "extruder7") is ControlResult.NotSent); assertTrue(unknown.sent.isEmpty())
        for (s in busyStates + "error") { val p = Fake(state = s); assertTrue(s, runTool(p, "extruder1") is ControlResult.NotSent); assertTrue(p.sent.isEmpty()) }
        // What is offered is what can be sent: the judgement and the carried rule agree on every state.
        for (s in busyStates + idleStates + listOf("unknown", "")) {
            val status = ToolStatus(listOf("extruder", "extruder1"), "extruder", true, s)
            val sendable = try { net.jamesjennison.klippercompanion.ToolControls.prepare(net.jamesjennison.klippercompanion.ToolRequest("extruder1"), status); true } catch (e: IllegalArgumentException) { false }
            assertEquals(s, sendable, judgeTool(status, "extruder1") is Judged.Allowed)
        }
        assertEquals(1, toolNumber("extruder")); assertEquals(4, toolNumber("extruder3"))
    }

    @Test fun lightsChangeAtAnyTimeWithoutAQuestion() {
        for (s in busyStates + idleStates) { val f = Fake(state = s); assertTrue(s, runLight(f, "cavity_led", 0) is ControlResult.Done); assertEquals(listOf("SET_LED LED=cavity_led WHITE=0 SYNC=0"), f.sent) }
        val f = Fake(); assertTrue(runLight(f, "cavity_led", 50) is ControlResult.Done); assertEquals(listOf("SET_LED LED=cavity_led WHITE=0.5 SYNC=0"), f.sent)
        for (p in listOf(-1, 10, 101)) { val g = Fake(); assertTrue("$p", runLight(g, "cavity_led", p) is ControlResult.NotSent); assertTrue(g.sent.isEmpty()) }
        val unread = Fake(light = null); assertTrue(runLight(unread, "cavity_led", 100) is ControlResult.NotSent); assertTrue(unread.sent.isEmpty())
        assertEquals("Cavity light", lightName("cavity_led")); assertEquals("Chamber light", lightName("chamber_light")); assertEquals(50, lightPercent(LedStatus("a", true, 0.5)))
        assertEquals(1, readLights(Fake()).size)
    }

    @Test fun theMotionReadingIsTakenFromThePrintersOwnAnswer() {
        val answer = JSONObject("""{"status":{"webhooks":{"state":"ready"},"print_stats":{"state":"standby"},
            "toolhead":{"homed_axes":"xy","position":[142.5,148.9,8.9,14409.4],"axis_minimum":[0.0,0.0,-6.0,0.0],"axis_maximum":[271.0,335.0,275.0,0.0]},
            "configfile":{"settings":{"gcode_macro g1":{},"printer":{}}}}}""")
        val m = MotionReading.parse(answer)
        assertTrue(m.ready); assertEquals("standby", m.printState); assertEquals(setOf("x", "y"), m.homed)
        assertEquals(8.9, m.position["z"]!!, 1e-9); assertEquals(-6.0, m.minimum["z"]!!, 1e-9); assertEquals(335.0, m.maximum["y"]!!, 1e-9); assertEquals(setOf("G1"), m.changedCommands)
        // Without its configuration, every watched command counts as changed: no moves on a printer that cannot be checked.
        assertEquals(MotionReading.WATCHED.toSet(), MotionReading.parse(JSONObject("""{"status":{"toolhead":{}}}""")).changedCommands)
    }

    @Test fun theLoadedFilamentsAreTakenFromThePrintersOwnReport() {
        val status = JSONObject("""{"print_task_config":{"filament_color_rgba":["00AEEFFF","bad","FFE600FF"],"filament_type":["PLA","PETG","PLA"],"filament_exist":[true,false,true]}}""")
        val f = loadedFilaments(status)
        assertEquals(3, f.size); assertEquals(0xFF00AEEFL, f[0].color); assertEquals(null, f[1].color); assertEquals("PETG", f[1].material); assertEquals(false, f[1].loaded)
        assertTrue(loadedFilaments(null).isEmpty()); assertTrue(loadedFilaments(JSONObject("{}")).isEmpty())
    }
}
