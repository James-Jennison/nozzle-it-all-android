package com.nozzleitall.companion

import java.io.IOException
import net.jamesjennison.klippercompanion.ApiFailure
import net.jamesjennison.klippercompanion.Camera
import net.jamesjennison.klippercompanion.Catalog
import net.jamesjennison.klippercompanion.PrinterCommand
import net.jamesjennison.klippercompanion.PrinterService
import net.jamesjennison.klippercompanion.PrinterSnapshot
import net.jamesjennison.klippercompanion.SpeedFlowStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Print speed during a print: the Owner's rule of 20 November 2026, and the printer clients' own. */
class SpeedControlTest {
    private fun status(state: String = "printing", ready: Boolean = true, factor: Double? = 1.0, standard: Boolean = true) = SpeedFlowStatus(ready, state, factor, 1.0, standard)
    private fun no(s: SpeedFlowStatus, percent: Int = 120) = (judgeSpeed(s, percent) as SpeedJudgement.No).sentence

    @Test fun itIsChangedOnlyDuringAPrintAndOnlyFromFiftyToOneHundredAndFifty() {
        for (state in listOf("printing", "paused")) for (percent in listOf(50, 100, 150)) assertEquals("$state $percent", SpeedJudgement.Allowed, judgeSpeed(status(state), percent))
        for (state in listOf("standby", "complete", "cancelled", "error", "")) assertTrue(state, no(status(state)).contains("only while a print"))
        for (percent in listOf(49, 151, 0, -10, 1000)) assertTrue("$percent", no(status(), percent).contains("from 50 to 150"))
        assertTrue(no(status(ready = false)).contains("not ready"))
        assertTrue(no(status(standard = false)).contains("changed what the standard speed command does"))
        for (factor in listOf(null, Double.NaN, 0.0, -1.0)) assertTrue("$factor", no(status(factor = factor)).contains("does not say"))
        assertEquals(120, speedPercent(status(factor = 1.2))); assertEquals(75, speedPercent(status(factor = 0.75))); assertNull(speedPercent(null))
    }

    private class Fake(var state: String = "printing", var file: String = "a.gcode", var seconds: Double? = 500.0, val refuse: Boolean = false, val lose: Boolean = false,
        var standard: Boolean = true, var down: Boolean = false, var snapState: String? = null) : PrinterService {
        val sent = mutableListOf<String>()
        override val address = "http://127.0.0.1/"
        override fun snapshot(): PrinterSnapshot = if (down) throw IOException("down") else PrinterSnapshot(true, snapState ?: state, file, printDuration = seconds)
        override fun catalog() = Catalog(emptyList(), emptyList(), emptyList(), emptyList())
        override fun image(camera: Camera) = ByteArray(0)
        override fun speedFlowStatus(): SpeedFlowStatus = if (down) throw IOException("down") else SpeedFlowStatus(true, state, 1.0, 1.0, standard)
        override fun command(command: PrinterCommand) { sent += command.arguments["script"] ?: command.path; if (refuse) throw ApiFailure("Printer request failed (HTTP 400)."); if (lose) throw IOException("lost") }
        override fun close() {}
    }
    private fun shown(file: String = "a.gcode", seconds: Double? = 400.0, state: String = "printing") = PrinterSnapshot(true, state, file, printDuration = seconds)

    @Test fun itIsSentOnceForThePrintThatWasAskedAbout() {
        val f = Fake(); assertTrue(runSpeed(f, 120, shown()) is ControlResult.Done); assertEquals(listOf("M220 S120"), f.sent)
    }

    @Test fun aPausedPrintAndAPrintJustBegunAreEachTheirOwn() {
        val paused = Fake(state = "paused", seconds = 400.0); assertTrue(runSpeed(paused, 80, shown(seconds = 400.0, state = "paused")) is ControlResult.Done); assertEquals(listOf("M220 S80"), paused.sent)
        val begun = Fake(seconds = 3.0); assertTrue(runSpeed(begun, 110, shown(seconds = 1.0)) is ControlResult.Done)
        // No count from the printer, on either reading: not shown to be the same print, so not sent.
        val noCount = Fake(seconds = null); assertTrue(runSpeed(noCount, 110, shown()) is ControlResult.NotSent); assertTrue(noCount.sent.isEmpty())
        val shownWithout = Fake(); assertTrue(runSpeed(shownWithout, 110, shown(seconds = null)) is ControlResult.NotSent); assertTrue(shownWithout.sent.isEmpty())
    }

    @Test fun itIsNotSentToAnotherPrintOrToAPrinterThatHasGoneIdle() {
        val other = Fake(file = "b.gcode"); assertTrue(runSpeed(other, 120, shown()) is ControlResult.NotSent); assertTrue(other.sent.isEmpty())
        val again = Fake(seconds = 5.0); assertTrue("the same file printed again", runSpeed(again, 120, shown(seconds = 4000.0)) is ControlResult.NotSent); assertTrue(again.sent.isEmpty())
        val ended = Fake(state = "complete"); val r = runSpeed(ended, 120, shown()); assertTrue(r is ControlResult.NotSent && r.sentence.contains("only while a print")); assertTrue(ended.sent.isEmpty())
        val endedSince = Fake(snapState = "complete"); assertTrue(runSpeed(endedSince, 120, shown()) is ControlResult.NotSent); assertTrue(endedSince.sent.isEmpty())
        val unnamed = Fake(); assertTrue("no print was named", runSpeed(unnamed, 120, null) is ControlResult.NotSent); assertTrue(unnamed.sent.isEmpty())
        val outside = Fake(); assertTrue(runSpeed(outside, 200, shown()) is ControlResult.NotSent); assertTrue(outside.sent.isEmpty())
        val changed = Fake(standard = false); assertTrue(runSpeed(changed, 120, shown()) is ControlResult.NotSent); assertTrue(changed.sent.isEmpty())
        val down = Fake(down = true); assertTrue(runSpeed(down, 120, shown()) is ControlResult.NotSent); assertTrue(down.sent.isEmpty())
    }

    @Test fun anErrorAnswerAndALostAnswerAreSaidAsWhatTheyAreAndNothingIsSentAgain() {
        val refused = Fake(refuse = true); val a = runSpeed(refused, 120, shown()); assertTrue(a is ControlResult.ErrorAnswer && a.sentence.contains("not sent again")); assertEquals(1, refused.sent.size)
        val lost = Fake(lose = true); val b = runSpeed(lost, 120, shown()); assertTrue(b is ControlResult.Unknown && b.sentence.contains("sent once")); assertEquals(1, lost.sent.size)
    }
}
