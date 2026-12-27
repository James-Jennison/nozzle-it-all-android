package com.nozzleitall.companion.scanprobe

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.os.SystemClock
import android.util.Size
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

private const val PREVIEW_EVERY_MS = 200L
private const val STILL_SHARPNESS_LONG_SIDE = 2000

/**
 * The back camera through CameraX: an analysis stream for the color preview and its sharpness, and a full-size JPEG
 * still on request. No ARCore. Bound to [owner]'s lifecycle from [start] to [stop]. The provider is only touched on the
 * main thread; pictures are handled on a thread of their own. [displayRotation] is asked on the main thread.
 */
@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
class CameraXFrameSource(private val context: Context, private val owner: LifecycleOwner, private val displayRotation: () -> Int) : FrameSource {
    override val kind = "camerax"
    private val state = MutableStateFlow(SourceState())
    override val states: StateFlow<SourceState> = state

    private val main = ContextCompat.getMainExecutor(context)
    // After [close] CameraX may still hand this thread a cancelled capture: it is dropped, not thrown back at CameraX.
    private val worker = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue(), ThreadPoolExecutor.DiscardPolicy())
    @Volatile private var listener: (PreviewFrame) -> Unit = {}

    // Main thread only.
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var analysis: ImageAnalysis? = null
    private var capture: ImageCapture? = null
    private var facts: SensorFacts? = null
    private var rotationNeeded = 90
    private var wantLock = true
    private val hold = FocusHold()
    private var closed = false
    /** Raised by every start and stop: what was begun before is dropped. */
    private var generation = 0
    private var lastPreviewMs = 0L

    /** What the camera reported of recent captures, by sensor time. */
    private val results = LinkedHashMap<Long, JSONObject>()

    override fun onPreview(listener: (PreviewFrame) -> Unit) { this.listener = listener }

    private fun withProvider(work: (ProcessCameraProvider) -> Unit) {
        val asked = ProcessCameraProvider.getInstance(context)
        asked.addListener({
            try {
                if (!closed) work(asked.get().also { provider = it })
            } catch (e: Exception) { fail("The camera could not be used: ${e.javaClass.simpleName}: ${e.message}") }
        }, main)
    }

    private fun fail(words: String) { state.update { it.copy(phase = SourcePhase.FAILED, problem = words) } }

    override fun prepare() = main.execute { withProvider { read(it) } }

    /** The sizes and the lens, read without opening the camera. */
    private fun read(provider: ProcessCameraProvider) {
        if (!provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) { fail("This phone reports no back camera."); return }
        val info = Camera2CameraInfo.from(provider.getCameraInfo(CameraSelector.DEFAULT_BACK_CAMERA))
        fun <T> ask(key: CameraCharacteristics.Key<T>): T? = info.getCameraCharacteristic(key)
        val map = ask(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val standard = map?.getOutputSizes(ImageFormat.JPEG).orEmpty().map { Resolution(it.width, it.height) }
        val high = map?.getHighResolutionOutputSizes(ImageFormat.JPEG).orEmpty().map { Resolution(it.width, it.height) }
        val sizes = orderResolutions(standard, high)
        val pixels = ask(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val physical = ask(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val active = ask(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val before = ask(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)
        val focals = ask(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        val calibration = ask(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)?.toList()
        facts = SensorFacts(pixels?.width ?: 0, pixels?.height ?: 0, physical?.width ?: 0f, physical?.height ?: 0f, active?.width() ?: 0, active?.height() ?: 0,
            before?.width() ?: 0, before?.height() ?: 0, focals?.firstOrNull() ?: 0f, calibration)
        val description = JSONObject().put("cameraId", info.cameraId)
            .put("hardwareLevel", ask(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL))
            .put("sensorOrientation", ask(CameraCharacteristics.SENSOR_ORIENTATION))
            .put("pixelArray", pixels?.toString()).put("physicalSizeMm", physical?.toString()).put("activeArray", active?.toShortString())
            .put("preCorrectionActiveArray", before?.toShortString()).put("focalLengthsMm", focals?.let { f -> JSONArray(f.map { it.toDouble() }) })
            .put("lensIntrinsicCalibration", calibration?.let { c -> JSONArray(c.map { it.toDouble() }) })
            .put("lensDistortion", ask(CameraCharacteristics.LENS_DISTORTION)?.let { d -> JSONArray(d.map { it.toDouble() }) })
            .put("jpegSizes", JSONArray(sizes.map { it.id }))
        state.update {
            it.copy(resolutions = sizes, cameraId = info.cameraId, description = description,
                problem = if (sizes.isEmpty()) "The camera lists no JPEG sizes." else if (it.phase == SourcePhase.FAILED) null else it.problem,
                phase = if (sizes.isEmpty()) SourcePhase.FAILED else if (it.phase == SourcePhase.FAILED) SourcePhase.CLOSED else it.phase)
        }
    }

    override fun start(options: SourceOptions) = main.execute {
        val mine = ++generation
        state.update { it.copy(phase = SourcePhase.OPENING, problem = null, lock = "", lockMissed = false) }
        withProvider { p -> if (mine == generation) bind(p, options) }
    }

    private fun bind(provider: ProcessCameraProvider, options: SourceOptions) {
        if (state.value.resolutions.isEmpty()) read(provider)
        val size = chooseResolution(state.value.resolutions, options.resolutionId) ?: return
        val ratio = size.width.toDouble() / size.height
        val wide = kotlin.math.abs(ratio - 16.0 / 9) < kotlin.math.abs(ratio - 4.0 / 3)
        val shape = AspectRatioStrategy(if (wide) AspectRatio.RATIO_16_9 else AspectRatio.RATIO_4_3, AspectRatioStrategy.FALLBACK_RULE_AUTO)
        val rotation = displayRotation()
        val wanted = Size(size.width, size.height)
        val stills = ResolutionSelector.Builder().setAspectRatioStrategy(shape)
            // The chosen size first; the rest stays as CameraX ordered it, for a phone that cannot give it here.
            .setResolutionFilter { sizes, _ -> sizes.filter { it == wanted } + sizes.filter { it != wanted } }
        if (size.high) stills.setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
        val builder = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY).setJpegQuality(options.jpegQuality.coerceIn(1, 100))
            .setTargetRotation(rotation).setResolutionSelector(stills.build())
        Camera2Interop.Extender(builder).setSessionCaptureCallback(object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) = remember(result)
        })
        val still = builder.build()
        val frames = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .setTargetRotation(rotation)
            .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(shape)
                .setResolutionStrategy(ResolutionStrategy(Size(1280, if (wide) 720 else 960), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)).build())
            .build()
        frames.setAnalyzer(worker, ::analyze)
        release()
        wantLock = options.lockFocus
        val bound = provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, frames, still)
        camera = bound; analysis = frames; capture = still
        rotationNeeded = bound.cameraInfo.getSensorRotationDegrees(rotation)
        bound.cameraInfo.cameraState.observe(owner) { now -> if (camera === bound) cameraState(now) }
    }

    private fun cameraState(now: CameraState) {
        val words = now.error?.let { error ->
            when (error.code) {
                CameraState.ERROR_CAMERA_IN_USE, CameraState.ERROR_MAX_CAMERAS_IN_USE -> "The camera is in use by another app."
                CameraState.ERROR_CAMERA_DISABLED -> "The camera is switched off on this phone."
                CameraState.ERROR_DO_NOT_DISTURB_MODE_ENABLED -> "Turn Do Not Disturb off to open the camera."
                CameraState.ERROR_CAMERA_FATAL_ERROR -> "The camera failed. End the session and start again."
                else -> "The camera reported error ${error.code}."
            }
        }
        val open = now.type == CameraState.Type.OPEN
        // Focus metering does not outlive a closed camera for certain: hold again at the next still.
        if (hold.camera(open)) {
            letGo()
            state.update { it.copy(lock = "", lockMissed = false) }
        }
        state.update {
            it.copy(phase = if (open) SourcePhase.OPEN else if (words != null) SourcePhase.FAILED else SourcePhase.OPENING, problem = if (open) null else words)
        }
    }

    /** Unbinds what this object bound, and nothing else. */
    private fun release() {
        letGo()
        hold.unbound()
        camera?.cameraInfo?.cameraState?.removeObservers(owner)
        analysis?.clearAnalyzer()
        val bound = listOfNotNull(analysis, capture)
        if (bound.isNotEmpty()) provider?.unbind(*bound.toTypedArray())
        camera = null; analysis = null; capture = null
    }

    override fun stop() = main.execute {
        generation++
        release()
        state.update { it.copy(phase = SourcePhase.CLOSED, problem = null, lock = "", lockMissed = false) }
    }

    override fun close() = main.execute {
        generation++
        release()
        closed = true
        listener = {}
        worker.shutdown()
        state.update { it.copy(phase = SourcePhase.CLOSED) }
    }

    private fun analyze(image: ImageProxy) {
        image.use {
            val now = SystemClock.elapsedRealtime()
            if (now - lastPreviewMs < PREVIEW_EVERY_MS) return
            lastPreviewMs = now
            val from = SystemClock.elapsedRealtimeNanos()
            // Even sizes: the color planes are half each way.
            val w = it.width and 1.inv(); val h = it.height and 1.inv()
            fun plane(index: Int, width: Int, height: Int) = it.planes[index].let { p -> packPlane(p.buffer, width, height, p.rowStride, p.pixelStride) }
            val y = plane(0, w, h)
            val small = previewArgb(y, plane(1, w / 2, h / 2), plane(2, w / 2, h / 2), w, h, rotation = it.imageInfo.rotationDegrees)
            listener(PreviewFrame(small, centerSharpness(y, w, h), it.imageInfo.timestamp, (SystemClock.elapsedRealtimeNanos() - from) / 1e6))
        }
    }

    private fun remember(result: TotalCaptureResult) {
        val at = result.get(TotalCaptureResult.SENSOR_TIMESTAMP) ?: return
        val data = JSONObject()
            .put("exposureNs", result.get(TotalCaptureResult.SENSOR_EXPOSURE_TIME)).put("iso", result.get(TotalCaptureResult.SENSOR_SENSITIVITY))
            .put("focalLengthMm", result.get(TotalCaptureResult.LENS_FOCAL_LENGTH)?.toDouble()).put("aperture", result.get(TotalCaptureResult.LENS_APERTURE)?.toDouble())
            .put("focusDistanceDiopters", result.get(TotalCaptureResult.LENS_FOCUS_DISTANCE)?.toDouble())
            .put("afState", result.get(TotalCaptureResult.CONTROL_AF_STATE)).put("aeState", result.get(TotalCaptureResult.CONTROL_AE_STATE))
            .put("aeLock", result.get(TotalCaptureResult.CONTROL_AE_LOCK)).put("awbLock", result.get(TotalCaptureResult.CONTROL_AWB_LOCK))
        synchronized(results) {
            results[at] = data
            while (results.size > 64) results.remove(results.keys.first())
        }
    }

    override fun capture(result: (Result<CapturedStill>) -> Unit) = main.execute {
        val mine = generation
        // A press given up on may still be focusing: it takes no picture and says nothing of the lock.
        val press = hold.press()
        val take = {
            val use = capture
            if (mine == generation && hold.current(press) && use != null) shoot(use, result)
        }
        if (capture == null) result(Result.failure(IllegalStateException("the camera is not open")))
        else if (wantLock && !hold.held) lock(mine, press, take) else take()
    }

    /** Focuses and meters on the middle and, when that worked, keeps the focus and holds exposure and white balance. */
    private fun lock(mine: Int, press: Int, then: () -> Unit) {
        val bound = camera ?: return then()
        val since = hold.locking()
        fun settle(focused: Boolean, exposureLocked: Boolean, words: String) {
            if (!hold.locked(since, focused, exposureLocked)) letGo()
            else state.update { it.copy(lock = words, lockMissed = !hold.held) }
            then()
        }
        fun stale() = mine != generation || !hold.current(press)
        try {
            val point = SurfaceOrientedMeteringPointFactory(1f, 1f).createPoint(0.5f, 0.5f)
            val focus = bound.cameraControl.startFocusAndMetering(FocusMeteringAction.Builder(point).disableAutoCancel().build())
            focus.addListener({
                if (stale()) return@addListener
                val focused = runCatching { focus.get().isFocusSuccessful }.getOrDefault(false)
                // Exposure is not held on a focus that failed: the next still finds both again.
                if (!focused) { settle(false, false, lockWords(false, false)); return@addListener }
                val held = Camera2CameraControl.from(bound.cameraControl).setCaptureRequestOptions(CaptureRequestOptions.Builder()
                    .setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, true).setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, true).build())
                held.addListener({
                    if (stale()) return@addListener
                    val applied = runCatching { held.get() }.isSuccess
                    settle(true, applied, lockWords(true, applied))
                }, main)
            }, main)
        } catch (e: Exception) {
            settle(false, false, "lock not possible: ${e.javaClass.simpleName}")
        }
    }

    override fun unlock() = main.execute {
        letGo()
        state.update { it.copy(lock = "", lockMissed = false) }
    }

    private fun letGo() {
        hold.release()
        val bound = camera ?: return
        runCatching {
            bound.cameraControl.cancelFocusAndMetering()
            Camera2CameraControl.from(bound.cameraControl).clearCaptureRequestOptions()
        }
    }

    private fun shoot(use: ImageCapture, result: (Result<CapturedStill>) -> Unit) {
        val needed = rotationNeeded
        val sensor = facts
        val lockWords = state.value.lock
        use.takePicture(worker, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) = result(runCatching { image.use { still(it, needed, sensor, lockWords) } })
            override fun onError(exception: ImageCaptureException) = result(Result.failure(IllegalStateException("capture error ${exception.imageCaptureError}: ${exception.message}")))
        })
    }

    private fun still(image: ImageProxy, needed: Int, sensor: SensorFacts?, lockWords: String): CapturedStill {
        check(image.format == ImageFormat.JPEG) { "the camera gave format ${image.format}, not JPEG" }
        val buffer = image.planes[0].buffer
        val jpeg = ByteArray(buffer.remaining()).also { buffer.get(it) }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        check(bounds.outWidth > 0 && bounds.outHeight > 0) { "the JPEG could not be read" }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > STILL_SHARPNESS_LONG_SIDE) sample *= 2
        val bitmap = checkNotNull(BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = sample })) { "the JPEG could not be decoded" }
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val sharp = centerSharpness(lumaFromArgb(pixels), bitmap.width, bitmap.height)
        bitmap.recycle()
        val at = image.imageInfo.timestamp
        val remaining = image.imageInfo.rotationDegrees
        val intrinsics = sensor?.let { jpegIntrinsics(it, bounds.outWidth, bounds.outHeight, needed, remaining) }
        val metadata = synchronized(results) { results[at]?.let { JSONObject(it.toString()) } } ?: JSONObject()
        val crop = image.cropRect
        metadata.put("sensorToUprightDegrees", needed).put("cropRect", crop.toShortString()).put("focusLock", lockWords)
        return CapturedStill(jpeg, bounds.outWidth, bounds.outHeight, remaining, at, sharp, intrinsics?.first, intrinsics?.second, metadata)
    }
}
