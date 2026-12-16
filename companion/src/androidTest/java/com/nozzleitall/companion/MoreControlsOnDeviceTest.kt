package com.nozzleitall.companion

import androidx.test.platform.app.InstrumentationRegistry
import java.net.HttpURLConnection
import java.net.URL
import net.jamesjennison.klippercompanion.Moonraker
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * The rest of the controls through the real printer client on a real phone, against the U1 simulator
 * (-e sim http://127.0.0.1:7341, started with U1SIM_WEB_ROOT so it reports its configuration); never a real printer.
 */
class MoreControlsOnDeviceTest {
    private val args = InstrumentationRegistry.getArguments()
    private val sim: String = args.getString("sim") ?: ""
    private val phase: String = args.getString("phase") ?: ""
    private fun post(path: String, body: String = "{}") {
        val http = URL(sim + path).openConnection() as HttpURLConnection
        http.requestMethod = "POST"; http.doOutput = true; http.setRequestProperty("Content-Type", "application/json")
        http.outputStream.use { it.write(body.toByteArray()) }
        assertTrue("$path: ${http.responseCode}", http.responseCode in 200..299); http.disconnect()
    }
    private fun scripts(): List<String> { val a = JSONObject(URL("$sim/sim/state").readText()).getJSONArray("scripts"); return (0 until a.length()).map { a.getString(it) } }

    @Before fun fresh() { assumeTrue("no simulator given", sim.isNotEmpty()); assumeTrue(phase.isEmpty()); post("/sim/reset") }

    @Test fun eachControlSendsWhatItSaysOnAnIdleSimulator() {
        val service = Moonraker(sim, "")
        try {
            assertTrue(runHome(service) is ControlResult.Done)
            assertTrue(runMove(service, "x", "10", true) is ControlResult.Done)
            assertTrue(runMacro(service, "PRINT_END") is ControlResult.Done)
            assertTrue(runTool(service, "extruder1") is ControlResult.Done); assertEquals("extruder1", service.toolStatus().activeTool)
            assertTrue(runLight(service, "cavity_led", 25) is ControlResult.Done); assertEquals(25, lightPercent(service.ledStatus("cavity_led")))
            assertTrue(runTyped(service, "QUERY_ENDSTOPS") is ControlResult.Done)
            assertTrue(runMeasureBed(service) is ControlResult.Done)
            assertEquals(listOf("G28", moveScript("x", "10", true), "PRINT_END", "T1", "SET_LED LED=cavity_led WHITE=0.25 SYNC=0", "QUERY_ENDSTOPS", "BED_MESH_CALIBRATE"), scripts())
            // What is read: the console lists what was sent; the mesh is there; the printer's own macros without hidden ones.
            assertTrue(readConsole(service).entries.any { it.message == "QUERY_ENDSTOPS" })
            assertTrue(meshSpread(readMesh(service).mesh) != null)
            val macros = offeredMacros(service.catalog().macros); assertTrue(macros.contains("PRINT_END")); assertTrue(macros.none { it.startsWith("_") })
            // Refused on the phone, nothing sent: a command that starts a print.
            assertTrue(runTyped(service, "SDCARD_PRINT_FILE FILENAME=a.gcode") is ControlResult.NotSent)
            assertEquals(7, scripts().size)
        } finally { service.close(); post("/sim/reset") }
    }
}
