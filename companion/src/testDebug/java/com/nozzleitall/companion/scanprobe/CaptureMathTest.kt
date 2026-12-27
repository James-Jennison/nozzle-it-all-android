package com.nozzleitall.companion.scanprobe

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureMathTest {
    private val facts = SensorFacts(4032, 3024, 8.064f, 6.048f, 4000, 3000, 4032, 3024, focalMm = 5.0f)

    @Test fun theDefaultSizeIsTheLargestOrdinaryFourByThreeOrSixteenByNine() {
        val sizes = orderResolutions(listOf(Resolution(640, 480), Resolution(4000, 3000), Resolution(4500, 3000), Resolution(3840, 2160)),
            listOf(Resolution(8000, 6000), Resolution(4000, 3000)))
        assertEquals(listOf("8000x6000", "4500x3000", "4000x3000", "3840x2160", "640x480"), sizes.map { it.id })
        assertTrue(sizes[0].high)
        assertFalse("in both lists, it is the ordinary one", sizes[2].high)
        assertEquals("4000x3000", defaultResolution(sizes)!!.id)
        assertEquals("3840x2160", defaultResolution(listOf(Resolution(3840, 2160), Resolution(640, 480)))!!.id)
        assertEquals("no such shape: the largest ordinary one", "4500x3000", defaultResolution(listOf(Resolution(4500, 3000), Resolution(9000, 6000, high = true)))!!.id)
        assertEquals("9000x6000", defaultResolution(listOf(Resolution(9000, 6000, high = true)))!!.id)
        assertNull(defaultResolution(emptyList()))
        assertEquals("640x480", chooseResolution(sizes, "640x480")!!.id)
        assertEquals("a size the camera no longer offers", "4000x3000", chooseResolution(sizes, "1x1")!!.id)
        assertEquals("4000 x 3000 (4:3, 12.0 MP)", resolutionLabel(Resolution(4000, 3000)))
        assertEquals("16:9", aspectWords(2160, 3840))
        assertTrue(resolutionLabel(sizes[0]).endsWith("high resolution, slower"))
    }

    @Test fun intrinsicsFromTheFocalLengthFollowTheCrop() {
        // Pixels of 2 um: 5 mm is 2500 pixels.
        val (full, source) = sensorIntrinsics(facts, 4000, 3000)!!
        assertEquals(INTRINSICS_COMPUTED, source)
        assertEquals(2500f, full.fx, 0.01f); assertEquals(2500f, full.fy, 0.01f)
        assertEquals(2000f, full.cx, 0.01f); assertEquals(1500f, full.cy, 0.01f)
        // 16:9 at half size keeps the width and cuts top and bottom.
        val wide = sensorIntrinsics(facts, 2000, 1125)!!.first
        assertEquals(1250f, wide.fx, 0.01f); assertEquals(1000f, wide.cx, 0.01f); assertEquals(562.5f, wide.cy, 0.01f)
        assertNull(sensorIntrinsics(facts.copy(focalMm = 0f), 4000, 3000))
        assertNull(sensorIntrinsics(facts, 0, 3000))
    }

    @Test fun theLensCalibrationComesFirstUnlessItIsEmpty() {
        val calibrated = facts.copy(calibration = listOf(3000f, 3010f, 2000f, 1500f, 0f))
        val (k, source) = sensorIntrinsics(calibrated, 4032, 3024)!!
        assertEquals(INTRINSICS_CALIBRATION, source)
        assertEquals(3000f, k.fx, 0.01f); assertEquals(3010f, k.fy, 0.01f); assertEquals(2000f, k.cx, 0.01f)
        assertEquals(INTRINSICS_COMPUTED, sensorIntrinsics(facts.copy(calibration = listOf(0f, 0f, 0f, 0f, 0f)), 4000, 3000)!!.second)
        assertEquals(INTRINSICS_COMPUTED, sensorIntrinsics(facts.copy(calibration = listOf(1f)), 4000, 3000)!!.second)
    }

    @Test fun turnedPixelsTurnTheIntrinsics() {
        val k = Intrinsics(100f, 200f, 30f, 10f, 80, 60)
        assertEquals(Intrinsics(200f, 100f, 50f, 30f, 60, 80), rotateIntrinsics(k, 90))
        assertEquals(Intrinsics(100f, 200f, 50f, 50f, 80, 60), rotateIntrinsics(k, 180))
        assertEquals(Intrinsics(200f, 100f, 10f, 50f, 60, 80), rotateIntrinsics(k, 270))
        assertEquals(k, rotateIntrinsics(k, 360))
        assertEquals(k, rotateIntrinsics(rotateIntrinsics(k, 90), -90))
    }

    @Test fun aJpegThePhoneTurnedItselfHasTurnedIntrinsics() {
        val off = facts.copy(calibration = listOf(3000f, 3000f, 2116f, 1412f, 0f))
        // Pixels as the sensor gives them, with the turn still to be made.
        val stored = jpegIntrinsics(off, 4032, 3024, needed = 90, remaining = 90)!!.first
        assertEquals(2116f, stored.cx, 0.01f); assertEquals(4032, stored.width)
        // Pixels already turned a quarter clockwise by the phone.
        val turned = jpegIntrinsics(off, 3024, 4032, needed = 90, remaining = 0)!!.first
        assertEquals(3024, turned.width); assertEquals(4032, turned.height)
        assertEquals(3024f - 1412f, turned.cx, 0.01f); assertEquals(2116f, turned.cy, 0.01f)
    }

    @Test fun lumaOfGrayAndColors() {
        assertArrayEquals(byteArrayOf(0, 255.toByte(), 76, 150.toByte(), 29),
            lumaFromArgb(intArrayOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFF0000FF.toInt())))
    }

    /** The sharpness of a still is measured on the luma of its pixels, over the middle. */
    @Test fun aDetailedStillIsSharperThanAFlatOne() {
        val size = 64
        val detail = IntArray(size * size) { val v = ((it % size) * 37 + (it / size) * 91 + (it % size) * (it / size) * 13) % 201; (0xFF shl 24) or (v * 0x010101) }
        val flat = IntArray(size * size) { 0xFF808080.toInt() }
        assertTrue(centerSharpness(lumaFromArgb(detail), size, size) > 1000)
        assertEquals(0.0, centerSharpness(lumaFromArgb(flat), size, size), 1e-9)
    }

    @Test fun theViewfinderTurnsByWhatTheCameraSays() {
        val gray = ByteArray(2) { 128.toByte() }
        val y = byteArrayOf(10, 20, 30, 40, 50, 60, 70, 80)
        fun at(rotation: Int) = previewArgb(y, gray, gray, 4, 2, rotation = rotation).let { p -> Triple(p.width, p.height, p.pixels.map { it and 255 }) }
        assertEquals(Triple(4, 2, listOf(10, 20, 30, 40, 50, 60, 70, 80)), at(0))
        assertEquals(Triple(2, 4, listOf(50, 10, 60, 20, 70, 30, 80, 40)), at(90))
        assertEquals(Triple(4, 2, listOf(80, 70, 60, 50, 40, 30, 20, 10)), at(180))
        assertEquals(Triple(2, 4, listOf(40, 80, 30, 70, 20, 60, 10, 50)), at(270))
    }

    @Test fun aStillsHeaderHasNoPose() {
        val still = CapturedStill(byteArrayOf(1, 2), 4000, 3000, 90, 123L, 55.0, Intrinsics(1f, 2f, 3f, 4f, 4000, 3000), INTRINSICS_COMPUTED, JSONObject().put("iso", 100))
        val h = stillHeader(still, "camerax", "camerax:0:4000x3000", 2, 7, 5, 100, 456L)
        assertFalse(h.has("pose"))
        assertEquals("keyframe", h.getString("type")); assertEquals("turntable", h.getString("mode"))
        assertEquals(2, h.getInt("height")); assertEquals(7, h.getInt("step")); assertEquals(5, h.getInt("seq"))
        assertEquals(123L, h.getLong("timestampNs")); assertEquals(456L, h.getLong("sentNs")); assertEquals("NONE", h.getString("tracking"))
        assertEquals(4000, h.getInt("width")); assertEquals(3000, h.getInt("imageHeight")); assertEquals(90, h.getInt("rotationDegrees"))
        assertEquals(1.0, h.getJSONObject("intrinsics").getDouble("fx"), 1e-9)
        assertFalse(h.getBoolean("intrinsicsVerified"))
        assertEquals(100, h.getJSONObject("capture").getInt("iso"))
        val bare = stillHeader(CapturedStill(byteArrayOf(1), 4, 3, 0, 1L, 0.0, null, null), "camerax", "c", 1, 1, 0, 90, 1L)
        assertFalse(bare.has("intrinsics")); assertFalse(bare.has("intrinsicsSource"))
    }
}
