package com.nozzleitall.companion

import java.io.File
import java.nio.file.Files
import net.jamesjennison.klippercompanion.PrinterKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrinterStoreTest {
    private object Reverse : Sealer {
        override fun seal(clear: String) = "sealed:" + clear.reversed()
        override fun open(sealed: String): String { require(sealed.startsWith("sealed:")) { "not sealed" }; return sealed.removePrefix("sealed:").reversed() }
    }
    private fun dir(): File = Files.createTempDirectory("store").toFile()
    private val two = listOf(SavedPrinter("a", "Bench", "http://192.168.1.50/", PrinterKind.SNAPMAKER_U1, "s3cret-key"),
        SavedPrinter("b", "", "http://192.168.1.51/", PrinterKind.GENERIC_KLIPPER))

    @Test fun noFileIsAnEmptyList() { assertEquals(StoreRead.Loaded(emptyList()), PrinterStore(File(dir(), "p.json"), Reverse).load()) }

    @Test fun whatIsSavedIsReadBack() {
        val f = File(dir(), "p.json"); PrinterStore(f, Reverse).save(two)
        assertEquals(StoreRead.Loaded(two), PrinterStore(f, Reverse).load())
        assertFalse("no half-written file is left", File(f.parentFile, "p.json.next").exists())
    }

    @Test fun theKeyIsNotStoredInTheClear() {
        val f = File(dir(), "p.json"); PrinterStore(f, Reverse).save(two)
        assertFalse(f.readText().contains("s3cret-key"))
    }

    @Test fun aDamagedFileIsReportedAndLeftAlone() {
        val f = File(dir(), "p.json"); f.writeText("{\"version\":1,\"printers\":[{\"id\":")
        val store = PrinterStore(f, Reverse)
        assertTrue(store.load() is StoreRead.Unreadable)
        assertEquals("{\"version\":1,\"printers\":[{\"id\":", f.readText())
    }

    @Test fun aKindThisBuildDoesNotKnowIsUnreadableNotDropped() {
        val f = File(dir(), "p.json"); f.writeText("{\"version\":1,\"printers\":[{\"id\":\"a\",\"address\":\"http://10.0.0.2/\",\"kind\":\"HOLOGRAPHIC\"}]}")
        assertTrue(PrinterStore(f, Reverse).load() is StoreRead.Unreadable)
    }

    @Test fun aKeyThatCannotBeOpenedKeepsThePrinterAndTheSealedText() {
        val f = File(dir(), "p.json"); f.writeText("{\"version\":1,\"printers\":[{\"id\":\"a\",\"address\":\"http://10.0.0.2/\",\"kind\":\"GENERIC_KLIPPER\",\"key\":\"garbage\"}]}")
        val store = PrinterStore(f, Reverse); val read = store.load() as StoreRead.Loaded
        assertTrue(read.printers.single().keyUnreadable); assertEquals("", read.printers.single().apiKey)
        store.save(read.printers + two[1])
        assertTrue("the sealed text is written back untouched", f.readText().contains("\"key\":\"garbage\""))
        assertEquals(2, (store.load() as StoreRead.Loaded).printers.size)
    }

    @Test fun anotherVersionIsUnreadable() {
        val f = File(dir(), "p.json"); f.writeText("{\"version\":2,\"printers\":[]}")
        assertTrue(PrinterStore(f, Reverse).load() is StoreRead.Unreadable)
    }

    @Test fun settingAsideKeepsTheOldFile() {
        val f = File(dir(), "p.json"); f.writeText("junk")
        val store = PrinterStore(f, Reverse); val kept = store.setAside(42)
        assertEquals("junk", kept.readText()); assertFalse(f.exists())
        assertEquals(StoreRead.Loaded(emptyList()), store.load())
    }
}
