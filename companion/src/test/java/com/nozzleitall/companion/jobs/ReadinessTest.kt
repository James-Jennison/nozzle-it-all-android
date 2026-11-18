package com.nozzleitall.companion.jobs

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The cases are data shared with NIA Desktop: src/test/resources/readiness-cases. */
class ReadinessTest {
    private fun cases(file: String): List<JSONObject> {
        val all = JSONObject(File(javaClass.classLoader!!.getResource("readiness-cases/$file")!!.toURI()).readText()).getJSONArray("cases")
        return (0 until all.length()).map { all.getJSONObject(it) }
    }

    private fun doubles(list: JSONArray) = (0 until list.length()).map { list.getDouble(it) }

    @Test
    fun `a start is refused unless the printer shows it is ready for this file`() {
        val all = cases("u1-start.json")
        assertTrue(all.size >= 36)
        for (case in all) {
            val name = case.getString("name")
            val facts = case.getJSONObject("facts").let { GcodeFacts(it.getString("printer_model"), doubles(it.getJSONArray("nozzles"))) }
            val map = case.getJSONArray("map").let { m -> (0 until m.length()).map { m.getInt(it) } }
            val got = u1StartBlocker(facts, case.optJSONObject("status"), map, case.getBoolean("start"))
            val expect = case.getJSONObject("expect")
            assertEquals(name, expect.getString("kind"), got.kind.name)
            if (expect.has("detail")) assertEquals(name, expect.getString("detail"), got.detail)
            if (expect.has("filament")) assertEquals(name, expect.getInt("filament"), got.filament)
            if (expect.has("toolhead")) assertEquals(name, expect.getInt("toolhead"), got.toolhead)
            if (expect.has("sliced")) assertEquals(name, expect.getDouble("sliced"), got.sliced, 1e-9)
            if (expect.has("fitted")) assertEquals(name, expect.getDouble("fitted"), got.fitted, 1e-9)
        }
    }

    @Test
    fun `the prepared file says what it was sliced for and which commands it runs`() {
        val all = cases("gcode-facts.json")
        assertTrue(all.size >= 13)
        for (case in all) {
            val name = case.getString("name")
            val got = readGcodeFacts(case.getString("text").toByteArray(Charsets.UTF_8))
            assertEquals(name, case.getString("printer_model"), got.printerModel)
            assertEquals(name, doubles(case.getJSONArray("nozzles")), got.nozzles)
            val commands = case.getJSONArray("commands").let { c -> (0 until c.length()).map { c.getString(it) }.toSet() }
            assertEquals(name, commands, got.commands)
            assertEquals(name, case.getBoolean("commands_complete"), got.commandsComplete)
        }
    }

    @Test
    fun `a file that is not text gives no facts and does not fail`() {
        val bytes = ByteArray(4096) { (it * 31 + 7).toByte() }
        val facts = readGcodeFacts(bytes)
        assertEquals("", facts.printerModel)
        assertTrue(facts.nozzles.isEmpty())
    }

    @Test
    fun `numbers are read as the desktop reads them`() {
        assertEquals(0.4, leadingNumber(" 0.4 ")!!, 0.0)
        assertEquals(0.6, leadingNumber("0.6mm")!!, 0.0)
        assertEquals(0.5, leadingNumber(".5")!!, 0.0)
        assertEquals(4.0, leadingNumber("4.")!!, 0.0)
        assertEquals(-1.0, leadingNumber("-1e0x")!!, 0.0)
        assertEquals(null, leadingNumber(""))
        assertEquals(null, leadingNumber("abc"))
        assertEquals(null, leadingNumber("1e999"))   // too large: the desktop leaves it out
        assertEquals(null, leadingNumber("1e-999"))  // too small: the same
        assertEquals(0.0, leadingNumber("0.000")!!, 0.0)
        assertTrue(leadingNumber("nan")!!.isNaN())
    }

    /** The one place the phone is stricter than the desktop, on purpose. */
    @Test
    fun `a sliced nozzle that is not a number refuses`() {
        val status = cases("u1-start.json").first().getJSONObject("status")
        val facts = GcodeFacts("Snapmaker U1", listOf(Double.NaN))
        assertEquals(BlockerKind.NozzleMismatch, u1StartBlocker(facts, status, listOf(0), true).kind)
    }

    @Test
    fun `every refusal has its own sentence for the person`() {
        assertEquals("", u1BlockerSentence(Blocker()))
        for (kind in BlockerKind.values()) if (kind != BlockerKind.None) assertTrue(kind.name, u1BlockerSentence(Blocker(kind, detail = "x", filament = 0, toolhead = 0)).length > 20)
        assertEquals("Filament 1 was sliced for a 0.4 mm nozzle, but toolhead 4 has a 0.6 mm nozzle.",
            u1BlockerSentence(Blocker(BlockerKind.NozzleMismatch, filament = 0, toolhead = 3, sliced = 0.4, fitted = 0.6)))
        assertEquals("Toolhead 3 has no filament loaded (needed for filament 2).", u1BlockerSentence(Blocker(BlockerKind.ToolheadEmpty, filament = 1, toolhead = 2)))
        assertTrue(u1BlockerSentence(Blocker(BlockerKind.NozzleMismatch, filament = 0, toolhead = 0, sliced = Double.NaN, fitted = 0.4)).contains("unreadable mm"))
    }
}
