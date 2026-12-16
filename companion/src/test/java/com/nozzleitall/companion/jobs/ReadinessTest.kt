package com.nozzleitall.companion.jobs

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        assertEquals(50, all.size)
        for (case in all) {
            val name = case.getString("name")
            val facts = case.getJSONObject("facts").let {
                GcodeFacts(it.getString("printer_model"), doubles(it.getJSONArray("nozzles")), nozzlesPlain = it.optBoolean("nozzles_plain", true))
            }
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
        assertEquals(20, all.size)
        for (case in all) {
            val name = case.getString("name")
            val got = readGcodeFacts(case.getString("text").toByteArray(Charsets.UTF_8))
            assertEquals(name, case.getString("printer_model"), got.printerModel)
            assertEquals(name, doubles(case.getJSONArray("nozzles")), got.nozzles)
            val commands = case.getJSONArray("commands").let { c -> (0 until c.length()).map { c.getString(it) }.toSet() }
            assertEquals(name, commands, got.commands)
            assertEquals(name, case.getBoolean("commands_complete"), got.commandsComplete)
            if (case.has("nozzles_plain")) assertEquals(name, case.getBoolean("nozzles_plain"), got.nozzlesPlain)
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
        assertTrue(leadingNumber("NAN(1)")!!.isNaN())
        assertEquals(Double.POSITIVE_INFINITY, leadingNumber("Infinity")!!, 0.0)
        assertEquals(Double.NEGATIVE_INFINITY, leadingNumber("-INF")!!, 0.0)
        assertEquals(0.25, leadingNumber("0x1p-2")!!, 0.0)      // hexadecimal, as std::stod reads it
        assertEquals(1.0, leadingNumber("0x1")!!, 0.0)
        assertEquals(0.5, leadingNumber("0X.8")!!, 0.0)
        assertEquals(0.0, leadingNumber("0xg")!!, 0.0)          // only the 0 is a number
        assertEquals(null, leadingNumber("1e-320"))             // too small to hold at full precision
        assertEquals(0.4, leadingNumber("0.4e")!!, 0.0)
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

    @Test
    fun `a printer's answer is read only when it is standard JSON`() {
        val good = """ {"result":{"status":{"print_stats":{"state":"standby","n":-1.5e3,"l":[true,false,null,[],{}]},"t":"a\n\u00e9\ud83d\ude00\\"}}} """
        assertEquals("standby", parseStandardJson(good)!!.getJSONObject("result").getJSONObject("status").getJSONObject("print_stats").getString("state"))
        val refused = listOf(
            "", "[]", "null", "\"text\"", "{", "{}x",
            "{'print_stats':{'state':'standby'}}",              // single quotes
            "{print_stats:{\"state\":\"standby\"}}",            // a name without quotes
            "{\"a\":standby}",                                  // a word without quotes
            "{\"a\":NaN}", "{\"a\":Infinity}", "{\"a\":-Infinity}", // what a Python program writes for such numbers
            "{\"a\":+1}", "{\"a\":01}", "{\"a\":1.}", "{\"a\":.5}", "{\"a\":0x10}", "{\"a\":1e}", "{\"a\":1e999}",
            "{\"a\":1,}", "{\"a\":[1,]}", "{\"a\":1;\"b\":2}", "{\"a\"=1}",
            "{\"a\":1} // note", "/* note */{\"a\":1}", "{\"a\":1}{\"b\":2}",
            "{\"a\":\"line\nbreak\"}", "{\"a\":\"\\x41\"}", "{\"a\":\"\\ud83d\"}", "{\"a\":\"\\ude00\"}", "{\"a\":\"open}",
            "{\"a\":" + "[".repeat(200) + "]".repeat(200) + "}",
        )
        for (text in refused) assertEquals(text.take(40), null, parseStandardJson(text))
        // Android's reader would have taken these and found an idle printer in them.
        assertEquals(null, parseStandardJson("{\"print_stats\":{\"state\":\"standby\"},\"heater_bed\":{\"temperature\":NaN}}"))
    }

    /** The desktop holds the same lines (test_u1_job_journal.cpp, "A nozzle line that is not plain numbers is never started"). */
    @Test
    fun `a nozzle line that is not plain numbers is never started from the phone`() {
        val status = cases("u1-start.json").first().getJSONObject("status")
        fun facts(line: String) = readGcodeFacts("; printer_model = Snapmaker U1\n; nozzle_diameter = $line\n".toByteArray())
        for (line in listOf("0.4,0.4", " 0.4 , 0.6\r", "+0.4,-.5,4.,1e0", "0.40")) {
            assertTrue(line, facts(line).nozzlesPlain)
        }
        assertEquals(BlockerKind.None, u1StartBlocker(facts("0.4,0.4"), status, listOf(0, 1), true).kind)
        for (line in listOf("0x1p-2", "0x1p-1070,0.4", "abc,0.4,0.6", "0.4mm", "0.4e", "nan", "inf", "1e400", "1e-320", "0.4,,0.4", "", "0.4;0.4", "0.4 0.4")) {
            val f = facts(line)
            assertFalse(line, f.nozzlesPlain)
            val refused = u1StartBlocker(f, status, listOf(0, 1), true)
            assertEquals(line, BlockerKind.FileNotChecked, refused.kind)
            assertTrue(u1BlockerSentence(refused).contains("nozzles"))
            // Sending without starting, and a start that maps no filament, compare no nozzle and are not held up.
            assertEquals(line, BlockerKind.None, u1StartBlocker(f, status, listOf(0, 1), false).kind)
            assertEquals(line, BlockerKind.None, u1StartBlocker(f, status, listOf(-1), true).kind)
        }
        // A file with no nozzle line at all is the person's own G-code, as on the desktop.
        assertTrue(readGcodeFacts("G28\n".toByteArray()).nozzlesPlain)
        // The case that showed why: the desktop reads [7.9e-323, 0.4] on Linux, so filament 1 would be compared with another nozzle there.
        assertEquals(listOf(0.4), facts("0x1p-1070,0.4").nozzles)
    }
}
