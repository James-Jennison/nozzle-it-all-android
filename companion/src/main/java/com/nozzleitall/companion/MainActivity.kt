package com.nozzleitall.companion

import com.nozzleitall.companion.jobs.samePrinter
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.runtime.DisposableEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import java.io.File
import com.nozzleitall.companion.jobs.JobJournal
import com.nozzleitall.companion.jobs.androidDirectorySync
import com.nozzleitall.companion.jobs.printersToSettle
import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.compose.runtime.key
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.foundation.border
import androidx.compose.ui.unit.sp
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Close
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import com.nozzleitall.companion.jobs.u1BlockerSentence
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import net.jamesjennison.klippercompanion.PrinterKind

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // The person turned background watching on earlier: it runs again whenever the app is opened.
        if (MonitorService.wanted(this) && MonitorService.canNotify(this)) try { MonitorService.set(this, true) } catch (_: Exception) { }
        // Opened by a printer's notice. Not again when the screen is rebuilt or the app is picked from the recents list.
        if (savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) toOpen.value = intent.getStringExtra(EXTRA_PRINTER)
        setContent { CompanionTheme { CompanionApp(toOpen = toOpen.value, opened = { toOpen.value = null }) } }
        // Once for each time the app's process starts, whatever the system hands back of an earlier screen: a process the
        // system stopped for memory comes back with saved state, and its interrupted send still has to be settled.
        if (settledThisProcess.compareAndSet(false, true)) settleWhatWasLeft()
        // The widget, if one is on the home screen, is brought up to date when the app is opened.
        PrintersWidget.refresh(applicationContext)
    }

    private val toOpen = mutableStateOf<String?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_PRINTER)?.let { toOpen.value = it }
    }

    companion object {
        private const val EXTRA_PRINTER = "printer"

        /** For a notification: the app, on that printer's screen. */
        fun openPrinter(context: Context, printerId: String): PendingIntent = PendingIntent.getActivity(context, 0,
            // The link makes each printer's intent its own; the extra is what the screen reads.
            Intent(context, MainActivity::class.java).setAction("com.nozzleitall.companion.OPEN_PRINTER").setData(Uri.parse(printerLink(printerId))).putExtra(EXTRA_PRINTER, printerId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    /**
     * After a launch: if a send was interrupted the last time (the app was stopped part-way), what happened is read
     * from that printer and its record settled. Nothing is sent to a printer to do this. It runs once the screen is up,
     * because the system lets the app ask for this work only while it is on screen, and off the thread that draws it.
     */
    /**
     * It goes through the send service, so it takes its turn with any send on the service's one worker and under the
     * owner's lock for that printer. Records are read here only to decide whether to ask; if that reading is a moment
     * old, the worst is one settle too many, which changes nothing, or one too few, which the next send to that
     * printer makes up for. A record on hold, and a record for a printer no longer saved, are not settled here.
     */
    private fun settleWhatWasLeft() {
        val app = applicationContext
        window.decorView.post {
            Thread {
                try {
                    val u1s = (PrinterStore(File(app.filesDir, "printers.json"), KeystoreSealer()).load() as? StoreRead.Loaded)?.printers
                        ?.filter { it.kind == PrinterKind.SNAPMAKER_U1 }?.map { it.address } ?: return@Thread
                    val jobs = JobJournal(File(app.filesDir, SendService.JOBS), androidDirectorySync).loadAll().jobs
                    for (address in printersToSettle(jobs, u1s)) SendService.settle(app, address)
                    // A file handed to a send whose screen was left before the outcome: gone after a day. No send can
                    // still be using one that old: the system ends this app's background work after six hours.
                    File(app.cacheDir, SENDING_FOLDER).listFiles()?.forEach { if (System.currentTimeMillis() - it.lastModified() > 24 * 3600_000L) it.delete() }
                } catch (_: Exception) {
                    // Nothing readable, or a fault: the next start of the app, or the next send to that printer, settles it.
                    settledThisProcess.set(false)
                }
            }.start()
        }
    }
}

private val settledThisProcess = java.util.concurrent.atomic.AtomicBoolean(false)

private val Violet = Color(0xFF8B5CF6)

/** The app's look: the family's design tokens (NiaUi.kt). */
@Composable
fun CompanionTheme(content: @Composable () -> Unit) = NiaTheme(content)

@Composable
fun CompanionApp(model: PrintersViewModel = viewModel(), toOpen: String? = null, opened: () -> Unit = {}) {
    val state by model.state.collectAsStateWithLifecycle()
    val owner = LocalLifecycleOwner.current
    // Printers are read only while the app is on screen. Watching in the background is the monitor's job, a later step.
    LaunchedEffect(model, owner) { owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { model.watch() } }
    var adding by rememberSaveable { mutableStateOf(false) }
    var history by rememberSaveable { mutableStateOf(false) }
    var filesOf by rememberSaveable { mutableStateOf<String?>(null) }
    var controlsOf by rememberSaveable { mutableStateOf<String?>(null) }
    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    var developer by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(toOpen) {
        if (toOpen != null) { openId = toOpen; developer = false; history = false; adding = false; filesOf = null; controlsOf = null; opened() }
    }
    val open = state.printers.firstOrNull { it.id == openId }
    state.notice?.let { notice ->
        AlertDialog(onDismissRequest = model::clearNotice, confirmButton = { TextButton(onClick = model::clearNotice) { Text("OK") } }, text = { Text(notice, Modifier.verticalScroll(rememberScrollState())) })
    }
    when {
        developer -> { BackHandler { developer = false }; DeveloperScreen(back = { developer = false }) }
        history -> { BackHandler { history = false }; HistoryScreen(state.printers, back = { history = false }) }
        adding -> { BackHandler { adding = false }; AddPrinterScreen(state.printers, onDone = { adding = false }, add = model::add) }
        open != null && controlsOf == open.id -> { BackHandler { controlsOf = null }; MoreControlsScreen(open, back = { controlsOf = null }) }
        open != null && filesOf == open.id -> { BackHandler { filesOf = null }; PrinterFilesScreen(open, back = { filesOf = null }) }
        // Keyed by printer: a question left open about one printer is never carried to another that a notice opens.
        open != null -> key(open.id) { BackHandler { openId = null }; PrinterScreen(open, state.readings[open.id], state.busy[open.id], model, back = { openId = null }, remove = { model.remove(open.id); openId = null }, files = { filesOf = open.id }, more = { controlsOf = open.id }) }
        else -> PrintersScreen(state, model, add = { adding = true }, open = { openId = it }, startNewList = model::startNewList, history = { history = true }, developer = { developer = true })
    }
}


@Composable
private fun PrintersScreen(state: UiState, model: PrintersViewModel, add: () -> Unit, open: (String) -> Unit, startNewList: () -> Unit, history: () -> Unit, developer: () -> Unit) {
    Page("Printers") {
        when {
            !state.loaded -> Text("Reading your saved printers.")
            state.unreadable != null -> {
                Text("Your saved printers could not be read.", style = MaterialTheme.typography.titleMedium)
                Text("Nothing was changed. The reason given: ${state.unreadable}")
                Text("You can start a new list. The old file is kept on this phone under another name, not deleted.")
                Button(onClick = startNewList) { Text("Start a new list") }
            }
            state.printers.isEmpty() -> {
                NiaCard {
                    Text("No printers yet", style = MaterialTheme.typography.titleMedium)
                    Text("Add a printer on your home network to see what it is doing. This app does not slice: prepare prints in Nozzle It All Desktop.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button(onClick = add, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("add-first")) {
                        Icon(Icons.Filled.Add, null, Modifier.size(18.dp)); androidx.compose.foundation.layout.Spacer(Modifier.size(8.dp)); Text("Add a printer") }
                }
            }
            else -> {
                SectionLabel("${state.printers.size} ${if (state.printers.size == 1) "printer" else "printers"}")
                state.printers.forEachIndexed { index, p -> Tile(p, tileOf(state.readings[p.id]), model, live = index < LIVE_TILES, onClick = { open(p.id) }) }
                // Side by side where there is room, one under the other at a large text size or on a small screen.
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    androidx.compose.material3.FilledTonalButton(onClick = add, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("add-another")) {
                        Icon(Icons.Filled.Add, null, Modifier.size(18.dp)); androidx.compose.foundation.layout.Spacer(Modifier.size(8.dp)); Text("Add a printer") }
                    OutlinedButton(onClick = history, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("history")) {
                        Icon(Icons.Filled.History, null, Modifier.size(18.dp)); androidx.compose.foundation.layout.Spacer(Modifier.size(8.dp)); Text("History") }
                }
                NiaCard { WatchSwitch() }
            }
        }
        // Nothing in a release build.
        if (state.loaded) DeveloperEntry(developer)
    }
}

/**
 * What this phone's own job records say, newest first. Read when the screen opens, off the thread that draws. The
 * screen changes no record itself; it asks the app's one owner of the records to find out how a started print ended.
 */
@Composable
private fun HistoryScreen(saved: List<SavedPrinter>, back: () -> Unit) {
    val context = LocalContext.current.applicationContext
    var read by remember { mutableStateOf<Pair<List<HistoryLine>, String?>?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(saved) {
        failed = false
        try {
            suspend fun load() = withContext(Dispatchers.IO) { JobJournal(File(context.filesDir, SendService.JOBS), androidDirectorySync).loadAll() }
            var records = load()
            read = historyLines(records.jobs, saved) to historyUnreadable(records.unreadable.size)
            // A print that was started and whose end is not recorded: its printer is asked how it ended, through the
            // app's one owner of the records, and the list is read again. Asking sends nothing to the printer but questions.
            val asked = printersToSettle(records.jobs, saved.filter { it.kind == PrinterKind.SNAPMAKER_U1 }.map { it.address }).map { SendService.settle(context, it) }
            if (asked.isNotEmpty()) {
                val until = android.os.SystemClock.elapsedRealtime() + 20_000
                while (asked.any { SendService.reportFor(it) == null } && android.os.SystemClock.elapsedRealtime() < until) delay(300)
                records = load(); read = historyLines(records.jobs, saved) to historyUnreadable(records.unreadable.size)
            }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { failed = true }
    }
    Page("History", back = back) {
        val got = read
        when {
            failed -> Text("The job records on this phone could not be read. Nothing was changed.")
            got == null -> Text("Reading the job records.")
            else -> {
                got.second?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (got.first.isEmpty()) NiaCard {
                    Box(Modifier.size(44.dp).clip(RoundedCornerShape(13.dp)).background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.History, null, tint = MaterialTheme.colorScheme.onPrimaryContainer) }
                    Text("Nothing sent from this phone yet", style = MaterialTheme.typography.titleMedium)
                    Muted("Prints sent from this phone are listed here, with how each one ended. Prints started from the desktop or at the printer are not.")
                }
                for (line in got.first) HistoryCard(line)
            }
        }
    }
}

@Composable
private fun HistoryCard(line: HistoryLine) {
    var open by rememberSaveable(line.id) { mutableStateOf(false) }
    val shape = RoundedCornerShape(18.dp)
    Surface(shape = shape, color = if (line.tone == Tone.ACTIVE) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer, border = androidx.compose.foundation.BorderStroke(1.dp, if (line.tone == Tone.ACTIVE) MaterialTheme.colorScheme.primary.copy(alpha = 0.5f) else MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().clip(shape).clickable(onClickLabel = if (open) "Show less" else "Show more", onClick = { open = !open }).testTag("history:${line.id}")) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(line.file, style = MaterialTheme.typography.titleMedium, maxLines = if (open) 6 else 2, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(8.dp).background(toneColor(line.tone), CircleShape))
                Text(line.state, style = MaterialTheme.typography.labelLarge, color = toneColor(line.tone))
            }
            Text(listOf(line.printer, line.whenText).filter { it.isNotBlank() }.joinToString(" · "), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (open) for (d in line.details) Text(d, style = MaterialTheme.typography.bodyMedium)
            else if (line.details.isNotEmpty()) Text("Tap for more", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
    }
}

/**
 * The files on a U1, and one of them got ready to start: fetched to this phone, read, and checked against the printer
 * as it is now, with which toolhead prints each filament. Up to the press everything on this screen reads. The press,
 * after one question, hands the file and the toolheads to the app's one send service: this screen sends nothing itself.
 * The gate for starting from the phone (contract section 8a) was opened for the phone by the Owner on 20 November 2026.
 */
/** In the app's cache: the files handed to the send service from the start screen. */
private const val SENDING_FOLDER = "sending"
/** Made once in each run of the app, and never the same twice. */
private val THIS_PROCESS: String = java.util.UUID.randomUUID().toString()
/** How long the start screen waits to hear how a send ended. Longer than an upload, its check and the wait for the print to show. */
private const val START_REPORT_WAIT_MS = 20 * 60_000L

@Composable
private fun PrinterFilesScreen(printer: SavedPrinter, back: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val refused = remember(printer.address) { addressRefusal(printer.address) }
    var files by remember { mutableStateOf<List<PrinterFile>?>(null) }
    var trouble by remember { mutableStateOf<String?>(null) }
    var fetching by remember { mutableStateOf<Pair<PrinterFile, Long>?>(null) }
    var picked by remember { mutableStateOf<PickedFile?>(null) }
    var status by remember { mutableStateOf<org.json.JSONObject?>(null) }
    var checking by remember { mutableStateOf(false) }
    val toolheads = remember { androidx.compose.runtime.mutableStateListOf<Int?>() }
    var bedLevel by rememberSaveable { mutableStateOf(true) }
    // What the question shows is what is sent: the toolheads and the bed levelling are taken when it is put, and
    // nothing changed behind it afterwards is sent in their place. Null when no question is up.
    var asking by remember { mutableStateOf<Pair<List<Int>, Boolean>?>(null) }
    // A file taken from this phone's own storage to be put on the printer, and nothing started: the upload of
    // 16 December 2026 (step 3 of the order). It goes through the same one send service, with no Start.
    var forUpload by rememberSaveable { mutableStateOf(false) }
    var askingUpload by remember { mutableStateOf(false) }
    // One file taken from the phone at a time; the button waits while one is being copied (review-cycle-ab3171c46ae1).
    var importing by remember { mutableStateOf(false) }
    var sentStart by rememberSaveable { mutableStateOf(true) }
    // Once a start has been asked for, this screen asks for no other: it shows that one's outcome. These are kept
    // when the phone is turned, so the screen does not come back to the list with a send under way.
    var sentId by rememberSaveable { mutableStateOf(0L) }
    var sentName by rememberSaveable { mutableStateOf("") }
    var handedPath by rememberSaveable { mutableStateOf("") }
    // The process the request was made in. The send service's reports live only as long as that process: in another
    // one there is no report to wait for, and a number must never be matched against another process's reports.
    var sentIn by rememberSaveable { mutableStateOf("") }
    var outcome by remember { mutableStateOf<SendReport?>(null) }
    var notKnownHere by rememberSaveable { mutableStateOf(false) }
    val sent = if (sentId != 0L) sentId to sentName else null
    if (sentId != 0L) LaunchedEffect(sentId) {
        // The send service keeps its reports only while the app's process lives. A report that does not come in the
        // time a send can take is not waited for for ever, and is never taken for a start.
        if (notKnownHere) return@LaunchedEffect
        if (sentIn != THIS_PROCESS) { notKnownHere = true; return@LaunchedEffect }
        val until = android.os.SystemClock.elapsedRealtime() + START_REPORT_WAIT_MS
        while (outcome == null && android.os.SystemClock.elapsedRealtime() < until) { outcome = SendService.reportFor(sentId); if (outcome == null) delay(400) }
        if (outcome == null) notKnownHere = true
        // The send has ended, whichever way: the copy it worked from is no longer needed by anything.
        else if (handedPath.isNotEmpty()) withContext(Dispatchers.IO) { File(handedPath).delete() }
    }
    fun reader() = PrinterFiles(printer.address, printer.apiKey)
    // Set when the screen is left: a fetch still under way stops writing and keeps nothing.
    val left = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    suspend fun readList() {
        trouble = null; files = null
        try { files = withContext(Dispatchers.IO) { reader().list() } } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { trouble = plainError(e) }
    }
    LaunchedEffect(printer.address) { if (refused == null) readList() }
    fun choose(file: PrinterFile) {
        if (fetching != null) return
        fetching = file to 0L; trouble = null
        scope.launch {
            try {
                val got = withContext(Dispatchers.IO) {
                    // One fetched file is kept at a time, in the app's own storage, where the send service will take it from.
                    val folder = File(context.cacheDir, "picked").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
                    val into = File(folder, java.util.UUID.randomUUID().toString() + ".gcode")
                    try {
                        reader().fetch(file, into, stopped = left::get) { done -> fetching = file to done }
                        val read = readPicked(into, file.name) to reader().status()
                        if (left.get()) throw java.io.IOException("Stopped.")
                        read
                    } catch (e: Exception) { into.delete(); throw e }
                }
                toolheads.clear(); toolheads.addAll(offeredToolheads(got.first.used, got.first.facts.nozzles.size))
                status = got.second; picked = got.first
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { trouble = plainError(e) } finally { fetching = null }
        }
    }
    /** A file chosen in the phone's own file picker is copied into this screen's folder and read, as a fetched one is. */
    fun takeFromPhone(uri: android.net.Uri) {
        if (fetching != null || importing) return
        trouble = null; importing = true
        scope.launch {
            try {
                val got = withContext(Dispatchers.IO) {
                    var size = -1L
                    val name = uploadName(context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE), null, null, null)?.use { c ->
                        if (c.moveToFirst()) { if (!c.isNull(1)) size = c.getLong(1); c.getString(0) } else null } ?: "")
                    uploadNameRefusal(name)?.let { throw PhoneFileProblem(it) }
                    // Refused before any of it is read when the phone says how large it is; the copy below holds the limit either way.
                    if (size > UPLOAD_MAX_BYTES) throw PhoneFileProblem("The file is larger than this app uploads.")
                    val folder = File(context.cacheDir, "picked").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
                    val into = File(folder, java.util.UUID.randomUUID().toString() + ".gcode")
                    try {
                        val input = context.contentResolver.openInputStream(uri) ?: throw PhoneFileProblem("The file could not be opened on this phone.")
                        input.use { i -> into.outputStream().use { o -> copyAtMost(i, o, UPLOAD_MAX_BYTES, stopped = left::get) } }
                        if (into.length() == 0L) throw PhoneFileProblem("The file is empty.")
                        val read = readPicked(into, name) to reader().status()
                        if (left.get()) throw java.io.IOException("Stopped.")
                        read
                    } catch (e: Exception) { into.delete(); throw e }
                }
                toolheads.clear(); status = got.second; picked = got.first; forUpload = true
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: PhoneFileProblem) { trouble = e.message }
            catch (e: java.io.FileNotFoundException) { trouble = "The file could not be opened on this phone." }
            catch (e: SecurityException) { trouble = "This phone did not let the app read that file." }
            catch (e: Exception) { trouble = plainError(e) }
            finally { importing = false }
        }
    }
    val pickFromPhone = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) takeFromPhone(uri) }
    // The fetched copy is this screen's own: it goes when the screen is left, so no file is kept that nothing will use.
    // A fetch under way is told first, and deletes its own file when it stops; what was already fetched is deleted here.
    DisposableEffect(Unit) { onDispose { left.set(true); Thread { try { File(context.cacheDir, "picked").listFiles()?.forEach { it.delete() } } catch (_: Exception) { } }.start() } }
    val chosen = picked
    BackHandler(enabled = chosen != null && sentId == 0L) { picked = null; forUpload = false }
    /**
     * The one place this screen asks the send service for anything: a start, or with [start] false an upload checked on
     * the printer and nothing started. The file goes out of this screen's folder into the one the send works from, so
     * that leaving the screen does not delete it; the app's one send service does the rest, and is the only thing that
     * sends. Moved here and not on another thread, so that nothing can come between the press and the request: it is a
     * rename inside the app's own cache.
     */
    fun hand(file: PickedFile, start: Boolean, options: com.nozzleitall.companion.jobs.StartOptions) {
        val handed = File(File(context.cacheDir, SENDING_FOLDER).apply { mkdirs() }, file.file.name)
        if (!file.file.renameTo(handed)) { trouble = "The file could not be handed over on this phone. Nothing was sent."; return }
        handedPath = handed.path; sentName = file.name; sentIn = THIS_PROCESS; sentStart = start
        sentId = SendService.send(context, printer.address, printer.label, file.name.substringAfterLast('/'), handed, start, options, expectedSha256 = file.sha256)
    }
    val asked = sent
    val question = asking
    // The toolheads' loaded filaments, as last read from the printer: shown on the tiles and in the question.
    val loadedNow = remember(status) { loadedFilaments(status) }
    if (question != null && chosen != null && asked == null) AlertDialog(onDismissRequest = { asking = null },
        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest, shape = RoundedCornerShape(22.dp),
        title = { Text("Start this print?") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Muted("${chosen.name} on ${printer.label}")
            if (question.first.any { it >= 0 }) SectionLabel("Filaments")
            for ((filament, toolhead) in question.first.withIndex()) if (toolhead >= 0) Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) { contentDescription = "Filament ${filament + 1} is printed by toolhead ${toolhead + 1}." },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Filament ${filament + 1}", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                Text("\u2192", color = MaterialTheme.colorScheme.onSurfaceVariant)
                FilamentDot(loadedNow.getOrNull(toolhead), 16.dp)
                Text("T${toolhead + 1}", style = MaterialTheme.typography.titleSmall, fontFamily = Numeric)
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Bed levelling", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                Text(if (question.second) "First" else "Not levelled", style = MaterialTheme.typography.titleSmall)
            }
            NiaNote(Tone2.WARN, null, "The printer heats up and moves as soon as it accepts. Make sure the bed is clear.", icon = Icons.Filled.Warning)
        } },
        confirmButton = { Button(modifier = Modifier.heightIn(min = 48.dp).testTag("start-confirm"), shape = RoundedCornerShape(14.dp), onClick = {
            // One press, one request: a second press finds the question gone and a request already made.
            if (asking == null || sentId != 0L) return@Button
            asking = null
            hand(chosen, true, com.nozzleitall.companion.jobs.StartOptions(question.first, bedLevel = question.second))
        }) { Text("Start print") } },
        dismissButton = { OutlinedButton(onClick = { asking = null }, shape = RoundedCornerShape(14.dp), modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") } })
    if (askingUpload && chosen != null && forUpload && asked == null) AlertDialog(onDismissRequest = { askingUpload = false },
        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest, shape = RoundedCornerShape(22.dp),
        title = { Text("Upload this file?") },
        text = { Text("${chosen.name} goes to ${printer.label} and is checked there. Nothing is started: start it afterwards from this list.", Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { Button(modifier = Modifier.heightIn(min = 48.dp).testTag("upload-confirm"), shape = RoundedCornerShape(14.dp), onClick = {
            if (!askingUpload || sentId != 0L) return@Button
            askingUpload = false
            hand(chosen, false, com.nozzleitall.companion.jobs.StartOptions())
        }) { Text("Upload") } },
        dismissButton = { OutlinedButton(onClick = { askingUpload = false }, shape = RoundedCornerShape(14.dp), modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") } })
    Page(if (asked != null) (if (sentStart) "Starting" else if (outcome?.ok == true) "Uploaded" else "Uploading") else if (chosen == null) "Files on ${printer.label}" else if (forUpload) "Ready to upload?" else "Ready to start?",
        back = { if (asked == null && chosen != null) { picked = null; forUpload = false } else back() }) {
        val busy = fetching
        when {
            refused != null -> Text(refused)
            asked != null -> {
                val report = outcome
                FileCard(asked.second, "to ${printer.label}")
                if (report == null && notKnownHere) {
                    NiaNote(Tone2.WARN, "Not known here", "This screen did not hear how the send ended. That is not a start and not a failure: look in History, and at the printer.",
                        Modifier.testTag("start-not-known"), icon = Icons.Filled.Info)
                } else if (report == null) {
                    NiaCard {
                        LinearProgressIndicator(Modifier.fillMaxWidth().clip(CircleShape))
                        Text(if (sentStart) "Being sent to ${printer.label}, checked there, and started. Nothing is sent twice." else "Being sent to ${printer.label} and checked there. Nothing is started.",
                            style = MaterialTheme.typography.bodyLarge)
                    }
                    Muted("You can leave this screen. The outcome is kept in History and, if notifications are allowed, shown as one.")
                } else {
                    if (!sentStart) NiaNote(if (report.ok) Tone2.GOOD else Tone2.BAD, if (report.ok) "Uploaded and checked" else "Not uploaded", report.sentence)
                    else NiaNote(if (report.ok) Tone2.GOOD else Tone2.BAD, if (report.ok) "Started" else "Not started", report.sentence,
                        Modifier.testTag(if (report.ok) "start-ok" else "start-not"))
                    if (!sentStart) OutlinedButton(onClick = { sentId = 0L; outcome = null; picked = null; forUpload = false; handedPath = ""; sentName = ""; sentIn = ""; scope.launch { readList() } },
                        shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("upload-back-to-files")) { Text("Back to the files") }
                }
                if (report != null || notKnownHere) OutlinedButton(onClick = back, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Back to ${printer.label}") }
            }
            chosen != null && forUpload -> {
                FileCard(chosen.name, listOf(sizeWords(chosen.file.length()), "from this phone").joinToString(" · "))
                // The send makes this check again itself: a file made for another printer never goes to a U1.
                val sentence = u1BlockerSentence(com.nozzleitall.companion.jobs.u1StartBlocker(chosen.facts, status, emptyList(), false))
                if (sentence.isNotEmpty()) NiaNote(Tone2.BAD, "This file cannot be uploaded", sentence)
                else NiaCard(label = "Checked on this phone") {
                    CheckLine(if (chosen.facts.printerModel.isBlank()) "No printer named in the file" else "Sliced for the ${chosen.facts.printerModel}")
                    val n = chosen.facts.nozzles
                    if (n.isNotEmpty()) CheckLine("${n.size} ${if (n.size == 1) "filament" else "filaments"} · ${n.distinct().joinToString(", ") { java.math.BigDecimal.valueOf(it).stripTrailingZeros().toPlainString() }} mm ${if (n.distinct().size == 1 && n.size > 1) "nozzles" else "nozzle"}")
                    CheckLine("Nothing is started after the upload")
                }
                trouble?.let { NiaNote(Tone2.BAD, "Something went wrong", it) }
                Muted("You are asked once before anything is sent. On the printer the file is read back and compared before it counts as uploaded.")
                Button(enabled = sentence.isEmpty(), onClick = { askingUpload = true }, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("upload-file")) {
                    Icon(Icons.Filled.FileUpload, null, Modifier.size(20.dp)); androidx.compose.foundation.layout.Spacer(Modifier.size(8.dp)); Text("Upload to the printer") }
            }
            chosen != null -> {
                FileCard(chosen.name, listOf(sizeWords(chosen.file.length()), chosen.facts.printerModel.let { if (it.isBlank()) "no printer named in the file" else "sliced for the $it" }).joinToString(" \u00b7 "))
                val using = toolheads.withIndex().filter { it.value != -1 }
                if (using.isNotEmpty()) NiaCard(label = "Which toolhead prints each filament") {
                    if (chosen.used == null) Muted("The file does not say which filaments it uses, so every one it was sliced for is counted.")
                    for ((filament, toolhead) in using) {
                        Text("Filament ${filament + 1}", style = MaterialTheme.typography.titleSmall)
                        Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for (t in 0 until com.nozzleitall.companion.jobs.U1_TOOLHEADS)
                                ToolChoice(t, loadedNow.getOrNull(t), toolhead == t, Modifier.weight(1f).testTag("start-tool-$filament-$t")) { toolheads[filament] = t }
                        }
                    }
                    if (loadedNow.isNotEmpty()) Muted("Colours and materials are what each toolhead has loaded now.")
                }
                val unchosen = toolheads.any { it == null }
                val sentence = if (unchosen) "Choose a toolhead for each filament." else u1BlockerSentence(earlyBlocker(chosen, status, toolheads.map { it ?: -1 }))
                if (sentence.isEmpty()) NiaNote(Tone2.GOOD, "Ready for this file", "The printer is ready for this file.")
                else if (unchosen) NiaNote(Tone2.WARN, "Not ready yet", sentence, icon = Icons.Filled.Info)
                else NiaNote(Tone2.BAD, "Not ready", sentence)
                TextButton(enabled = !checking, onClick = { checking = true; scope.launch { try { status = withContext(Dispatchers.IO) { reader().status() } } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { status = null } finally { checking = false } } },
                    modifier = Modifier.align(Alignment.End)) {
                    Icon(Icons.Filled.Refresh, null, Modifier.size(18.dp)); androidx.compose.foundation.layout.Spacer(Modifier.size(6.dp)); Text(if (checking) "Looking" else "Look at the printer again")
                }
                NiaCard {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("Level the bed before the print", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                        Switch(checked = bedLevel, onCheckedChange = { bedLevel = it }, modifier = Modifier.testTag("bed-level"))
                    }
                }
                trouble?.let { NiaNote(Tone2.BAD, "Something went wrong", it) }
                // Offered only when the check above finds nothing against it. The send makes the same check again itself.
                Button(enabled = sentence.isEmpty() && !checking, onClick = { asking = toolheads.map { it ?: -1 } to bedLevel }, shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("start-print")) {
                    Icon(Icons.Filled.PlayArrow, null, Modifier.size(20.dp)); androidx.compose.foundation.layout.Spacer(Modifier.size(8.dp)); Text("Start this print") }
                Muted("One question is asked before anything is sent.", Modifier.align(Alignment.CenterHorizontally))
            }
            busy != null -> {
                Text("Fetching ${busy.first.name}", style = MaterialTheme.typography.titleMedium)
                val part = (busy.second.toFloat() / busy.first.bytes.coerceAtLeast(1)).coerceIn(0f, 1f)
                LinearProgressIndicator(progress = { part }, modifier = Modifier.fillMaxWidth().clip(CircleShape).semantics { contentDescription = "${(part * 100).toInt()} percent fetched" })
                Text("${sizeWords(busy.second)} of ${sizeWords(busy.first.bytes)}", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            else -> {
                trouble?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                val list = files
                when {
                    list == null && trouble == null -> Text("Reading the printer's files.")
                    list != null && list.isEmpty() -> Text("There are no G-code files on the printer.")
                    list != null -> {
                        Text("Choose a file to get it ready. It is fetched to this phone and checked; nothing on the printer is changed.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        val stamp = remember { java.text.SimpleDateFormat("d MMM yyyy, HH:mm", java.util.Locale.ENGLISH) }
                        if (list.size > MAX_LISTED) Text("The printer has ${list.size} files. The newest $MAX_LISTED are shown.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        for (f in list.take(MAX_LISTED)) {
                            val shape = RoundedCornerShape(18.dp)
                            Surface(shape = shape, color = MaterialTheme.colorScheme.surfaceContainer, border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), modifier = Modifier.fillMaxWidth().clip(shape).clickable(onClickLabel = "Get ${f.name} ready", onClick = { choose(f) })) {
                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(f.name, style = MaterialTheme.typography.titleMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                                    Text(listOfNotNull(sizeWords(f.bytes), if (f.modifiedSeconds > 0) stamp.format(java.util.Date((f.modifiedSeconds * 1000).toLong())) else null).joinToString(" · "),
                                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
                if (trouble != null || list != null) OutlinedButton(onClick = { scope.launch { readList() } }) { Text("Read the list again") }
                // The phone's own file picker: this app reads only the one file chosen there.
                androidx.compose.material3.FilledTonalButton(enabled = !importing, onClick = { pickFromPhone.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("upload-from-phone")) {
                    Icon(Icons.Filled.FileUpload, null, Modifier.size(20.dp)); androidx.compose.foundation.layout.Spacer(Modifier.size(8.dp)); Text(if (importing) "Reading the file" else "Upload a file from this phone") }
            }
        }
    }
}

@Composable
private fun toneColor(tone: Tone) = when (tone) {
    Tone.PROBLEM -> LocalNia.current.status.error
    Tone.ACTIVE -> LocalNia.current.status.printing
    Tone.QUIET -> MaterialTheme.colorScheme.onSurfaceVariant
}

/** How many tiles, from the top of the list, show a moving picture; the rest show still pictures, so many printers do not all stream at once. */
private const val LIVE_TILES = 4

@Composable
private fun Tile(printer: SavedPrinter, view: TileView, model: PrintersViewModel, live: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    val owner = LocalLifecycleOwner.current
    // The printer's camera, asked for each time the screen comes back and again every ten seconds until one is found.
    // A printer with no camera has no picture area: its tile is as it was.
    var camera by remember(printer.id) { mutableStateOf<net.jamesjennison.klippercompanion.Camera?>(null) }
    var started by remember(printer.id) { mutableStateOf(false) }
    LaunchedEffect(printer, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            started = true
            try { while (camera == null) { camera = model.cameraOf(printer).first; if (camera == null) delay(10_000) }; kotlinx.coroutines.awaitCancellation() }
            finally { started = false }
        }
    }
    Surface(shape = shape, color = if (view.tone == Tone.ACTIVE) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer, border = androidx.compose.foundation.BorderStroke(1.dp, if (view.tone == Tone.ACTIVE) MaterialTheme.colorScheme.primary.copy(alpha = 0.5f) else MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().clip(shape).clickable(onClickLabel = "Open ${printer.label}", onClick = onClick).testTag("printer-tile:${printer.id}")) {
        val c = camera
        if (c == null) Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { TileBody(printer.label, view) }
        else Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TilePreview(printer, c, model, live, started, onClick, Modifier.weight(0.42f).align(Alignment.Top))
            Column(Modifier.weight(0.58f), verticalArrangement = Arrangement.spacedBy(6.dp)) { TileBody(printer.label, view) }
        }
    }
}

/**
 * The camera's picture at the left of a tile: moving where the printer's camera gives one and this tile is one of the
 * first [LIVE_TILES], still pictures otherwise or when the moving one does not start in time. A tap anywhere on it opens
 * the printer, the same as a tap on the rest of the tile; the large picture is on the printer's own screen.
 */
@Composable
private fun TilePreview(printer: SavedPrinter, camera: net.jamesjennison.klippercompanion.Camera, model: PrintersViewModel, live: Boolean, started: Boolean, onOpen: () -> Unit, modifier: Modifier) {
    val kind = videoKind(camera)
    var gaveUp by remember(printer.id) { mutableStateOf(false) }
    var video by remember(printer.id) { mutableStateOf(VideoState()) }
    val moving = live && kind != VideoKind.NONE && !gaveUp
    if (moving && started) LaunchedEffect(printer.id, camera) { delay(VIDEO_PATIENCE_MS); if (video.pictures == 0L) gaveUp = true }
    val label = "Camera of ${printer.label}"
    Box(modifier.aspectRatio(16f / 9f).clip(RoundedCornerShape(10.dp)).background(Color.Black).testTag("tile-camera:${printer.id}")) {
        when {
            !started -> {}
            moving && kind == VideoKind.WEBRTC -> WebRtcVideo(printer.address, camera, Modifier.matchParentSize(), label) { video = it }
            moving && kind == VideoKind.MJPEG -> MjpegVideo(printer.address, camera, Modifier.matchParentSize(), label) { video = it }
            else -> StillPictures(printer, model, Modifier.matchParentSize(), label)
        }
        // Over the picture, because a web view under it would keep the touch to itself.
        Box(Modifier.matchParentSize().clickable(onClickLabel = "Open ${printer.label}", role = Role.Button, onClick = onOpen))
        val still = !moving || !video.playing
        val badge = if (moving && video.playing) Color(0xFF5EEAD4) else Color(0xFFC9D1D5)
        if (started) Row(Modifier.align(Alignment.TopStart).padding(5.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.55f)).padding(horizontal = 7.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (!still) Box(Modifier.size(5.dp).clip(CircleShape).background(badge))
            Text(if (still) "STILL" else "LIVE", fontSize = 9.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, letterSpacing = 0.6.sp, color = badge, maxLines = 1, softWrap = false)
        }
    }
}

@Composable
private fun TileBody(label: String?, view: TileView, showState: Boolean = true) {
    label?.let { Text(it, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis) }
    if (showState) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(8.dp).background(toneColor(view.tone), CircleShape))
        Text(view.state, style = MaterialTheme.typography.labelLarge, color = toneColor(view.tone))
    }
    Text(view.detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
    view.percent?.let { percent ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.weight(1f).clip(CircleShape).semantics { contentDescription = "$percent percent printed" })
            Text("$percent%", style = MaterialTheme.typography.labelLarge, fontFamily = Numeric, color = MaterialTheme.colorScheme.primary)
        }
    }
    if (view.nozzle != null || view.bed != null) Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        view.nozzle?.let { Readout("Nozzle", it) }
        view.bed?.let { Readout("Bed", it) }
    }
}

@Composable
private fun WatchSwitch() {
    val context = LocalContext.current
    var reason by remember { mutableStateOf(MonitorService.tellsPauseReason(context)) }
    var on by remember { mutableStateOf(MonitorService.wanted(context) && MonitorService.canNotify(context)) }
    var refused by rememberSaveable { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) { MonitorService.set(context, true); on = true } else refused = true
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text("Tell me about my prints", style = MaterialTheme.typography.titleSmall)
            Text(if (refused) "Notifications are turned off for this app in the phone's settings." else "Keeps watching while the app is closed: started, paused, finished, cancelled, failed, stopped answering.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = on, modifier = Modifier.testTag("watch-switch"), onCheckedChange = { want ->
            refused = false
            if (!want) { MonitorService.set(context, false); on = false }
            else if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) ask.launch(Manifest.permission.POST_NOTIFICATIONS)
            else { MonitorService.set(context, true); on = true }
        })
    }
    // The whole row is the switch, so that a screen reader says what it is for along with whether it is on.
    Row(Modifier.fillMaxWidth().testTag("pause-reason-switch").toggleable(value = reason, role = Role.Switch) { reason = it; MonitorService.setTellsPauseReason(context, it) },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text("Why a printer paused a print", style = MaterialTheme.typography.titleSmall)
            Text("While watching is on: when a printer pauses a print and says why, such as by its own defect detection, the notification says it.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = reason, onCheckedChange = null)
    }
}

/**
 * How long a moving picture is given to show its first picture before still pictures are shown in its place. Longer
 * than the player's own wait before it tries again (twenty seconds), so that it is not given up on mid-try.
 */
private const val VIDEO_PATIENCE_MS = 25_000L

@Composable
private fun CameraView(printer: SavedPrinter, model: PrintersViewModel) {
    val owner = LocalLifecycleOwner.current
    // Asked again each time the screen comes back: a camera can be switched on or off at the printer meanwhile.
    var camera by remember(printer.id) { mutableStateOf<net.jamesjennison.klippercompanion.Camera?>(null) }
    var noCamera by remember(printer.id) { mutableStateOf<String?>(null) }
    var started by remember(printer.id) { mutableStateOf(false) }
    LaunchedEffect(printer, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            started = true
            try { while (camera == null) { val (found, why) = model.cameraOf(printer); camera = found; noCamera = why; if (found == null) delay(10_000) }; kotlinx.coroutines.awaitCancellation() }
            finally { started = false }
        }
    }
    val kind = camera?.let { videoKind(it) } ?: VideoKind.NONE
    // Still pictures are shown when the camera has no moving picture this app can show, or when the moving picture
    // did not start in time; the person can ask for it again.
    var gaveUp by rememberSaveable(printer.id) { mutableStateOf(false) }
    var full by rememberSaveable(printer.id) { mutableStateOf(false) }
    // One try of the moving picture: a new one each time the person asks again, and each time the picture is made
    // large or small, because that builds the player anew. Each try has its own count of pictures and its own wait.
    var tries by rememberSaveable(printer.id) { mutableStateOf(0) }
    var video by remember(printer.id, tries, full) { mutableStateOf(VideoState()) }
    val live = kind != VideoKind.NONE && !gaveUp
    if (live && started) LaunchedEffect(printer.id, camera, tries, full) { delay(VIDEO_PATIENCE_MS); if (video.pictures == 0L) gaveUp = true }
    val label = "Camera of ${printer.label}"
    val picture: @Composable (Modifier) -> Unit = { modifier ->
        val c = camera
        when {
            c == null || !started -> Box(modifier)
            live && kind == VideoKind.WEBRTC -> WebRtcVideo(printer.address, c, modifier.testTag("camera-live"), label) { video = it }
            live && kind == VideoKind.MJPEG -> MjpegVideo(printer.address, c, modifier.testTag("camera-live"), label) { video = it }
            else -> StillPictures(printer, model, modifier, label)
        }
    }
    if (full) Dialog(onDismissRequest = { full = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black).testTag("camera-full")) {
            picture(Modifier.fillMaxSize())
            // Over the picture, because a web view under it would keep the touch to itself.
            Box(Modifier.matchParentSize().clickable(onClickLabel = "Close the large picture", role = Role.Button) { full = false })
            // Over the picture, the same as the page header: close, the printer and what the picture is. The bands
            // darken only the picture's edges, so the words stay readable on a bright camera picture.
            val still = kind == VideoKind.NONE || gaveUp
            Row(Modifier.align(Alignment.TopCenter).fillMaxWidth().background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.8f), Color.Transparent)))
                .windowInsetsPadding(androidx.compose.foundation.layout.WindowInsets.safeDrawing.only(androidx.compose.foundation.layout.WindowInsetsSides.Top + androidx.compose.foundation.layout.WindowInsetsSides.Horizontal))
                .padding(start = 12.dp, end = 16.dp, top = 12.dp, bottom = 28.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                IconButton(onClick = { full = false }, modifier = Modifier.size(48.dp).clip(CircleShape).background(Color(0xB314191D)).border(1.dp, Color.White.copy(alpha = 0.14f), CircleShape).testTag("camera-close")) {
                    Icon(Icons.Filled.Close, "Close", tint = Color.White) }
                Text(printer.label, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                // Fixed colours: the picture is always on black, whatever the phone's theme.
                val badge = if (still) Color(0xFFC9D1D5) else Color(0xFF5EEAD4)
                Row(Modifier.clip(CircleShape).background(badge.copy(alpha = 0.14f)).border(1.dp, badge.copy(alpha = 0.35f), CircleShape).padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (!still) Box(Modifier.size(6.dp).clip(CircleShape).background(badge))
                    Text(if (still) "STILL" else "LIVE", fontSize = 11.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, letterSpacing = 0.8.sp, color = badge, maxLines = 1, softWrap = false)
                }
            }
            Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.8f))))
                .windowInsetsPadding(androidx.compose.foundation.layout.WindowInsets.safeDrawing.only(androidx.compose.foundation.layout.WindowInsetsSides.Bottom + androidx.compose.foundation.layout.WindowInsetsSides.Horizontal))
                .padding(start = 18.dp, end = 8.dp, top = 28.dp, bottom = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(when {
                    kind == VideoKind.NONE -> "Still pictures, one a second. Tap anywhere to close."
                    gaveUp -> "Live video did not start, so these are still pictures."
                    video.playing -> "Live video. Tap anywhere to close."
                    video.pictures > 0 -> "Live video stopped for a moment. Trying again."
                    else -> "Live video: connecting."
                }, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = Color(0xFFC9D1D5))
                if (gaveUp) TextButton(onClick = { tries++; gaveUp = false }) { Text("Try live video", color = Color(0xFFA78BFA)) }
            }
        }
    }
    Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainer, border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), modifier = Modifier.fillMaxWidth()) {
        Column {
            when {
                camera == null -> Text(if (noCamera != null) "Camera: $noCamera" else "Camera: asking the printer.", Modifier.padding(14.dp), style = MaterialTheme.typography.bodySmall)
                // One player at a time: while the large picture is open, the small one is not drawn.
                full -> Text("The camera is shown large.", Modifier.padding(14.dp), style = MaterialTheme.typography.bodySmall)
                else -> Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black)) {
                    picture(Modifier.fillMaxSize())
                    Box(Modifier.matchParentSize().clickable(onClickLabel = "Show the camera large", role = Role.Button) { full = true }.testTag("camera-open"))
                }
            }
            if (camera != null && !full) Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(when {
                    kind == VideoKind.NONE -> "Still pictures, one a second. Tap the picture to see it large."
                    gaveUp -> "Live video did not start, so these are still pictures."
                    video.playing -> "Live video. Tap it to see it large."
                    video.pictures > 0 -> "Live video stopped for a moment. Trying again."
                    else -> "Live video: connecting."
                }, Modifier.weight(1f).testTag("camera-line"), style = MaterialTheme.typography.bodySmall)
                if (gaveUp) TextButton(onClick = { tries++; gaveUp = false }, modifier = Modifier.testTag("camera-retry")) { Text("Try live video") }
            }
        }
    }
}

/** The camera's still pictures, one a second, for as long as the screen is in front. */
@Composable
private fun StillPictures(printer: SavedPrinter, model: PrintersViewModel, modifier: Modifier, description: String) {
    var frame by remember(printer.id) { mutableStateOf<ByteArray?>(null) }
    var problem by remember(printer.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(printer) { model.camera(printer) { bytes, why -> if (bytes != null) frame = bytes; problem = why } }
    val bitmap = remember(frame) { frame?.let { try { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() } catch (e: Exception) { null } } }
    Box(modifier, contentAlignment = Alignment.Center) {
        when {
            bitmap != null -> Image(bitmap, contentDescription = description, contentScale = ContentScale.Fit, modifier = Modifier.matchParentSize().testTag("camera"))
            problem != null -> Text("Camera: $problem", Modifier.padding(14.dp), style = MaterialTheme.typography.bodySmall, color = Color.White)
            else -> Text("Camera: waiting for a picture.", Modifier.padding(14.dp), style = MaterialTheme.typography.bodySmall, color = Color.White)
        }
    }
}

private fun degrees(value: Double?): String = value?.let { "${Math.round(it)} °C" } ?: "not reported"

/** The nozzle in use and the bed: what they are at, what they are set to, and the controls the desktop's rules allow. */
@Composable
private fun HeatCard(printer: SavedPrinter, shown: net.jamesjennison.klippercompanion.PrinterSnapshot?, model: PrintersViewModel) {
    val owner = LocalLifecycleOwner.current
    var facts by remember(printer.id) { mutableStateOf<HeatFacts?>(null) }
    var speed by remember(printer.id) { mutableStateOf<net.jamesjennison.klippercompanion.SpeedFlowStatus?>(null) }
    LaunchedEffect(printer, owner) { owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { model.heat(printer) { h, s -> facts = h; speed = s } } }
    var settingSpeed by rememberSaveable(printer.id) { mutableStateOf(false) }
    val busy = printer.id in model.state.collectAsStateWithLifecycle().value.heating
    var setting by rememberSaveable(printer.id) { mutableStateOf<HeatAction?>(null) }
    var typed by rememberSaveable(printer.id) { mutableStateOf("") }
    val f = facts ?: return
    val file = shown?.filename?.takeIf { f.inPrint }
    val asked = shown?.takeIf { f.inPrint }
    setting?.let { action ->
        val heater = f.of(action)
        val target = typed.trim().toIntOrNull()
        val judged = if (target == null) null else judgeHeat(action, f, target)
        val range = heater?.let { heatRange(it) }
        AlertDialog(onDismissRequest = { setting = null },
            title = { Text(if (action == HeatAction.SET_NOZZLE) "Nozzle temperature" else "Bed temperature") },
            text = {
                // The words scroll: on a small screen, such as a folding phone's outer one, the last of them was cut off.
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(typed, { typed = it.filter(Char::isDigit).take(3) }, label = { Text("Degrees Celsius") }, singleLine = true,
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number), modifier = Modifier.testTag("heat-field"))
                    Text(if (range != null) "0 switches it off. Otherwise ${range.first} to ${range.last} °C, which is what this printer allows." else "The printer does not report this heater's limits.", style = MaterialTheme.typography.bodySmall)
                    if (f.inPrint) Text("This changes the print that is ${if (f.printState == "paused") "paused" else "running"}: ${file?.substringAfterLast('/') ?: "file not named"}.", style = MaterialTheme.typography.bodySmall)
                    (judged as? HeatJudgement.No)?.let { Text(it.sentence, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = { TextButton(enabled = judged is HeatJudgement.Allowed, onClick = { setting = null; model.heatControl(printer.id, action, target ?: 0, asked) }, modifier = Modifier.testTag("heat-set")) {
                Text(if (target == 0) "Switch off" else if (f.inPrint) "Change this print" else "Set") } },
            dismissButton = { TextButton(onClick = { setting = null }) { Text("Cancel") } })
    }
    val speedNow = speedPercent(speed)
    if (settingSpeed) speed?.let { status ->
        val percent = typed.trim().toIntOrNull()
        val judged = percent?.let { judgeSpeed(status, it) }
        AlertDialog(onDismissRequest = { settingSpeed = false },
            title = { Text("Print speed") },
            text = {
                // The words scroll: on a small screen, such as a folding phone's outer one, the last of them was cut off.
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(typed, { typed = it.filter(Char::isDigit).take(3) }, label = { Text("Percent") }, singleLine = true,
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number), modifier = Modifier.testTag("speed-field"))
                    Text("From $SPEED_LOWEST to $SPEED_HIGHEST. 100 is the speed the file was made for. If the file itself changes the speed further on, that replaces this.", style = MaterialTheme.typography.bodySmall)
                    Text("This changes the print that is ${if (f.printState == "paused") "paused" else "running"}: ${file?.substringAfterLast('/') ?: "file not named"}.", style = MaterialTheme.typography.bodySmall)
                    (judged as? SpeedJudgement.No)?.let { Text(it.sentence, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = { TextButton(enabled = judged is SpeedJudgement.Allowed, onClick = { settingSpeed = false; model.speedControl(printer.id, percent ?: 100, asked) }, modifier = Modifier.testTag("speed-set")) { Text("Change this print") } },
            dismissButton = { TextButton(onClick = { settingSpeed = false }) { Text("Cancel") } })
    }
    Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainer, border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), modifier = Modifier.fillMaxWidth().testTag("heat-card")) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SectionLabel(if (f.inPrint && speedNow != null) "Temperatures and speed" else "Temperatures")
            for ((action, name) in listOf(HeatAction.SET_NOZZLE to "Nozzle", HeatAction.SET_BED to "Bed")) {
                val heater = f.of(action) ?: continue
                // A printer with several toolheads: say which one this is, counting from one as its own screen does.
                val which = if (action == HeatAction.SET_NOZZLE && heater.heater != "extruder") " ${(heater.heater.removePrefix("extruder").toIntOrNull() ?: 0) + 1}" else ""
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Muted("$name$which")
                        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(degrees(heater.temperature), fontFamily = Numeric, fontSize = 22.sp, color = if ((heater.target ?: 0.0) > 0.0) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurface)
                            Muted(if ((heater.target ?: 0.0) > 0.0) "→ ${degrees(heater.target)}" else "off", Modifier.padding(bottom = 3.dp))
                        }
                    }
                    OutlinedButton(onClick = { typed = heater.target?.takeIf { it > 0 }?.let { Math.round(it).toString() } ?: ""; setting = action }, enabled = !busy && f.ready,
                        modifier = Modifier.testTag("heat-${action.name}")) { Text("Change") }
                }
            }
            if (f.of(HeatAction.SET_BED) == null) Text("This printer reports no heated bed.", style = MaterialTheme.typography.bodySmall)
            // Only while a print is under way, and only when the printer says what its speed is.
            if (f.inPrint && speedNow != null) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Muted("Print speed")
                    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("$speedNow%", fontFamily = Numeric, fontSize = 22.sp)
                        Muted("of the file's speed", Modifier.padding(bottom = 3.dp))
                    }
                }
                OutlinedButton(onClick = { typed = speedNow.toString(); settingSpeed = true }, enabled = !busy && f.ready, modifier = Modifier.testTag("speed-change")) { Text("Change") }
            }
            // Light by the desktop's rule: it only cools an idle printer, so it is sent at once.
            if (judgeHeat(HeatAction.HEATERS_OFF, f) is HeatJudgement.Allowed && listOfNotNull(f.nozzle, f.bed).any { (it.target ?: 0.0) > 0.0 })
                OutlinedButton(onClick = { model.heatControl(printer.id, HeatAction.HEATERS_OFF, 0, null) }, enabled = !busy, modifier = Modifier.testTag("heat-off")) { Text("Heaters off") }
        }
    }
}

@Composable
private fun PrinterScreen(printer: SavedPrinter, reading: Reading?, busy: Control?, model: PrintersViewModel, back: () -> Unit, remove: () -> Unit, files: () -> Unit, more: () -> Unit) {
    var confirming by rememberSaveable { mutableStateOf(false) }
    var asking by rememberSaveable { mutableStateOf<Control?>(null) }
    // The reading the buttons are shown for. Resume is only sent for exactly this print.
    val shown = reading?.snapshot?.takeIf { reading.error == null }
    var asked by remember { mutableStateOf<net.jamesjennison.klippercompanion.PrinterSnapshot?>(null) }
    if (confirming) AlertDialog(onDismissRequest = { confirming = false },
        title = { Text("Remove ${printer.label}?") },
        text = { Text("This removes the printer and its saved key from this phone. Nothing is sent to the printer.", Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton(onClick = { confirming = false; remove() }) { Text("Remove") } },
        dismissButton = { TextButton(onClick = { confirming = false }) { Text("Keep") } })
    asking?.let { control ->
        AlertDialog(onDismissRequest = { asking = null },
            title = { Text(if (control == Control.STOP) "Stop this print?" else "Emergency stop?") },
            text = { Text(if (control == Control.STOP) "The print on ${printer.label} is cancelled and cannot be continued."
                else "${printer.label} halts at once: heaters and motors off. It needs a firmware restart before it can be used again.", Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = { asking = null; model.control(printer.id, control, asked) }) { Text(control.label) } },
            dismissButton = { TextButton(onClick = { asking = null }) { Text(if (control == Control.STOP) "Keep printing" else "Cancel") } })
    }
    val view = tileOf(reading)
    Page(printer.label, back, status = PageStatus(toneColor(view.tone), view.state)) {
        NiaCard { TileBody(null, view, showState = false) }
        // Why the printer paused or stopped, in its own words; nothing when it gives none. Pause and Resume are below.
        shown?.takeIf { it.ready }?.let { s -> pauseBlockText(s, multiTool(printer.kind))?.let {
            NiaNote(if (s.state == "error") Tone2.BAD else Tone2.WARN, null, it, Modifier.testTag("pause-reason"), icon = if (s.state == "error") Icons.Filled.Error else Icons.Filled.Warning)
        } }
        val offered = offeredControls(reading)
        if (offered.any { it != Control.EMERGENCY_STOP }) Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            for (c in offered) when (c) {
                Control.PAUSE, Control.RESUME -> Button(onClick = { model.control(printer.id, c, shown) }, enabled = busy == null, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("control-${c.name}")) { Text(if (busy == c) "Sending" else c.label) }
                Control.STOP -> OutlinedButton(onClick = { asked = shown; asking = c }, enabled = busy == null, border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.6f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error), modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("control-STOP")) { Text(c.label) }
                Control.EMERGENCY_STOP -> {}
            }
        }
        if (printer.keyUnreadable) Text("This printer's saved key could not be read from the phone's key store, so it is being read without one. If the printer needs its key, remove it here and add it again.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        CameraView(printer, model)
        HeatCard(printer, shown, model)
        NiaCard {
            NavRow(Icons.Filled.Tune, "Machine", "Move and home, toolhead, lights, bed mesh, macros, console", "more-controls", more)
            // Only where this app knows the printer's start rules: the U1.
            if (printer.kind == PrinterKind.SNAPMAKER_U1) {
                androidx.compose.material3.HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                NavRow(Icons.Filled.Folder, "Files on the printer", "Start a print, or upload one from this phone", "printer-files", files)
            }
        }
        // Always there and never switched off, whatever else is on its way or whatever the printer last said (R14).
        OutlinedButton(onClick = { asked = shown; asking = Control.EMERGENCY_STOP }, border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.6f)),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("control-EMERGENCY_STOP")) { Text("Emergency stop") }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Muted(printer.address, Modifier.weight(1f))
            TextButton(onClick = { confirming = true }, modifier = Modifier.testTag("remove-printer"), colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Remove") }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AddPrinterScreen(saved: List<SavedPrinter>, onDone: () -> Unit, add: (String, String, PrinterKind, String) -> String?) {
    var name by rememberSaveable { mutableStateOf("") }
    var address by rememberSaveable { mutableStateOf("") }
    var key by rememberSaveable { mutableStateOf("") }
    var kind by rememberSaveable { mutableStateOf(OFFERED_KINDS.first().first) }
    var problem by rememberSaveable { mutableStateOf<String?>(null) }
    // Looking for printers: only when asked, only on Wi-Fi or a cable, and stopped when this screen is left.
    val context = LocalContext.current
    var looking by remember { mutableStateOf(false) }
    var looked by rememberSaveable { mutableStateOf(false) }
    var found by remember { mutableStateOf(listOf<net.jamesjennison.klippercompanion.DiscoveredPrinter>()) }
    var lookProblem by rememberSaveable { mutableStateOf<String?>(null) }
    val stop = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    DisposableEffect(Unit) { onDispose { stop.set(true) } }
    if (looking) LaunchedEffect(Unit) {
        val own = HomeScan.ownNetwork(context)
        val hosts = own?.let { HomeScan.hostsToAsk(it.first, it.second) }
        if (hosts == null) lookProblem = if (own == null) "This phone is not on Wi-Fi, so there is no home network to look on." else "This phone's network is not a home network, so it is not searched."
        else { lookProblem = null; found = emptyList(); stop.set(false); withContext(Dispatchers.IO) { HomeScan.scan(hosts, cancelled = stop) { p -> found = (found + p).distinctBy { it.address } } } }
        looked = true; looking = false
    }
    Page("Add a printer", back = onDone) {
        NiaCard(label = "Find on this network") {
            androidx.compose.material3.FilledTonalButton(onClick = { looking = true }, enabled = !looking, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("look")) {
                Icon(Icons.Filled.Search, null, Modifier.size(18.dp)); androidx.compose.foundation.layout.Spacer(Modifier.size(8.dp)); Text(if (looking) "Looking on this network" else "Look for printers on this network") }
            Muted("Each address on this phone's Wi-Fi is asked one question that changes nothing. It takes about ten seconds.")
        }
        lookProblem?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        for (p in found) {
            val offered = HomeScan.offered(p)
            // A printer that is already on the list is said to be, by the name it was given, and is not filled in again.
            val already = saved.firstOrNull { samePrinter(it.address, p.address) }
            Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainer, border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), modifier = Modifier.fillMaxWidth().testTag("found")
                .clickable(enabled = offered != null && already == null, onClickLabel = "Fill in this printer", role = Role.Button) { name = p.name; address = p.address; kind = offered!!; problem = null }) {
                Column(Modifier.padding(12.dp)) {
                    Text(p.name, style = MaterialTheme.typography.titleSmall)
                    Text("${p.detail}, at ${p.address}", style = MaterialTheme.typography.bodySmall)
                    Text(when { already != null -> "Already added, as ${already.label}."; offered != null -> "Tap to fill it in below."; else -> "Found, but this app does not show this kind of printer yet." },
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (looked && !looking && found.isEmpty() && lookProblem == null) Text("No printer answered. A printer that is off, or on another network, is not found; its address can still be typed in below.", style = MaterialTheme.typography.bodySmall)
        SectionLabel("Or type it in")
        Muted("Kind of printer")
        // The choices go onto a second line when they do not fit on one, as at the largest text size on a small phone:
        // side by side in one line, the last was squeezed until its name broke in the middle of the word.
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for ((k, label) in OFFERED_KINDS) FilterChip(selected = kind == k, onClick = { kind = k }, label = { Text(label, softWrap = false) })
        }
        OutlinedTextField(address, { address = it; problem = null }, label = { Text("Address") }, singleLine = true, isError = problem != null,
            supportingText = { Text(problem ?: "For example 192.168.1.50, as shown on the printer's own screen.") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth().testTag("address"))
        OutlinedTextField(name, { name = it }, label = { Text("Name (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("name"))
        OutlinedTextField(key, { key = it }, label = { Text("API key (only if the printer asks for one)") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            supportingText = { Text("Kept encrypted on this phone.") }, modifier = Modifier.fillMaxWidth().testTag("api-key"))
        Button(onClick = { problem = add(name, address, kind, key); if (problem == null) onDone() }, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("save-printer")) { Text("Add printer") }
    }
}

/** A file about to be sent: a G-code page, its name and what it is. */
@Composable
private fun FileCard(name: String, detail: String) {
    NiaCard {
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(width = 46.dp, height = 56.dp).clip(RoundedCornerShape(topStart = 10.dp, topEnd = 18.dp, bottomStart = 10.dp, bottomEnd = 10.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHighest).border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(topStart = 10.dp, topEnd = 18.dp, bottomStart = 10.dp, bottomEnd = 10.dp)),
                contentAlignment = Alignment.BottomCenter) {
                // Sized in dp, not sp: the label is part of the page drawing and must fit it at any text size.
                Text("GCODE", Modifier.padding(bottom = 7.dp), fontSize = with(androidx.compose.ui.platform.LocalDensity.current) { 9.dp.toSp() }, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, letterSpacing = 0.6.sp, color = MaterialTheme.colorScheme.primary, maxLines = 1, softWrap = false)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                Muted(detail)
            }
        }
    }
}

/** One line of a checklist, with a teal tick. */
@Composable
private fun CheckLine(text: String) {
    val ok = LocalNia.current.status.ready
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(22.dp).clip(CircleShape).background(ok.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
            Icon(Icons.Filled.Check, null, Modifier.size(14.dp), tint = ok) }
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}


/** A filament's colour as a round swatch; an outline only when the printer reports no colour. */
@Composable
internal fun FilamentDot(filament: LoadedFilament?, size: androidx.compose.ui.unit.Dp) {
    val swatch = filament?.color?.let { Color(it) }
    Box(Modifier.size(size).clip(CircleShape).background(swatch ?: Color.Transparent)
        .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape))  // an outline in both themes, so a white or black filament still shows
}

/** One toolhead to choose for a filament: its loaded colour and material, chosen or not. */
@Composable
private fun ToolChoice(index: Int, filament: LoadedFilament?, chosen: Boolean, modifier: Modifier, choose: () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    val what = when { filament == null -> ""; filament.loaded == false -> "Empty"; else -> filament.material }
    Column(modifier.clip(shape).background(MaterialTheme.colorScheme.surfaceContainerHighest)
        .border(if (chosen) 2.dp else 1.dp, if (chosen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, shape)
        .selectable(selected = chosen, role = Role.RadioButton, onClick = choose)
        .semantics(mergeDescendants = true) { contentDescription = "Toolhead ${index + 1}" + if (what.isBlank()) "" else ", $what" }
        .heightIn(min = 48.dp).padding(vertical = 8.dp, horizontal = 4.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        FilamentDot(filament, 18.dp)
        Text("T${index + 1}", style = MaterialTheme.typography.titleSmall, maxLines = 1, softWrap = false)
        Text(what.ifBlank { " " }, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** A small label over a value in tabular figures: "NOZZLE" over "215 °C". */
@Composable
private fun Readout(label: String, value: String) {
    Column {
        SectionLabel(label)
        Text(value, style = MaterialTheme.typography.titleSmall, fontFamily = Numeric)
    }
}

/** A row that opens another page: an icon, a title, what is there, and a chevron. */
@Composable
private fun NavRow(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, detail: String, tag: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClickLabel = "Open $title", onClick = onClick).heightIn(min = 56.dp).padding(vertical = 6.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(38.dp).clip(RoundedCornerShape(11.dp)).background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer) }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Muted(detail)
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
