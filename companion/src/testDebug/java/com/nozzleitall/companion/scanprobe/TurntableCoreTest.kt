package com.nozzleitall.companion.scanprobe

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TurntableCoreTest {
    @get:Rule val folder = TemporaryFolder()

    private fun TurntablePlan.at() = target!!.let { it.height to it.step }

    @Test fun stepsAdvanceThroughTheHeightsAndWaitForThePhone() {
        val plan = TurntablePlan(3, 2)
        assertEquals(1 to 1, plan.at())
        for (i in 0..2) assertNull(plan.captured(i, 100.0))
        assertEquals(2 to 1, plan.at())
        assertTrue(plan.awaitingHeight)
        assertFalse("no skip before the phone is in place", plan.skip())
        assertEquals("Height 1 done. Raise the phone.", heightPrompt(plan.view()))
        plan.confirmHeight()
        assertFalse(plan.awaitingHeight)
        for (i in 3..5) plan.captured(i, 100.0)
        assertTrue(plan.complete)
        assertNull(plan.target)
        assertNull("nothing left to take", plan.captured(9, 1.0))
        assertEquals(6, plan.view().taken)
    }

    @Test fun aSkippedStepCanBeCapturedAgain() {
        val plan = TurntablePlan(3, 1)
        assertTrue(plan.skip())
        assertEquals(1 to 2, plan.at())
        plan.captured(0, 100.0); plan.captured(1, 100.0)
        assertTrue(plan.complete)
        assertEquals(listOf(1), plan.view().skipped().map { it.step })
        plan.retake(1, 1)
        assertFalse(plan.complete)
        assertTrue(plan.retaking)
        assertFalse("no skip while capturing again", plan.skip())
        assertNull("a skipped step has no frame to discard", plan.captured(2, 100.0))
        assertTrue(plan.complete)
        assertEquals(StepState.TAKEN, plan.view().at(1, 1).state)
        assertTrue(plan.view().discarded.isEmpty())
    }

    @Test fun undoAfterAFrameASkipAndARetake() {
        val plan = TurntablePlan(4, 1)
        assertNull(plan.undo())
        plan.captured(0, 100.0)
        assertEquals(0, plan.undo())
        assertEquals(1 to 1, plan.at())
        plan.captured(1, 100.0); plan.skip()
        assertNull("a skip has no frame", plan.undo())
        assertEquals(1 to 2, plan.at())
        plan.captured(2, 100.0)
        plan.retake(1, 1)
        assertEquals("the replaced frame", 1, plan.captured(3, 100.0))
        assertEquals("after a retake, back to where it was", 1 to 3, plan.at())
        assertEquals(3, plan.undo())
        assertEquals("the step stays open", 1 to 1, plan.at())
        assertEquals(2, plan.undo())
        assertNull("the first frame's own action went with the retake", plan.undo())
        assertEquals(listOf(0, 1, 3, 2), plan.view().discarded)
    }

    @Test fun aRetakeAtAnotherHeightAsksForThePhoneAndAsksAgainOnTheWayBack() {
        val plan = TurntablePlan(2, 2)
        plan.captured(0, 1.0); plan.captured(1, 1.0); plan.confirmHeight(); plan.captured(2, 1.0)
        plan.retake(1, 2)
        assertTrue(plan.awaitingHeight)
        assertEquals("Move the phone to height 1.", heightPrompt(plan.view()))
        plan.confirmHeight()
        plan.captured(3, 1.0)
        assertEquals(2 to 2, plan.at())
        assertTrue(plan.awaitingHeight)
        plan.retake(9, 9)
        assertFalse("no such step", plan.retaking)
        plan.retake(1, 1); plan.cancelRetake()
        assertEquals(2 to 2, plan.at())
    }

    @Test fun aFrameThatDidNotGoDoesNotAdvance() {
        val plan = TurntablePlan(3, 1)
        assertNull(plan.captured(0, 100.0, handedOver = false))
        assertEquals(1 to 1, plan.at())
        assertEquals(0, plan.view().taken)
        assertFalse(plan.view().canUndo)
    }

    @Test fun onlyConfirmedFramesAreCounted() {
        val plan = TurntablePlan(3, 1)
        plan.ack(0) // may arrive before the frame is put into the plan
        plan.captured(0, 100.0); plan.captured(1, 100.0)
        assertEquals(1, plan.view().confirmed)
        plan.ack(1); plan.ack(1); plan.ack(77)
        assertEquals(2, plan.view().confirmed)
        plan.undo()
        assertEquals(1, plan.view().confirmed)
    }

    @Test fun aSoftFrameIsToldFromTheThirdOfItsHeight() {
        val plan = TurntablePlan(6, 2)
        plan.captured(0, 100.0); plan.captured(1, 10.0)
        assertNull(plan.view().at(1, 1).softRatio)
        assertNull(plan.view().at(1, 2).softRatio)
        plan.captured(2, 22.0)
        assertEquals(22.0 / 55.0, plan.view().at(1, 3).softRatio!!, 1e-9)
        plan.captured(3, 66.0)
        assertEquals(3.0, plan.view().at(1, 4).softRatio!!, 1e-9)
        assertEquals(listOf(3), plan.view().soft(0.6).map { it.step })
        plan.captured(4, 1.0); plan.captured(5, 1.0); plan.confirmHeight()
        plan.captured(6, 5.0)
        assertNull("another height starts again", plan.view().at(2, 1).softRatio)
        assertEquals(2.5, median(listOf(4.0, 1.0, 2.0, 3.0)), 1e-9)
        assertEquals(0.0, median(emptyList()), 1e-9)
    }

    @Test fun stepsNeverReachedAreGiven() {
        val plan = TurntablePlan(5, 2)
        plan.captured(0, 1.0)
        plan.retake(1, 3); plan.captured(1, 1.0)
        assertEquals(listOf(StepRange(1, 2, 2), StepRange(1, 4, 5), StepRange(2, 1, 5)), plan.view().notTaken())
    }

    @Test fun theRecordIsWrittenWhole() {
        val plan = TurntablePlan(2, 1)
        plan.captured(4, 12.5); plan.skip(); plan.ack(4)
        val file = folder.newFile("session.json")
        writeAtomically(file, "old")
        writeAtomically(file, plan.toJson().put("ended", JSONObject.NULL).toString())
        val data = JSONObject(file.readText())
        assertEquals(2, data.getInt("marks")); assertEquals(1, data.getInt("heights"))
        val first = data.getJSONArray("steps").getJSONObject(0); val second = data.getJSONArray("steps").getJSONObject(1)
        assertEquals("taken", first.getString("state")); assertEquals(4, first.getInt("seq")); assertTrue(first.getBoolean("confirmed"))
        assertEquals("skipped", second.getString("state")); assertTrue(second.isNull("seq")); assertFalse(second.getBoolean("confirmed"))
        assertEquals(12.5, first.getDouble("sharpness"), 1e-9)
        assertEquals(0, data.getJSONArray("discarded").length())
        assertTrue(data.isNull("ended"))
        assertEquals(listOf("session.json"), folder.root.list()!!.toList())
    }

    @Test fun theReceiversReplies() {
        assertEquals(Reply.Ack(3, 4, 1), parseReply("""{"type":"ack","seq":3,"stored":4,"discarded":1}"""))
        assertEquals(Reply.Finished(9, 0), parseReply("""{"type":"finished","stored":9}"""))
        for (junk in listOf("", "junk", "[]", "{}", """{"type":"ack","stored":1}""", """{"type":"ack","seq":"x","stored":1}""", """{"type":"other","stored":1}""", """{"type":"finished"}"""))
            assertNull(junk, parseReply(junk))
    }

    @Test fun aStillIsTheSharpestOfItsWindow() {
        val window = StillWindow(1000)
        assertFalse(window.isOpen(999)); assertTrue(window.isOpen(1000))
        assertEquals(StillWindow.Decision.WAIT, window.decide(1000))
        assertTrue(window.offer(5.0)); assertFalse(window.offer(4.0)); assertTrue(window.offer(6.0))
        assertEquals(StillWindow.Decision.WAIT, window.decide(1299))
        assertEquals(StillWindow.Decision.TAKE, window.decide(1300))
    }

    @Test fun aStillWithoutAnImageFailsAfterTwoSeconds() {
        val window = StillWindow(1000)
        assertEquals(StillWindow.Decision.WAIT, window.decide(2999))
        assertEquals(StillWindow.Decision.FAIL, window.decide(3000))
        // An image that comes late, but in time, is taken at once; a featureless one (sharpness 0) counts too.
        assertTrue(window.offer(0.0))
        assertEquals(StillWindow.Decision.TAKE, window.decide(2500))
    }

    @Test fun theHeightsAreNamed() {
        assertEquals("level", heightName(1)); assertEquals("30-45° above", heightName(2)); assertEquals("near the top", heightName(3))
        assertTrue(heightGuide(3).contains("top"))
    }
}
