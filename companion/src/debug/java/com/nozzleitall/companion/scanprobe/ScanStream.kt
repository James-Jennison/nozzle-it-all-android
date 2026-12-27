package com.nozzleitall.companion.scanprobe

import java.io.File
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject

/** What the probe showed and did, one JSON object a line, in the app's own files. */
class ScanLog(filesDir: File) {
    val file: File = File(File(filesDir, "scanprobe").apply { mkdirs() }, "run-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".jsonl")
    private var out: Writer? = null

    @Synchronized fun write(event: String, data: JSONObject = JSONObject()) {
        try {
            val w = out ?: java.io.FileOutputStream(file, true).bufferedWriter().also { out = it }
            w.write(data.put("event", event).put("wallMs", System.currentTimeMillis()).toString()); w.write("\n"); w.flush()
        } catch (_: Exception) {
            // The log is a convenience; the probe goes on without it.
        }
    }

    @Synchronized fun close() { try { out?.close() } catch (_: Exception) { }; out = null }
}

/** The connection to the computer, as a session uses it. */
interface ScanLink {
    val state: String
    val open: Boolean
    /** The connection ended and not by [close]: the receiver closed it, it failed, or it was never made. There is no reconnect. */
    val lost: Boolean
    /** Bytes handed over and not yet written to the network. */
    fun queued(): Long
    /** False when the message was not taken: not connected, or the network is this far behind already. */
    fun send(message: ByteArray): Boolean
    fun send(message: JSONObject): Boolean
    /** Closes after what is queued has been written. */
    fun close()
}

/**
 * The one plain WebSocket to the desktop receiver. No discovery, pairing or TLS in this step: the address is typed, and
 * what is sent can be read by anyone on the same network. [queueLimit] is how far behind the network may be before a
 * message is refused.
 */
class ScanStream(host: String, port: Int, private val log: ScanLog, private val queueLimit: Long = QUEUE_LIMIT, private val received: (String) -> Unit = {}) : ScanLink {
    private val client = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).pingInterval(10, TimeUnit.SECONDS).build()
    @Volatile override var state: String = "connecting"; private set
    @Volatile override var open = false; private set
    @Volatile override var lost = false; private set
    @Volatile private var closing = false

    private val socket: WebSocket = client.newWebSocket(Request.Builder().url("http://$host:$port/").build(), object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) { open = true; say("connected") }
        override fun onMessage(webSocket: WebSocket, text: String) = received(text)
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { gone(); webSocket.close(1000, null); say("closed by the receiver ($code)") }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { gone(); say("closed") }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { gone(); say("failed: ${t.javaClass.simpleName}: ${t.message}") }
    })

    private fun gone() { open = false; if (!closing) lost = true }

    private fun say(words: String) { state = words; log.write("stream", JSONObject().put("state", words)) }

    override fun queued(): Long = socket.queueSize()
    override fun send(message: ByteArray): Boolean = open && socket.queueSize() + message.size <= queueLimit && socket.send(message.toByteString())
    override fun send(message: JSONObject): Boolean = open && socket.send(message.toString())
    override fun close() { closing = true; open = false; socket.close(1000, "done"); client.dispatcher.executorService.shutdown() }

    private companion object { const val QUEUE_LIMIT = 8L * 1024 * 1024 }
}
