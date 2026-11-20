package com.nozzleitall.companion

import net.jamesjennison.klippercompanion.PrinterSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TileTest {
    @Test fun nothingHeardYet() { assertEquals("Connecting", tileOf(null).state) }

    @Test fun aFailedReadShowsNoLiveValues() {
        val v = tileOf(Reading(PrinterSnapshot(true, "printing", "a.gcode", 0.5f, nozzle = 210.0), error = "timeout"))
        assertEquals("No answer", v.state); assertEquals(Tone.PROBLEM, v.tone); assertEquals("timeout", v.detail)
        assertNull(v.percent); assertNull(v.nozzle); assertNull(v.filename)
    }

    @Test fun printing() {
        val v = tileOf(Reading(PrinterSnapshot(true, "printing", "plates/benchy.gcode", 0.426f, nozzle = 219.6, bed = 60.0)))
        assertEquals("Printing", v.state); assertEquals(Tone.ACTIVE, v.tone); assertEquals("benchy.gcode", v.filename)
        assertEquals(42, v.percent); assertEquals("220 °C", v.nozzle); assertEquals("60 °C", v.bed)
    }

    @Test fun aFinishedPrintIsIdleAndShowsNoProgress() {
        val v = tileOf(Reading(PrinterSnapshot(true, "complete", "benchy.gcode", 1f)))
        assertEquals("Idle", v.state); assertNull(v.percent); assertNull(v.filename); assertEquals("The last print finished.", v.detail)
    }

    @Test fun firmwareNotReady() {
        val v = tileOf(Reading(PrinterSnapshot(false, "startup")))
        assertEquals("Not ready", v.state); assertEquals(Tone.PROBLEM, v.tone)
    }

    @Test fun aStateTheAppDoesNotKnowIsNotCalledIdle() {
        val v = tileOf(Reading(PrinterSnapshot(true, "levitating")))
        assertEquals("State not recognised", v.state); assertEquals(Tone.PROBLEM, v.tone)
    }

    @Test fun aTemperatureThatIsNotANumberIsNotShown() { assertNull(tileOf(Reading(PrinterSnapshot(true, "standby", nozzle = Double.NaN))).nozzle) }

    @Test fun addresses() {
        assertEquals("http://192.168.1.50", normalAddress(" 192.168.1.50 "))
        assertEquals("https://printer.example", normalAddress("https://printer.example"))
        assertEquals("", normalAddress("  "))
    }

    @Test fun theWidgetShowsOnlyWhatIsRunningWhenSomethingIs() {
        fun row(name: String, state: String, file: String = "") = WidgetRow(name, tileOf(Reading(net.jamesjennison.klippercompanion.PrinterSnapshot(true, state, file, 0.4f))))
        val idle = row("A", "standby"); val printing = row("B", "printing", "gcodes/x.gcode"); val paused = row("C", "paused", "y.gcode"); val down = WidgetRow("D", tileOf(Reading(error = "No answer.")))
        assertEquals(listOf(printing, paused), widgetRows(listOf(idle, printing, paused, down)))
        assertEquals(listOf(idle, down), widgetRows(listOf(idle, down)))
        assertEquals(emptyList<WidgetRow>(), widgetRows(emptyList()))
        // A printer that prints without naming the file is not counted as running here, as on its tile.
        val unnamed = row("E", "printing"); assertEquals(listOf(idle, unnamed), widgetRows(listOf(idle, unnamed)))
        // What is left out is said, and so is when it was read.
        assertEquals("Read at 12:17. 2 more printers are not printing.", widgetFoot(listOf(idle, printing, paused, down), "12:17"))
        assertEquals("Read at 12:17. 1 more printer is not printing.", widgetFoot(listOf(idle, printing), "12:17")); assertEquals("Read at 09:05.", widgetFoot(listOf(idle, down), "09:05"))
    }
}
