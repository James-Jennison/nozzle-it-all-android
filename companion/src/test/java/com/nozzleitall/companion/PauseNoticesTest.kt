package com.nozzleitall.companion

import net.jamesjennison.klippercompanion.Moonraker
import net.jamesjennison.klippercompanion.PauseReason
import net.jamesjennison.klippercompanion.PrinterSnapshot
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PauseNoticesTest {
    private val noodle = PauseReason("detected noodle", 532)
    private fun snap(state: String, reason: PauseReason? = null, file: String = "a.gcode", ready: Boolean = true) =
        PrinterSnapshot(ready, state, file, 0.5f, pauseReason = reason)

    @Test fun theMoonrakerReadingCarriesTheReason() {
        fun read(stats: String, klippy: String = "ready") = Moonraker.parseSnapshot(JSONObject("""{"status":{"webhooks":{"state":"$klippy"},"print_stats":$stats}}""")).pauseReason
        assertEquals(noodle, read("""{"state":"paused","exception":{"id":532,"message":"detected noodle"}}"""))
        assertNull(read("""{"state":"paused","exception":{},"message":""}"""))
        assertNull(read("""{"state":"paused","message":"old"}""", klippy = "shutdown"))
    }

    @Test fun theDefectDetectionIsNamedOnlyForItsOwnId() {
        assertEquals("The printer's defect detection paused this print: detected noodle", pauseReasonText(noodle, "paused"))
        assertEquals("The printer's defect detection stopped this print with an error: detected noodle", pauseReasonText(noodle, "error"))
        assertEquals("The printer paused this print: Filament ran out", pauseReasonText(PauseReason("Filament ran out", 523), "paused"))
        assertEquals("The printer stopped this print with an error: Heater failed", pauseReasonText(PauseReason("Heater failed"), "error"))
    }

    @Test fun theLayerAndToolheadAreShownOnlyWhenGiven() {
        val s = snap("paused", noodle)
        assertEquals("The printer's defect detection paused this print: detected noodle", pauseBlockText(s, multiTool = true))
        assertEquals("The printer's defect detection paused this print: detected noodle\nLayer 12 of 300.\nActive toolhead: T3.",
            pauseBlockText(s.copy(currentLayer = 12, totalLayers = 300, activeExtruder = "extruder2"), multiTool = true))
        assertEquals("The printer's defect detection paused this print: detected noodle", pauseBlockText(s.copy(currentLayer = 12, activeExtruder = "extruder"), multiTool = false))
        assertTrue(pauseBlockText(s.copy(activeExtruder = "extruder"), multiTool = true)!!.endsWith("\nActive toolhead: T1."))
        assertNull(pauseBlockText(snap("paused"), multiTool = true))
    }

    @Test fun aPrintersPauseNoticeFiresOncePerPauseOnlyWithAReason() {
        val events = PauseEvents()
        val settle = PauseEvents.SETTLE_MS
        assertFalse(events.saw("one", false, "a.gcode", "", 0))
        // A person's pause gives no reason.
        assertFalse(events.saw("one", true, "a.gcode", "", 1000))
        assertTrue(events.saw("one", true, "a.gcode", "noodle", 2000))
        // Repeated polls, and much later while still paused.
        assertFalse(events.saw("one", true, "a.gcode", "noodle", 3000))
        assertFalse(events.saw("one", true, "a.gcode", "noodle", 100 * settle))
        // The reason changing during the same pause is not a new event.
        assertFalse(events.saw("one", true, "a.gcode", "dirty bed", 100 * settle + 1000))
        // Another printer is its own.
        assertTrue(events.saw("two", true, "a.gcode", "noodle", 100 * settle))
        // Resumed, then paused again for the same reason: a new event, even when that is quick.
        val t0 = 200 * settle
        assertFalse(events.saw("one", false, "a.gcode", "", t0))
        assertTrue(events.saw("one", true, "a.gcode", "noodle", t0 + 1000))
        // An older "not stopped" answer arriving just after the notice does not make the pause new.
        assertFalse(events.saw("one", false, "a.gcode", "", t0 + 1500))
        assertFalse(events.saw("one", true, "a.gcode", "noodle", t0 + 1800))
        // A resume read some seconds later ends it.
        assertFalse(events.saw("one", false, "a.gcode", "", t0 + 1000 + settle))
        assertTrue(events.saw("one", true, "a.gcode", "noodle", t0 + 1000 + settle + 3000))
        // Another file is another print.
        assertTrue(events.saw("one", true, "b.gcode", "dirty bed", t0 + 1000 + settle + 4000))
        assertFalse(events.saw("", true, "a.gcode", "noodle", 0))
    }

    /** The monitor's own notices and the reason's together, one reading every 15 seconds. */
    private fun run(tellReason: Boolean, vararg steps: PrinterSnapshot?): List<Alerting> {
        val events = PauseEvents(); var watched: Watched? = null
        return steps.mapIndexed { i, s ->
            val (next, plain) = watchStep("Bench", watched, s); watched = next
            alertStep(events, "one", "Bench", s, plain, tellReason, false, i * 15_000L)
        }
    }

    @Test fun aPrintersPauseIsOneNotificationWithItsReason() {
        val a = run(true, snap("printing"), snap("paused", noodle), snap("paused", noodle), snap("printing"), snap("paused", noodle), snap("error", noodle))
        assertEquals(listOf(null, "Bench is paused", null, null, "Bench is paused", "Bench reports an error"), a.map { it.notice?.title })
        assertEquals(listOf(false, true, false, false, true, false), a.map { it.isReason })
        assertTrue(a[3].resumed); assertFalse(a[2].resumed)
    }

    @Test fun aPersonsPauseRaisesNoReason() {
        val a = run(true, snap("printing"), snap("paused"), snap("paused"))
        assertEquals("a.gcode", a[1].notice!!.text); assertFalse(a[1].isReason); assertTrue(a[1].isPlainPause); assertNull(a[2].notice)
    }

    @Test fun aReasonThatArrivesAfterThePauseStillComesOnce() {
        val a = run(true, snap("printing"), snap("paused"), snap("paused", noodle), snap("paused", noodle))
        assertTrue(a[1].isPlainPause); assertTrue(a[2].isReason); assertNull(a[3].notice)
    }

    @Test fun anErrorStopWithAReasonReplacesTheOrdinaryNotice() {
        val a = run(true, snap("printing"), snap("error", noodle), null, snap("shutdown", ready = false), snap("error", noodle))
        assertTrue(a[1].isReason); assertTrue(a[1].notice!!.text.contains("with an error")); assertNull(a[4].notice)
    }

    @Test fun withTheSwitchOffTheOrdinaryNoticeIsAsBefore() {
        val a = run(false, snap("printing"), snap("paused", noodle), snap("paused", noodle))
        assertEquals(listOf(null, "Bench is paused", null), a.map { it.notice?.title }); assertEquals("a.gcode", a[1].notice!!.text); assertFalse(a[1].isReason)
    }

    /** What reaches the notification slot: each post with whether it is silent, and each time it is taken down. */
    private class Shade {
        val slots = PauseSlots(); val did = mutableListOf<String>(); var removed = false
        fun publish(told: Alerting) = slots.publish("one", told, { removed }, { n, quiet -> did += "post ${n.title}${if (quiet) " quietly" else ""}" }, { did += "cancel" })
        fun forget() = slots.forget("one") { did += "cancel" }
    }

    @Test fun aReasonAfterAResumedPlainPauseIsAFreshNotification() {
        val shade = Shade()
        run(true, snap("printing"), snap("paused"), snap("printing"), snap("paused", noodle), snap("printing")).forEach(shade::publish)
        assertEquals(listOf("post Bench is paused", "cancel", "post Bench is paused", "cancel"), shade.did)
    }

    @Test fun aReasonDuringTheSamePauseUpdatesItQuietly() {
        val shade = Shade()
        run(true, snap("printing"), snap("paused"), snap("paused", noodle)).forEach(shade::publish)
        assertEquals(listOf("post Bench is paused", "post Bench is paused quietly"), shade.did)
    }

    @Test fun removingAPrinterTakesDownItsPauseNoticeAndNoneIsPostedAfter() {
        for (paused in listOf(snap("paused"), snap("paused", noodle))) {
            val shade = Shade()
            val (_, pause) = run(true, snap("printing"), paused)
            shade.publish(pause); shade.removed = true; shade.forget()
            // A reading that was under way when the printer was removed.
            shade.publish(pause)
            assertEquals(listOf("post Bench is paused", "cancel"), shade.did)
        }
    }

    @Test fun removingAPrinterLeavesANoticeThatIsNotAboutAPause() {
        val shade = Shade()
        shade.publish(Alerting(Notice("Bench finished", "a.gcode"))); shade.forget(); shade.forget()
        assertEquals(listOf("post Bench finished"), shade.did)
        // Nothing known of the slot: a notice from before the process restarted may be showing.
        val fresh = Shade(); fresh.forget()
        assertEquals(listOf("cancel"), fresh.did)
    }

    @Test fun printersWhoseIdsShareAHashKeepTheirOwnLinks() {
        assertEquals("Aa".hashCode(), "BB".hashCode())
        assertEquals("nia://printer/Aa", printerLink("Aa")); assertEquals("nia://printer/BB", printerLink("BB"))
        assertEquals("nia://printer/a%20b%2Fc%3Fd%23e%2Bf", printerLink("a b/c?d#e+f"))
    }
}
