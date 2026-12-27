package com.nozzleitall.companion.scanprobe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FocusHoldTest {
    @Test fun onlyAWholeLockIsKept() {
        val hold = FocusHold()
        assertTrue(hold.locked(hold.locking(), focused = false, exposureLocked = false))
        assertFalse(hold.held)
        hold.locked(hold.locking(), focused = true, exposureLocked = false)
        assertFalse(hold.held)
        hold.locked(hold.locking(), focused = true, exposureLocked = true)
        assertTrue(hold.held)
    }

    @Test fun aLockReleasedWhileItWasMadeIsNotKept() {
        val hold = FocusHold()
        val since = hold.locking()
        hold.release()
        assertFalse(hold.locked(since, focused = true, exposureLocked = true))
        assertFalse(hold.held)
    }

    @Test fun aLaterPressSupersedesAnEarlierOne() {
        val hold = FocusHold()
        val first = hold.press()
        assertTrue(hold.current(first))
        val second = hold.press()
        assertFalse(hold.current(first))
        assertTrue(hold.current(second))
    }

    @Test fun aCameraThatClosesOrOpensAgainLosesTheHold() {
        val hold = FocusHold()
        assertFalse("still closed", hold.camera(false))
        assertFalse("the first opening", hold.camera(true))
        assertFalse(hold.camera(true))
        assertTrue("closed", hold.camera(false))
        assertFalse(hold.camera(false))
        assertTrue("open again", hold.camera(true))
        hold.locked(hold.locking(), focused = true, exposureLocked = true)
        hold.unbound()
        assertFalse(hold.held)
        assertFalse("a first opening again", hold.camera(true))
    }

    @Test fun theWordsSayWhatWasHeld() {
        assertEquals("focus did not report success, nothing held", lockWords(focused = false, exposureLocked = false))
        assertTrue(lockWords(focused = true, exposureLocked = false).endsWith("refused"))
        assertTrue(lockWords(focused = true, exposureLocked = true).endsWith("asked for"))
    }
}
