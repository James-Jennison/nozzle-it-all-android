package com.nozzleitall.companion

import java.io.ByteArrayInputStream
import net.jamesjennison.klippercompanion.ApiFailure
import net.jamesjennison.klippercompanion.Camera
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class LiveVideoTest {
    private fun camera(service: String, stream: String = "/webcam/stream", snapshot: String = "/webcam/snapshot.jpg") = Camera("c", snapshot, stream, service)
    private fun jpeg(vararg body: Int) = (intArrayOf(0xFF, 0xD8) + body + intArrayOf(0xFF, 0xD9)).map { it.toByte() }.toByteArray()

    @Test fun whatKindOfMovingPictureACameraHas() {
        assertEquals(VideoKind.WEBRTC, videoKind(camera("webrtc-camerastreamer", "/webcam/webrtc")))
        assertEquals(VideoKind.MJPEG, videoKind(camera("mjpegstreamer"))); assertEquals(VideoKind.MJPEG, videoKind(camera("mjpegstreamer-adaptive")))
        // Kinds this app has no player for, and a camera with no stream at all: still pictures.
        for (service in listOf("hlsstream", "webrtc-go2rtc", "webrtc-mediamtx", "iframe", "", "uv4l-mjpeg")) assertEquals(service, VideoKind.NONE, videoKind(camera(service)))
        assertEquals(VideoKind.NONE, videoKind(camera("mjpegstreamer", stream = "")))
    }

    @Test fun theCameraWithAMovingPictureIsShownBeforeOneWithStillsOnly() {
        val stills = camera("hlsstream"); val moving = camera("webrtc-camerastreamer", "/webcam/webrtc"); val nothing = camera("iframe", snapshot = "")
        assertEquals(moving, cameraToShow(listOf(stills, moving))); assertEquals(stills, cameraToShow(listOf(nothing, stills)))
        assertNull(cameraToShow(listOf(nothing))); assertNull(cameraToShow(emptyList()))
    }

    @Test fun picturesAreCutOutOfAStreamOneAfterAnother() {
        val a = jpeg(1, 2, 3); val b = jpeg(9, 0xFF, 0x00, 7)
        val stream = ByteArrayInputStream("--frame\r\nContent-Type: image/jpeg\r\n\r\n".toByteArray() + a + "\r\n--frame\r\n\r\n".toByteArray() + b + "\r\n".toByteArray())
        assertArrayEquals(a, nextJpeg(stream)); assertArrayEquals(b, nextJpeg(stream))
        try { nextJpeg(stream); fail("a third picture came out of a stream of two") } catch (e: ApiFailure) { }
    }

    @Test fun aStreamWithNoPictureOrAnEndlessOneIsGivenUpOn() {
        try { nextJpeg(ByteArrayInputStream(ByteArray(5000) { 0x41 }), maximum = 1000); fail("read on without end") } catch (e: ApiFailure) { assertTrue(e.message!!.contains("no picture")) }
        try { nextJpeg(ByteArrayInputStream(byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + ByteArray(5000) { 0x41 }), maximum = 1000); fail("took a picture without end") } catch (e: ApiFailure) { assertTrue(e.message!!.contains("too large")) }
        try { nextJpeg(ByteArrayInputStream(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2))); fail("took half a picture") } catch (e: ApiFailure) { assertTrue(e.message!!.contains("inside a picture")) }
        try { nextJpeg(ByteArrayInputStream(ByteArray(0))); fail() } catch (e: ApiFailure) { }
    }

    @Test fun atMostFifteenPicturesASecondReachTheScreen() {
        val gate = FrameGate(); var through = 0
        for (i in 0 until 600) if (gate.accept(i * 1_000_000_000L / 60)) through++   // ten seconds at sixty a second
        assertTrue("$through", through in 100..151)   // every fourth or fifth of sixty: never more than fifteen a second
    }
}
