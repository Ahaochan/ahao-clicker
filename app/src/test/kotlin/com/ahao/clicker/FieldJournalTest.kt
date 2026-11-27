package com.ahao.clicker

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class FieldJournalTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `usage follows persisted files and warns before the oldest can be overwritten`() {
        val dir = folder.newFolder()
        val journal = FieldJournal(dir, 12)
        assertEquals(FieldJournalUsage(0, 0, 0, 10, 12), journal.usage())
        dir.resolve("active.tsv").writeText("not a journal segment")
        journal.append((1..9).map { "record-%04d".format(it) })
        val near = journal.usage()
        assertEquals(FieldJournalUsage(9, 108, 12, 10, 12), near)
        assertEquals(1, near.remainingSlots)
        journal.append(listOf("short"))
        val full = journal.usage()
        assertEquals(FieldJournalUsage(10, 114, 6, 10, 12), full)
        assertEquals(0, full.remainingSlots)
        journal.append(listOf("another one"))
        assertEquals(FieldJournalUsage(10, 114, 12, 10, 12), FieldJournal(dir, 12).usage())
    }

    @Test fun `retain only ten newest segments in chronological order across restarts`() {
        val dir = folder.newFolder()
        for (i in 1..12) FieldJournal(dir, 12).append(listOf("record-%04d".format(i)))
        val names = listOf("events.tsv", "events.previous.tsv") + (2..9).map { "events.$it.tsv" }
        assertEquals(names.toSet(), dir.list()!!.toSet())
        assertEquals((12 downTo 3).map { "record-%04d".format(it) }, names.map { dir.resolve(it).readText().trim() })
        assertTrue(dir.listFiles()!!.all { it.length() <= 12 })
    }

    @Test fun `queue drops new records at capacity and can be reused after draining`() {
        val queue = FieldBuffer<Int>(8)
        val workers = Executors.newFixedThreadPool(4)
        try {
            val writers = List(4) { offset -> workers.submit { repeat(100) { queue.offer(100 * offset + it) } } }
            writers.forEach { it.get(2, TimeUnit.SECONDS) }
            val values = generateSequence(queue::poll).toList()
            assertEquals(8, values.toSet().size)
            assertEquals(392L, queue.takeDropped())
            assertEquals(0L, queue.takeDropped())
            queue.offer(900)
            assertEquals(900, queue.poll())
        } finally { workers.shutdownNow() }
    }

    @Test fun `journal rotation keeps complete records and resumes without replacing prior data`() {
        val dir = folder.newFolder()
        FieldJournal(dir, 16).append(listOf("one", "two", "three"))
        FieldJournal(dir, 16).append(listOf("four", "five", "six"))
        assertEquals(listOf("four", "five", "six"), dir.resolve("events.tsv").readLines())
        assertEquals(listOf("one", "two", "three"), dir.resolve("events.previous.tsv").readLines())
        FieldJournal(dir, 16).append(listOf("a record exceeding the file limit", "seven"))
        assertEquals(listOf("seven"), dir.resolve("events.tsv").readLines())
        assertEquals(listOf("four", "five", "six"), dir.resolve("events.previous.tsv").readLines())
        assertTrue(dir.listFiles()!!.all { it.length() <= 16 })
    }

    @Test fun `restart preserves complete records and removes interrupted tail`() {
        val dir = folder.newFolder()
        val current = dir.resolve("events.tsv")
        current.writeText("first\npartially written")
        FieldJournal(dir, 50).append(listOf("resumed"))
        assertEquals(listOf("first", "resumed"), current.readLines())
    }

    @Test fun `diagnostic preference defaults to build flag and preserves explicit toggle`() {
        assertFalse(FieldDiagnosticsPreference.resolve("", buildDefault = false))
        assertTrue(FieldDiagnosticsPreference.resolve("", buildDefault = true))
        val enabled = FieldDiagnosticsPreference.encode(true)
        val disabled = FieldDiagnosticsPreference.encode(false)
        assertNotEquals(enabled, disabled)
        assertTrue(FieldDiagnosticsPreference.resolve(enabled, buildDefault = false))
        assertFalse(FieldDiagnosticsPreference.resolve(disabled, buildDefault = true))
    }
}
