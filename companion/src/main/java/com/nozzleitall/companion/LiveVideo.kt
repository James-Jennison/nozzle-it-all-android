package com.nozzleitall.companion

import android.annotation.SuppressLint
import android.graphics.BitmapFactory
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import net.jamesjennison.klippercompanion.ApiFailure
import net.jamesjennison.klippercompanion.Camera
import net.jamesjennison.klippercompanion.Moonraker
import net.jamesjennison.klippercompanion.cameraResponse
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.json.JSONTokener

/** How a camera's moving picture can be shown by this app, going by what the printer says the camera is. */
enum class VideoKind {
    /** camera-streamer's WebRTC, as on the Snapmaker U1. */
    WEBRTC,
    /** A stream of JPEG pictures over one connection, as most Klipper printers have. */
    MJPEG,
    /** No moving picture this app can show: still pictures are used. */
    NONE
}

fun videoKind(camera: Camera): VideoKind = when {
    camera.stream.isBlank() -> VideoKind.NONE
    camera.service == "webrtc-camerastreamer" -> VideoKind.WEBRTC
    camera.service.startsWith("mjpegstreamer") -> VideoKind.MJPEG
    else -> VideoKind.NONE
}

/** Of a printer's cameras, the one to show: the first with a moving picture this app can show, else the first with still pictures. */
fun cameraToShow(cameras: List<Camera>): Camera? =
    cameras.firstOrNull { videoKind(it) != VideoKind.NONE } ?: cameras.firstOrNull { it.snapshot.isNotBlank() }

/** What a player says about itself. [pictures] goes up with every picture shown; it is how "nothing is coming" is told. */
data class VideoState(val playing: Boolean = false, val pictures: Long = 0)

/**
 * The next whole JPEG picture from a stream of them. Bounded: a stream that holds no picture within [maximum] bytes, or
 * a picture larger than that, is an error and not a reason to keep reading. Nothing in the stream is run or interpreted.
 */
fun nextJpeg(input: InputStream, maximum: Int = 2_000_000): ByteArray {
    var previous = -1; var scanned = 0
    while (true) {
        val byte = input.read(); if (byte < 0) throw ApiFailure("The camera's stream ended.")
        if (++scanned > maximum) throw ApiFailure("The camera's stream holds no picture.")
        if (previous == 0xFF && byte == 0xD8) break
        previous = byte
    }
    val frame = ByteArrayOutputStream().apply { write(0xFF); write(0xD8) }; previous = 0xD8
    while (frame.size() < maximum) {
        val byte = input.read(); if (byte < 0) throw ApiFailure("The camera's stream ended inside a picture.")
        frame.write(byte); if (previous == 0xFF && byte == 0xD9) return frame.toByteArray(); previous = byte
    }
    throw ApiFailure("A picture from the camera is too large.")
}

/** Lets at most fifteen pictures a second through to the screen; the rest are read and dropped, so the stream never falls behind. */
internal class FrameGate {
    private var last: Long? = null
    fun accept(nowNanos: Long): Boolean { if (last?.let { nowNanos - it < 66_666_667L } == true) return false; last = nowNanos; return true }
}

/**
 * Reads the camera's stream of pictures at [stream] and hands each one on, at most fifteen a second, until it is
 * cancelled or the stream fails, which it says by throwing. [client] must not follow redirects by itself.
 */
suspend fun readPictures(client: OkHttpClient, address: String, stream: String, onPicture: suspend (android.graphics.Bitmap) -> Unit) {
    cameraResponse(client, address, stream).use { response ->
        if (!response.isSuccessful || response.header("Content-Type")?.startsWith("multipart/x-mixed-replace", true) != true) throw ApiFailure("Not a stream of pictures.")
        val input = response.body?.byteStream()?.buffered() ?: throw ApiFailure("No stream.")
        val gate = FrameGate()
        while (true) {
            val bytes = nextJpeg(input); kotlin.coroutines.coroutineContext.ensureActive()
            if (!gate.accept(System.nanoTime())) continue
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth !in 1..8192 || bounds.outHeight !in 1..8192) throw ApiFailure("A picture of a size this app does not show.")
            val options = BitmapFactory.Options().apply { inSampleSize = maxOf(1, maxOf(bounds.outWidth, bounds.outHeight) / 1280) }
            onPicture(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: throw ApiFailure("A picture that could not be read."))
        }
    }
}

/**
 * The camera's stream of JPEG pictures, shown as they come. It only reads; the address is checked by the printer
 * clients' own rule (the printer's own host, plain http only on the home network) before anything is opened.
 */
@Composable
fun MjpegVideo(address: String, camera: Camera, modifier: Modifier, description: String, onState: (VideoState) -> Unit) {
    val report by rememberUpdatedState(onState)
    var bitmap by remember(address, camera.stream) { mutableStateOf<android.graphics.Bitmap?>(null) }
    val client = remember(address, camera.stream) { OkHttpClient.Builder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false).build() }
    DisposableEffect(address, camera.stream) { onDispose { client.dispatcher.cancelAll(); client.connectionPool.evictAll() } }
    LaunchedEffect(address, camera.stream) {
        var shown = 0L
        withContext(Dispatchers.IO) {
            while (isActive) {
                try { readPictures(client, address, camera.stream) { decoded -> shown++; withContext(Dispatchers.Main) { bitmap = decoded; report(VideoState(true, shown)) } } }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { withContext(Dispatchers.Main) { report(VideoState(false, shown)) }; delay(3000) }
            }
        }
    }
    Box(modifier) { bitmap?.let { Image(it.asImageBitmap(), description, Modifier.matchParentSize(), contentScale = ContentScale.Fit) } }
}

/**
 * camera-streamer's WebRTC video, played by the phone's own web view from a page that is part of this app
 * (assets/camera.html). The page may talk to the camera's one address and to nothing else: every other request it
 * could make is answered with nothing, it cannot navigate, and it has no access to files or storage.
 *
 * What is trusted and what is not: the page and its script are this app's. The printer supplies only the answers to
 * the signalling requests, which the script hands to the web view's own WebRTC and never runs as script. The page is
 * given the camera's address as its own so that those requests are not cross-site. What remains is what WebRTC itself
 * allows a camera to do: name network addresses for the video to come from. It can receive video and nothing else
 * (one receive-only video line, no microphone, no camera of the phone's).
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebRtcVideo(address: String, camera: Camera, modifier: Modifier, description: String, onState: (VideoState) -> Unit) {
    val report by rememberUpdatedState(onState)
    val endpoint = remember(address, camera.stream) { try { Moonraker.cameraUrl(address, camera.stream) } catch (e: Exception) { null } }
    if (endpoint == null) { LaunchedEffect(Unit) { report(VideoState(false, 0)) }; Box(modifier); return }
    val context = LocalContext.current
    var web by remember(endpoint) { mutableStateOf<WebView?>(null) }
    val url = endpoint.toString()
    val html = remember(endpoint) {
        val origin = endpoint.newBuilder().encodedPath("/").query(null).build().toString().trimEnd('/')
        context.assets.open("camera.html").bufferedReader().use { it.readText() }.replace("__ORIGIN__", origin).replace("__ENDPOINT__", JSONObject.quote(url))
    }
    AndroidView(modifier = modifier, factory = { ctx ->
        WebView(ctx).apply {
            layoutParams = android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundColor(android.graphics.Color.BLACK)
            contentDescription = description
            settings.javaScriptEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = false; settings.allowContentAccess = false
            settings.domStorageEnabled = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    // The one request let through: the signalling POST to the camera's own address, compared as addresses and
                    // not as text, so that a different spelling of the same address is not turned away.
                    if (request.method == "POST" && request.url.toString().toHttpUrlOrNull() == endpoint) return null
                    return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                }
            }
            loadDataWithBaseURL(url, html, "text/html", "UTF-8", null)
            web = this
        }
    }, onRelease = { view ->
        web = null
        view.evaluateJavascript("window.stopCamera && window.stopCamera()", null)
        view.stopLoading(); view.loadUrl("about:blank"); view.onPause(); view.removeAllViews(); view.destroy()
    })
    LaunchedEffect(web) {
        val view = web ?: return@LaunchedEffect
        while (true) {
            delay(1000)
            view.evaluateJavascript("JSON.stringify(window.cameraStats || {})") { raw ->
                try {
                    val text = JSONTokener(raw).nextValue() as? String ?: return@evaluateJavascript
                    val stats = JSONObject(text)
                    report(VideoState(stats.optString("state") == "Playing", stats.optLong("frames")))
                } catch (_: Exception) { }
            }
        }
    }
}
