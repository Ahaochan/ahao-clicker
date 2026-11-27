package com.ahao.clicker

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal object FieldDiagnosticsPreference {
    const val KEY = "fieldDiagnostics"
    fun resolve(stored: String, buildDefault: Boolean): Boolean = when (stored) {
        "1", "true" -> true
        "0", "false" -> false
        else -> buildDefault
    }
    fun encode(enabled: Boolean): String = if (enabled) "1" else "0"
}

internal data class FieldJournalUsage(val files: Int, val bytes: Long, val currentBytes: Long,
    val fileLimit: Int, val segmentLimit: Long) {
    val remainingSlots get() = fileLimit - files
}

internal class FieldBuffer<T : Any>(private val capacity: Int) {
    private val queue = ConcurrentLinkedQueue<T>()
    private val size = AtomicInteger()
    private val dropped = AtomicLong()

    fun offer(value: T) {
        if (size.incrementAndGet() <= capacity) queue.offer(value) else {
            size.decrementAndGet()
            dropped.incrementAndGet()
        }
    }
    fun poll(): T? = queue.poll()?.also { size.decrementAndGet() }
    fun takeDropped(): Long = dropped.getAndSet(0)
}

/** Single writer; an interrupted final record is removed before appending on restart. */
internal class FieldJournal(dir: File, private val limit: Long = 500L * 1024 * 1024) {
    // Keep the original first backup name so upgrades can read files already on the phone.
    private val segments = listOf("events.tsv", "events.previous.tsv").map(dir::resolve) +
        (2..9).map { dir.resolve("events.$it.tsv") }
    private val current = segments.first()

    fun usage(): FieldJournalUsage {
        val currentBytes = current.length()
        var totalBytes = currentBytes
        var files = if (currentBytes > 0) 1 else 0
        for (index in 1..segments.lastIndex) {
            val size = segments[index].length()
            if (size > 0) files++
            totalBytes += size
        }
        return FieldJournalUsage(files, totalBytes, currentBytes, segments.size, limit)
    }

    init {
        if (current.isFile) RandomAccessFile(current, "rw").use { file ->
            var end = minOf(file.length(), limit)
            val chunk = ByteArray(4096)
            while (end > 0) {
                val count = minOf(end, chunk.size.toLong()).toInt()
                val offset = end - count
                file.seek(offset)
                file.readFully(chunk, 0, count)
                val newline = (count - 1 downTo 0).firstOrNull { chunk[it] == '\n'.code.toByte() }
                if (newline != null) { end = offset + newline + 1; break }
                end = offset
            }
            if (end != file.length()) file.setLength(end)
        }
    }

    fun append(lines: List<String>) {
        var size = current.length()
        var output: java.io.OutputStream? = null
        try {
            for (line in lines) {
                val bytes = (line + '\n').toByteArray(Charsets.UTF_8)
                if (bytes.size > limit) continue
                if (size + bytes.size > limit) {
                    output?.close(); output = null
                    for (index in segments.lastIndex downTo 1) {
                        val source = segments[index - 1]
                        if (source.exists()) Files.move(source.toPath(), segments[index].toPath(), StandardCopyOption.REPLACE_EXISTING)
                    }
                    size = 0
                }
                val sink = output ?: current.outputStreamAppend().also { output = it }
                sink.write(bytes)
                size += bytes.size
            }
        } finally { output?.close() }
    }

    private fun File.outputStreamAppend() = java.io.FileOutputStream(this, true).buffered()
}
