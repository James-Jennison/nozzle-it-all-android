package com.nozzleitall.companion.scanprobe

import android.content.SharedPreferences
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.nozzleitall.companion.LocalNia
import com.nozzleitall.companion.Muted
import com.nozzleitall.companion.SectionLabel

/** Everything chosen on the Scan probe's screen, saved as it is changed. Numbers that are typed stay as typed. */
data class ScanSettings(
    val mode: ScanMode = ScanMode.TURNTABLE,
    val receiver: String = "",
    val marks: Int = 36,
    val heights: Int = 3,
    val configId: String = "",
    val depth: Boolean = false,
    val autofocus: Boolean = true,
    val delayMs: Long = 500,
    val volumeKey: Boolean = true,
    val warnPercent: String = "60",
    val quality: String = "90",
    val moveMm: String = "15",
    val turnDeg: String = "4",
    val rate: String = "5",
    val sharp: String = "0",
    /** Turntable: the still's size as "WxH" (blank: the default), its JPEG quality, and whether focus and exposure are held. */
    val resolutionId: String = "",
    val stillQuality: String = "100",
    val lockFocus: Boolean = true,
) {
    fun live() = LiveSettings(GateSettings(moveMm.toDoubleOrNull() ?: 15.0, turnDeg.toDoubleOrNull() ?: 4.0, rate.toDoubleOrNull() ?: 5.0, sharp.toDoubleOrNull() ?: 0.0),
        (quality.toIntOrNull() ?: 90).coerceIn(1, 100), delayMs, warnRatio)

    val stillJpegQuality: Int get() = (stillQuality.toIntOrNull() ?: 100).coerceIn(1, 100)

    val warnRatio: Double get() = (warnPercent.toIntOrNull() ?: 60).coerceIn(0, 100) / 100.0

    fun save(prefs: SharedPreferences) {
        prefs.edit().putString("mode", mode.name).putString("receiver", receiver).putInt("marks", marks).putInt("heights", heights).putString("configId", configId)
            .putBoolean("depth", depth).putBoolean("autofocus", autofocus).putLong("delayMs", delayMs).putBoolean("volumeKey", volumeKey).putString("warnPercent", warnPercent)
            .putString("quality", quality).putString("moveMm", moveMm).putString("turnDeg", turnDeg).putString("rate", rate).putString("sharp", sharp)
            .putString("resolutionId", resolutionId).putString("stillQuality", stillQuality).putBoolean("lockFocus", lockFocus).apply()
    }

    companion object {
        fun load(prefs: SharedPreferences): ScanSettings = ScanSettings().let { d ->
            fun text(key: String, otherwise: String) = prefs.getString(key, otherwise) ?: otherwise
            ScanSettings(
                mode = ScanMode.entries.firstOrNull { it.name == text("mode", "") } ?: d.mode, receiver = text("receiver", d.receiver),
                marks = prefs.getInt("marks", d.marks), heights = prefs.getInt("heights", d.heights), configId = text("configId", d.configId),
                depth = prefs.getBoolean("depth", d.depth), autofocus = prefs.getBoolean("autofocus", d.autofocus), delayMs = prefs.getLong("delayMs", d.delayMs),
                volumeKey = prefs.getBoolean("volumeKey", d.volumeKey), warnPercent = text("warnPercent", d.warnPercent), quality = text("quality", d.quality),
                moveMm = text("moveMm", d.moveMm), turnDeg = text("turnDeg", d.turnDeg), rate = text("rate", d.rate), sharp = text("sharp", d.sharp),
                resolutionId = text("resolutionId", d.resolutionId), stillQuality = text("stillQuality", d.stillQuality), lockFocus = prefs.getBoolean("lockFocus", d.lockFocus),
            )
        }
    }
}

/**
 * A sheet over the page, above the bottom bar: the bar's Start or Stop stays where it is and usable. It scrolls inside
 * itself and makes room for the keyboard.
 */
@Composable
internal fun BottomSheet(title: String, done: String, close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.7f)).clickable(interactionSource = null, indication = null, onClick = close).imePadding()
        .padding(top = 24.dp), contentAlignment = Alignment.BottomCenter) {
        Surface(shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp), color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.fillMaxWidth().clickable(interactionSource = null, indication = null) { }) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = close, modifier = Modifier.testTag("scan-sheet-close")) { Text(done) }
                }
                content()
            }
        }
    }
}

/** The settings. While a session runs ([locked]) what only Start applies is shown dimmed and cannot be changed. */
@Composable
internal fun SettingsContent(value: ScanSettings, change: (ScanSettings) -> Unit, configs: List<CameraChoice>, resolutions: List<Resolution>, locked: Boolean,
                             details: @Composable ColumnScope.() -> Unit) {
    val dim = if (locked) Modifier.alpha(0.4f) else Modifier
    OutlinedTextField(value.receiver, { change(value.copy(receiver = it)) }, label = { Text("Receiver (host:port)") }, singleLine = true, enabled = !locked,
        modifier = Modifier.fillMaxWidth().testTag("scan-receiver"), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
    Muted("Local or Tailscale addresses only. Pictures are sent without encryption.")
    SectionLabel("Fixed for a session")
    if (locked) Text("locked while a session runs", style = MaterialTheme.typography.bodySmall, color = LocalNia.current.status.paused)
    Setting("Mark every", dim) { Choice(listOf(24 to "15° (24)", 36 to "10° (36)"), value.marks, !locked) { change(value.copy(marks = it)) } }
    Setting("Heights", dim) { Choice(listOf(2 to "2", 3 to "3"), value.heights, !locked) { change(value.copy(heights = it)) } }
    val turntable = value.mode == ScanMode.TURNTABLE
    if (turntable) {
        Picker("Still size", chooseResolution(resolutions, value.resolutionId)?.let(::resolutionLabel), resolutions.map { it.id to resolutionLabel(it) },
            locked, "scan-resolution", dim) { change(value.copy(resolutionId = it)) }
        NumberField("Still JPEG quality, 1 to 100", value.stillQuality, !locked) { change(value.copy(stillQuality = it)) }
        Toggle("Hold focus and exposure at each height", value.lockFocus, !locked, "scan-lock-focus", dim) { change(value.copy(lockFocus = it)) }
    } else {
        Picker("Camera configuration", (configs.firstOrNull { it.id == value.configId } ?: configs.firstOrNull())?.label, configs.map { it.id to it.label },
            locked, "scan-config", dim) { change(value.copy(configId = it)) }
        Toggle("Send depth and confidence", value.depth, !locked, "scan-depth", dim) { change(value.copy(depth = it)) }
        Toggle("Autofocus", value.autofocus, !locked, "scan-autofocus", dim) { change(value.copy(autofocus = it)) }
    }
    HorizontalDivider()
    SectionLabel("Can change at any time")
    Setting("Take after press") { Choice(listOf(0L to "0 s", 500L to "0.5 s", 2000L to "2 s"), value.delayMs, true) { change(value.copy(delayMs = it)) } }
    Toggle("Volume key captures", value.volumeKey, true, "scan-volume") { change(value.copy(volumeKey = it)) }
    NumberField("Warn when softer than, %", value.warnPercent) { change(value.copy(warnPercent = it)) }
    if (!turntable) {
        NumberField("JPEG quality, 1 to 100", value.quality) { change(value.copy(quality = it)) }
        Expandable("Continuous mode: keyframe gates") {
            NumberField("Move at least, mm", value.moveMm) { change(value.copy(moveMm = it)) }
            NumberField("or turn at least, degrees", value.turnDeg) { change(value.copy(turnDeg = it)) }
            NumberField("At most, per second", value.rate) { change(value.copy(rate = it)) }
            NumberField("Sharpness at least (0 is off)", value.sharp) { change(value.copy(sharp = it)) }
        }
    }
    Expandable(if (turntable) "Phone, camera, readouts, log file" else "Phone, ARCore, readouts, log file", details)
    Muted("Saved on this phone as you change it.")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Setting(label: String, modifier: Modifier = Modifier, control: @Composable () -> Unit) {
    // The control goes under its name when the two do not fit on a line, as at a large text size.
    FlowRow(modifier.fillMaxWidth().heightIn(min = 48.dp), horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, Modifier.align(Alignment.CenterVertically))
        control()
    }
}

/** A few values side by side, the chosen one framed. */
@Composable
internal fun <T> Choice(items: List<Pair<T, String>>, chosen: T, enabled: Boolean, choose: (T) -> Unit) {
    Row(Modifier.clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerLowest).padding(3.dp)) {
        items.forEach { (value, words) ->
            val on = value == chosen
            Box(Modifier.heightIn(min = 40.dp).clip(RoundedCornerShape(9.dp)).background(if (on) MaterialTheme.colorScheme.surfaceContainerHighest else Color.Transparent)
                .let { if (on) it.border(1.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(9.dp)) else it }
                .selectable(selected = on, enabled = enabled, role = Role.RadioButton) { choose(value) }.padding(horizontal = 14.dp), contentAlignment = Alignment.Center) {
                Text(words, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
            }
            Spacer(Modifier.width(2.dp))
        }
    }
}

/** One of a list, chosen from a menu. */
@Composable
private fun Picker(label: String, chosen: String?, items: List<Pair<String, String>>, locked: Boolean, tag: String, modifier: Modifier, choose: (String) -> Unit) {
    var choosing by remember { mutableStateOf(false) }
    Box {
        Column(modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = !locked && items.isNotEmpty()) { choosing = true }.padding(vertical = 6.dp).testTag(tag)) {
            Text(label)
            Muted(chosen ?: "Read after the camera is allowed")
        }
        DropdownMenu(choosing, { choosing = false }) {
            items.forEach { (id, words) -> DropdownMenuItem(text = { Text(words, style = MaterialTheme.typography.bodySmall) }, onClick = { choose(id); choosing = false }) }
        }
    }
}

@Composable
private fun NumberField(label: String, value: String, enabled: Boolean = true, change: (String) -> Unit) {
    OutlinedTextField(value, change, label = { Text(label) }, singleLine = true, enabled = enabled, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
}

@Composable
private fun Toggle(label: String, on: Boolean, enabled: Boolean, tag: String, modifier: Modifier = Modifier, change: (Boolean) -> Unit) {
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected = on, enabled = enabled, role = Role.Switch) { change(!on) }.testTag(tag),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = on, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun Expandable(label: String, content: @Composable ColumnScope.() -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { open = !open }, verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Text(if (open) "⌃" else "›", color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (open) Column(verticalArrangement = Arrangement.spacedBy(6.dp)) { content() }
}
