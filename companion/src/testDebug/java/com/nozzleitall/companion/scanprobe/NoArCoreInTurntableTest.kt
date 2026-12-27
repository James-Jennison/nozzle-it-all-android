package com.nozzleitall.companion.scanprobe

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Turntable path must not depend on ARCore: it is the one meant for release builds. Only the two files of the
 * Continuous mode may name it; this reads the sources, in the module's folder where Gradle runs the tests.
 */
class NoArCoreInTurntableTest {
    private val continuousOnly = setOf("ArProbeSession.kt", "ArContinuous.kt")
    private val sources = File("src/debug/java/com/nozzleitall/companion/scanprobe")

    @Test fun onlyTheContinuousFilesNameArCore() {
        val files = sources.listFiles { f: File -> f.extension == "kt" }.orEmpty()
        assertTrue("the sources were found", files.map { it.name }.containsAll(listOf("TurntableSession.kt", "CameraXFrameSource.kt", "ScanProbeScreen.kt") + continuousOnly))
        val naming = files.filter { it.name !in continuousOnly }.filter { file ->
            val text = file.readText()
            listOf("com.google.ar", "ArCoreApk", "ArProbeSession(").any { it in text }
        }
        assertEquals(emptyList<String>(), naming.map { it.name })
    }
}
