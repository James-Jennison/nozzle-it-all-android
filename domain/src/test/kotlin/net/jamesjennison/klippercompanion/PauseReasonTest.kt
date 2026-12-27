package net.jamesjennison.klippercompanion

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PauseReasonTest {
    private fun shown(stats: String) = PauseReason.shown(JSONObject(stats))

    @Test fun anEmptyExceptionAndNoMessageGiveNoReason() {
        assertNull(shown("""{"state":"paused","exception":{},"message":""}"""))
        assertNull(shown("""{"state":"paused"}"""))
        assertNull(shown("""{"state":"error","exception":{},"message":null}"""))
        assertNull(PauseReason.shown(null))
    }

    @Test fun aFullException() {
        assertEquals(PauseReason("detected noodle", 532, 0, 0, 2),
            shown("""{"state":"paused","exception":{"id":532,"index":0,"code":0,"message":"detected noodle","level":2},"message":"other words"}"""))
    }

    @Test fun aPartialExceptionKeepsOnlyWhatWasGiven() {
        assertEquals(PauseReason("detected noodle"), shown("""{"state":"paused","exception":{"message":"detected noodle"}}"""))
        assertEquals(PauseReason("x", code = 7), shown("""{"state":"paused","exception":{"id":"532","code":7,"level":1.5,"message":"x"}}"""))
    }

    @Test fun anExceptionWithoutAMessageFallsBackToTheJobMessage() {
        assertEquals(PauseReason("Filament ran out"), shown("""{"state":"paused","exception":{"id":532},"message":"Filament ran out"}"""))
        assertEquals(PauseReason("Filament ran out"), shown("""{"state":"paused","message":"Filament ran out"}"""))
    }

    @Test fun onlyAPausedOrFailedPrintHasAReason() {
        assertEquals(PauseReason("Heater failed"), shown("""{"state":"error","exception":{},"message":"Heater failed"}"""))
        for (state in listOf("printing", "standby", "complete", "cancelled"))
            assertNull(state, shown("""{"state":"$state","exception":{"id":532,"message":"detected noodle"},"message":"detected noodle"}"""))
    }

    @Test fun theMessageIsOneBoundedLine() {
        assertEquals("a b", shown("""{"state":"paused","message":" a\nb "}""")!!.message)
        assertEquals(PauseReason.MAX_MESSAGE, shown("""{"state":"paused","message":"${"x".repeat(1000)}"}""")!!.message.length)
    }
}
