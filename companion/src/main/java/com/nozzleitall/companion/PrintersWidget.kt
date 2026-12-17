package com.nozzleitall.companion

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.action.ActionParameters
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.LinearProgressIndicator
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.lazy.LazyColumn
import androidx.glance.appwidget.lazy.itemsIndexed
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Spacer
import androidx.glance.layout.Row
import androidx.glance.layout.width
import androidx.glance.text.FontFamily
import androidx.compose.ui.unit.sp
import androidx.glance.unit.ColorProvider as GlanceColor
import com.nozzleitall.design.NozzlePalette
import com.nozzleitall.design.NozzleTokens
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.color.ColorProvider
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One printer on the widget: its name and the same words its tile in the app shows. */
data class WidgetRow(val label: String, val view: TileView)

/**
 * The rows the widget shows. When a print is under way anywhere, only the printers that are printing or paused: a
 * look at the widget then answers "is anything running" at once. Otherwise every saved printer.
 */
fun widgetRows(all: List<WidgetRow>): List<WidgetRow> = all.filter { it.view.filename != null }.ifEmpty { all }

/** The line under the rows: when they were read, and how many printers are left out because others are printing. */
fun widgetFoot(all: List<WidgetRow>, readAt: String): String {
    val left = all.size - widgetRows(all).size
    return "Read at $readAt." + when (left) { 0 -> ""; 1 -> " 1 more printer is not printing."; else -> " $left more printers are not printing." }
}

/** What the widget was last given to show, and when it was read. */
data class WidgetReading(val rows: List<WidgetRow>, val atMillis: Long)

/** How long the widget waits for the printers when it has to ask them itself. */
const val WIDGET_READ_MILLIS = 8_000L

// The widget is drawn by the launcher, outside the app's own theme, so it carries its own colours: the brand tokens
// (design/tokens/nozzle.tokens.json), the same as the app. Each colour has a day and a night value, so that the widget
// follows the phone's theme as the app does. Glance has no borders, so a card's fine border is a line-coloured box
// one dp larger than the card.
private val Day = NozzleTokens.lightPalette
private val Night = NozzleTokens.darkPalette
private fun token(pick: (NozzlePalette) -> Color) = ColorProvider(day = pick(Day), night = pick(Night))
private val Back = token { it.background }
private val Card = token { it.surface }
private val Line = token { it.line }
private val Accent = token { it.accent }
private val Problem = token { it.danger }
private val Heat = token { it.heat }
private val Plain = token { it.text }
private val Dim = token { it.textMuted }
private val Track = token { it.surfaceSunken }
private val Ready = ColorProvider(day = NozzleTokens.lightStatus.ready, night = NozzleTokens.darkStatus.ready)

/**
 * The home-screen widget: every saved printer and what it is doing, in the words the app's own tiles use. It reads
 * and never sends: nothing on it pauses, stops or starts anything. A tap opens the app. Ported from the old app's
 * widget (NozzlePrinterWidget), which the Owner had asked to cover every printer in one widget.
 */
class PrintersWidget : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        // What the background watching last read, if it is running; otherwise the printers are asked now, all at once
        // so that one that does not answer does not hold the others up.
        // The widget's own read is bounded, so that a printer that does not answer cannot hold the widget up.
        val reading = latest ?: (kotlinx.coroutines.withTimeoutOrNull(WIDGET_READ_MILLIS) { WidgetReading(readAll(context), System.currentTimeMillis()) })
        val all = reading?.rows
        val rows = all?.let { widgetRows(it) } ?: emptyList()
        val foot = when {
            reading == null -> "The printers did not answer in time."
            else -> widgetFoot(reading.rows, java.text.SimpleDateFormat("HH:mm", java.util.Locale.ROOT).format(java.util.Date(reading.atMillis)))
        }
        val open = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        provideContent {
            Column(GlanceModifier.fillMaxSize().background(Back).cornerRadius(22.dp).padding(10.dp)) {
                if (reading != null && rows.isEmpty()) Box(GlanceModifier.fillMaxSize().clickable(actionStartActivity(open)), contentAlignment = Alignment.Center) {
                    Text("Add a printer in the app", style = TextStyle(color = Plain))
                } else {
                    // A list that scrolls inside whatever room the launcher gives, so that many printers are not cut off.
                    LazyColumn(GlanceModifier.fillMaxWidth().defaultWeight()) {
                        itemsIndexed(rows, itemId = { index, _ -> index.toLong() }) { index, row ->
                            Column(GlanceModifier.fillMaxWidth()) { PrinterRow(row, open); if (index != rows.lastIndex) Spacer(GlanceModifier.height(8.dp)) }
                        }
                        // What is shown is only as new as its reading, so the reading's time is always there. It is in
                        // the list so that at a large text size it scrolls rather than being cut short.
                        item(itemId = Long.MAX_VALUE) { Text(foot, style = TextStyle(color = Dim, fontSize = 12.sp), modifier = GlanceModifier.fillMaxWidth().padding(top = 8.dp, start = 4.dp)) }
                    }
                    Box(GlanceModifier.fillMaxWidth().height(48.dp).padding(start = 4.dp).clickable(actionRunCallback<RefreshWidget>()), contentAlignment = Alignment.CenterStart) {
                        Text("\u21bb  Read again", style = TextStyle(color = Accent, fontWeight = FontWeight.Bold))
                    }
                }
            }
        }
    }

    companion object {
        /** What the background watching last read. Null when it is not running, or has not read yet. */
        @Volatile private var latest: WidgetReading? = null
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        /** From the background watching: these are the printers as just read. The widget is redrawn from them. */
        fun show(context: Context, rows: List<WidgetRow>, mark: Long) {
            // A reading that was begun before the last "ask again" is not shown: once the watching has stopped, nothing
            // would ever replace it, and the widget would stand on an old reading.
            synchronized(lock) { if (mark != asked) return; latest = WidgetReading(rows, System.currentTimeMillis()) }
            redraw(context)
        }
        /** Taken by the watching before it reads the printers, and given back with what it read. */
        fun mark(): Long = synchronized(lock) { asked }
        private val lock = Any()
        private var asked = 0L
        /** The watching has stopped, or the app was opened: what was read before is no longer vouched for, so the widget asks again. */
        fun refresh(context: Context) { synchronized(lock) { asked++; latest = null }; redraw(context) }
        private fun redraw(context: Context) {
            val app = context.applicationContext
            scope.launch { try { if (GlanceAppWidgetManager(app).getGlanceIds(PrintersWidget::class.java).isNotEmpty()) PrintersWidget().updateAll(app) } catch (_: Exception) { } }
        }

        /** Every saved printer, read once. A printer that cannot be read is a row that says so. */
        suspend fun readAll(context: Context): List<WidgetRow> = withContext(Dispatchers.IO) {
            val printers = (PrinterStore(File(context.filesDir, "printers.json"), KeystoreSealer()).load() as? StoreRead.Loaded)?.printers ?: return@withContext emptyList()
            coroutineScope {
                printers.map { p -> async {
                    val reading = try { val service = serviceFor(p); try { Reading(service.snapshot()) } finally { try { service.close() } catch (_: Exception) { } } }
                        catch (e: Exception) { Reading(error = plainError(e)) }
                    WidgetRow(p.label, tileOf(reading))
                } }.awaitAll()
            }
        }
    }
}

@Composable
private fun PrinterRow(row: WidgetRow, open: Intent) {
    val v = row.view
    // The state in the app's colours: violet for under way, red for a problem, teal for an idle printer ready to use.
    val tone = when { v.tone == Tone.ACTIVE -> Accent; v.tone == Tone.PROBLEM -> Problem; v.state == "Idle" -> Ready; else -> Dim }
    Box(GlanceModifier.fillMaxWidth().background(Line).cornerRadius(16.dp).padding(1.dp).clickable(actionStartActivity(open))) {
        Column(GlanceModifier.fillMaxWidth().background(Card).cornerRadius(15.dp).padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(row.label, style = TextStyle(color = Plain, fontWeight = FontWeight.Bold, fontSize = 15.sp), maxLines = 1, modifier = GlanceModifier.defaultWeight())
                if (v.percent != null) Text("${v.percent}%", style = TextStyle(color = tone, fontWeight = FontWeight.Medium, fontSize = 15.sp, fontFamily = FontFamily.Monospace), maxLines = 1)
            }
            Text("\u25cf  ${v.state}", style = TextStyle(color = tone, fontSize = 13.sp), maxLines = 1)
            if (v.filename != null) {
                Text(v.filename, style = TextStyle(color = Dim, fontSize = 13.sp), maxLines = 1)
                Spacer(GlanceModifier.height(6.dp))
                LinearProgressIndicator(progress = (v.percent ?: 0) / 100f, modifier = GlanceModifier.fillMaxWidth().height(5.dp).cornerRadius(3.dp),
                    color = Accent, backgroundColor = Track)
            } else if (v.tone == Tone.PROBLEM) Text(v.detail, style = TextStyle(color = Dim, fontSize = 13.sp), maxLines = 2)
            if (v.nozzle != null || v.bed != null) {
                Spacer(GlanceModifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    v.nozzle?.let { WidgetReadout("NOZZLE", it, if (v.tone == Tone.ACTIVE) Heat else Plain); Spacer(GlanceModifier.width(14.dp)) }
                    v.bed?.let { WidgetReadout("BED", it, Plain) }
                }
            }
        }
    }
}

/** "NOZZLE 215 °C": a small label and a number in even-width figures, as in the app. */
@Composable
private fun WidgetReadout(label: String, value: String, color: GlanceColor) {
    Text(label, style = TextStyle(color = Dim, fontSize = 11.sp, fontWeight = FontWeight.Bold))
    Spacer(GlanceModifier.width(5.dp))
    Text(value, style = TextStyle(color = color, fontSize = 14.sp, fontFamily = FontFamily.Monospace), maxLines = 1)
}

class PrintersWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = PrintersWidget()
}

/** "Read again" on the widget: the printers are asked now. */
class RefreshWidget : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) { PrintersWidget.refresh(context) }
}
