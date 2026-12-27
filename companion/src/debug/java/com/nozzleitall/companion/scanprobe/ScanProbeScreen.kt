package com.nozzleitall.companion.scanprobe

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.Surface
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.nozzleitall.companion.LocalNia
import com.nozzleitall.companion.Muted
import com.nozzleitall.companion.NiaCard
import com.nozzleitall.companion.NiaTabs
import com.nozzleitall.companion.Numeric
import com.nozzleitall.companion.addressRefusal
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

private fun activityOf(context: Context): Activity? = when (context) { is Activity -> context; is ContextWrapper -> activityOf(context.baseContext); else -> null }
private fun f(value: Double, places: Int = 1) = String.format(Locale.US, "%.${places}f", value)

private enum class Sheet { NONE, SETTINGS, STEPS }

/**
 * The developer's Scan probe: pictures of an object for a desktop receiver, taken on a turntable (the phone's own camera)
 * or in a walk around it (ARCore).
 * The page does not scroll as a whole, and Start, Finish or Stop stay at the bottom in every state.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScanProbeScreen(back: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext
    val log = remember { ScanLog(app.filesDir) }
    val prefs = remember { app.getSharedPreferences("scanprobe", Context.MODE_PRIVATE) }
    var settings by remember { mutableStateOf(ScanSettings.load(prefs)) }
    val change = { next: ScanSettings -> settings = next; next.save(prefs) }
    var problem by remember { mutableStateOf<String?>(null) }
    var sheet by rememberSaveable { mutableStateOf(Sheet.NONE) }
    var leaving by rememberSaveable { mutableStateOf(false) }
    fun allowed() = context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    var granted by remember { mutableStateOf(allowed()) }

    val owner = LocalLifecycleOwner.current
    val view = LocalView.current
    // The Turntable session has a thread of its own. Its camera is bound to this page's lifecycle and opens at Start.
    val thread = remember(owner) { SessionThread("scanprobe-turntable") }
    val turntableSession = remember(owner) {
        TurntableSession(CameraXFrameSource(app, owner) { view.display?.rotation ?: Surface.ROTATION_0 }, log,
            { host, port, reply -> ScanStream(host, port, log, STILL_MESSAGE_LIMIT, reply) }, thread::post, SystemClock::elapsedRealtime,
            android.os.Build.MODEL, { p -> Bitmap.createBitmap(p.pixels, p.width, p.height, Bitmap.Config.ARGB_8888) })
    }
    // ARCore: only while Continuous is chosen.
    var continuous by remember { mutableStateOf<ContinuousController?>(null) }

    val turntableState by turntableSession.states.collectAsState()
    val idle = remember { MutableStateFlow(ProbeState(mode = ScanMode.CONTINUOUS)) }
    val continuousState by (continuous?.session?.states ?: idle).collectAsState()
    val turntable = when { turntableState.running -> true; continuousState.running -> false; else -> settings.mode == ScanMode.TURNTABLE }
    val state = if (turntable) turntableState else continuousState

    fun openContinuous() { activityOf(context)?.let { continuous?.open(it) } }
    fun useCamera() { if (turntable) turntableSession.prepare() else openContinuous() }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { now ->
        granted = now
        if (now) { problem = null; useCamera() } else problem = "The camera was not allowed. It can be allowed in the phone's settings for this app."
    }

    LaunchedEffect(settings.mode) {
        problem = null
        if (settings.mode == ScanMode.TURNTABLE) {
            continuous?.close(); continuous = null
            log.write("phone", JSONObject().put("phone", android.os.Build.MODEL).put("android", android.os.Build.VERSION.RELEASE))
        } else {
            val made = continuous ?: ContinuousController(app, log).also { continuous = it }
            made.check()
        }
    }
    // What the camera offers is read at once when it is already allowed. Nothing is sent before Start.
    LaunchedEffect(turntableSession, settings.mode, granted, continuous?.availability) {
        if (granted && settings.mode == ScanMode.TURNTABLE) turntableSession.prepare()
        else if (granted && continuous?.installed == true) openContinuous()
    }

    SideEffect {
        turntableSession.settings = settings.live()
        continuous?.session?.settings = settings.live()
    }

    fun endAll(reason: String) { turntableSession.end(reason); continuous?.session?.end(reason) }

    // The camera runs only while this page is on screen.
    DisposableEffect(turntableSession, owner) {
        thread.every(50) { turntableSession.tick() }
        val watch = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) endAll("left-app")
            // The permission may have been given in the phone's settings meanwhile.
            if (event == Lifecycle.Event.ON_RESUME) granted = allowed()
        }
        owner.lifecycle.addObserver(watch)
        // The session's close is posted before the thread is shut down, so it still runs.
        onDispose { owner.lifecycle.removeObserver(watch); turntableSession.close(); thread.shutdown() }
    }
    DisposableEffect(Unit) { onDispose { continuous?.close() } }
    // While it runs the screen stays on and does not turn: a turn would rebuild the page and end the run.
    val running = state.running
    DisposableEffect(running) {
        val activity = activityOf(context)
        if (running) { view.keepScreenOn = true; activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED }
        onDispose { view.keepScreenOn = false; if (running) activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
    }
    LaunchedEffect(running, state.checking) {
        if (!running || state.checking) { if (sheet == Sheet.STEPS) sheet = Sheet.NONE }
        if (!running) leaving = false
    }

    val plan = state.plan
    val available = if (turntable) state.source.resolutions.isNotEmpty() else state.configs.isNotEmpty()

    fun leave() {
        when {
            sheet != Sheet.NONE -> sheet = Sheet.NONE
            running -> leaving = true
            else -> back()
        }
    }
    // Composed after the page's own handler, so it comes first: a sheet closes, and a running session is asked about.
    BackHandler(enabled = sheet != Sheet.NONE || running) { leave() }

    fun start() {
        val at = parseHostPort(settings.receiver)
        // The printer clients' rule for plain connections: a local or Tailscale address only.
        problem = if (at == null) "Type the receiver as host:port, for example 192.168.1.20:8765."
            else if (addressRefusal("http://${at.first}:${at.second}") != null) "Only an address on your own network or Tailscale is used."
            else null
        problem?.let { log.write("problem", JSONObject().put("words", it)); sheet = Sheet.SETTINGS }
        if (problem == null && at != null) {
            sheet = Sheet.NONE
            if (!allowed()) { granted = false; ask.launch(Manifest.permission.CAMERA) }
            else if (turntable) turntableSession.start(TurntableStart(at.first, at.second, settings.marks, settings.heights, settings.resolutionId, settings.lockFocus, settings.stillJpegQuality))
            else {
                val config = state.configs.indexOfFirst { it.id == settings.configId }.coerceAtLeast(0)
                continuous?.session?.start(config, settings.depth, settings.autofocus, at.first, at.second)
            }
        }
    }

    // The volume keys take a still while a turntable session is being captured.
    val focus = remember { FocusRequester() }
    val volume = running && turntable && settings.volumeKey && !state.checking && sheet == Sheet.NONE
    LaunchedEffect(volume) { if (volume) runCatching { focus.requestFocus() } }

    val modeWords = if (turntable) "Turntable" else "Continuous"
    val there = if (turntable) plan?.confirmed ?: 0 else state.stored - state.discardedThere
    val here = if (turntable) plan?.taken ?: 0 else state.sent
    val status = when {
        !running && !available -> "Camera not opened"
        !running -> "Ready · not connected"
        state.lost -> "$modeWords · receiver lost"
        state.checking -> "Check · session still open"
        !state.connected -> "$modeWords · connecting"
        here == 0 -> "$modeWords · connected"
        state.acks -> "$modeWords · computer has $there of $here"
        else -> "$modeWords · computer has ?"
    }
    val dot = when { state.lost -> MaterialTheme.colorScheme.error; running && state.connected -> LocalNia.current.status.ready; else -> MaterialTheme.colorScheme.onSurfaceVariant }

    Scaffold(
        modifier = Modifier.focusRequester(focus).onKeyEvent { event ->
            if (volume && (event.key == Key.VolumeUp || event.key == Key.VolumeDown)) {
                if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) turntableSession.capture()
                true
            } else false
        }.focusable(),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                title = {
                    Column {
                        Text("Scan probe", style = MaterialTheme.typography.titleLarge, maxLines = 1)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(Modifier.size(7.dp).clip(CircleShape).background(dot))
                            Text(status, Modifier.testTag("scan-status"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                        }
                    }
                },
                navigationIcon = { IconButton(onClick = ::leave, modifier = Modifier.testTag("back")) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    IconButton(onClick = { sheet = if (sheet == Sheet.SETTINGS) Sheet.NONE else Sheet.SETTINGS }, modifier = Modifier.testTag("scan-settings")) { Icon(Icons.Filled.Tune, "Settings") }
                })
        },
        bottomBar = {
            Box(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 14.dp, vertical = 8.dp)) {
                val size = Modifier.fillMaxWidth().heightIn(min = 56.dp)
                when {
                    !running -> Button(onClick = ::start, enabled = available, modifier = size.testTag("scan-start")) { Text("Start") }
                    state.lost -> Button(onClick = { endAll("receiver-lost") }, modifier = size.testTag("scan-stop")) { Text("End session") }
                    state.checking -> Button(onClick = { endAll("done") }, modifier = size.testTag("scan-done")) { Text("Done, end session") }
                    turntable -> OutlinedButton(onClick = { sheet = Sheet.NONE; turntableSession.finishCheck() }, enabled = !state.capturing, modifier = size.testTag("scan-finish")) { Text("Finish") }
                    else -> Button(onClick = { endAll("done") }, modifier = size.testTag("scan-stop")) { Text("Stop") }
                }
            }
        },
    ) { inner ->
        Box(Modifier.padding(inner).consumeWindowInsets(inner).fillMaxSize()) {
            val body = Modifier.fillMaxSize().padding(horizontal = 14.dp)
            when {
                !running -> Column(body.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    NiaTabs(listOf("Turntable", "Continuous"), settings.mode.ordinal, { change(settings.copy(mode = ScanMode.entries[it])) })
                    (problem ?: continuous?.problem?.takeIf { !turntable } ?: state.problem)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    val cameraProblem = state.source.problem
                    if (turntable && cameraProblem != null) NiaCard(Modifier.testTag("scan-camera-problem"), label = "Camera") {
                        Text(cameraProblem, color = MaterialTheme.colorScheme.error)
                        Button(onClick = turntableSession::prepare, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("scan-retry")) { Text("Try again") }
                    }
                    val availability = continuous?.availability ?: "checking"
                    if (!granted || (!turntable && !available)) NiaCard(label = "Camera") {
                        Text("The probe needs the camera to take pictures of the object. Pictures go only to the receiver you type in Settings, without encryption, " +
                            "so use your own network. Nothing is sent until you press Start.")
                        var button = "Allow the camera"
                        if (!turntable) {
                            Text("ARCore: $availability", Modifier.testTag("scan-availability"))
                            val outdated = availability == "SUPPORTED_NOT_INSTALLED" || availability == "SUPPORTED_APK_TOO_OLD"
                            if (outdated) { Text("Google Play Services for AR is missing or out of date. The button offers Google's install screen."); button = "Allow the camera and install it" }
                            if (availability.startsWith("UNSUPPORTED")) Text("Continuous mode cannot run on this phone.", color = MaterialTheme.colorScheme.error)
                        }
                        Button(onClick = { if (allowed()) { granted = true; useCamera() } else ask.launch(Manifest.permission.CAMERA) },
                            enabled = turntable || !availability.startsWith("UNSUPPORTED"), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("scan-open")) { Text(button) }
                    } else {
                        if (turntable) NiaCard(label = "Set up") {
                            listOf("Print the 50 mm scale marker and put it flat under the object. Check one square with calipers.",
                                "The paper with numbered marks turns together with the object and the marker.",
                                "Phone on a fixed stand, $CAPTURE_DISTANCE away, whole object in view.",
                                "Height 1: level. Height 2: about 30-45° above. Height 3: near the top, looking down.").forEachIndexed { i, words ->
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Text("${i + 1}", fontFamily = Numeric, color = MaterialTheme.colorScheme.primary)
                                    Text(words, style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        } else NiaCard(label = "Continuous") {
                            Text("Walk the phone around the object. Frames are taken by movement, while ARCore tracks. Mark start and end show the drift of a loop.")
                        }
                        NiaCard(onClick = { sheet = Sheet.SETTINGS }) {
                            Text("Receiver: " + settings.receiver.ifBlank { "not typed yet" }, fontFamily = Numeric)
                            if (turntable) {
                                Text("Plan: ${settings.marks} marks × ${settings.heights} heights = ${settings.marks * settings.heights}", fontFamily = Numeric)
                                chooseResolution(state.source.resolutions, settings.resolutionId)?.let { Text("Still: " + resolutionLabel(it), fontFamily = Numeric) }
                            }
                        }
                    }
                    if (!turntable) Muted(ARCORE_NOTICE)
                }
                turntable && state.checking -> CheckScreen(state, settings.warnRatio, turntableSession::retake, turntableSession::resumeCapture, body)
                turntable && plan != null -> Column(body, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    TurntableInfo(plan, settings.warnRatio) { if (!state.lost && !state.capturing) sheet = Sheet.STEPS }
                    Viewfinder(state, guide = true, settings.warnRatio, Modifier.weight(1f)) {
                        if (state.lost) LostCard(state) else if (plan.awaitingHeight && !state.capturing) RaisePhoneCard(plan, turntableSession::confirmHeight)
                    }
                    val (words, warn) = turntableMessage(state, settings.warnRatio)
                    MessageLine(words, warn)
                    CaptureRow(state, turntableSession::undo, turntableSession::capture, turntableSession::skip, turntableSession::cancelRetake)
                }
                else -> Column(body, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    NiaCard {
                        Text("${state.sent} sent", fontFamily = Numeric, style = MaterialTheme.typography.titleLarge)
                        Text("Tracking: ${state.tracking}", style = MaterialTheme.typography.titleSmall)
                        val d = state.drift
                        Muted(if (d != null) "Drift ${f(d.positionMm)} mm, ${f(d.rotationDeg, 2)} deg. Path ${f(d.pathMm / 1000, 2)} m in ${f(d.seconds)} s, tracking lost ${d.trackingLosses} times."
                            else if (state.loopRunning) "Path ${f(state.loopPathMm / 1000, 2)} m since Mark start. Drift appears here after Mark end."
                            else "Mark start with the phone against a fixed stop, orbit, put it back exactly there, then Mark end.")
                    }
                    Viewfinder(state, guide = false, settings.warnRatio, Modifier.weight(1f)) { if (state.lost) LostCard(state) }
                    MessageLine(if (state.lost) "Nothing more is sent." else "Orbit slowly. Frames are taken by movement.", state.lost)
                    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(onClick = { continuous?.session?.markStart() }, enabled = state.pose != null, modifier = Modifier.weight(1f).heightIn(min = 56.dp).testTag("scan-mark-start")) { Text("Mark start") }
                        OutlinedButton(onClick = { continuous?.session?.markEnd() }, enabled = state.pose != null && state.loopRunning, modifier = Modifier.weight(1f).heightIn(min = 56.dp).testTag("scan-mark-end")) { Text("Mark end") }
                    }
                }
            }
            when (sheet) {
                Sheet.NONE -> Unit
                Sheet.SETTINGS -> BottomSheet("Settings", "Done", { sheet = Sheet.NONE }) {
                    SettingsContent(settings, change, state.configs, state.source.resolutions, locked = running) {
                        if (turntable) {
                            Line("Camera ${state.source.cameraId.ifBlank { "not read yet" }} through CameraX, ${state.source.phase.name.lowercase()}\nLog: ${log.file.name}")
                            if (running) TurntableReadouts(state)
                        } else {
                            Line("ARCore: ${continuous?.availability ?: "checking"}\nDepth, automatic: ${yesNo(state.depthAutomatic)}; raw depth only: ${yesNo(state.depthRawOnly)}\nLog: ${log.file.name}")
                            if (running) Readouts(state)
                            Muted(ARCORE_NOTICE)
                        }
                    }
                }
                Sheet.STEPS -> if (plan != null) BottomSheet("Capture a step again", "Close", { sheet = Sheet.NONE }) {
                    StepsContent(plan, settings.warnRatio) { height, step -> turntableSession.retake(height, step); sheet = Sheet.NONE }
                }
            }
        }
    }

    if (leaving) AlertDialog(
        onDismissRequest = { leaving = false },
        title = { Text("Leave this session?") },
        text = {
            val at = plan?.target
            val has = if (state.acks) "The computer has $there frames." else "What the computer has is not known."
            Text(has + (if (at != null) " Height ${at.height} is at step ${at.step} of ${plan.marks}." else "") + " A session that has ended cannot be joined again.")
        },
        confirmButton = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { leaving = false; if (state.checking && !state.lost) turntableSession.resumeCapture() }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("scan-keep")) { Text("Keep capturing") }
                if (turntable) OutlinedButton(onClick = { leaving = false; turntableSession.finishCheck() }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("scan-check-first")) { Text("Check the record first") }
                OutlinedButton(onClick = { leaving = false; endAll("left"); back() }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("scan-leave")) {
                    Text("Leave now", color = MaterialTheme.colorScheme.error)
                }
            }
        },
    )
}

private fun yesNo(value: Boolean?) = when (value) { null -> "not read yet"; true -> "supported"; false -> "not supported" }

@Composable
private fun MessageLine(words: String, warn: Boolean) {
    Box(Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("scan-message"), contentAlignment = Alignment.Center) {
        Text(words, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center,
            color = if (warn) LocalNia.current.status.paused else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Readouts(state: ProbeState) {
    Line("Camera ${f(state.cameraFps)} fps, tracking ${state.tracking}")
    Line("Sent ${state.sent} (${f(state.sentPerSecond)} per second, ${f(state.mbit, 2)} Mbit/s), dropped ${state.dropped}, with depth ${state.depthSent}")
    Line("Queued ${state.queuedKb} kB, receiver ${state.stream}")
    Line("Sharpness ${f(state.sharpness, 0)}, preview ${f(state.previewMs)} ms")
    state.pose?.let { p -> Line("x ${f(p.tx, 3)}  y ${f(p.ty, 3)}  z ${f(p.tz, 3)} m\nq ${f(p.qx, 3)} ${f(p.qy, 3)} ${f(p.qz, 3)} ${f(p.qw, 3)}") }
    state.intrinsics?.let { i -> Line("fx ${f(i.fx.toDouble())} fy ${f(i.fy.toDouble())} cx ${f(i.cx.toDouble())} cy ${f(i.cy.toDouble())}\nimage ${i.width}x${i.height}") }
}

@Composable
private fun TurntableReadouts(state: ProbeState) {
    Line("Sent ${state.sent}, queued ${state.queuedKb} kB, receiver ${state.stream}")
    Line("Preview sharpness ${f(state.sharpness, 0)}, preview ${f(state.previewMs)} ms")
    if (state.source.lock.isNotEmpty()) Line(state.source.lock.replaceFirstChar { it.uppercase() })
    state.intrinsics?.let { i -> Line("Last still ${i.width}x${i.height}, intrinsics from ${state.intrinsicsSource} (not verified):\nfx ${f(i.fx.toDouble())} fy ${f(i.fy.toDouble())} cx ${f(i.cx.toDouble())} cy ${f(i.cy.toDouble())}") }
}

@Composable
private fun Line(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, fontFamily = Numeric)
