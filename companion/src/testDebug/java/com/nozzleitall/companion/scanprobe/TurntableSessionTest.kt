package com.nozzleitall.companion.scanprobe

import java.io.File
import java.nio.ByteBuffer
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The Turntable session from Start to the last word, with a camera and a connection that are not real. */
class TurntableSessionTest {
    @get:Rule val folder = TemporaryFolder()

    private class FakeSource : FrameSource {
        override val kind = "fake"
        override val states = MutableStateFlow(SourceState())
        var started: SourceOptions? = null
        var stops = 0; var unlocks = 0; var closed = false
        val waiting = ArrayList<(Result<CapturedStill>) -> Unit>()
        var preview: (PreviewFrame) -> Unit = {}
        override fun onPreview(listener: (PreviewFrame) -> Unit) { preview = listener }
        override fun prepare() { states.value = SourceState(resolutions = listOf(Resolution(4000, 3000), Resolution(1920, 1080)), cameraId = "0") }
        override fun start(options: SourceOptions) { started = options; states.value = states.value.copy(phase = SourcePhase.OPEN) }
        override fun stop() { stops++; states.value = states.value.copy(phase = SourcePhase.CLOSED) }
        override fun capture(result: (Result<CapturedStill>) -> Unit) { waiting.add(result) }
        override fun unlock() { unlocks++ }
        override fun close() { closed = true }

        fun give(sharpness: Double = 100.0, jpeg: ByteArray = byteArrayOf(1, 2, 3), width: Int = 4000, height: Int = 3000) = waiting.removeAt(0)(Result.success(
            CapturedStill(jpeg, width, height, 90, 42L, sharpness, Intrinsics(2500f, 2500f, 2000f, 1500f, 4000, 3000), INTRINSICS_COMPUTED)))
        fun fail(words: String) = waiting.removeAt(0)(Result.failure(IllegalStateException(words)))
    }

    private class FakeLink(val reply: (String) -> Unit) : ScanLink {
        override var state = "connected"
        override var open = true
        override var lost = false
        var takes = true
        var closed = false
        val frames = ArrayList<Pair<JSONObject, ByteArray>>()
        val words = ArrayList<JSONObject>()
        override fun queued() = 0L
        override fun send(message: ByteArray): Boolean {
            if (!takes) return false
            val b = ByteBuffer.wrap(message); b.position(4)
            val header = ByteArray(b.getInt()).also { b.get(it) }
            val data = JSONObject(String(header, Charsets.UTF_8))
            frames.add(data to ByteArray(data.getInt("jpegBytes")).also { b.get(it) })
            return true
        }
        override fun send(message: JSONObject): Boolean { words.add(JSONObject(message.toString())); return open }
        override fun close() { closed = true; open = false }
        fun ofType(type: String) = words.filter { it.getString("type") == type }
    }

    private inner class Rig(marks: Int = 3, heights: Int = 2) {
        val source = FakeSource()
        var now = 1_000L
        lateinit var link: FakeLink
        val log = ScanLog(folder.newFolder())
        val session = TurntableSession(source, log, { _, _, reply -> FakeLink(reply).also { link = it } }, { it() }, { now }, "test phone")
        val state get() = session.states.value
        val plan get() = state.plan!!

        init {
            session.settings = LiveSettings(delayMs = 500)
            session.prepare()
            session.start(TurntableStart("h", 1, marks, heights, "", lockFocus = true, jpegQuality = 100))
            session.tick()
        }

        fun pass(ms: Long) { now += ms; session.tick() }
        fun take(sharpness: Double = 100.0) { session.capture(); pass(500); source.give(sharpness) }
        fun record(): JSONObject = JSONObject(log.file.parentFile!!.listFiles { f: File -> f.name.startsWith("session-") && f.name.endsWith(".json") }!!.single().readText())
    }

    @Test fun startOpensTheCameraAtTheDefaultSizeAndSaysHello() {
        val rig = Rig()
        assertEquals("4000x3000", rig.source.started!!.resolutionId)
        assertTrue(rig.source.started!!.lockFocus)
        val hello = rig.link.ofType("hello").single()
        assertEquals(2, hello.getInt("protocol")); assertEquals("turntable", hello.getString("mode")); assertEquals("fake", hello.getString("source"))
        assertEquals("fake:0:4000x3000", hello.getJSONObject("config").getString("id"))
        assertTrue(rig.state.running && rig.state.connected)
    }

    @Test fun nothingStartsBeforeTheCameraHasSaidItsSizes() {
        val source = FakeSource()
        val session = TurntableSession(source, ScanLog(folder.newFolder()), { _, _, reply -> FakeLink(reply) }, { it() }, { 0L })
        session.start(TurntableStart("h", 1, 3, 1, "", true, 100))
        assertFalse(session.states.value.running)
        assertNull(source.started)
    }

    @Test fun aPressTakesOneStillAfterTheDelayAndTheStepAdvances() {
        val rig = Rig()
        rig.session.capture()
        assertTrue(rig.state.capturing)
        rig.pass(499)
        assertTrue("not before the delay", rig.source.waiting.isEmpty())
        rig.pass(1)
        assertEquals(1, rig.source.waiting.size)
        rig.session.capture(); rig.pass(100)
        assertEquals("one at a time", 1, rig.source.waiting.size)
        rig.source.give()
        val (header, jpeg) = rig.link.frames.single()
        assertArrayEquals(byteArrayOf(1, 2, 3), jpeg)
        assertFalse(header.has("pose"))
        assertEquals(1, header.getInt("height")); assertEquals(1, header.getInt("step")); assertEquals(0, header.getInt("seq"))
        assertEquals("fake:0:4000x3000", header.getString("configId"))
        assertFalse(rig.state.capturing)
        assertEquals(2, rig.plan.target!!.step)
        assertEquals(1, rig.state.sent)
        assertTrue(rig.link.ofType("still").single().getBoolean("ok"))
    }

    @Test fun aCameraOrConnectionFailureLeavesTheStepOpen() {
        val rig = Rig()
        rig.session.capture(); rig.pass(500); rig.source.fail("no light")
        assertTrue(rig.state.message!!.contains("no light"))
        assertEquals(1, rig.plan.target!!.step); assertFalse(rig.state.capturing)
        rig.link.takes = false
        rig.take()
        assertTrue(rig.state.message!!.contains("did not reach"))
        assertEquals(0, rig.plan.taken)
        rig.link.takes = true
        rig.take()
        assertEquals(1, rig.plan.taken)
        assertNull(rig.state.message)
    }

    @Test fun aCameraThatGivesNothingTimesOutAndItsLatePictureIsIgnored() {
        val rig = Rig()
        rig.session.capture(); rig.pass(500)
        rig.pass(STILL_CAPTURE_TIMEOUT_MS)
        assertFalse(rig.state.capturing)
        assertTrue(rig.state.message!!.contains("no picture"))
        rig.source.give()
        assertTrue(rig.link.frames.isEmpty())
        assertEquals(1, rig.plan.target!!.step)
    }

    @Test fun aPictureTooLargeForTheConnectionIsSaid() {
        val rig = Rig()
        rig.session.capture(); rig.pass(500)
        rig.source.give(jpeg = ByteArray(STILL_MESSAGE_LIMIT.toInt()))
        assertTrue(rig.state.message!!.contains("too large"))
        assertTrue("the settings are locked while it runs", rig.state.message!!.contains("end this session"))
        assertTrue(rig.link.frames.isEmpty())
    }

    @Test fun anotherSizeThanTheChosenOneIsSaidAndNamed() {
        val rig = Rig()
        rig.session.capture(); rig.pass(500)
        rig.source.give(width = 1920, height = 1080)
        assertEquals("fake:0:1920x1080", rig.link.frames.single().first.getString("configId"))
        assertEquals("4000x3000", rig.link.ofType("still").single().getString("askedResolution"))
        val (words, warn) = turntableMessage(rig.state, 0.6)
        assertTrue(warn && words.contains("gave 1920x1080, not the chosen 4000x3000"))
        assertTrue("the instruction stays", words.contains("Turn the paper"))
        assertTrue(rig.record().getString("otherSize").contains("1920x1080"))
    }

    @Test fun theChosenSizeTurnedByThePhoneIsNotAnotherSize() {
        val rig = Rig()
        rig.session.capture(); rig.pass(500)
        rig.source.give(width = 3000, height = 4000)
        assertNull(rig.state.sizeNote)
        assertEquals("fake:0:4000x3000", rig.link.frames.single().first.getString("configId"))
    }

    @Test fun aLockThatWasNotMadeIsSaidOnTheCaptureScreen() {
        val rig = Rig()
        rig.take()
        rig.source.states.value = rig.source.states.value.copy(lockMissed = true)
        rig.session.tick()
        val (words, warn) = turntableMessage(rig.state, 0.6)
        assertTrue(warn && words.contains("not held") && words.contains("Turn the paper"))
        rig.source.states.value = rig.source.states.value.copy(lockMissed = false)
        rig.session.tick()
        assertFalse(turntableMessage(rig.state, 0.6).first.contains("not held"))
    }

    @Test fun aRefusalIsNotSaidOnceTheCameraIsAllowed() {
        assertNull(problemOnReturn(CAMERA_DENIED, allowed = true))
        assertEquals(CAMERA_DENIED, problemOnReturn(CAMERA_DENIED, allowed = false))
        assertEquals("another", problemOnReturn("another", allowed = true))
    }

    @Test fun captureUndoSkipFinishAndTheReceiversReplies() {
        val rig = Rig(marks = 3, heights = 2)
        rig.take()
        rig.link.reply("""{"type":"ack","seq":0,"stored":1,"discarded":0}""")
        assertTrue(rig.state.acks); assertEquals(1, rig.plan.confirmed)

        rig.session.undo()
        assertEquals(0, rig.link.ofType("discard").single().getInt("seq"))
        assertEquals(1, rig.plan.target!!.step); assertEquals(0, rig.plan.taken)

        rig.take(); rig.session.skip(); rig.take()
        assertTrue(rig.plan.awaitingHeight)
        rig.session.capture(); rig.pass(600)
        assertTrue("capture is off until the phone is in place", rig.source.waiting.isEmpty())
        rig.session.confirmHeight()
        assertEquals("focus is found again at the new height", 1, rig.source.unlocks)
        rig.take()

        rig.session.finishCheck()
        assertTrue(rig.state.checking)
        val finish = rig.link.ofType("finish").single()
        assertEquals(6, finish.getJSONArray("steps").length())
        rig.link.reply("""{"type":"finished","stored":4,"discarded":1}""")
        assertTrue(rig.state.summaryWritten); assertEquals(4, rig.state.stored); assertEquals(1, rig.state.discardedThere)

        // The skipped step is captured from the check screen, which comes back.
        rig.session.retake(1, 2)
        assertFalse(rig.state.checking)
        rig.session.confirmHeight()
        rig.take()
        assertTrue(rig.state.checking)
        assertEquals(StepState.TAKEN, rig.plan.at(1, 2).state)
        assertEquals(2, rig.link.ofType("finish").size)

        rig.session.end("done")
        val end = rig.link.ofType("end").single()
        assertEquals("done", end.getString("reason")); assertEquals(5, end.getInt("sent"))
        assertTrue(rig.link.closed); assertEquals(1, rig.source.stops); assertFalse(rig.state.running)
        val record = rig.record()
        assertEquals("done", record.getString("ended")); assertEquals("fake", record.getString("source"))
        assertEquals("taken", record.getJSONArray("steps").getJSONObject(1).getString("state"))
    }

    @Test fun aRetakeDiscardsTheOldFrameOnlyWhenTheNewOneWent() {
        val rig = Rig(marks = 3, heights = 1)
        rig.take()
        rig.session.retake(1, 1)
        rig.link.takes = false
        rig.take()
        assertTrue(rig.link.ofType("discard").isEmpty())
        rig.link.takes = true
        rig.take()
        assertEquals(0, rig.link.ofType("discard").single().getInt("seq"))
        assertEquals(2, rig.plan.target!!.step)
    }

    @Test fun aSoftStillIsToldFromTheThirdOfItsHeight() {
        val rig = Rig(marks = 6, heights = 1)
        rig.take(100.0); rig.take(100.0); rig.take(20.0)
        assertEquals(0.2, rig.state.lastFrame!!.softRatio!!, 1e-9)
        assertTrue(turntableMessage(rig.state, 0.6).first.contains("looks soft"))
    }

    @Test fun anUnconfirmedFrameIsPointedOutAfterFiveSeconds() {
        val rig = Rig()
        rig.take()
        rig.pass(CONFIRM_LATE_MS + 1)
        assertTrue(rig.state.unconfirmedLate)
        rig.link.reply("""{"type":"ack","seq":0,"stored":1,"discarded":0}""")
        assertFalse(rig.state.unconfirmedLate)
    }

    @Test fun aLostReceiverEndsCaptureAndAStillOnItsWayIsNotSent() {
        val rig = Rig()
        rig.take()
        rig.session.capture(); rig.pass(500)
        rig.link.lost = true; rig.link.open = false
        rig.session.tick()
        assertTrue(rig.state.lost); assertFalse(rig.state.capturing)
        rig.source.give()
        assertEquals(1, rig.link.frames.size)
        assertEquals("receiver-lost", rig.record().getString("ended"))
        rig.session.end("done")
        assertEquals("receiver-lost", rig.record().getString("ended"))
        assertEquals(1, rig.source.stops)
    }

    @Test fun leavingReleasesTheCamera() {
        val rig = Rig()
        rig.session.capture(); rig.pass(500)
        rig.session.close()
        assertEquals(1, rig.source.stops); assertTrue(rig.source.closed)
        assertEquals("left", rig.record().getString("ended"))
        rig.source.give()
        assertTrue(rig.link.frames.isEmpty())
    }

    @Test fun aCameraThatFailsIsSaidAndCaptureIsOff() {
        val rig = Rig()
        rig.source.states.value = rig.source.states.value.copy(phase = SourcePhase.FAILED, problem = "The camera is in use by another app.")
        rig.session.tick()
        assertEquals("The camera is in use by another app." to true, turntableMessage(rig.state, 0.6))
        rig.session.capture(); rig.pass(600)
        assertTrue(rig.source.waiting.isEmpty())
    }

    @Test fun thePreviewsSharpnessReachesTheScreenOnlyWhileRunning() {
        val rig = Rig()
        rig.source.preview(PreviewFrame(Preview(IntArray(1), 1, 1), 77.0, 1L))
        assertEquals(77.0, rig.state.sharpness, 1e-9)
        rig.session.end("done")
        rig.source.preview(PreviewFrame(Preview(IntArray(1), 1, 1), 5.0, 2L))
        assertEquals(77.0, rig.state.sharpness, 1e-9)
    }
}
