package com.nozzleitall.companion

import net.jamesjennison.klippercompanion.DiscoveredPrinter
import net.jamesjennison.klippercompanion.PrinterKind
import org.junit.Assert.assertEquals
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
}
