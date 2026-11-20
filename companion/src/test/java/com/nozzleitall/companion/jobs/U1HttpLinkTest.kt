package com.nozzleitall.companion.jobs

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

class U1HttpLinkTest {
    @Test fun theStartRequestIsTheDesktopsOwn() {
        assertEquals("[]", formatMapTable(emptyList())); assertEquals("[]", formatMapTable(listOf(-1, -1)))
        assertEquals("[[0,2],[1,0]]", formatMapTable(listOf(2, 0))); assertEquals("[[1,3]]", formatMapTable(listOf(-1, 3)))
        assertEquals("""{"path":"a.gcode","print_plate":1}""", sorted(startLocalPrintParams("a.gcode", StartOptions())))
        assertEquals("""{"options":{"bed_level":1,"flow_calibrate":0,"map_table":"[[0,1]]"},"path":"a.gcode","print_plate":1}""",
            sorted(startLocalPrintParams("a.gcode", StartOptions(listOf(1), bedLevel = true, flowCalibrate = false))))
    }
    private fun sorted(json: JSONObject): String = json.keys().asSequence().sorted().joinToString(",", "{", "}") { key ->
        val value = json.get(key)
        "\"$key\":" + when (value) { is JSONObject -> sorted(value); is String -> JSONObject.quote(value); else -> value.toString() }
    }

    /** The answers are the real U1's own, recorded on 18 November 2026. */
    @Test fun aStartsAnswerIsReadAsTheDesktopReadsIt() {
        val id = 13418289
        assertEquals(StartOutcome.Accepted, startOutcomeOf("""{"jsonrpc": "2.0", "result": {"state": "success", "message": "Print started", "filename": "a.gcode"}, "id": 13418289, "cli_time": -1, "dev_time": 1795004991}""", id))
        assertEquals(StartOutcome.Rejected("Failed to start print: SD busy"), startOutcomeOf("""{"jsonrpc": "2.0", "result": {"state": "error", "message": "Failed to start print: SD busy"}, "id": 13418289, "cli_time": -1, "dev_time": 1795004991}""", id))
        assertEquals(StartOutcome.Rejected("Printer is busy, cannot start print"), startOutcomeOf("""{"jsonrpc": "2.0", "result": {"state": "error", "message": "Printer is busy, cannot start print"}, "id": 13418289}""", id))
        assertEquals(StartOutcome.Rejected("Method not found"), startOutcomeOf("""{"jsonrpc":"2.0","error":{"code":-32601,"message":"Method not found"},"id":13418289}""", id))
        assertEquals(StartOutcome.Rejected("unknown error"), startOutcomeOf("""{"jsonrpc":"2.0","error":"no","id":13418289}""", id))
        assertEquals("Moonraker's own plain ok", StartOutcome.Accepted, startOutcomeOf("""{"jsonrpc":"2.0","result":"ok","id":13418289}""", id))
        // Not this request's answer: keep waiting.
        assertNull(startOutcomeOf("""{"jsonrpc":"2.0","result":{"state":"success"},"id":7}""", id))
        assertNull(startOutcomeOf("""{"jsonrpc":"2.0","method":"notify_status_update","params":[{"print_stats":{"state":"printing"}},1.5]}""", id))
        assertNull(startOutcomeOf("""{"jsonrpc":"2.0","result":{"state":"success"},"id":"13418289"}""", id))
        assertNull(startOutcomeOf("""{'result':{'state':'success'},'id':13418289}""", id))
        assertNull(startOutcomeOf("not json", id))
    }

    @Test fun aFilesNameIsWrittenSafelyIntoAnAddress() {
        assertEquals("cube-0123-abcd.gcode", urlPart("cube-0123-abcd.gcode"))
        assertEquals("my%20part%231-ab.g%3Fx", urlPart("my part#1-ab.g?x"))
        assertEquals("%C3%A9", urlPart("é"))
    }

    @Test fun aPrinterThatIsNotThereIsNoStatusAndAStartThatNeverLeft() {
        val link = U1HttpLink("http://127.0.0.1:9", queryMillis = 500, connectMillis = 500, replyMillis = 500)
        assertNull(link.statusText())
        assertTrue(link.start("a.gcode", StartOptions()) is StartOutcome.NotSent)
        assertNull(link.readBackSha256("a.gcode", 10))
        val file = File(Files.createTempDirectory("f").toFile(), "a.gcode").also { it.writeText("G28\n") }
        assertTrue(link.upload("a.gcode", file) != null)
    }
}

/** The start's websocket against a server that misbehaves in a chosen way. */
class U1StartSocketTest {
    /** Serves one connection: reads the upgrade request, then lets [serve] answer. Returns the port. */
    private fun server(serve: (java.io.InputStream, java.io.OutputStream, String) -> Unit): Int {
        val listener = java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())
        thread(isDaemon = true) {
            listener.use { l -> l.accept().use { s ->
                val input = s.getInputStream(); val head = StringBuilder()
                while (!head.endsWith("\r\n\r\n")) { val b = input.read(); if (b < 0) return@thread; head.append(b.toChar()) }
                val key = head.lines().first { it.startsWith("Sec-WebSocket-Key:") }.substringAfter(":").trim()
                val accept = java.util.Base64.getEncoder().encodeToString(java.security.MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
                try { serve(input, s.getOutputStream(), accept) } catch (e: Exception) {}
            } }
        }
        return listener.localPort
    }
    private fun upgrade(accept: String) = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray()
    /** The id of the request the client sent, read from its one (masked) frame. */
    private fun requestId(input: java.io.InputStream): Int {
        val d = java.io.DataInputStream(input)
        d.readUnsignedByte(); var n = d.readUnsignedByte() and 0x7F
        if (n == 126) n = d.readUnsignedShort()
        val mask = ByteArray(4).also { d.readFully(it) }; val data = ByteArray(n).also { d.readFully(it) }
        for (i in data.indices) data[i] = (data[i].toInt() xor mask[i % 4].toInt()).toByte()
        return JSONObject(String(data)).getInt("id")
    }
    private fun frame(first: Int, payload: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream(); out.write(first)
        if (payload.size < 126) out.write(payload.size) else { out.write(126); out.write(payload.size shr 8); out.write(payload.size and 0xFF) }
        out.write(payload); return out.toByteArray()
    }
    private fun link(port: Int) = U1HttpLink("http://127.0.0.1:$port", connectMillis = 1500, replyMillis = 1500)
    private fun reply(id: Int, state: String = "success") = """{"jsonrpc":"2.0","result":{"state":"$state","message":"m"},"id":$id}""".toByteArray()

    @Test fun anAnswerInPiecesWithOtherTrafficAroundItIsRead() {
        val port = server { input, out, accept ->
            out.write(upgrade(accept)); val id = requestId(input)
            out.write(frame(0x81, """{"jsonrpc":"2.0","method":"notify_proc_stat_update","params":[{}]}""".toByteArray()))
            out.write(frame(0x81, reply(id + 1)))                       // another request's answer
            out.write(frame(0x82, byteArrayOf(1, 2, 3)))                // a binary message
            val whole = reply(id)
            out.write(frame(0x01, whole.copyOfRange(0, 10)))            // our answer, in three pieces, a ping in between
            out.write(frame(0x89, "p".toByteArray()))
            out.write(frame(0x00, whole.copyOfRange(10, 20)))
            out.write(frame(0x80, whole.copyOfRange(20, whole.size))); out.flush(); Thread.sleep(300)
        }
        assertEquals(StartOutcome.Accepted, link(port).start("a.gcode", StartOptions()))
    }

    @Test fun aRefusalIsARefusal() {
        val port = server { input, out, accept -> out.write(upgrade(accept)); out.write(frame(0x81, reply(requestId(input), "error"))); out.flush(); Thread.sleep(300) }
        assertEquals(StartOutcome.Rejected("m"), link(port).start("a.gcode", StartOptions()))
    }

    @Test fun beforeTheRequestIsWrittenEveryFailureIsNotSent() {
        val wrongAccept = server { _, out, _ -> out.write(upgrade("AAAAAAAAAAAAAAAAAAAAAAAAAAA=")); out.flush(); Thread.sleep(300) }
        val notAnUpgrade = server { _, out, _ -> out.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray()); out.flush(); Thread.sleep(300) }
        val looksLike101 = server { _, out, accept -> out.write("HTTP/1.1 404 not 101 here\r\nUpgrade: websocket\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray()); out.flush(); Thread.sleep(300) }
        val silent = server { _, _, _ -> Thread.sleep(4000) }
        val dripping = server { _, out, _ -> for (c in "HTTP/1.1 101 Switching Protocols\r\n") { out.write(c.code); out.flush(); Thread.sleep(400) } }
        val closes = server { _, _, _ -> }
        for ((name, port) in listOf("wrong accept" to wrongAccept, "not an upgrade" to notAnUpgrade, "101 only in the text" to looksLike101, "silent" to silent, "dripping" to dripping, "closes" to closes)) {
            val began = System.nanoTime()
            val outcome = link(port).start("a.gcode", StartOptions())
            assertTrue("$name: $outcome", outcome is StartOutcome.NotSent)
            assertTrue("$name: ended by its deadline", (System.nanoTime() - began) / 1_000_000 < 3500)
        }
        assertTrue(U1HttpLink("http://127.0.0.1:1/some/path", connectMillis = 500).start("a.gcode", StartOptions()) is StartOutcome.NotSent)
    }

    @Test fun afterTheRequestIsWrittenEveryFailureIsUnknown() {
        val closes = server { input, out, accept -> out.write(upgrade(accept)); out.flush(); requestId(input) }
        val silent = server { input, out, accept -> out.write(upgrade(accept)); out.flush(); requestId(input); Thread.sleep(4000) }
        val stalls = server { input, out, accept -> out.write(upgrade(accept)); val id = requestId(input); out.write(frame(0x81, reply(id)).copyOfRange(0, 12)); out.flush(); Thread.sleep(4000) }
        val reserved = server { input, out, accept -> out.write(upgrade(accept)); val id = requestId(input); out.write(frame(0xC1, reply(id))); out.flush(); Thread.sleep(300) }
        val orphan = server { input, out, accept -> out.write(upgrade(accept)); val id = requestId(input); out.write(frame(0x80, reply(id))); out.flush(); Thread.sleep(300) }
        val chatter = server { input, out, accept -> out.write(upgrade(accept)); requestId(input)
            repeat(40) { out.write(frame(0x81, """{"jsonrpc":"2.0","method":"notify_status_update","params":[{}]}""".toByteArray())); out.flush(); Thread.sleep(100) } }
        for ((name, port) in listOf("closes" to closes, "silent" to silent, "stalls inside the answer" to stalls, "reserved bits" to reserved, "continuation of nothing" to orphan, "talks but never answers" to chatter)) {
            val began = System.nanoTime()
            val outcome = link(port).start("a.gcode", StartOptions())
            assertTrue("$name: $outcome", outcome is StartOutcome.Unknown)
            assertTrue("$name: ended by its deadline", (System.nanoTime() - began) / 1_000_000 < 3500)
        }
    }
}

/** The read-back against a server that answers with the wrong piece. */
class U1ReadBackTest {
    private fun server(answer: (String) -> ByteArray): Int {
        val listener = java.net.ServerSocket(0, 8, java.net.InetAddress.getLoopbackAddress())
        thread(isDaemon = true) { listener.use { l -> repeat(8) { try { l.accept().use { s ->
            val input = s.getInputStream(); val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) { val b = input.read(); if (b < 0) break; head.append(b.toChar()) }
            s.getOutputStream().write(answer(head.toString())); s.getOutputStream().flush()
        } } catch (e: Exception) {} } } }
        return listener.localPort
    }
    private val content = ByteArray(1000) { (it % 251).toByte() }
    private val digest = java.security.MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }
    private fun http(status: String, headers: String, body: ByteArray) = ("HTTP/1.1 $status\r\nContent-Length: ${body.size}\r\nConnection: close\r\n$headers\r\n").toByteArray() + body
    private fun range(request: String): Pair<Int, Int> = Regex("Range: bytes=(\\d+)-(\\d+)").find(request)!!.let { it.groupValues[1].toInt() to it.groupValues[2].toInt() }
    private fun read(port: Int, expected: Long = 1000) = U1HttpLink("http://127.0.0.1:$port", readBackChunk = 400).readBackSha256("a.gcode", expected)

    @Test fun theFileIsReadBackPieceByPiece() {
        val honest = server { request -> val (a, b) = range(request); http("206 Partial Content", "Content-Range: bytes $a-$b/1000\r\n", content.copyOfRange(a, b + 1)) }
        assertEquals(digest, read(honest))
        val whole = server { http("200 OK", "", content) }
        assertEquals("a server that ignores ranges, at exactly the expected length", digest, read(whole))
    }

    @Test fun aPieceThatIsNotThePieceAskedForIsNotTheFile() {
        val alwaysFirst = server { request -> val (a, b) = range(request); http("206 Partial Content", "Content-Range: bytes 0-${b - a}/1000\r\n", content.copyOfRange(0, b - a + 1)) }
        val noRange = server { request -> val (a, b) = range(request); http("206 Partial Content", "", content.copyOfRange(a, b + 1)) }
        val longerFile = server { request -> val (a, b) = range(request); http("206 Partial Content", "Content-Range: bytes $a-$b/1001\r\n", content.copyOfRange(a, b + 1)) }
        val tooMuch = server { http("200 OK", "", content + byteArrayOf(1)) }
        val tooLittle = server { http("200 OK", "", content.copyOfRange(0, 999)) }
        val missing = server { http("404 Not Found", "", ByteArray(0)) }
        for ((name, port) in listOf("always the first piece" to alwaysFirst, "no Content-Range" to noRange, "a longer file" to longerFile, "one byte more" to tooMuch, "one byte less" to tooLittle, "missing" to missing))
            assertNull(name, read(port))
    }
}

/**
 * The whole sequence over the real network code against the U1 simulator (bridge/sim/u1sim.py), with the simulator's
 * faults. Runs only where U1SIM_URL names a running simulator; never against a real printer.
 */
class StartSequenceOnSimulatorTest {
    private val sim: String = System.getenv("U1SIM_URL") ?: ""
    private val gcode: File = File(Files.createTempDirectory("prepared").toFile(), "cube.gcode").also {
        it.writeText("; printer_model = Snapmaker U1\n; nozzle_diameter = 0.4,0.4,0.4,0.4\nG28\n" + "G1 X1\n".repeat(20000))
    }

    private fun post(path: String, body: String = "{}") {
        val http = URL(sim + path).openConnection() as HttpURLConnection
        http.requestMethod = "POST"; http.doOutput = true; http.setRequestProperty("Content-Type", "application/json")
        http.outputStream.use { it.write(body.toByteArray()) }
        assertTrue("$path: ${http.responseCode}", http.responseCode in 200..299); http.disconnect()
    }
    private fun state(): JSONObject = JSONObject(URL("$sim/sim/state").readText())
    private class Device(sim: String) {
        val dir: File = Files.createTempDirectory("jobs").toFile()
        val journal = JobJournal(dir, channelDirectorySync)
        val link = U1HttpLink(sim, replyMillis = 3_000)
        val sequence = StartSequence(journal, PrinterLocks(), sleep = { Thread.sleep(200) }, confirmSeconds = 10, reconcileSeconds = 10)
        fun job(): Job = journal.loadAll().jobs.single()
    }
    private fun request(start: Boolean = true) = SendRequest("cube.gcode", gcode, start, StartOptions(listOf(0), bedLevel = false))

    @Before fun fresh() { assumeTrue("no simulator named in U1SIM_URL", sim.isNotEmpty()); post("/sim/reset") }

    @Test fun sentCheckedAndStartedOnce() {
        val phone = Device(sim)
        val result = phone.sequence.send(phone.link, request())
        assertTrue(result.sentence, result.ok)
        assertEquals(JobState.PRINTING, phone.job().state); assertEquals(phone.job().sha256, phone.job().uploadedSha256)
        val s = state()
        assertEquals(1, s.getInt("startRequests")); assertEquals(1, s.getInt("startsExecuted"))
        assertEquals(phone.job().remotePath, s.getJSONObject("printStats").getString("filename"))
    }

    @Test fun aStartLostWhileAnotherDevicesPrintBeginsIsNotStartedAndNotHeld() {
        // The race as it happens: this phone's Start is lost on the way, and in the same moment a print is started from
        // somewhere else. The other file is put on the printer first, as another device would have.
        assertNull(U1HttpLink(sim).upload("someone-elses-benchy.gcode", gcode))
        post("/sim/fault", """{"lose_start":1}""")
        val elsewhere = Thread {
            val until = System.currentTimeMillis() + 20_000
            // The simulator drops a lost Start before it counts it, so the sign that it came is the fault having been used up.
            while (System.currentTimeMillis() < until && state().getJSONObject("faults").getInt("lose_start") > 0) Thread.sleep(100)
            post("/sim/play", """{"name":"someone-elses-benchy.gcode"}""")
        }.also { it.start() }
        val phone = Device(sim)
        val result = phone.sequence.send(phone.link, request())
        elsewhere.join()
        assertFalse(result.sentence, result.ok)
        assertEquals(JobState.OTHER_PRINT, phone.job().state); assertFalse(phone.job().unresolved)
        assertTrue(result.sentence, result.sentence.contains("someone-elses-benchy.gcode"))
        assertEquals("someone-elses-benchy.gcode", state().getJSONObject("printStats").getString("filename").substringAfterLast('/'))
        // Nothing holds the printer: once that print has ended, the same phone sends and starts.
        post("/sim/finish", """{"state":"complete"}""")
        val again = phone.sequence.send(phone.link, request())
        assertTrue(again.sentence, again.ok); assertEquals(2, phone.journal.loadAll().jobs.size)
    }

    @Test fun sentAndCheckedWithoutAStart() {
        val phone = Device(sim)
        assertTrue(phone.sequence.send(phone.link, request(start = false)).ok)
        assertEquals(JobState.UPLOADED, phone.job().state); assertEquals(0, state().getInt("startRequests"))
    }

    @Test fun aLargeFileIsReadBackInPieces() {
        val phone = Device(sim)
        val link = U1HttpLink(sim, readBackChunk = 4096)
        assertNull(link.upload("big.gcode", gcode))
        assertEquals(sha256Hex(gcode), link.readBackSha256("big.gcode", gcode.length()))
        assertNull("one byte short is not the file", link.readBackSha256("big.gcode", gcode.length() + 1))
        assertFalse(sha256Hex(gcode) == link.readBackSha256("big.gcode", gcode.length() - 1))
        assertNull(link.readBackSha256("missing.gcode", 10))
        assertTrue(phone.journal.loadAll().jobs.isEmpty())
    }

    @Test fun anUploadCutShortStartsNothing() {
        post("/sim/fault", """{"drop_upload":1}""")
        val phone = Device(sim)
        val result = phone.sequence.send(phone.link, request())
        assertFalse(result.ok); assertEquals(JobState.FAILED, phone.job().state); assertEquals(0, state().getInt("startRequests"))
    }

    /** The start ran and its answer never arrived, in each way the simulator can lose it. */
    @Test fun aStartWhoseAnswerIsLostIsBoundFromThePrintersStateAndNeverSentAgain() {
        for (fault in listOf("drop_start_ack", "silent_start", "unanswered_start", "stall_start_reply")) {
            post("/sim/reset"); post("/sim/fault", """{"$fault":1}""")
            val phone = Device(sim)
            val result = phone.sequence.send(phone.link, request())
            assertTrue("$fault: ${result.sentence}", result.ok)
            assertEquals(fault, JobState.PRINTING, phone.job().state); assertTrue(fault, phone.job().recoveredFromLostAck)
            val s = state()
            assertEquals(fault, 1, s.getInt("startRequests")); assertEquals(fault, 1, s.getInt("startsExecuted"))
        }
    }

    @Test fun aStartThatNeverReachedThePrinterIsHeldAndNotSentAgain() {
        post("/sim/fault", """{"lose_start":1}""")
        val phone = Device(sim)
        val first = phone.sequence.send(phone.link, request())
        assertFalse(first.ok); assertEquals(JobState.HELD, phone.job().state)
        assertEquals(0, state().getInt("startsExecuted"))
        // The printer is idle and would take a start now. None is sent: only a person can settle a held job.
        val second = phone.sequence.send(phone.link, request())
        assertFalse(second.ok); assertTrue(second.sentence.contains("never confirmed"))
        assertEquals(0, state().getInt("startRequests")); assertEquals(0, state().getInt("startsExecuted"))
    }

    @Test fun aBusyPrinterIsSentNothing() {
        val desktop = Device(sim)
        assertTrue(desktop.sequence.send(desktop.link, request()).ok)
        val phone = Device(sim)
        val result = phone.sequence.send(phone.link, request())
        assertFalse(result.ok); assertTrue(result.sentence, result.sentence.contains("The printer is printing")); assertTrue(phone.journal.loadAll().jobs.isEmpty())
        assertEquals(1, state().getInt("startRequests"))
    }

    /** Contract section 8 point 7: two devices, each with its own records and its own lock, start at the same moment. */
    @Test fun twoDevicesStartingAtOnceRunExactlyOnePrint() {
        repeat(5) { round ->
            post("/sim/reset")
            val devices = listOf(Device(sim), Device(sim))
            val gate = CyclicBarrier(2)
            val results = arrayOfNulls<SendResult>(2)
            devices.mapIndexed { i, device -> thread { gate.await(); results[i] = device.sequence.send(device.link, request()) } }.forEach { it.join() }
            val jobs = devices.map { it.job() }
            val s = state()
            assertEquals("round $round: one print", 1, s.getInt("startsExecuted"))
            assertEquals("round $round: one device printing: ${jobs.map { it.state }}", 1, jobs.count { it.state == JobState.PRINTING })
            val loser = jobs.single { it.state != JobState.PRINTING }
            assertEquals("round $round: ${loser.message}", JobState.FAILED, loser.state); assertFalse(loser.unresolved)
            val winner = jobs.single { it.state == JobState.PRINTING }
            assertEquals("the printer runs the winner's own file", winner.remotePath, s.getJSONObject("printStats").getString("filename"))
            assertTrue("the loser's file is on the printer, unstarted", results.count { it!!.ok } == 1)
        }
    }
}
