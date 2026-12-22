package com.nozzleitall.companion

import net.jamesjennison.klippercompanion.DiscoveredPrinter
import net.jamesjennison.klippercompanion.PrinterKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeScanTest {
    @Test fun thePhonesOwnNetworkIsAskedAndNothingElse() {
        val home = HomeScan.hostsToAsk("192.168.1.37", 24)!!
        assertEquals(253, home.size); assertEquals("192.168.1.1", home.first()); assertEquals("192.168.1.254", home.last())
        assertTrue("192.168.1.37" !in home); assertTrue("192.168.1.0" !in home); assertTrue("192.168.1.255" !in home)
        // A larger network is still asked only around the phone, so the number of questions is bounded.
        val large = HomeScan.hostsToAsk("10.4.9.200", 16)!!; assertEquals(253, large.size); assertTrue(large.all { it.startsWith("10.4.9.") })
        // A smaller one only in its own range.
        assertEquals(listOf("192.168.1.33", "192.168.1.34", "192.168.1.35", "192.168.1.36", "192.168.1.38"), HomeScan.hostsToAsk("192.168.1.37", 29))
        assertEquals(253, HomeScan.hostsToAsk("172.20.5.9", 24)!!.size)
    }

    @Test fun anAddressThatIsNotAHomeAddressIsNeverSearched() {
        for (own in listOf("8.8.8.8", "100.64.0.9", "172.32.0.1", "169.254.1.1", "192.169.1.1", "", "not.an.address", "192.168.1", "192.168.1.999"))
            assertNull(own, HomeScan.hostsToAsk(own, 24))
        assertNull(HomeScan.hostsToAsk("192.168.1.37", 31)); assertNull(HomeScan.hostsToAsk("192.168.1.37", 0))
    }

    @Test fun onlyAKindThisAppShowsIsOffered() {
        fun found(kind: PrinterKind) = DiscoveredPrinter("192.168.1.5", kind, "p", null)
        assertEquals(PrinterKind.SNAPMAKER_U1, HomeScan.offered(found(PrinterKind.SNAPMAKER_U1))); assertEquals(PrinterKind.GENERIC_KLIPPER, HomeScan.offered(found(PrinterKind.GENERIC_KLIPPER)))
        assertEquals(PrinterKind.ELEGOO_COSMOS, HomeScan.offered(found(PrinterKind.ELEGOO_COSMOS)))
        for (kind in PrinterKind.entries - OFFERED_KINDS.map { it.first }.toSet()) assertNull(kind.name, HomeScan.offered(found(kind)))
    }

    @Test fun aHostThatDoesNotAnswerIsNotAPrinter() {
        // Nothing listens on port 9 of this computer.
        assertNull(HomeScan.ask(HomeScan.client(200), "127.0.0.1", listOf(9), 200))
    }

    @Test fun wordsFromADeviceOnTheNetworkAreOnlyEverPlainAndShort() {
        assertEquals("printer", HomeScan.plain("  printer\n", 60)); assertEquals("ab", HomeScan.plain("a\u0000\u001b\u202eb", 60)); assertEquals("x".repeat(60), HomeScan.plain("x".repeat(5000), 60))
        assertEquals("", HomeScan.plain(null, 60)); assertEquals("K1 Max", HomeScan.plain("K1 Max", 60))
    }

    @Test fun aSearchEndsAtItsTimeLimitAndHandsNothingOnAfterwards() {
        // Addresses that do not answer (a range kept for documentation): the search is over by its limit, not by theirs.
        val started = System.nanoTime(); var found = 0
        HomeScan.scan((1..200).map { "192.0.2.$it" }, listOf(9), millis = 1200) { found++ }
        val took = (System.nanoTime() - started) / 1_000_000
        assertTrue("took $took ms", took < 4000); assertEquals(0, found)
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(true)
        HomeScan.scan(listOf("127.0.0.1"), listOf(9), cancelled) { found++ }; assertEquals(0, found)
    }

    @Test fun aU1IsKnownByWhatItIsMadeOfWhateverItsFirmwareCallsItself() {
        val classify = net.jamesjennison.klippercompanion.PrinterDiscovery::classifyMoonraker
        val u1Objects = listOf("gcode_move", "print_task_config", "filament_detect", "extruder", "extruder1")
        // The Owner's own U1, on PAXX's firmware: the version text places it as plain Klipper.
        val paxx = classify("lava", "", "2.0.0-paxx12-24", "192.168.1.243", false, false)
        assertEquals(PrinterKind.GENERIC_KLIPPER, paxx.kind)
        val seen = HomeScan.asU1IfItIsOne(paxx, u1Objects, "2.0.0-paxx12-24")
        assertEquals(PrinterKind.SNAPMAKER_U1, seen.kind); assertEquals("Snapmaker U1 (2.0.0-paxx12-24)", seen.detail); assertEquals("lava", seen.name); assertEquals("192.168.1.243", seen.address)
        // An ordinary Klipper printer stays one, and so does a Centauri Carbon on COSMOS, whatever objects it lists.
        val voron = classify("voron", "", "v0.12.0-300", "192.168.1.9", false, false)
        assertEquals(PrinterKind.GENERIC_KLIPPER, HomeScan.asU1IfItIsOne(voron, listOf("gcode_move", "extruder"), "v0.12.0-300").kind)
        val carbon = classify("centauri-carbon-1", "OpenCentauri Cosmos", "Release - 26.10.1", "192.168.1.114", false, false)
        assertEquals(carbon, HomeScan.asU1IfItIsOne(carbon, u1Objects, "Release - 26.10.1"))
        // A U1 on Snapmaker's own firmware was already known by its version, and is left as it was.
        val stock = classify("u1", "", "1.6.0.267_20260815150420", "192.168.1.7", false, false)
        assertEquals(stock, HomeScan.asU1IfItIsOne(stock, u1Objects, "1.6.0.267_20260815150420")); assertEquals(PrinterKind.SNAPMAKER_U1, stock.kind)
        assertEquals(listOf(80, 7125), HomeScan.PORTS)
    }

    @Test fun aCentauriCarbonOnCosmosIsItsOwnKindAndAnAfcObjectMeansACanvas() {
        val classify = net.jamesjennison.klippercompanion.PrinterDiscovery::classifyMoonraker
        val plain = classify("centauri-carbon-1", "OpenCentauri Cosmos", "Release - 26.10.1", "192.168.1.114", false, false)
        assertEquals("the shared classification is unchanged", PrinterKind.GENERIC_KLIPPER, plain.kind)
        val noCanvas = HomeScan.asCosmosCentauriIfItIsOne(plain, listOf("gcode_move", "extruder"))
        assertEquals(PrinterKind.ELEGOO_COSMOS, noCanvas.kind); assertEquals(net.jamesjennison.klippercompanion.SlicingPrinterModel.ELEGOO_CENTAURI_CARBON, noCanvas.slicingModel)
        assertEquals("Elegoo Centauri Carbon (COSMOS) (Release - 26.10.1)", noCanvas.detail); assertEquals("192.168.1.114", noCanvas.address); assertEquals("centauri-carbon-1", noCanvas.name)
        val canvas = HomeScan.asCosmosCentauriIfItIsOne(plain, listOf("gcode_move", "extruder", "AFC", "AFC_lane CANVAS_1"))
        assertEquals(PrinterKind.ELEGOO_COSMOS, canvas.kind); assertEquals(net.jamesjennison.klippercompanion.SlicingPrinterModel.ELEGOO_CENTAURI_CARBON_COSMOS_CANVAS, canvas.slicingModel)
        assertEquals("Elegoo Centauri Carbon with CANVAS (COSMOS) (Release - 26.10.1)", canvas.detail)
        // Anything else is left as it was: plain Klipper, a U1, and a printer the discovery already placed as a Carbon on stock firmware.
        val voron = classify("voron", "", "v0.12.0-300", "192.168.1.9", false, false)
        assertEquals(voron, HomeScan.asCosmosCentauriIfItIsOne(voron, listOf("AFC")))
        val u1 = classify("u1", "", "1.6.0.267_20260815150420", "192.168.1.7", false, false)
        assertEquals(u1, HomeScan.asCosmosCentauriIfItIsOne(u1, listOf("AFC")))
    }

    @Test fun aCosmosCentauriCanBeReadButNotStartedFromThePhone() {
        val caps = net.jamesjennison.klippercompanion.capabilitiesFor(PrinterKind.ELEGOO_COSMOS)
        assertEquals(net.jamesjennison.klippercompanion.PrinterTransport.MOONRAKER, caps.transport); assertTrue(caps.supportsCamera); assertFalse("not yet run on a real print from the phone", caps.verifiedOnRealHardware)
        assertFalse("start is off until one verified physical print (COMPANION_PLAN rule 7)", net.jamesjennison.klippercompanion.startVerifiedFor(PrinterKind.ELEGOO_COSMOS))
        assertTrue(net.jamesjennison.klippercompanion.startVerifiedFor(PrinterKind.GENERIC_KLIPPER))
        assertTrue(serviceFor(SavedPrinter("a", "cc", "http://192.168.1.114", PrinterKind.ELEGOO_COSMOS)) is net.jamesjennison.klippercompanion.Moonraker)
    }

    @Test fun aVpnIsNeverTheNetworkToSearch() {
        val tailscale = HomeScan.Candidate(wifiOrCable = true, vpn = true, address = "100.64.0.5", prefix = 32)   // reports Wi-Fi and VPN
        val wifi = HomeScan.Candidate(true, false, "192.168.1.20", 24)
        val cell = HomeScan.Candidate(false, false, "100.64.7.9", 30)
        assertEquals("192.168.1.20" to 24, HomeScan.pickOwn(listOf(cell, tailscale, wifi)))
        assertEquals("192.168.1.20" to 24, HomeScan.pickOwn(listOf(tailscale, wifi)))
        assertNull("a VPN over mobile data is not a home network", HomeScan.pickOwn(listOf(cell, tailscale)))
        assertNull(HomeScan.pickOwn(emptyList()))
        assertNull("a Wi-Fi network with no IPv4 address", HomeScan.pickOwn(listOf(HomeScan.Candidate(true, false, null, 0))))
        assertEquals("the phone's own /24 minus the phone itself", 253, HomeScan.hostsToAsk("192.168.1.20", 24)!!.size)
    }
}
