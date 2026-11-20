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
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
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

// The widget is drawn by the launcher, outside the app's own theme, so it carries its own colours. Dark, as the app is
// by default; the violet is for what is under way and for what can be tapped.
private val Back = Color(0xFF14121A)
private val Card = Color(0xFF1F1D29)
private val Violet = Color(0xFFA78BFA)
private val Problem = Color(0xFFFB7185)
private val Plain = Color(0xFFEDEAF4)
private val Dim = Color(0xFF9D99AB)
private val Track = Color(0xFF34313F)

/**
 * The home-screen widget: every saved printer and what it is doing, in the words the app's own tiles use. It reads
 * and never sends: nothing on it pauses, stops or starts anything. A tap opens the app. Ported from the old app's
 * widget (NozzlePrinterWidget), which the Owner had asked to cover every printer in one widget.
 */
class PrintersWidget : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        // What the background watching last read, if it is running; otherwise the printers are asked now, all at once
        // so that one that does not answer does not hold the others up.
        val rows = widgetRows(latest ?: readAll(context))
        val open = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        provideContent {
            Column(GlanceModifier.fillMaxSize().background(Back).cornerRadius(20.dp).padding(10.dp)) {
                if (rows.isEmpty()) Box(GlanceModifier.fillMaxSize().clickable(actionStartActivity(open)), contentAlignment = Alignment.Center) {
                    Text("Add a printer in the app", style = TextStyle(color = ColorProvider(Plain)))
                } else {
                    // A list that scrolls inside whatever room the launcher gives, so that many printers are not cut off.
                    LazyColumn(GlanceModifier.fillMaxWidth().defaultWeight()) {
                        itemsIndexed(rows, itemId = { index, _ -> index.toLong() }) { index, row ->
                            Column(GlanceModifier.fillMaxWidth()) { Row(row, open); if (index != rows.lastIndex) Spacer(GlanceModifier.height(8.dp)) }
                        }
                    }
                    Box(GlanceModifier.fillMaxWidth().height(48.dp).clickable(actionRunCallback<RefreshWidget>()), contentAlignment = Alignment.CenterStart) {
                        Text("Read again", style = TextStyle(color = ColorProvider(Violet), fontWeight = FontWeight.Bold))
                    }
                }
            }
        }
    }

    companion object {
        /** What the background watching last read. Null when it is not running, or has not read yet. */
        @Volatile private var latest: List<WidgetRow>? = null
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        /** From the background watching: these are the printers as just read. The widget is redrawn from them. */
        fun show(context: Context, rows: List<WidgetRow>) { latest = rows; redraw(context) }
        /** The watching has stopped, or the app was opened: what was read before is no longer vouched for, so the widget asks again. */
        fun refresh(context: Context) { latest = null; redraw(context) }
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
private fun Row(row: WidgetRow, open: Intent) {
    val v = row.view
    val tone = when (v.tone) { Tone.ACTIVE -> Violet; Tone.PROBLEM -> Problem; Tone.QUIET -> Dim }
    Column(GlanceModifier.fillMaxWidth().background(Card).cornerRadius(14.dp).padding(10.dp).clickable(actionStartActivity(open))) {
        Text(row.label, style = TextStyle(color = ColorProvider(Plain), fontWeight = FontWeight.Bold), maxLines = 1)
        Text(if (v.percent != null) "${v.state}, ${v.percent}%" else v.state, style = TextStyle(color = ColorProvider(tone)))
        if (v.filename != null) {
            Text(v.filename, style = TextStyle(color = ColorProvider(Dim)), maxLines = 1)
            Spacer(GlanceModifier.height(4.dp))
            LinearProgressIndicator(progress = (v.percent ?: 0) / 100f, modifier = GlanceModifier.fillMaxWidth().height(6.dp).cornerRadius(3.dp),
                color = ColorProvider(Violet), backgroundColor = ColorProvider(Track))
        } else if (v.tone == Tone.PROBLEM) Text(v.detail, style = TextStyle(color = ColorProvider(Dim)), maxLines = 2)
        if (v.nozzle != null || v.bed != null) Text(listOfNotNull(v.nozzle?.let { "Nozzle $it" }, v.bed?.let { "Bed $it" }).joinToString("   "), style = TextStyle(color = ColorProvider(Plain)))
    }
}

class PrintersWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = PrintersWidget()
}

/** "Read again" on the widget: the printers are asked now. */
class RefreshWidget : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) { PrintersWidget.refresh(context) }
}
