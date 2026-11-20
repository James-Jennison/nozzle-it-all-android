package com.nozzleitall.companion

import java.io.IOException
import net.jamesjennison.klippercompanion.ApiFailure
import net.jamesjennison.klippercompanion.Camera
import net.jamesjennison.klippercompanion.Catalog
import net.jamesjennison.klippercompanion.HeaterStatus
import net.jamesjennison.klippercompanion.PrinterCommand
import net.jamesjennison.klippercompanion.PrinterService
import net.jamesjennison.klippercompanion.PrinterSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The temperature controls against the desktop's rules (U1Controls::judge) and the printer clients' own. */
class HeatControlsTest {
    private fun heater(name: String, active: String = "extruder", state: String = "standby", ready: Boolean = true, temperature: Double? = 25.0, target: Double? = 0.0,
        min: Double? = 0.0, max: Double? = 300.0, standard: Boolean = true) = HeaterStatus(name, active, ready, state, temperature, target, min, max, standard)
    private fun facts(state: String = "standby", ready: Boolean = true, nozzle: HeaterStatus? = heater("extruder", state = state, ready = ready),
        bed: HeaterStatus? = heater("heater_bed", state = state, ready = ready, max = 110.0)) = HeatFacts(ready, state, nozzle, bed)
    private fun risk(action: HeatAction, f: HeatFacts, target: Int = 0) = (judgeHeat(action, f, target) as? HeatJudgement.Allowed)?.risk

    @Test fun onAnIdlePrinterHeatingTakesOneQuestionAndSwitchingOffNone() {
        assertEquals(HeatRisk.CONFIRM, risk(HeatAction.SET_NOZZLE, facts(), 220)); assertEquals(HeatRisk.LIGHT, risk(HeatAction.SET_NOZZLE, facts(), 0))
        assertEquals(HeatRisk.CONFIRM, risk(HeatAction.SET_BED, facts(), 60)); assertEquals(HeatRisk.LIGHT, risk(HeatAction.SET_BED, facts(), 0))
        assertEquals(HeatRisk.LIGHT, risk(HeatAction.HEATERS_OFF, facts()))
        for (idle in listOf("standby", "complete", "cancelled", "error")) assertEquals(idle, HeatRisk.CONFIRM, risk(HeatAction.SET_NOZZLE, facts(idle), 200))
    }

    @Test fun duringAPrintAHeaterIsSetAfterAQuestionThatNamesThePrintAndHeatersOffIsNotOffered() {
        for (state in listOf("printing", "paused")) {
            assertEquals(HeatRisk.CONFIRM_DURING_PRINT, risk(HeatAction.SET_NOZZLE, facts(state), 230)); assertEquals(HeatRisk.CONFIRM_DURING_PRINT, risk(HeatAction.SET_NOZZLE, facts(state), 0))
            assertEquals(HeatRisk.CONFIRM_DURING_PRINT, risk(HeatAction.SET_BED, facts(state), 65))
            assertTrue((judgeHeat(HeatAction.HEATERS_OFF, facts(state)) as HeatJudgement.No).sentence.contains("Stop print"))
        }
    }

    @Test fun whatIsNeverSent() {
        fun no(action: HeatAction, f: HeatFacts, target: Int = 200) = (judgeHeat(action, f, target) as HeatJudgement.No).sentence
        assertTrue(no(HeatAction.SET_NOZZLE, facts(ready = false)).contains("not ready")); assertTrue(no(HeatAction.HEATERS_OFF, facts(ready = false)).contains("not ready"))
        assertTrue(no(HeatAction.SET_BED, facts(bed = null), 60).contains("no heated bed")); assertTrue(no(HeatAction.SET_BED, facts(bed = heater("heater_bed", temperature = null)), 60).contains("no heated bed"))
        assertTrue(no(HeatAction.SET_NOZZLE, facts(nozzle = null)).contains("which nozzle"))
        assertTrue("another toolhead than the one in use", no(HeatAction.SET_NOZZLE, facts(nozzle = heater("extruder", active = "extruder2"))).contains("has changed"))
        assertTrue(no(HeatAction.SET_NOZZLE, facts(nozzle = heater("extruder", standard = false))).contains("changed what the standard heater command does"))
        for (limits in listOf(null to 300.0, 0.0 to null, 300.0 to 300.0, 0.0 to 900.0, 0.0 to Double.NaN))
            assertTrue("$limits", no(HeatAction.SET_NOZZLE, facts(nozzle = heater("extruder", min = limits.first, max = limits.second))).contains("limits"))
        assertTrue(no(HeatAction.SET_NOZZLE, facts(), 301).contains("from 1 to 300")); assertTrue(no(HeatAction.SET_NOZZLE, facts(), -5).contains("from 1 to 300"))
        assertTrue(no(HeatAction.SET_BED, facts(), 111).contains("from 1 to 110"))
        // The lower limit the printer gives is kept too.
        assertTrue(no(HeatAction.SET_NOZZLE, facts(nozzle = heater("extruder", min = 150.0)), 100).contains("from 150 to 300"))
        assertEquals(1..300, heatRange(heater("extruder"))); assertEquals(11..249, heatRange(heater("extruder", min = 10.5, max = 249.9))); assertNull(heatRange(heater("extruder", min = 5.0, max = 5.0)))
    }

    @Test fun theOneLineThatIsSent() {
        assertEquals("SET_HEATER_TEMPERATURE HEATER=extruder TARGET=220", heatScript(HeatAction.SET_NOZZLE, facts(), 220))
        assertEquals("SET_HEATER_TEMPERATURE HEATER=extruder2 TARGET=0", heatScript(HeatAction.SET_NOZZLE, facts(nozzle = heater("extruder2", active = "extruder2")), 0))
        assertEquals("SET_HEATER_TEMPERATURE HEATER=heater_bed TARGET=60", heatScript(HeatAction.SET_BED, facts(), 60))
        assertEquals("TURN_OFF_HEATERS", heatScript(HeatAction.HEATERS_OFF, facts(), 0))
        // A name that is not a heater's never reaches a command, whatever the printer reported.
        try { heatScript(HeatAction.SET_NOZZLE, facts(nozzle = heater("extruder TARGET=300\nM112", active = "extruder TARGET=300\nM112")), 200); throw AssertionError("a made-up heater name was put into a command") } catch (e: IllegalArgumentException) { }
    }

    private class Fake(var state: String = "standby", var file: String = "", var active: String = "extruder", var bed: Boolean = true, val refuse: Boolean = false, val lose: Boolean = false, var down: Boolean = false, var seconds: Double? = null, var snapState: String? = null) : PrinterService {
        val sent = mutableListOf<String>()
        var flipOnSnapshot: String? = null
        override val address = "http://127.0.0.1/"
        override fun snapshot(): PrinterSnapshot { if (down) throw IOException("down"); flipOnSnapshot?.let { active = it }; return PrinterSnapshot(true, snapState ?: state, file, printDuration = seconds) }
        override fun catalog() = Catalog(emptyList(), emptyList(), emptyList(), emptyList())
        override fun image(camera: Camera) = ByteArray(0)
        override fun heaterStatus(heater: String): HeaterStatus {
            if (down) throw IOException("down")
            if (heater == "heater_bed" && !bed) throw ApiFailure("Heater state unavailable.")
            return HeaterStatus(heater, active, true, state, 25.0, 0.0, 0.0, if (heater == "heater_bed") 110.0 else 300.0, true)
        }
        override fun command(command: PrinterCommand) { sent += command.arguments["script"] ?: command.path; if (refuse) throw ApiFailure("Printer request failed (HTTP 400)."); if (lose) throw IOException("lost") }
        override fun close() {}
    }

    @Test fun aTemperatureIsSentOnceToTheNozzleInUse() {
        val f = Fake(active = "extruder1")
        assertTrue(runHeat(f, HeatAction.SET_NOZZLE, 215, null) is ControlResult.Done); assertEquals(listOf("SET_HEATER_TEMPERATURE HEATER=extruder1 TARGET=215"), f.sent)
        val g = Fake(); assertTrue(runHeat(g, HeatAction.SET_BED, 60, null) is ControlResult.Done); assertTrue(runHeat(g, HeatAction.HEATERS_OFF, 0, null) is ControlResult.Done)
        assertEquals(listOf("SET_HEATER_TEMPERATURE HEATER=heater_bed TARGET=60", "TURN_OFF_HEATERS"), g.sent)
    }

    @Test fun aNozzleThatStoppedBeingTheOneInUseWhileItWasCheckedIsNotSet() {
        // A printer with several toolheads changes the one in use during a print: between the first reading and the command.
        val f = Fake(state = "printing", file = "a.gcode", active = "extruder", seconds = 100.0); f.flipOnSnapshot = "extruder1"
        val r = runHeat(f, HeatAction.SET_NOZZLE, 215, PrinterSnapshot(true, "printing", "a.gcode", printDuration = 90.0))
        assertTrue(r is ControlResult.NotSent && r.sentence.contains("nozzle in use changed")); assertTrue(f.sent.isEmpty())
        // The bed is the same bed whichever nozzle is in use, so it is still set.
        val g = Fake(state = "printing", file = "a.gcode", active = "extruder", seconds = 100.0); g.flipOnSnapshot = "extruder1"
        assertTrue(runHeat(g, HeatAction.SET_BED, 60, PrinterSnapshot(true, "printing", "a.gcode", printDuration = 90.0)) is ControlResult.Done)
        assertEquals(listOf("SET_HEATER_TEMPERATURE HEATER=heater_bed TARGET=60"), g.sent)
    }

    @Test fun nothingIsSentWhenThePrinterNoLongerAllowsIt() {
        val none = Fake(bed = false); assertTrue(runHeat(none, HeatAction.SET_BED, 60, null) is ControlResult.NotSent); assertTrue(none.sent.isEmpty())
        val high = Fake(); val r = runHeat(high, HeatAction.SET_NOZZLE, 400, null); assertTrue(r is ControlResult.NotSent && r.sentence.endsWith("Nothing was sent.")); assertTrue(high.sent.isEmpty())
        val down = Fake(down = true); assertTrue(runHeat(down, HeatAction.SET_NOZZLE, 200, null) is ControlResult.NotSent); assertTrue(down.sent.isEmpty())
        // The button was pressed on an idle printer; a print began meanwhile. Heaters off is not sent into it.
        val began = Fake(state = "printing", file = "a.gcode"); assertTrue(runHeat(began, HeatAction.HEATERS_OFF, 0, null) is ControlResult.NotSent); assertTrue(began.sent.isEmpty())
    }

    private fun shown(file: String, seconds: Double? = null, state: String = "printing") = PrinterSnapshot(true, state, file, printDuration = seconds)

    @Test fun duringAPrintItIsSentOnlyForThePrintThatWasAskedAbout() {
        val same = Fake(state = "printing", file = "a.gcode", seconds = 130.0); assertTrue(runHeat(same, HeatAction.SET_NOZZLE, 230, shown("a.gcode", 100.0)) is ControlResult.Done); assertEquals(1, same.sent.size)
        val other = Fake(state = "printing", file = "b.gcode", seconds = 200.0); val r = runHeat(other, HeatAction.SET_NOZZLE, 230, shown("a.gcode", 100.0))
        assertTrue(r is ControlResult.NotSent && r.sentence.contains("no longer on the print")); assertTrue(other.sent.isEmpty())
        // The same file, printed again: its count of seconds has started over.
        val again = Fake(state = "printing", file = "a.gcode", seconds = 12.0); assertTrue(runHeat(again, HeatAction.SET_NOZZLE, 230, shown("a.gcode", 3000.0)) is ControlResult.NotSent); assertTrue(again.sent.isEmpty())
        // A printer that gives no count cannot be shown to be on the same print: a name is not enough to change a print on.
        val noCount = Fake(state = "paused", file = "a.gcode"); assertTrue(runHeat(noCount, HeatAction.SET_BED, 60, shown("a.gcode", 500.0, "paused")) is ControlResult.NotSent); assertTrue(noCount.sent.isEmpty())
        val neverCounted = Fake(state = "printing", file = "a.gcode", seconds = 40.0); assertTrue(runHeat(neverCounted, HeatAction.SET_BED, 60, shown("a.gcode")) is ControlResult.NotSent)
        // A paused print's count stands still: the same count is the same print.
        val paused = Fake(state = "paused", file = "a.gcode", seconds = 500.0); assertTrue(runHeat(paused, HeatAction.SET_BED, 60, shown("a.gcode", 500.0, "paused")) is ControlResult.Done)
        // Asked of an idle printer, so no print was named: a print that began meanwhile is not changed.
        val began = Fake(state = "paused", file = "a.gcode"); assertTrue(runHeat(began, HeatAction.SET_BED, 60, null) is ControlResult.NotSent); assertTrue(began.sent.isEmpty())
        val idleShown = Fake(state = "printing", file = "a.gcode"); assertTrue(runHeat(idleShown, HeatAction.SET_BED, 60, shown("a.gcode", state = "standby")) is ControlResult.NotSent)
        assertTrue(samePrintStill(shown("a.gcode", 100.0), shown("a.gcode", 100.0))); assertTrue(!samePrintStill(shown("", 1.0), shown("", 2.0))); assertTrue(!samePrintStill(null, shown("a.gcode", 5.0)))
        assertTrue(!samePrintStill(shown("a.gcode"), shown("a.gcode", 5.0))); assertTrue(!samePrintStill(shown("a.gcode", 5.0), shown("a.gcode"))); assertTrue(!samePrintStill(shown("a.gcode", 100.0), shown("a.gcode", 99.0)))
    }

    @Test fun whatWasAllowedOnAnIdlePrinterIsNotSentIntoAPrintThatBeganInTheMeantime() {
        // The heaters were read on an idle printer; by the read just before the command, a print is running.
        for ((action, target) in listOf(HeatAction.HEATERS_OFF to 0, HeatAction.SET_NOZZLE to 0, HeatAction.SET_BED to 60)) {
            val f = Fake(state = "standby", file = "a.gcode", snapState = "printing")
            val r = runHeat(f, action, target, null)
            assertTrue("$action", r is ControlResult.NotSent && r.sentence.contains("A print has begun")); assertTrue(f.sent.isEmpty())
        }
    }

    @Test fun anErrorAnswerAndALostAnswerAreSaidAsWhatTheyAreAndNothingIsSentAgain() {
        val refused = Fake(refuse = true); val a = runHeat(refused, HeatAction.SET_NOZZLE, 200, null); assertTrue(a is ControlResult.ErrorAnswer && a.sentence.contains("not sent again")); assertEquals(1, refused.sent.size)
        val lost = Fake(lose = true); val b = runHeat(lost, HeatAction.SET_NOZZLE, 200, null); assertTrue(b is ControlResult.Unknown && b.sentence.contains("sent once")); assertEquals(1, lost.sent.size)
    }
}
