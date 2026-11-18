package com.nozzleitall.companion

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import net.jamesjennison.klippercompanion.PrinterKind
import org.json.JSONArray
import org.json.JSONObject

/** One printer the person added. [apiKey] is held in the clear only in memory; on storage it is sealed. */
/**
 * [keptSealed] is set when the saved key could not be opened (the phone's key store lost or refused its key): the
 * printer is still listed, with no key, and the sealed text is written back untouched on every save, so nothing is lost
 * if the key store answers again.
 */
data class SavedPrinter(val id: String, val name: String, val address: String, val kind: PrinterKind, val apiKey: String = "", val keptSealed: String = "") {
    val keyUnreadable: Boolean get() = keptSealed.isNotEmpty()
    val label: String get() = name.ifBlank { address }
}

/** Seals a credential for storage. On the phone this is a key in the Android Keystore that never leaves the device. */
interface Sealer {
    fun seal(clear: String): String
    fun open(sealed: String): String
}

sealed interface StoreRead {
    data class Loaded(val printers: List<SavedPrinter>) : StoreRead
    /** The file is there and could not be read. It is never repaired, guessed at or written over. */
    data class Unreadable(val reason: String) : StoreRead
}

/**
 * The saved printers, in one file. A file that cannot be read is reported, not replaced: the person decides
 * (see [setAside]). A save is written to a second file, forced to storage and renamed over the first, so a save that is
 * interrupted leaves the earlier list.
 */
class PrinterStore(private val file: File, private val sealer: Sealer) {
    fun load(): StoreRead {
        if (!file.exists()) return StoreRead.Loaded(emptyList())
        return try {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val version = root.getInt("version")
            if (version != VERSION) return StoreRead.Unreadable("The saved printers were written by another version of the app ($version).")
            val list = root.getJSONArray("printers")
            StoreRead.Loaded((0 until list.length()).map { i ->
                val o = list.getJSONObject(i)
                val sealed = o.optString("key", "")
                val opened = if (sealed.isEmpty()) "" else try { sealer.open(sealed) } catch (e: Exception) { null }
                SavedPrinter(o.getString("id"), o.optString("name", ""), o.getString("address"),
                    PrinterKind.valueOf(o.getString("kind")), opened.orEmpty(), if (opened == null) sealed else "")
            })
        } catch (e: Exception) {
            StoreRead.Unreadable(e.message ?: e.javaClass.simpleName)
        }
    }

    fun save(printers: List<SavedPrinter>) {
        val list = JSONArray()
        for (p in printers) list.put(JSONObject().put("id", p.id).put("name", p.name).put("address", p.address)
            .put("kind", p.kind.name).put("key", if (p.keyUnreadable) p.keptSealed else if (p.apiKey.isEmpty()) "" else sealer.seal(p.apiKey)))
        val bytes = JSONObject().put("version", VERSION).put("printers", list).toString().toByteArray(Charsets.UTF_8)
        val next = File(file.parentFile, file.name + ".next")
        FileOutputStream(next).use { out -> out.write(bytes); out.fd.sync() }
        Files.move(next.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        // The rename itself is forced to storage where the system allows a directory to be opened for that.
        try { java.nio.channels.FileChannel.open(file.parentFile.toPath(), java.nio.file.StandardOpenOption.READ).use { it.force(true) } } catch (_: java.io.IOException) { }
    }

    /** Moves an unreadable file out of the way, keeping it, so that a new list can be started. Returns the kept file. */
    fun setAside(nowMs: Long): File {
        val kept = File(file.parentFile, file.name + ".unreadable-" + nowMs)
        Files.move(file.toPath(), kept.toPath(), StandardCopyOption.ATOMIC_MOVE)
        return kept
    }

    companion object { const val VERSION = 1 }
}
