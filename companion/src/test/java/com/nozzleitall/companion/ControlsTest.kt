package com.nozzleitall.companion

import java.io.IOException
import net.jamesjennison.klippercompanion.Camera
import net.jamesjennison.klippercompanion.Catalog
import net.jamesjennison.klippercompanion.PrinterCommand
import net.jamesjennison.klippercompanion.PrinterService
import net.jamesjennison.klippercompanion.PrinterSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlsTest {
    private class Fake(var snap: PrinterSnapshot?, val failCommand: Boolean = false, val refuse: Boolean = false) : PrinterService {
        val sent = mutableListOf<String>()
        override val address = "http://127.0.0.1/"
        override fun snapshot(): PrinterSnapshot = snap ?: throw IOException("down")
        override fun catalog() = Catalog(emptyList(), emptyList(), emptyList(), emptyList())
        override fun image(camera: Camera) = ByteArray(0)
        override fun command(command: PrinterCommand) { sent += command.path; if (refuse) throw net.jamesjennison.klippercompanion.ApiFailure("Printer request failed (HTTP 400)."); if (failCommand) throw IOException("lost") }
        override fun close() {}
    }
    private val printing = PrinterSnapshot(true, "printing", "a.gcode", 0.3f, printDuration = 100.0)
    private val paused = PrinterSnapshot(true, "paused", "a.gcode", 0.3f, printDuration = 120.0)

    @Test fun whatIsOffered() {
        assertEquals(listOf(Control.EMERGENCY_STOP), offeredControls(null))
        assertEquals(listOf(Control.EMERGENCY_STOP), offeredControls(Reading(printing, error = "x")))
        assertEquals(listOf(Control.PAUSE, Control.STOP, Control.EMERGENCY_STOP), offeredControls(Reading(printing)))
        assertEquals(listOf(Control.RESUME, Control.STOP, Control.EMERGENCY_STOP), offeredControls(Reading(paused)))
        assertEquals(listOf(Control.EMERGENCY_STOP), offeredControls(Reading(PrinterSnapshot(true, "standby"))))
        assertEquals(listOf(Control.EMERGENCY_STOP), offeredControls(Reading(PrinterSnapshot(false, "shutdown"))))
    }

    @Test fun pauseIsSentOnceWhenPrinting() {
        val f = Fake(printing); assertTrue(runControl(f, Control.PAUSE, printing) is ControlResult.Done)
        assertEquals(listOf("printer/print/pause"), f.sent)
    }

    @Test fun pauseIsNotSentWhenThePrinterIsNoLongerPrinting() {
        val f = Fake(PrinterSnapshot(true, "complete", "a.gcode", 1f)); assertTrue(runControl(f, Control.PAUSE, printing) is ControlResult.NotSent)
        assertTrue(f.sent.isEmpty())
    }

    @Test fun nothingIsSentWhenThePrinterCannotBeRead() {
        val f = Fake(null)
        for (c in listOf(Control.PAUSE, Control.RESUME, Control.STOP)) assertTrue(runControl(f, c, paused) is ControlResult.NotSent)
        assertTrue(f.sent.isEmpty())
    }

    @Test fun resumeOnlyForThePrintTheButtonWasShownFor() {
        val f = Fake(paused)
        assertTrue(runControl(f, Control.RESUME, paused.copy(filename = "b.gcode")) is ControlResult.NotSent)
        assertTrue(runControl(f, Control.RESUME, null) is ControlResult.NotSent)
        assertTrue(runControl(f, Control.RESUME, printing) is ControlResult.NotSent)
        assertTrue(f.sent.isEmpty())
        assertTrue(runControl(f, Control.RESUME, paused) is ControlResult.Done)
        assertEquals(listOf("printer/print/resume"), f.sent)
    }

    @Test fun resumeIsNotSentForALaterPrintOfAFileWithTheSameName() {
        val f = Fake(paused.copy(printDuration = 119.0))
        assertTrue(runControl(f, Control.RESUME, paused) is ControlResult.NotSent); assertTrue(f.sent.isEmpty())
    }

    @Test fun resumeIsNotSentWhenThePrintedTimeIsNotGiven() {
        assertTrue(runControl(Fake(paused.copy(printDuration = null)), Control.RESUME, paused) is ControlResult.NotSent)
        assertTrue(runControl(Fake(paused), Control.RESUME, paused.copy(printDuration = null)) is ControlResult.NotSent)
        assertTrue(runControl(Fake(paused.copy(printDuration = Double.NaN)), Control.RESUME, paused) is ControlResult.NotSent)
    }

    @Test fun resumeIsNotSentWhenNotPaused() {
        val f = Fake(printing); assertTrue(runControl(f, Control.RESUME, paused) is ControlResult.NotSent); assertTrue(f.sent.isEmpty())
    }

    @Test fun anErrorAnswerIsNotCalledALostReplyAndIsNeverSentAgain() {
        val f = Fake(printing, refuse = true); val r = runControl(f, Control.PAUSE, printing)
        assertTrue(r is ControlResult.ErrorAnswer); assertEquals(1, f.sent.size); assertTrue(r.sentence.contains("not sent again"))
    }

    @Test fun aLostReplyIsUnknownAndNeverSentAgain() {
        for (c in listOf(Control.PAUSE to printing, Control.RESUME to paused, Control.STOP to printing)) {
            val f = Fake(c.second, failCommand = true); val r = runControl(f, c.first, c.second)
            assertTrue(r is ControlResult.Unknown); assertEquals(1, f.sent.size); assertTrue(r.sentence.contains("not sent again"))
        }
    }

    @Test fun nothingStandsInTheWayOfAnEmergencyStop() {
        val f = Fake(null); assertTrue(runControl(f, Control.EMERGENCY_STOP, null) is ControlResult.Done)
        assertEquals(listOf("printer/emergency_stop"), f.sent)
    }

    @Test fun stopWorksWhilePaused() {
        val f = Fake(paused); assertTrue(runControl(f, Control.STOP, null) is ControlResult.Done); assertEquals(listOf("printer/print/cancel"), f.sent)
    }
}
