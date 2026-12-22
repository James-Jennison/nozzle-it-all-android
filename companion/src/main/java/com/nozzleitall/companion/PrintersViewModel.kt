package com.nozzleitall.companion

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.jamesjennison.klippercompanion.Moonraker
import net.jamesjennison.klippercompanion.PrinterKind
import net.jamesjennison.klippercompanion.PrinterService
import net.jamesjennison.klippercompanion.PrinterSnapshot

/** [busy]: the control being sent to each printer, by printer id. One at a time per printer. */
data class UiState(val busy: Map<String, Control> = emptyMap(), val loaded: Boolean = false, val printers: List<SavedPrinter> = emptyList(), val readings: Map<String, Reading> = emptyMap(),
                   val unreadable: String? = null, val notice: String? = null,
                   /** The printers a temperature control is on its way to. One at a time per printer. */
                   val heating: Set<String> = emptySet())

/** The printer kinds this build shows. A kind is added here only once its screens have been run against a simulator or a printer. */
val OFFERED_KINDS: List<Pair<PrinterKind, String>> = listOf(
    PrinterKind.GENERIC_KLIPPER to "Klipper (Moonraker)",
    PrinterKind.SNAPMAKER_U1 to "Snapmaker U1",
    PrinterKind.ELEGOO_COSMOS to "Centauri Carbon (COSMOS)")

fun serviceFor(printer: SavedPrinter): PrinterService = when (printer.kind) {
    PrinterKind.GENERIC_KLIPPER, PrinterKind.SNAPMAKER_U1, PrinterKind.ELEGOO_COSMOS -> Moonraker(printer.address, printer.apiKey)
    else -> throw IllegalArgumentException("This build does not show ${printer.kind.name} printers yet.")
}

class PrintersViewModel(app: Application) : AndroidViewModel(app) {
    private val store = PrinterStore(File(app.filesDir, "printers.json"), KeystoreSealer())
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    init { viewModelScope.launch { reload() } }

    private suspend fun reload() {
        when (val read = withContext(Dispatchers.IO) { store.load() }) {
            is StoreRead.Loaded -> _state.update { it.copy(loaded = true, printers = read.printers, unreadable = null) }
            is StoreRead.Unreadable -> _state.update { it.copy(loaded = true, printers = emptyList(), unreadable = read.reason) }
        }
    }

    /** Checks what was typed. Returns the sentence to show, or null when the printer was accepted and is being saved. */
    fun add(name: String, typedAddress: String, kind: PrinterKind, apiKey: String): String? {
        val address = normalAddress(typedAddress)
        if (address.isEmpty()) return "Enter the printer's address."
        val base = try { Moonraker.parseAddress(address).toString() } catch (e: IllegalArgumentException) { return e.message ?: "That address cannot be used." }
        if (_state.value.printers.any { it.address == base }) return "That printer is already in the list."
        val added = SavedPrinter(UUID.randomUUID().toString(), name.trim(), base, kind, apiKey.trim())
        persist { list -> if (list.any { it.address == base }) list else list + added }
        return null
    }

    fun remove(id: String) { persist { list -> list.filterNot { it.id == id } }; MonitorService.forget(getApplication(), id) }

    private val saving = kotlinx.coroutines.sync.Mutex()

    /** Changes the list. Changes are applied one after another, each to the list the one before it left. */
    private fun persist(change: (List<SavedPrinter>) -> List<SavedPrinter>) {
        if (_state.value.unreadable != null) return
        viewModelScope.launch {
            try {
                saving.lock()
                try {
                    // Worked out, saved and shown before the next change may start, so no change is built on an old list.
                    val next = change(_state.value.printers)
                    withContext(Dispatchers.IO) { store.save(next) }
                    _state.update { it.copy(printers = next, readings = it.readings.filterKeys { id -> next.any { p -> p.id == id } }) }
                } finally { saving.unlock() }
            } catch (e: Exception) {
                _state.update { it.copy(notice = "The change was not saved: ${e.message ?: e.javaClass.simpleName}") }
            }
        }
    }

    /** The person chose to start a new list. The unreadable file is kept beside it under another name. */
    fun startNewList() {
        viewModelScope.launch {
            try {
                val kept = withContext(Dispatchers.IO) { store.setAside(System.currentTimeMillis()) }
                _state.update { it.copy(notice = "The old file was kept as ${kept.name}.") }
                reload()
            } catch (e: Exception) {
                _state.update { it.copy(notice = "The old file could not be moved: ${e.message ?: e.javaClass.simpleName}") }
            }
        }
    }

    fun clearNotice() = _state.update { it.copy(notice = null) }

    /** Reads every saved printer every few seconds for as long as the caller stays active (the screen being shown). */
    suspend fun watch() {
        state.map { it.printers }.distinctUntilChanged().collectLatest { printers ->
            coroutineScope { for (p in printers) launch(Dispatchers.IO) { watchOne(p) } }
        }
    }

    private suspend fun watchOne(printer: SavedPrinter) {
        val service = try { serviceFor(printer) } catch (e: IllegalArgumentException) {
            put(printer.id, Reading(error = e.message ?: "This printer cannot be read.")); return
        }
        try {
            while (kotlin.coroutines.coroutineContext.isActive) {
                val started = SystemClock.elapsedRealtime()
                val reading = try { Reading(snapshot = service.snapshot()) } catch (e: Exception) { Reading(error = plainError(e)) }
                if (kotlin.coroutines.coroutineContext.isActive) put(printer.id, reading)
                delay((PERIOD_MS - (SystemClock.elapsedRealtime() - started)).coerceAtLeast(500))
            }
        } finally {
            try { service.close() } catch (_: Exception) { }
            // A reading is current only while it is being renewed.
            _state.update { it.copy(readings = it.readings - printer.id) }
        }
    }

    /**
     * Sends one control to one printer, with its own connection. [shown] is the reading the button was shown for.
     * One control at a time per printer: a second press while one is running does nothing. Called on the main thread
     * only, so the check and the mark cannot interleave. A printer that has been removed is sent nothing.
     */
    fun control(printerId: String, control: Control, shown: PrinterSnapshot?) {
        val printer = _state.value.printers.firstOrNull { it.id == printerId }
        if (printer == null) { _state.update { it.copy(notice = "That printer is no longer in the list. Nothing was sent.") }; return }
        // Nothing stands in the way of an emergency stop (R14): it is sent even while another control is still on its way.
        val urgent = control == Control.EMERGENCY_STOP
        if (!urgent && printerId in _state.value.busy) return
        if (!urgent) _state.update { it.copy(busy = it.busy + (printerId to control)) }
        viewModelScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    val service = try { serviceFor(printer) } catch (e: IllegalArgumentException) { return@withContext ControlResult.NotSent(plainError(e)) }
                    try { runControl(service, control, shown) } finally { try { service.close() } catch (_: Exception) { } }
                }
            } finally { if (!urgent) _state.update { it.copy(busy = it.busy - printerId) } }
            _state.update { it.copy(notice = "${printer.label}: ${result.sentence}") }
        }
    }

    /** Reads the printer's heaters every few seconds for as long as the caller stays active. */
    suspend fun heat(printer: SavedPrinter, show: (HeatFacts?, net.jamesjennison.klippercompanion.SpeedFlowStatus?) -> Unit) = withContext(Dispatchers.IO) {
        val service = try { serviceFor(printer) } catch (e: IllegalArgumentException) { show(null, null); return@withContext }
        try {
            while (kotlin.coroutines.coroutineContext.isActive) {
                val facts = try { readHeat(service) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { null }
                // The speed is read only while a print is under way: it is only then that it is shown.
                val speed = if (facts?.inPrint == true) try { service.speedFlowStatus() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { null } else null
                if (kotlin.coroutines.coroutineContext.isActive) show(facts, speed)
                delay(4000)
            }
        } finally { try { service.close() } catch (_: Exception) { } }
    }

    /** Sends one temperature control. [shown] is the reading the person was asked on, which names the print when one was running. */
    fun heatControl(printerId: String, action: HeatAction, target: Int, shown: PrinterSnapshot?) {
        val printer = _state.value.printers.firstOrNull { it.id == printerId } ?: return
        // One at a time per printer: taken and checked in one step, so two presses cannot both get through.
        var taken = false
        _state.update { if (printerId in it.heating) it else { taken = true; it.copy(heating = it.heating + printerId) } }
        if (!taken) return
        viewModelScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    val service = try { serviceFor(printer) } catch (e: IllegalArgumentException) { return@withContext ControlResult.NotSent(plainError(e)) }
                    try { runHeat(service, action, target, shown) } finally { try { service.close() } catch (_: Exception) { } }
                }
            } finally { _state.update { it.copy(heating = it.heating - printerId) } }
            // An accepted control needs no notice: the temperatures on screen follow. Anything else is said.
            if (result !is ControlResult.Done) _state.update { it.copy(notice = "${printer.label}: ${result.sentence}") }
        }
    }

    /** Sets the print speed of the print the person was asked about. */
    fun speedControl(printerId: String, percent: Int, shown: PrinterSnapshot?) {
        val printer = _state.value.printers.firstOrNull { it.id == printerId } ?: return
        var taken = false
        _state.update { if (printerId in it.heating) it else { taken = true; it.copy(heating = it.heating + printerId) } }
        if (!taken) return
        viewModelScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    val service = try { serviceFor(printer) } catch (e: IllegalArgumentException) { return@withContext ControlResult.NotSent(plainError(e)) }
                    try { runSpeed(service, percent, shown) } finally { try { service.close() } catch (_: Exception) { } }
                }
            } finally { _state.update { it.copy(heating = it.heating - printerId) } }
            if (result !is ControlResult.Done) _state.update { it.copy(notice = "${printer.label}: ${result.sentence}") }
        }
    }

    /** The camera of this printer to show, or null with the reason there is none. One question to the printer. */
    suspend fun cameraOf(printer: SavedPrinter): Pair<net.jamesjennison.klippercompanion.Camera?, String?> = withContext(Dispatchers.IO) {
        val service = try { serviceFor(printer) } catch (e: IllegalArgumentException) { return@withContext null to plainError(e) }
        try { cameraToShow(service.cameras())?.let { it to null } ?: (null to "This printer lists no camera.") }
        catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { null to plainError(e) }
        finally { try { service.close() } catch (_: Exception) { } }
    }

    /** Fetches still pictures from the printer's first camera for as long as the caller stays active. */
    suspend fun camera(printer: SavedPrinter, show: (ByteArray?, String?) -> Unit) = withContext(Dispatchers.IO) {
        val service = try { serviceFor(printer) } catch (e: IllegalArgumentException) { show(null, plainError(e)); return@withContext }
        try {
            var camera: net.jamesjennison.klippercompanion.Camera? = null
            while (kotlin.coroutines.coroutineContext.isActive) {
                try {
                    if (camera == null) camera = service.cameras().firstOrNull { it.snapshot.isNotBlank() }
                    val c = camera
                    if (c == null) { show(null, "This printer lists no camera that gives still pictures."); delay(10_000); continue }
                    val bytes = service.image(c)
                    if (kotlin.coroutines.coroutineContext.isActive) show(bytes, null)
                    delay(1000)
                } catch (e: kotlinx.coroutines.CancellationException) { throw e
                } catch (e: Exception) { show(null, plainError(e)); camera = null; delay(3000) }
            }
        } finally { try { service.close() } catch (_: Exception) { } }
    }

    private fun put(id: String, reading: Reading) = _state.update { if (it.printers.none { p -> p.id == id }) it else it.copy(readings = it.readings + (id to reading)) }

    private companion object { const val PERIOD_MS = 3000L }
}
