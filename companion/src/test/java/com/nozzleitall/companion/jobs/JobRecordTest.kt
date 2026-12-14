package com.nozzleitall.companion.jobs

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JobRecordTest {
    private fun fixtures(folder: String): List<File> =
        File(javaClass.classLoader!!.getResource("job-records/$folder")!!.toURI()).listFiles()!!.filter { it.name.endsWith(".json") }.sortedBy { it.name }

    /** Two JSON values hold the same content: same keys, same values, numbers compared as numbers. */
    private fun same(a: Any?, b: Any?, at: String): String? = when {
        a is JSONObject && b is JSONObject -> { val ka = a.keys().asSequence().toSet(); val kb = b.keys().asSequence().toSet()
            if (ka != kb) "$at: keys ${ka - kb} / ${kb - ka}" else ka.firstNotNullOfOrNull { same(a.get(it), b.get(it), "$at.$it") } }
        a is JSONArray && b is JSONArray -> if (a.length() != b.length()) "$at: length" else (0 until a.length()).firstNotNullOfOrNull { same(a.get(it), b.get(it), "$at[$it]") }
        a is Number && b is Number -> if (a.toDouble() == b.toDouble()) null else "$at: $a / $b"
        else -> if (a == b) null else "$at: $a / $b"
    }

    /**
     * What the desktop's `from_json` takes a field to be when an older record does not have it. A record written back
     * gains these and nothing else.
     */
    private val defaults = JSONObject("""{"format":1,"uploadedSha256":"","sourceSha256":"","message":"","bytes":0,"start":false,"recoveredFromLostAck":false,
        "toolheadMap":[],"spools":[],"createdAt":0,"progress":0,"fedPart":-1,"startedAt":0,"endedAt":0,"assessment":"","events":[],
        "notes":"","tags":[],"photos":[],"observation":"",
        "origin":{"fileName":"","project":"","projectSavedAt":0,"projectChanged":false,"plate":0,"plateName":"","reprintOf":"","filaments":[],"estimatedTime":""}}""")

    private fun withDefaults(original: JSONObject): JSONObject {
        val full = JSONObject(original.toString())
        for (k in defaults.keys()) if (!full.has(k)) full.put(k, defaults.get(k))
        val origin = full.getJSONObject("origin"); val d = defaults.getJSONObject("origin")
        for (k in d.keys()) if (!origin.has(k)) origin.put(k, d.get(k))
        return full
    }

    @Test fun everyRecordTheDesktopWroteIsReadAndWrittenBackTheSame() {
        val files = fixtures("desktop-written") + fixtures("derived")
        assertTrue("fixtures present", files.size >= 13)
        var older = 0
        for (f in files) {
            val text = f.readText(); val original = JSONObject(text)
            if (defaults.keys().asSequence().any { !original.has(it) }) older++
            val job = jobFromJson(text); assertNotNull("${f.name} is trusted", job)
            assertNull("${f.name} written back", same(withDefaults(original), jobToJson(job!!), f.name))
        }
        assertTrue("records from an older desktop build are among the fixtures", older >= 1)
    }

    @Test fun everyStateHasARecord() {
        val seen = (fixtures("desktop-written") + fixtures("derived")).map { jobFromJson(it.readText())!!.state }.toSet()
        assertEquals(JobState.entries.toSet(), seen)
    }

    @Test fun whichRecordsHoldTheirPrinter() {
        val by = (fixtures("desktop-written") + fixtures("derived")).associate { it.name.removeSuffix(".json") to jobFromJson(it.readText())!! }
        assertEquals(setOf("held", "starting", "start-unconfirmed"), by.filterValues { it.unresolved }.keys)
    }

    @Test fun recordsThatCannotBeTrustedAreNotRead() {
        val files = fixtures("untrustworthy"); assertTrue(files.size >= 12)
        for (f in files) assertNull("${f.name} must not be trusted", jobFromJson(f.readText()))
    }

    @Test fun eachJobsFileNameOnThePrinterIsItsOwn() {
        val sha = "0123456789abcdef".repeat(4); val a = "11111111-2222-3333-4444-555555555555"; val b = "99999999-2222-3333-4444-555555555555"
        val nameA = remoteName("Cube 20mm (v2).gcode", sha, a)
        assertEquals("Cube 20mm _v2_-" + sha.take(24) + "-" + a.take(8) + ".gcode", nameA)
        assertFalse(nameA == remoteName("Cube 20mm (v2).gcode", sha, b))
        assertEquals("print-" + sha.take(24) + "-" + a.take(8) + ".gcode", remoteName("", sha, a))
        // What the desktop's own remote_name() gave, compiled unchanged against its Boost 1.84 and run on 17 November 2026.
        val tail = "-" + sha.take(24) + "-" + a.take(8)
        for ((name, expected) in listOf(
            "Café 日本.gcode" to "Caf__ ______$tail.gcode", "dir/a.b.gcode" to "a.b$tail.gcode", ".hidden" to "print$tail.hidden",
            ".." to "..$tail.gcode", "." to ".$tail.gcode", "a." to "a$tail.", "dir/" to ".$tail.gcode", "noext" to "noext$tail.gcode",
            "x.tar.gz" to "x.tar$tail.gz", "weird\\name.gcode" to "weird_name$tail.gcode", ".gcode" to "print$tail.gcode",
            "é".repeat(40) + ".gcode" to "_".repeat(60) + "$tail.gcode", "x".repeat(80) + ".3mf" to "x".repeat(60) + "$tail.3mf"))
            assertEquals(name, expected, remoteName(name, sha, a))
        val job = Job(a, "192.168.1.50", sha, "folder/$nameA", false, JobState.UPLOADING)
        assertTrue(isJobFile(job, "folder/$nameA")); assertTrue(isJobFile(job, nameA)); assertFalse(isJobFile(job, ""))
        assertFalse(isJobFile(job, remoteName("Cube 20mm (v2).gcode", sha, b)))
    }

    @Test fun printerAddressesAreMatchedAsTheSamePrinterOnlyWhenTheyCanBe() {
        assertEquals("192.168.1.50:7125", printerKey("HTTP://192.168.1.50:7125/printer/info"))
        assertTrue(samePrinter("192.168.1.50", "http://192.168.1.50:7125")); assertTrue(samePrinter("192.168.1.50:80", "192.168.1.50"))
        assertFalse(samePrinter("192.168.1.50:8080", "192.168.1.50")); assertFalse(samePrinter("127.0.0.1:47125", "127.0.0.1:47225"))
        assertFalse(samePrinter("192.168.1.50", "192.168.1.51")); assertFalse(samePrinter("", "")); assertTrue(samePrinter("[fd00::1]:7125", "[fd00::1]"))
    }

    @Test fun theNotebookAndTheProjectVersionAreKeptWhenARecordIsWrittenBack() {
        val text = File(javaClass.classLoader!!.getResource("job-records/desktop-written/failed-with-notebook.json")!!.toURI()).readText()
        val job = jobFromJson(text)!!
        assertEquals(1, job.photos.size)
        val withAll = job.copy(notes = "Retraction up next time", tags = listOf("stringing", "hair"), origin = job.origin.copy(version = "v-123"))
        val back = jobFromJson(jobToJson(withAll).toString())!!
        assertEquals("Retraction up next time", back.notes)
        assertEquals(listOf("stringing", "hair"), back.tags)
        assertEquals(job.photos, back.photos)
        assertEquals("v-123", back.origin.version)
        assertEquals("seen", jobFromJson(jobToJson(withAll.copy(observation = "seen")).toString())!!.observation)
        // A record without a version does not gain one: the desktop writes it only when there is one.
        assertFalse(jobToJson(job.copy(origin = job.origin.copy(version = ""))).getJSONObject("origin").has("version"))
    }

    @Test fun aMalformedNotebookEntryIsDroppedNotTheRecord() {
        val o = JSONObject(File(javaClass.classLoader!!.getResource("job-records/desktop-written/failed-with-notebook.json")!!.toURI()).readText())
        o.put("tags", JSONArray(listOf("ok", 7, "x".repeat(MAX_TAG_CHARS + 1))))
        o.put("photos", JSONArray(listOf("fine.jpg", "../bad.jpg", ".hidden.png", "photo.exe")))
        o.put("notes", "é".repeat(MAX_NOTE_BYTES)) // 2 bytes each: cut at a whole character within the bound
        val job = jobFromJson(o.toString())
        assertNotNull(job)
        assertEquals(listOf("ok"), job!!.tags)
        assertEquals(listOf("fine.jpg"), job.photos)
        assertTrue(job.notes.toByteArray(Charsets.UTF_8).size <= MAX_NOTE_BYTES)
        assertTrue(job.notes.all { it == 'é' })
    }
}
