package com.nozzleitall.companion

import net.jamesjennison.klippercompanion.PrinterSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MonitorTest {
    private fun snap(state: String, file: String = "a.gcode", ready: Boolean = true) = PrinterSnapshot(ready, state, file, 0.5f)
    private fun run(vararg steps: PrinterSnapshot?): List<Notice?> {
        var w: Watched? = null; val out = mutableListOf<Notice?>()
        for (s in steps) { val (n, notice) = watchStep("Bench", w, s); w = n; out += notice }
        return out
    }

    @Test fun nothingIsToldOnTheFirstReading() { assertNull(run(snap("printing")).single()); assertNull(run(snap("complete")).single()) }

    @Test fun aWholePrint() {
        val n = run(snap("standby", ""), snap("printing"), snap("printing"), snap("paused"), snap("printing"), snap("complete"), snap("complete"))
        assertEquals(listOf(null, "Bench started printing", null, "Bench is paused", null, "Bench finished", null), n.map { it?.title })
        assertEquals("a.gcode", n[5]!!.text)
    }

    @Test fun cancelledAndFailed() {
        assertEquals("Bench: print cancelled", run(snap("printing"), snap("cancelled")).last()!!.title)
        assertEquals("Bench reports an error", run(snap("paused"), snap("error")).last()!!.title)
        assertEquals("Bench is not ready", run(snap("printing"), snap("shutdown", ready = false)).last()!!.title)
    }

    @Test fun anIdlePrinterGoingQuietIsNotNews() { assertTrue(run(snap("standby", ""), null, null, null, null).all { it == null }) }

    @Test fun aPrintingPrinterGoingQuietIsToldOnceAfterThreeMisses() {
        val n = run(snap("printing"), null, null, null, null, null)
        assertEquals(listOf(null, null, null, "Bench stopped answering", null, null), n.map { it?.title })
    }

    @Test fun comingBackIsToldAndTheOutcomeIsStillReported() {
        val n = run(snap("printing"), null, null, null, snap("printing"), snap("complete"))
        assertEquals("Bench is answering again", n[4]!!.title); assertEquals("Bench finished", n[5]!!.title)
    }

    @Test fun aPrintThatFinishedWhileQuietIsReportedAsFinished() {
        assertEquals("Bench finished", run(snap("printing"), null, snap("complete")).last()!!.title)
    }

    @Test fun neverHeardFromIsNotNews() { assertTrue(run(null, null, null, null).all { it == null }) }

    @Test fun progressIsShownOnlyForAPrintThePrinterNames() {
        fun snap(state: String, file: String = "gcodes/benchy.gcode", progress: Float = 0.342f, ready: Boolean = true) = PrinterSnapshot(ready, state, file, progress)
        assertEquals(PrintProgress("U1: 34% printed", "benchy.gcode", 34, false), progressOf("U1", snap("printing")))
        assertEquals(PrintProgress("U1: paused at 34%", "benchy.gcode", 34, true), progressOf("U1", snap("paused")))
        assertEquals(100, progressOf("U1", snap("printing", progress = 1.7f))!!.percent); assertEquals(0, progressOf("U1", snap("printing", progress = Float.NaN))!!.percent)
        for (state in listOf("standby", "complete", "cancelled", "error")) assertNull(state, progressOf("U1", snap(state)))
        assertNull(progressOf("U1", snap("printing", ready = false))); assertNull(progressOf("U1", snap("printing", file = ""))); assertNull(progressOf("U1", null))
    }
}
