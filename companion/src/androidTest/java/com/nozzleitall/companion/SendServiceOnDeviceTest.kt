package com.nozzleitall.companion

import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import com.nozzleitall.companion.jobs.JobJournal
import com.nozzleitall.companion.jobs.JobState
import com.nozzleitall.companion.jobs.SendOwner
import com.nozzleitall.companion.jobs.StartOptions
import com.nozzleitall.companion.jobs.U1HttpLink
import com.nozzleitall.companion.jobs.androidDirectorySync
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * The send service in the real app on a real phone, against the U1 simulator (-e sim http://127.0.0.1:7341); never
 * against a real printer. These use the app's own job folder, so they refuse to run when that folder holds records
 * they did not make, and they take away what they made.
 *
 * The two "kill" tests are one scenario in two runs, with the app stopped from outside in between (-e phase kill1,
 * then `am force-stop`, then -e phase kill2). Without -e phase they are skipped.
 */
class SendServiceOnDeviceTest {
    private val args = InstrumentationRegistry.getArguments()
    private val sim: String = args.getString("sim") ?: ""
    private val phase: String = args.getString("phase") ?: ""
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val jobs get() = File(context.filesDir, SendService.JOBS)
    private val marker get() = File(context.filesDir, "send-service-test-owns-the-job-folder")
    private fun post(path: String, body: String = "{}") {
        val http = URL(sim + path).openConnection() as HttpURLConnection
        http.requestMethod = "POST"; http.doOutput = true; http.setRequestProperty("Content-Type", "application/json")
        http.outputStream.use { it.write(body.toByteArray()) }
        assertTrue("$path: ${http.responseCode}", http.responseCode in 200..299); http.disconnect()
    }
    private fun state(): JSONObject = JSONObject(URL("$sim/sim/state").readText())
    private fun journal() = JobJournal(jobs, androidDirectorySync)
    private fun gcode(name: String): File = File(context.filesDir, name).also {
        it.writeText("; printer_model = Snapmaker U1\n; nozzle_diameter = 0.4,0.4,0.4,0.4\nG28\n" + "G1 X1\n".repeat(200000))
    }
    private val options = StartOptions(listOf(0), bedLevel = false)
    /** The system lets an app ask for foreground work only while it is on screen. */
    private fun onScreen() { instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    private fun reportOf(id: Long, seconds: Int): SendReport {
        val until = System.currentTimeMillis() + seconds * 1000L
        while (System.currentTimeMillis() < until) { SendService.reportFor(id)?.let { return it }; Thread.sleep(200) }
        fail("no report for request $id within $seconds seconds"); throw IllegalStateException()
    }
    private fun claimTheJobFolder() {
        // What an earlier run of these tests left behind (it was stopped before it could tidy) is theirs to take away.
        if (marker.exists()) jobs.deleteRecursively()
        val records = jobs.listFiles()?.size ?: 0
        assertTrue("the app's own job folder holds $records records these tests did not make; they are left alone", records == 0)
        marker.writeText("made by SendServiceOnDeviceTest")
    }
    private fun giveTheJobFolderBack() { if (marker.exists()) { jobs.deleteRecursively(); marker.delete() }; context.filesDir.listFiles { f -> f.name.startsWith("sst-") }?.forEach { it.delete() } }

    @Before fun fresh() { assumeTrue("no simulator given", sim.isNotEmpty()) }

    @Test fun aSendThroughTheServiceIsCheckedAndStartedOnce() {
        assumeTrue(phase.isEmpty()); post("/sim/reset"); claimTheJobFolder()
        try {
            onScreen()
            val report = reportOf(SendService.send(context, sim, "the simulator", "cube.gcode", gcode("sst-cube.gcode"), true, options), 90)
            assertTrue(report.sentence, report.ok)
            val job = journal().loadAll().jobs.single()
            assertEquals(JobState.PRINTING, job.state); assertEquals(job.sha256, job.uploadedSha256)
            assertEquals(1, state().getInt("startRequests")); assertEquals(1, state().getInt("startsExecuted"))
            // A second file while that one prints: the service is asked, and the printer is sent nothing.
            val second = reportOf(SendService.send(context, sim, "the simulator", "other.gcode", gcode("sst-other.gcode"), true, options), 90)
            assertFalse(second.sentence, second.ok)
            assertEquals(1, state().getInt("startRequests")); assertEquals(1, journal().loadAll().jobs.size)
        } finally { giveTheJobFolderBack(); post("/sim/reset") }
    }

    @Test fun anUploadFromThisPhoneIsCheckedOnThePrinterAndNothingIsStarted() {
        assumeTrue(phase.isEmpty()); post("/sim/reset"); claimTheJobFolder()
        try {
            onScreen()
            val report = reportOf(SendService.send(context, sim, "the simulator", "cube.gcode", gcode("sst-upload.gcode"), false, StartOptions()), 90)
            assertTrue(report.sentence, report.ok); assertTrue(report.sentence, report.sentence.contains("No print was started"))
            val job = journal().loadAll().jobs.single()
            assertEquals(JobState.UPLOADED, job.state); assertEquals(job.sha256, job.uploadedSha256); assertFalse(job.startSent)
            assertEquals(1, state().getJSONArray("uploads").length()); assertEquals(0, state().getInt("startRequests"))
        } finally { giveTheJobFolderBack(); post("/sim/reset") }
    }

    @Test fun aFileOutsideTheAppIsNotSent() {
        assumeTrue(phase.isEmpty()); post("/sim/reset"); claimTheJobFolder()
        try {
            onScreen()
            val report = reportOf(SendService.send(context, sim, "the simulator", "hosts", File("/system/etc/hosts"), true, options), 30)
            assertFalse(report.ok); assertTrue(report.sentence, report.sentence.contains("Nothing was sent"))
            assertEquals(0, state().getInt("startRequests")); assertTrue(journal().loadAll().jobs.isEmpty())
        } finally { giveTheJobFolderBack() }
    }

    @Test fun twoRequestsAtOnceAreBothAnsweredAndOnePrintIsStarted() {
        assumeTrue(phase.isEmpty()); post("/sim/reset"); claimTheJobFolder()
        try {
            onScreen()
            val first = SendService.send(context, sim, "the simulator", "cube.gcode", gcode("sst-cube.gcode"), true, options)
            val second = SendService.send(context, sim, "the simulator", "other.gcode", gcode("sst-other.gcode"), true, options)
            // The service does its work one piece after another, so the settle runs once both sends have ended.
            val settle = SendService.settle(context, sim)
            val a = reportOf(first, 90); val b = reportOf(second, 90); val c = reportOf(settle, 90)
            assertTrue(a.sentence, a.ok); assertFalse(b.sentence, b.ok); assertTrue(c.sentence, c.ok)
            assertEquals(1, state().getInt("startRequests")); assertEquals(1, state().getInt("startsExecuted"))
        } finally { giveTheJobFolderBack(); post("/sim/reset") }
    }

    @Test fun anAddressOutsideTheHomeNetworkIsNotSentTo() {
        assumeTrue(phase.isEmpty()); post("/sim/reset"); claimTheJobFolder()
        try {
            onScreen()
            val report = reportOf(SendService.send(context, "http://printer.example.com", "elsewhere", "cube.gcode", gcode("sst-cube.gcode"), true, options), 30)
            assertFalse(report.ok); assertTrue(report.sentence, report.sentence.contains("Nothing was sent")); assertTrue(journal().loadAll().jobs.isEmpty())
        } finally { giveTheJobFolderBack() }
    }

    @Test fun aScreenRebuiltPartWayThroughDoesNotDisturbTheSend() {
        assumeTrue(phase.isEmpty()); post("/sim/reset"); claimTheJobFolder()
        try {
            val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val id = SendService.send(context, sim, "the simulator", "cube.gcode", gcode("sst-cube.gcode"), true, options)
            // The screen is thrown away and built again, twice, while the file is on its way (as a turn of the phone does).
            repeat(2) { Thread.sleep(300); instrumentation.runOnMainSync { activity.recreate() }; instrumentation.waitForIdleSync() }
            val report = reportOf(id, 90)
            assertTrue(report.sentence, report.ok)
            assertEquals(JobState.PRINTING, journal().loadAll().jobs.single().state)
            assertEquals(1, state().getInt("startRequests")); assertEquals(1, state().getInt("startsExecuted"))
        } finally { giveTheJobFolderBack(); post("/sim/reset") }
    }

    @Test fun aRequestFromBehindIsAnsweredAndNeverHalfDone() {
        // With the app off the screen the system may refuse foreground work. Whichever it does on this phone, the request
        // gets its report, and the printer either got the whole checked send or nothing at all.
        assumeTrue(phase.isEmpty()); post("/sim/reset"); claimTheJobFolder()
        try {
            onScreen(); instrumentation.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
            Thread.sleep(20_000)
            val report = reportOf(SendService.send(context, sim, "the simulator", "cube.gcode", gcode("sst-cube.gcode"), true, options), 90)
            val starts = state().getInt("startRequests"); val jobs = journal().loadAll().jobs
            android.util.Log.i("SendServiceTest", "from behind: ok=${report.ok} starts=$starts sentence=${report.sentence}")
            if (report.ok) { assertEquals(1, starts); assertEquals(JobState.PRINTING, jobs.single().state) }
            else { assertEquals(0, starts); assertTrue(jobs.isEmpty()); assertTrue(report.sentence, report.sentence.contains("did not let the app work in the background")) }
        } finally { giveTheJobFolderBack(); post("/sim/reset") }
    }

    @Test fun aNozzleAndBedTemperatureAreSetAndSwitchedOffOnTheSimulatorFromThisPhone() {
        assumeTrue(phase.isEmpty()); post("/sim/reset")
        fun targets() = state().getJSONObject("targets")
        val service = net.jamesjennison.klippercompanion.Moonraker(sim, "")
        try {
            val facts = readHeat(service)
            // The simulator must be one that reports its configuration, as a real printer does (U1SIM_WEB_ROOT set).
            assertTrue(facts.ready); assertTrue(facts.bed != null); val nozzle = facts.nozzle!!.heater
            assertTrue("the simulator does not report its heaters' limits", heatRange(facts.nozzle!!) != null)
            assertTrue(runHeat(service, HeatAction.SET_NOZZLE, 215, null) is ControlResult.Done); assertEquals(215.0, targets().getDouble(nozzle), 0.01)
            // Only the nozzle in use was set.
            for (other in listOf("extruder", "extruder1", "extruder2", "extruder3") - nozzle) assertEquals(other, 0.0, targets().getDouble(other), 0.01)
            assertTrue(runHeat(service, HeatAction.SET_BED, 60, null) is ControlResult.Done); assertEquals(60.0, targets().getDouble("heater_bed"), 0.01)
            assertEquals(215.0, readHeat(service).nozzle!!.target!!, 0.01)
            // Beyond what the simulator's own configuration allows: not sent.
            val limit = heatRange(readHeat(service).nozzle!!)!!.last
            assertTrue(runHeat(service, HeatAction.SET_NOZZLE, limit + 1, null) is ControlResult.NotSent); assertEquals(215.0, targets().getDouble(nozzle), 0.01)
            assertTrue(runHeat(service, HeatAction.HEATERS_OFF, 0, null) is ControlResult.Done)
            assertEquals(0.0, targets().getDouble(nozzle), 0.01); assertEquals(0.0, targets().getDouble("heater_bed"), 0.01)
        } finally { service.close(); post("/sim/reset") }
    }

    @Test fun theSimulatorIsFoundAsAPrinterByItsAnswerOnThisPhone() {
        assumeTrue(phase.isEmpty())
        val port = java.net.URL(sim).port
        // Only this phone's own loopback address is asked, on the simulator's port: no network is searched by this test.
        val seen = java.util.Collections.synchronizedList(ArrayList<net.jamesjennison.klippercompanion.DiscoveredPrinter>())
        HomeScan.scan(listOf("127.0.0.1"), listOf(port)) { seen += it }
        val found = seen.single()
        assertEquals("127.0.0.1:$port", found.address); assertNotNull(HomeScan.offered(found))
        // Nothing answers as a printer on a port where nothing listens.
        seen.clear(); HomeScan.scan(listOf("127.0.0.1"), listOf(9)) { seen += it }; assertTrue(seen.isEmpty())
        // What this phone's network is: on Wi-Fi it is a home range of a few hundred addresses at most, without the phone itself.
        HomeScan.ownNetwork(context)?.let { (own, prefix) -> HomeScan.hostsToAsk(own, prefix)?.let { hosts -> assertTrue(hosts.size <= 253); assertFalse(own in hosts) } }
    }

    @Test fun printSpeedIsChangedDuringAPrintOnTheSimulatorAndNotOnAnIdleOne() {
        assumeTrue(phase.isEmpty()); post("/sim/reset")
        val service = net.jamesjennison.klippercompanion.Moonraker(sim, "")
        try {
            // Idle: not sent.
            val idle = runSpeed(service, 120, service.snapshot())
            assertTrue(idle.sentence, idle is ControlResult.NotSent)
            // A print, started on the simulator as if at the printer's own screen.
            assertNull(U1HttpLink(sim).upload("sst-speed.gcode", gcode("sst-speed.gcode")))
            post("/sim/play", """{"name":"sst-speed.gcode"}""")
            val printing = service.snapshot(); assertEquals("printing", printing.state)
            // The simulator must be one that reports its configuration and keeps a speed factor (the companion's own copy).
            assumeTrue("this simulator does not report a print speed", speedPercent(service.speedFlowStatus()) != null && service.speedFlowStatus().noMacroOverride)
            val done = runSpeed(service, 120, printing); assertTrue(done.sentence, done is ControlResult.Done)
            assumeTrue("this simulator does not keep the speed it is given", speedPercent(service.speedFlowStatus()) == 120)
            assertTrue(runSpeed(service, 151, printing) is ControlResult.NotSent); assertEquals(120, speedPercent(service.speedFlowStatus()))
            assertTrue(runSpeed(service, 100, printing) is ControlResult.Done); assertEquals(100, speedPercent(service.speedFlowStatus()))
        } finally { service.close(); post("/sim/reset") }
    }

    @Test fun theSimulatorsCameraStreamIsReadAsPicturesOnThisPhone() {
        assumeTrue(phase.isEmpty())
        val client = okhttp3.OkHttpClient.Builder().connectTimeout(4, java.util.concurrent.TimeUnit.SECONDS).readTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(false).followSslRedirects(false).build()
        val cameras = net.jamesjennison.klippercompanion.Moonraker(sim, "").let { m -> try { m.cameras() } finally { m.close() } }
        val shown = cameraToShow(cameras)!!
        assertEquals(VideoKind.MJPEG, videoKind(shown))
        var pictures = 0; var width = 0
        kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeoutOrNull(8_000) { readPictures(client, sim, shown.stream) { pictures++; width = it.width } }
        }
        // Fifteen a second at most; the simulator sends fifteen. Well over one a second is the point: this is not stills.
        assertTrue("$pictures pictures in 8 seconds", pictures >= 40); assertTrue(width > 100)
    }

    @Test fun theFirstScreenDrawsSomething() {
        // The app class and the screen's root function once shared a name, and the screen was empty while every other
        // test here passed. This one copies the app's own window and looks at it: an empty screen is one flat colour.
        assumeTrue(phase.isEmpty())
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        instrumentation.waitForIdleSync(); Thread.sleep(2500)
        val view = activity.window.decorView
        val picture = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
        val thread = android.os.HandlerThread("copy").also { it.start() }
        val done = java.util.concurrent.CountDownLatch(1); var result = -1
        android.view.PixelCopy.request(activity.window, picture, { result = it; done.countDown() }, android.os.Handler(thread.looper))
        assertTrue("the window could not be copied", done.await(10, java.util.concurrent.TimeUnit.SECONDS) && result == android.view.PixelCopy.SUCCESS)
        thread.quitSafely()
        // The middle of the window, away from the system's bars at its top and bottom.
        val colours = HashSet<Int>()
        for (y in picture.height / 8 until picture.height * 7 / 8 step 7) for (x in 0 until picture.width step 7) colours += picture.getPixel(x, y)
        assertTrue("the first screen is ${colours.size} flat colour(s): nothing was drawn", colours.size > 8)
    }

    @Test fun theOwnerRefusesTheScreensThreadInTheRealApp() {
        assumeTrue(phase.isEmpty())
        var refused = false
        instrumentation.runOnMainSync {
            try { SendOwner.get(jobs, androidDirectorySync).settle(U1HttpLink(sim)) } catch (e: IllegalStateException) { refused = true }
        }
        assertTrue("a settle ran on the thread that draws the screen", refused)
    }

    /**
     * Run only with the system's time limit for this kind of background work shortened from outside (-e phase limit).
     * One send is under way, its answer stalled, and a second waits behind it when the limit is reached.
     */
    @Test fun atTheSystemsTimeLimitWhatWaitsIsDroppedAndTheSendUnderWayEndsByItself() {
        assumeTrue(phase == "limit"); post("/sim/reset"); claimTheJobFolder()
        try {
            post("/sim/fault", """{"silent_start":1}""")
            onScreen()
            val first = SendService.send(context, sim, "the simulator", "cube.gcode", gcode("sst-cube.gcode"), true, options)
            val second = SendService.send(context, sim, "the simulator", "other.gcode", gcode("sst-other.gcode"), true, options)
            // The system counts the limit only while the app is off the screen (seen on this phone: with the app on screen
            // a three-second limit never came). So the person leaves the app while the send is under way.
            instrumentation.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
            val dropped = reportOf(second, 120)
            android.util.Log.i("SendServiceTest", "limit: second ok=${dropped.ok} sentence=${dropped.sentence}")
            assertFalse(dropped.sentence, dropped.ok); assertTrue(dropped.sentence, dropped.sentence.contains("time limit") && dropped.sentence.contains("not taken up"))
            // The first was under way. It is not interrupted: its answer never comes, it reads the printer, and binds.
            val ended = reportOf(first, 240)
            android.util.Log.i("SendServiceTest", "limit: first ok=${ended.ok} sentence=${ended.sentence}")
            assertTrue(ended.sentence, ended.ok)
            val jobs = journal().loadAll().jobs
            assertEquals(JobState.PRINTING, jobs.single().state); assertTrue(jobs.single().recoveredFromLostAck)
            assertEquals(1, state().getInt("startRequests")); assertEquals(1, state().getInt("startsExecuted"))
        } finally { giveTheJobFolderBack(); post("/sim/reset") }
    }

    /** Run 1 of 2: the start reaches the printer, its answer never comes, and the app is stopped from outside while it waits. */
    @Test fun killOneTheAppIsStoppedWhileAStartIsUnanswered() {
        assumeTrue(phase == "kill1"); post("/sim/reset"); claimTheJobFolder()
        post("/sim/fault", """{"stall_start_reply":1}""")
        onScreen()
        SendService.send(context, sim, "the simulator", "cube.gcode", gcode("sst-cube.gcode"), true, options)
        // Whoever runs this stops the app once the simulator shows the start has run. If nobody does, that is a failure.
        Thread.sleep(150_000); giveTheJobFolderBack(); fail("the app was not stopped from outside")
    }

    /** Run 2 of 2: a new launch. Nothing is sent again, and the record is settled from what the printer shows. */
    @Test fun killTwoAfterTheStopNothingIsSentAgainAndTheRecordIsSettled() {
        assumeTrue(phase == "kill2"); assertTrue("run kill1 first", marker.exists())
        try {
            assertEquals("the start ran once before the app was stopped", 1, state().getInt("startsExecuted"))
            val left = journal().loadAll(); assertTrue(left.unreadable.isEmpty())
            val before = left.jobs.single()
            assertTrue("left as ${before.state}", before.state in setOf(JobState.STARTING, JobState.START_UNCONFIRMED))
            // Opening the app settles it by itself when the simulator is one of the saved printers; asking again here
            // covers a phone on which it is not. Either way the settle only reads the printer.
            onScreen()
            val settled = reportOf(SendService.settle(context, sim), 120)
            assertTrue(settled.sentence, settled.ok)
            val after = journal().loadAll().jobs.single()
            assertEquals(JobState.PRINTING, after.state); assertEquals(before.id, after.id)
            assertEquals("nothing was sent again", 1, state().getInt("startRequests")); assertEquals(1, state().getInt("startsExecuted"))
            // And a new file now: the printer is busy with that job, so it is sent nothing.
            val second = reportOf(SendService.send(context, sim, "the simulator", "other.gcode", gcode("sst-other.gcode"), true, options), 90)
            assertFalse(second.sentence, second.ok); assertEquals(1, state().getInt("startRequests"))
        } finally { giveTheJobFolderBack(); post("/sim/reset") }
    }
}
