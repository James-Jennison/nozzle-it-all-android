package com.nozzleitall.companion.scanprobe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TurntableViewsTest {
    private val late = "A frame is not confirmed yet by the computer."

    private fun state(plan: TurntablePlan = TurntablePlan(3, 2)) = ProbeState(running = true, connected = true, plan = plan.view())

    @Test fun anUnconfirmedFrameIsAddedToTheInstructionNotPutInItsPlace() {
        val usual = turntableMessage(state(), 0.6)
        assertTrue(usual.first.startsWith("Turn the paper to mark 1"))
        assertFalse(usual.second)
        // An old receiver never confirms, so this stays for the whole session.
        val words = turntableMessage(state().copy(unconfirmedLate = true), 0.6)
        assertEquals(usual.first + "\n" + late, words.first)
        assertTrue(words.second)

        val plan = TurntablePlan(1, 2).apply { captured(0, 1.0) }
        assertEquals("Capture is off until the phone is in place.\n$late", turntableMessage(state(plan).copy(unconfirmedLate = true), 0.6).first)
    }

    @Test fun otherWarningsStandAlone() {
        val base = state().copy(unconfirmedLate = true)
        assertEquals("Capture is off.", turntableMessage(base.copy(lost = true), 0.6).first)
        assertEquals("Said", turntableMessage(base.copy(message = "Said"), 0.6).first)
        assertFalse(late in turntableMessage(base.copy(capturing = true), 0.6).first)
    }

    @Test fun nothingIsOfferedAgainOnceTheReceiverIsLost() {
        val open = state()
        assertTrue(canRetake(open))
        assertTrue(checkClosing(open).startsWith("The session is still open"))
        val lost = open.copy(lost = true, connected = false, checking = true)
        assertFalse(canRetake(lost))
        assertFalse("still open" in checkClosing(lost))
        assertTrue(lostWords(lost).any { "cannot be joined again" in it })
    }
}
