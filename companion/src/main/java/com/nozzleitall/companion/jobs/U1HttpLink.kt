package com.nozzleitall.companion.jobs

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import org.json.JSONObject

/*
 * A Snapmaker U1 over its home network, as NIA Desktop reaches it (U1LanPrintHost.cpp): status and files over HTTP,
 * the start as one JSON-RPC call on Moonraker's websocket. Each function makes one attempt. Nothing here repeats a
 * request, and the start in particular is written to the socket once.
 */

/** The filament-to-toolhead map as the firmware's MAP_TABLE literal, e.g. "[[0,2],[1,0]]"; unused filaments are left out. */
fun formatMapTable(map: List<Int>): String = map.withIndex().filter { it.value != -1 }.joinToString(",", "[", "]") { "[${it.index},${it.value}]" }

/** The parameters of server.files.start_local_print; the desktop's build_start_local_print_body. Flags go as 0 or 1. */
fun startLocalPrintParams(path: String, options: StartOptions): JSONObject {
    val opts = JSONObject()
    formatMapTable(options.toolheadMap).let { if (it != "[]") opts.put("map_table", it) }
    fun flag(key: String, value: Boolean?) { if (value != null) opts.put(key, if (value) 1 else 0) }
    flag("bed_level", options.bedLevel); flag("flow_calibrate", options.flowCalibrate)
    flag("shaper_calibrate", options.shaperCalibrate); flag("time_lapse_camera", options.timeLapse)
    val body = JSONObject().put("path", path).put("print_plate", 1)
    if (opts.length() > 0) body.put("options", opts)
    return body
}

/** What a start's answer means. A reply that is not standard JSON, or is another request's, is null: keep waiting. */
fun startOutcomeOf(reply: String, requestId: Int): StartOutcome? {
    val json = parseStandardJson(reply) ?: return null
    if ((json.opt("id") as? Number)?.toLong() != requestId.toLong()) return null
    if (json.has("error")) return StartOutcome.Rejected((json.opt("error") as? JSONObject)?.opt("message") as? String ?: "unknown error")
    val result = json.opt("result") as? JSONObject
    if (result != null && result.opt("state") == "error") return StartOutcome.Rejected(result.opt("message") as? String ?: "unknown error")
    return StartOutcome.Accepted
}

/** One part of a path, percent-encoded: everything but letters, digits and - _ . ~ */
internal fun urlPart(part: String): String = buildString {
    for (byte in part.toByteArray(Charsets.UTF_8)) {
        val c = byte.toInt() and 0xFF
        if (c in 0x30..0x39 || c in 0x41..0x5A || c in 0x61..0x7A || c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code) append(c.toChar())
        else append('%').append("%02X".format(c))
    }
}

class U1HttpLink(
    /** "http://host" or "http://host:port". */
    baseUrl: String,
    private val queryMillis: Int = 5_000,
    private val connectMillis: Int = 10_000,
    private val replyMillis: Int = 60_000,
    private val readBackChunk: Int = 4 * 1024 * 1024,
) : PrinterLink {
    private val base = baseUrl.trimEnd('/').let { if (it.contains("://")) it else "http://$it" }
    override val address: String get() = base

    override fun statusText(): String? = try {
        val http = URL(base + U1_STATUS_QUERY).openConnection() as HttpURLConnection
        try {
            http.connectTimeout = queryMillis; http.readTimeout = queryMillis
            if (http.responseCode == 200) http.inputStream.use { readLimited(it, 4 * 1024 * 1024) }?.toString(Charsets.UTF_8) else null
        } finally { http.disconnect() }
    } catch (e: Exception) { null }

    override fun upload(remoteName: String, file: File): String? = try {
        val boundary = "----nia" + java.util.UUID.randomUUID().toString().replace("-", "")
        fun field(name: String, value: String) = "--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n"
        val safeName = remoteName.replace("\"", "%22").replace("\r", "").replace("\n", "")
        val head = (field("root", "gcodes") + field("print", "false") +
            "--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$safeName\"\r\nContent-Type: application/octet-stream\r\n\r\n").toByteArray(Charsets.UTF_8)
        val tail = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
        val http = URL("$base/server/files/upload").openConnection() as HttpURLConnection
        try {
            http.connectTimeout = connectMillis; http.readTimeout = 120_000
            http.requestMethod = "POST"; http.doOutput = true
            http.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            http.setFixedLengthStreamingMode(head.size + file.length() + tail.size)
            http.outputStream.use { out ->
                out.write(head)
                file.inputStream().use { input -> val buffer = ByteArray(256 * 1024); while (true) { val n = input.read(buffer); if (n < 0) break; out.write(buffer, 0, n) } }
                out.write(tail)
            }
            val code = http.responseCode
            if (code in 200..299) null else "the printer answered HTTP $code"
        } finally { http.disconnect() }
    } catch (e: Exception) { e.message ?: e.javaClass.simpleName }

    override fun readBackSha256(remoteName: String, expectedBytes: Long): String? = try {
        val digest = MessageDigest.getInstance("SHA-256")
        val url = "$base/server/files/gcodes/" + remoteName.split('/').joinToString("/") { urlPart(it) }
        var offset = 0L
        var ok = true
        // A server that ignores Range answers 200 with the whole file: taken only as the first answer and only at exactly the expected length.
        while (ok && offset < expectedBytes) {
            val last = minOf(expectedBytes, offset + readBackChunk) - 1
            val http = URL(url).openConnection() as HttpURLConnection
            try {
                http.connectTimeout = queryMillis; http.readTimeout = 120_000
                http.setRequestProperty("Range", "bytes=$offset-$last")
                http.setRequestProperty("Accept-Encoding", "identity")
                val code = http.responseCode
                // A 206 has to say it is the range asked for, of a file of the expected length.
                val range = http.getHeaderField("Content-Range")?.trim()
                val rightRange = range == "bytes $offset-$last/$expectedBytes" || range == "bytes $offset-$last/*"
                val want = if (code == 206 && rightRange) last - offset + 1 else if (code == 200 && offset == 0L) expectedBytes else -1
                val body = if (want < 0) null else http.inputStream.use { readExactlyInto(it, want, digest) }
                if (body == true) offset += want else ok = false
            } finally { http.disconnect() }
        }
        if (ok && offset == expectedBytes) digest.digest().joinToString("") { "%02x".format(it) } else null
    } catch (e: Exception) { null }

    /** True when the stream held exactly [want] bytes, all of which went into [digest]. */
    private fun readExactlyInto(input: InputStream, want: Long, digest: MessageDigest): Boolean {
        val buffer = ByteArray(256 * 1024)
        var got = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            got += n
            if (got > want) return false
            digest.update(buffer, 0, n)
        }
        return got == want
    }

    private fun readLimited(input: InputStream, limit: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (true) { val n = input.read(buffer); if (n < 0) break; if (out.size() + n > limit) return null; out.write(buffer, 0, n) }
        return out.toByteArray()
    }

    override fun start(remoteName: String, options: StartOptions): StartOutcome {
        val requestId = 100_000 + SecureRandom().nextInt(1_900_000_000)
        val request = JSONObject().put("jsonrpc", "2.0").put("method", "server.files.start_local_print")
            .put("params", startLocalPrintParams(remoteName, options)).put("id", requestId).toString()
        val hostPort = base.substringAfter("://")
        // Before the first byte of the request is written the printer cannot have started anything. From then on,
        // anything short of an answer is "unknown" and is settled from the printer's state.
        var writeBegun = false
        var socket: Socket? = null
        try {
            val uri = java.net.URI(base)
            val host = uri.host ?: throw java.io.IOException("the printer's address has no host")
            if (!uri.path.isNullOrEmpty() || uri.query != null) throw java.io.IOException("the printer's address must be a host and a port only")
            val port = if (uri.port > 0) uri.port else 80
            socket = Socket()
            socket.connect(InetSocketAddress(host.removePrefix("[").removeSuffix("]"), port), connectMillis)
            // One deadline for the whole handshake: a printer that takes the connection and then says nothing, or a byte at a time, ends it.
            val handshakeBy = System.nanoTime() + connectMillis * 1_000_000L
            val out = socket.getOutputStream()
            val input = DataInputStream(socket.getInputStream().buffered())
            val key = Base64.getEncoder().encodeToString(ByteArray(16).also { SecureRandom().nextBytes(it) })
            out.write(("GET /websocket HTTP/1.1\r\nHost: $hostPort\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\n\r\n").toByteArray(Charsets.US_ASCII))
            out.flush()
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) {
                if (head.length > 16 * 1024) throw java.io.IOException("the handshake answer is too long")
                val left = (handshakeBy - System.nanoTime()) / 1_000_000L
                if (left <= 0) throw java.net.SocketTimeoutException("the websocket handshake timed out")
                socket.soTimeout = left.toInt().coerceAtLeast(1)
                head.append((input.readUnsignedByte()).toChar())
            }
            val lines = head.toString().split("\r\n")
            if (!lines[0].startsWith("HTTP/1.1 101")) throw java.io.IOException("the printer refused the websocket: " + lines[0])
            val headers = lines.drop(1).mapNotNull { line -> line.indexOf(':').takeIf { it > 0 }?.let { line.substring(0, it).trim().lowercase() to line.substring(it + 1).trim() } }.toMap()
            val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII)))
            if (headers["upgrade"]?.lowercase() != "websocket" || headers["sec-websocket-accept"] != accept) throw java.io.IOException("the answer is not a websocket's")

            val frame = textFrame(request)
            writeBegun = true
            out.write(frame); out.flush()

            // One deadline covers the whole wait, so a printer that goes silent or stalls part-way through a frame ends it as "unknown".
            val deadline = System.nanoTime() + replyMillis * 1_000_000L
            while (true) {
                val text = readMessage(input, out, socket, deadline) ?: continue
                startOutcomeOf(text, requestId)?.let { return it }
            }
        } catch (e: Exception) {
            val why = e.message ?: e.javaClass.simpleName
            return if (writeBegun) StartOutcome.Unknown(why) else StartOutcome.NotSent(why)
        } finally { try { socket?.close() } catch (e: Exception) {} }
    }

    private fun textFrame(text: String, opcode: Int = 1, payload: ByteArray = text.toByteArray(Charsets.UTF_8)): ByteArray {
        val mask = ByteArray(4).also { SecureRandom().nextBytes(it) }
        val out = ByteArrayOutputStream(payload.size + 14)
        out.write(0x80 or opcode)
        when {
            payload.size < 126 -> out.write(0x80 or payload.size)
            payload.size < 65536 -> { out.write(0x80 or 126); out.write(payload.size shr 8); out.write(payload.size and 0xFF) }
            else -> { out.write(0x80 or 127); for (shift in 56 downTo 0 step 8) out.write(((payload.size.toLong() shr shift) and 0xFF).toInt()) }
        }
        out.write(mask)
        for (i in payload.indices) out.write(payload[i].toInt() xor mask[i % 4].toInt())
        return out.toByteArray()
    }

    /** One whole text message, or null for anything else (a ping is answered). Throws when the deadline passes or the socket ends. */
    private fun readMessage(input: DataInputStream, out: java.io.OutputStream, socket: Socket, deadline: Long): String? {
        val message = ByteArrayOutputStream()
        var kind = 0
        while (true) {
            val left = (deadline - System.nanoTime()) / 1_000_000L
            if (left <= 0) throw java.net.SocketTimeoutException("no answer to the Start in time")
            socket.soTimeout = left.toInt().coerceAtLeast(1)
            val b0 = input.readUnsignedByte()
            val b1 = input.readUnsignedByte()
            // Anything a websocket server may not send ends the wait as "unknown": the request has gone out by now.
            if (b0 and 0x70 != 0 || (b0 and 0x0F) !in intArrayOf(0, 1, 2, 8, 9, 10)) throw java.io.IOException("the printer sent something that is not a websocket frame")
            var length = (b1 and 0x7F).toLong()
            if (length == 126L) length = input.readUnsignedShort().toLong() else if (length == 127L) length = input.readLong()
            if (length < 0 || length > 32L * 1024 * 1024) throw java.io.IOException("a frame too large to be an answer")
            val mask = if (b1 and 0x80 != 0) ByteArray(4).also { input.readFully(it) } else null
            val data = ByteArray(length.toInt())
            // Read in pieces so that the deadline holds inside a stalled frame too.
            var got = 0
            while (got < data.size) {
                val remaining = (deadline - System.nanoTime()) / 1_000_000L
                if (remaining <= 0) throw java.net.SocketTimeoutException("no answer to the Start in time")
                socket.soTimeout = remaining.toInt().coerceAtLeast(1)
                val n = input.read(data, got, data.size - got)
                if (n < 0) throw java.io.EOFException("the printer closed the connection")
                got += n
            }
            if (mask != null) for (i in data.indices) data[i] = (data[i].toInt() xor mask[i % 4].toInt()).toByte()
            val opcode = b0 and 0x0F
            when (opcode) {
                8 -> throw java.io.EOFException("the printer closed the connection")
                9 -> { out.write(textFrame("", 10, data)); out.flush(); continue }
                10 -> continue
                0 -> if (kind == 0) throw java.io.IOException("a continuation with nothing to continue")
                else -> { if (kind != 0) throw java.io.IOException("a new message inside an unfinished one"); kind = opcode; message.reset() }
            }
            if (message.size() + data.size > 32 * 1024 * 1024) throw java.io.IOException("a message too large to be an answer")
            message.write(data)
            if (b0 and 0x80 != 0) return if (kind == 1) message.toString("UTF-8") else null   // the caller reads the next message afresh
        }
    }
}
