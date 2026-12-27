package com.nozzleitall.companion.scanprobe

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.ar.core.ArCoreApk
import com.nozzleitall.companion.Muted
import com.nozzleitall.companion.NiaCard
import com.nozzleitall.companion.Numeric
import com.nozzleitall.companion.Page
import com.nozzleitall.companion.addressRefusal
import java.util.Locale
import kotlinx.coroutines.delay
import org.json.JSONObject

private fun activityOf(context: Context): Activity? = when (context) { is Activity -> context; is ContextWrapper -> activityOf(context.baseContext); else -> null }
private fun f(value: Double, places: Int = 1) = String.format(Locale.US, "%.${places}f", value)

/** The developer's Scan probe: what ARCore offers on this phone, and a stream of keyframes to a desktop receiver. */
@Composable
fun ScanProbeScreen(back: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext
    val log = remember { ScanLog(app.filesDir) }
    val probe = remember { ArProbeSession(app, log) }
    val state by probe.states.collectAsState()
    val prefs = remember { app.getSharedPreferences("scanprobe", Context.MODE_PRIVATE) }

    var availability by remember { mutableStateOf("checking") }
    var problem by remember { mutableStateOf<String?>(null) }
    var receiver by rememberSaveable { mutableStateOf(prefs.getString("receiver", "") ?: "") }
    var quality by rememberSaveable { mutableStateOf("90") }
    var moveMm by rememberSaveable { mutableStateOf("15") }
    var turnDeg by rememberSaveable { mutableStateOf("4") }
    var rate by rememberSaveable { mutableStateOf("5") }
    var sharp by rememberSaveable { mutableStateOf("0") }
    var depth by rememberSaveable { mutableStateOf(false) }
    var autofocus by rememberSaveable { mutableStateOf(true) }
    var chosen by remember { mutableIntStateOf(0) }

    LaunchedEffect(Unit) {
        val apk = ArCoreApk.getInstance()
        var a = apk.checkAvailability(app)
        repeat(50) { if (a.isTransient) { delay(200); a = apk.checkAvailability(app) } }
        availability = a.name
        log.write("availability", JSONObject().put("arcore", a.name).put("phone", android.os.Build.MODEL).put("android", android.os.Build.VERSION.RELEASE))
    }

    fun openSession() {
        val activity = activityOf(context) ?: return
        try {
            problem = null
            if (ArCoreApk.getInstance().requestInstall(activity, true) == ArCoreApk.InstallStatus.INSTALL_REQUESTED)
                problem = "Google Play Services for AR is being installed or updated. Tap the button again afterwards."
            else probe.open()
        } catch (e: Exception) { problem = "ARCore could not be used: ${e.javaClass.simpleName}" }
        problem?.let { log.write("problem", JSONObject().put("words", it)) }
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) openSession() else problem = "The camera was not allowed. It can be allowed in the phone's settings for this app."
    }

    val live = LiveSettings(GateSettings(moveMm.toDoubleOrNull() ?: 15.0, turnDeg.toDoubleOrNull() ?: 4.0, rate.toDoubleOrNull() ?: 5.0, sharp.toDoubleOrNull() ?: 0.0),
        (quality.toIntOrNull() ?: 90).coerceIn(1, 100))
    SideEffect { probe.settings = live }

    // The camera runs only while this page is on screen.
    val owner = LocalLifecycleOwner.current
    DisposableEffect(probe, owner) {
        val watch = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) probe.stop() }
        owner.lifecycle.addObserver(watch)
        onDispose { owner.lifecycle.removeObserver(watch); probe.close() }
    }
    // While it runs the screen stays on and does not turn: a turn would rebuild the page and end the run.
    val view = LocalView.current
    val running = state.running
    DisposableEffect(running) {
        val activity = activityOf(context)
        if (running) { view.keepScreenOn = true; activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED }
        onDispose { view.keepScreenOn = false; if (running) activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
    }

    Page("Scan probe", back = back) {
        NiaCard(label = "This phone") {
            Text("ARCore: $availability", Modifier.testTag("scan-availability"))
            Text("Depth, automatic: ${yesNo(state.depthAutomatic)}; raw depth only: ${yesNo(state.depthRawOnly)}")
            Muted("This application runs on Google Play Services for AR (ARCore), which is provided by Google and governed by the Google Privacy Policy.")
            Muted("Log: ${log.file.name}")
        }
        (problem ?: state.problem)?.let { Text(it, color = MaterialTheme.colorScheme.error) }

        if (state.configs.isEmpty()) NiaCard(label = "Camera") {
            Text("The probe needs the camera to follow the phone's movement and to take pictures of the object. Pictures go only to the receiver you type in below, " +
                "without encryption, so use your own network. Nothing is sent until you press Start.")
            Button(onClick = {
                if (context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) openSession() else ask.launch(Manifest.permission.CAMERA)
            }, enabled = !availability.startsWith("UNSUPPORTED"), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("scan-open")) { Text("Allow the camera and read what ARCore offers") }
        }

        if (state.configs.isNotEmpty() && !state.running) {
            NiaCard(label = "Camera configuration") {
                state.configs.forEach { c ->
                    Row(Modifier.fillMaxWidth().selectable(selected = chosen == c.index, role = Role.RadioButton) { chosen = c.index }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = chosen == c.index, onClick = null)
                        Text(c.label, style = MaterialTheme.typography.bodySmall)
                    }
                }
                Toggle("Send depth and confidence", depth, "scan-depth") { depth = it }
                Toggle("Autofocus", autofocus, "scan-autofocus") { autofocus = it }
            }
            NiaCard(label = "Receiver") {
                OutlinedTextField(receiver, { receiver = it }, label = { Text("host:port") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("scan-receiver"),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
            }
        }
        if (state.configs.isNotEmpty()) NiaCard(label = "Keyframes") {
            NumberField("Move at least, mm", moveMm) { moveMm = it }
            NumberField("or turn at least, degrees", turnDeg) { turnDeg = it }
            NumberField("At most, per second", rate) { rate = it }
            NumberField("Sharpness at least (0 is off)", sharp) { sharp = it }
            NumberField("JPEG quality, 1 to 100", quality) { quality = it }
        }
        if (state.configs.isNotEmpty() && !state.running) Button(onClick = {
            val at = parseHostPort(receiver)
            // The printer clients' rule for plain connections: a local or Tailscale address only.
            problem = if (at == null) "Type the receiver as host:port, for example 192.168.1.20:8765."
                else if (addressRefusal("http://${at.first}:${at.second}") != null) "Only an address on your own network or Tailscale is used."
                else null
            problem?.let { log.write("problem", JSONObject().put("words", it)) }
            if (problem == null && at != null) { prefs.edit().putString("receiver", receiver).apply(); probe.start(chosen, depth, autofocus, at.first, at.second) }
        }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("scan-start")) { Text("Start") }

        if (state.running) {
            state.preview?.let { Image(it.asImageBitmap(), "What the camera sees", Modifier.fillMaxWidth().height(240.dp)) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = probe::markStart, enabled = state.pose != null, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("scan-mark-start")) { Text("Mark start") }
                OutlinedButton(onClick = probe::markEnd, enabled = state.pose != null && state.loopRunning, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("scan-mark-end")) { Text("Mark end") }
            }
            Button(onClick = probe::stop, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("scan-stop")) { Text("Stop") }
        }

        if (state.running || state.sent > 0 || state.drift != null) {
            NiaCard(label = "Loop closure drift") {
                val d = state.drift
                if (d != null) Line("Position ${f(d.positionMm)} mm, rotation ${f(d.rotationDeg, 2)} deg\nPath ${f(d.pathMm / 1000, 2)} m in ${f(d.seconds)} s, tracking lost ${d.trackingLosses} times")
                else if (state.loopRunning) Line("Marked. Path so far ${f(state.loopPathMm / 1000, 2)} m")
                Muted("Mark start with the phone against a fixed stop, orbit the object, put the phone back exactly there, then mark end. The numbers include how exactly the phone was put back.")
            }
            NiaCard(label = "Readouts") {
                Line("Camera ${f(state.cameraFps)} fps, tracking ${state.tracking}")
                Line("Sent ${state.sent} (${f(state.sentPerSecond)} per second, ${f(state.mbit, 2)} Mbit/s), dropped ${state.dropped}, with depth ${state.depthSent}")
                Line("Queued ${state.queuedKb} kB, receiver ${state.stream}")
                Line("Sharpness ${f(state.sharpness, 0)}")
                state.pose?.let { p -> Line("x ${f(p.tx, 3)}  y ${f(p.ty, 3)}  z ${f(p.tz, 3)} m\nq ${f(p.qx, 3)} ${f(p.qy, 3)} ${f(p.qz, 3)} ${f(p.qw, 3)}") }
                state.intrinsics?.let { i -> Line("fx ${f(i.fx.toDouble())} fy ${f(i.fy.toDouble())} cx ${f(i.cx.toDouble())} cy ${f(i.cy.toDouble())}\nimage ${i.width}x${i.height}") }
            }
        }
    }
}

private fun yesNo(value: Boolean?) = when (value) { null -> "not read yet"; true -> "supported"; false -> "not supported" }

@Composable
private fun Line(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, fontFamily = Numeric)

@Composable
private fun NumberField(label: String, value: String, change: (String) -> Unit) {
    OutlinedTextField(value, change, label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
}

@Composable
private fun Toggle(label: String, on: Boolean, tag: String, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected = on, role = Role.Switch) { change(!on) }.testTag(tag), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = on, onCheckedChange = null)
    }
}
