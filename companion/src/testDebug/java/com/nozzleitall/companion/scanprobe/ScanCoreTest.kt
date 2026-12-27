package com.nozzleitall.companion.scanprobe

import java.nio.ByteBuffer
import java.util.zip.Inflater
import kotlin.math.cos
import kotlin.math.sin
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanCoreTest {
    /** A pose [x] metres along, turned [deg] about the vertical. */
    private fun pose(x: Double = 0.0, deg: Double = 0.0) = Math.toRadians(deg / 2).let { PoseSample(x, 0.0, 0.0, 0.0, sin(it), 0.0, cos(it)) }

    @Test fun distanceAndAngleBetweenPoses() {
        assertEquals(30.0, distanceMm(pose(0.01), pose(0.04)), 1e-9)
        assertEquals(90.0, angleDeg(pose(), pose(deg = 90.0)), 1e-9)
        assertEquals(2.0, angleDeg(pose(deg = 359.0), pose(deg = 1.0)), 1e-6)
        val q = pose(deg = 40.0)
        assertEquals(0.0, angleDeg(q, q.copy(qx = -q.qx, qy = -q.qy, qz = -q.qz, qw = -q.qw)), 1e-5)
    }

    @Test fun aLoopGivesDriftAndPathLength() {
        val loop = LoopMeter()
        assertNull(loop.markEnd(pose(), 0))
        loop.markStart(pose(), 1_000_000_000)
        loop.add(pose(0.1)); loop.add(null); loop.add(null); loop.add(pose(0.2)); loop.add(pose(0.1))
        val d = loop.markEnd(pose(0.003, 2.0), 31_000_000_000)!!
        assertEquals(3.0, d.positionMm, 1e-9)
        assertEquals(2.0, d.rotationDeg, 1e-6)
        assertEquals(100.0 + 100.0 + 100.0 + 97.0, d.pathMm, 1e-9)
        assertEquals(30.0, d.seconds, 1e-9)
        assertEquals(1, d.trackingLosses)
        assertFalse(loop.running)
    }

    @Test fun theGateWantsAChangeOfPoseAndKeepsTheRate() {
        val gate = KeyframeGate()
        val s = GateSettings(minMoveMm = 10.0, minTurnDeg = 5.0, maxPerSecond = 5.0)
        assertTrue(gate.due(pose(), 0, s))
        gate.taken(pose(), 0)
        assertFalse("not moved", gate.due(pose(0.005), 1_000_000_000, s))
        assertTrue("moved", gate.due(pose(0.011), 1_000_000_000, s))
        assertTrue("turned", gate.due(pose(deg = 6.0), 1_000_000_000, s))
        assertFalse("too soon", gate.due(pose(0.5), 199_000_000, s))
        assertTrue(gate.due(pose(0.5), 200_000_000, s))
    }

    @Test fun zeroMinimumsAndRateTakeEveryFrame() {
        val gate = KeyframeGate()
        gate.taken(pose(), 0)
        assertTrue(gate.due(pose(), 1, GateSettings(minMoveMm = 0.0, minTurnDeg = 0.0, maxPerSecond = 0.0)))
        assertFalse(gate.due(pose(), 1, GateSettings(minMoveMm = 1.0, minTurnDeg = 0.0, maxPerSecond = 0.0)))
    }

    @Test fun ratesOverTheWindow() {
        val rate = RateMeter(windowNs = 1_000_000_000)
        for (i in 0..10) rate.add(i * 100_000_000L, 12_500)
        assertEquals(10.0, rate.perSecond(1_000_000_000), 1e-9)
        assertEquals(1.1, rate.mbitPerSecond(1_000_000_000), 1e-9)
        assertEquals(0.0, rate.perSecond(5_000_000_000), 1e-9)
    }

    @Test fun sharpnessRisesWithDetail() {
        val flat = ByteArray(64 * 64) { 100 }
        val detail = ByteArray(64 * 64) { if ((it % 64 + it / 64) % 2 == 0) 0 else 200.toByte() }
        assertEquals(0.0, sharpness(flat, 64, 64), 1e-9)
        assertTrue(sharpness(detail, 64, 64, step = 3) > 1000)
        assertEquals(0.0, sharpness(ByteArray(2), 64, 64), 1e-9)
    }

    @Test fun planesArePackedAndTurnedIntoNv21() {
        // Two rows of two, a row stride of 5 and a pixel stride of 2.
        val spaced = ByteBuffer.wrap(byteArrayOf(1, 0, 2, 0, 0, 3, 0, 4))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), packPlane(spaced, 2, 2, rowStride = 5, pixelStride = 2))
        val padded = ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4, 9, 9, 5, 6, 7, 8))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), packPlane(padded, 2, 2, rowStride = 6, pixelStride = 2, bytesPerPixel = 2))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 7, 5), nv21(byteArrayOf(1, 2, 3, 4), byteArrayOf(5), byteArrayOf(7)))
    }

    @Test fun aKeyframeMessageIsFramedAsTheReceiverReadsIt() {
        val depth = ByteArray(400) { (it % 7).toByte() }
        val packed = deflate(depth)
        val message = ByteBuffer.wrap(keyframeMessage(JSONObject().put("type", "keyframe").put("seq", 3), byteArrayOf(1, 2, 3), packed, null))
        val magic = ByteArray(4).also { message.get(it) }
        assertArrayEquals("NSP1".toByteArray(), magic)
        val header = ByteArray(message.getInt()).also { message.get(it) }.let { JSONObject(String(it, Charsets.UTF_8)) }
        assertEquals(3, header.getInt("seq")); assertEquals(3, header.getInt("jpegBytes"))
        assertEquals(packed.size, header.getInt("depthBytes")); assertEquals(0, header.getInt("confidenceBytes"))
        assertArrayEquals(byteArrayOf(1, 2, 3), ByteArray(3).also { message.get(it) })
        val back = ByteArray(depth.size)
        Inflater().apply { setInput(ByteArray(packed.size).also { message.get(it) }) }.inflate(back)
        assertArrayEquals(depth, back)
        assertEquals(0, message.remaining())
    }

    @Test fun aCameraConfigurationIsNamedAndDescribed() {
        val c = CameraChoice(1, "0", 640, 480, 1920, 1080, 30, 30, "not used")
        assertEquals("1:0:640x480:1920x1080:30-30", c.id)
        assertEquals("CPU 640x480, GPU 1920x1080, 30 fps, depth sensor not used, camera 0", c.label)
        assertTrue(c.copy(fpsMin = 15).label.contains("15 to 30 fps"))
        assertEquals(c.id, c.json().getString("id"))
    }

    @Test fun theReceiversAddress() {
        assertEquals("192.168.1.20" to 8765, parseHostPort(" 192.168.1.20:8765 "))
        assertEquals("desk.local" to 80, parseHostPort("ws://desk.local:80/"))
        assertEquals("[fd7a:115c:a1e0::1]" to 9, parseHostPort("[fd7a:115c:a1e0::1]:9"))
        for (bad in listOf("", "192.168.1.20", ":8765", "host:0", "host:70000", "host:x", "a b:1", "http://host:1", "fe80::1:5", "user@host:1"))
            assertNull(bad, parseHostPort(bad))
    }
}
