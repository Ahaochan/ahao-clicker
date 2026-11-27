package com.ahao.clicker

import android.app.Application
import android.os.Debug
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import androidx.core.os.HandlerCompat
import com.ahao.clicker.core.BuiltinTimeSource
import com.ahao.clicker.core.TimingObservation
import com.ahao.clicker.core.TimingObserver
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLongArray

/** Automatic capture in the dedicated diagnosis APK. Persistence and sampling stay on one worker. */
internal object FieldDiagnostics {
    enum class Status { STARTING, ACTIVE, ERROR }
    data class Display(val status: Status, val usage: FieldJournalUsage? = null)
    private const val FLUSH = 5_000L
    private const val SAMPLE = 60_000L
    private const val CAPACITY = 512
    private const val SYNC_FIELDS = 5
    private var worker: ScheduledThreadPoolExecutor? = null
    private lateinit var directory: File
    private lateinit var marker: AtomicFile
    @Volatile private var session: Session? = null
    @Volatile var display = Display(Status.STARTING)
        private set
    val enabled get() = session != null

    fun initialize(app: Application) {
        if (!BuildConfig.FIELD_DIAGNOSTICS) return
        val executor = ScheduledThreadPoolExecutor(1) { action ->
            Thread({ runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }; action.run() }, "field-diagnostics")
        }.apply { setKeepAliveTime(15, TimeUnit.SECONDS); allowCoreThreadTimeOut(true) }
        worker = executor
        executor.execute { safely {
            directory = app.noBackupFilesDir.resolve("field-diagnostics")
            marker = AtomicFile(directory.resolve("active.tsv"))
            val saved = try { marker.readFully().decodeToString().trimEnd().split('\t') }
                catch (_: FileNotFoundException) { emptyList() }
            val started = saved.getOrNull(1)?.toLongOrNull()
            if (started != null) {
                start(saved[0], started, resumed = true)
            } else {
                start(UUID.randomUUID().toString(), System.currentTimeMillis(), resumed = false)
            }
        } }
    }

    private fun start(id: String, started: Long, resumed: Boolean) {
        check(directory.isDirectory || directory.mkdirs())
        val current = Session(id, directory)
        if (!resumed) {
            val output = marker.startWrite()
            try {
                output.write("$id\t$started\n".toByteArray(Charsets.UTF_8))
                marker.finishWrite(output)
            } catch (error: Exception) { marker.failWrite(output); throw error }
        }
        current.journal.append(listOf(current.line(Event(if (resumed) "capture_resume" else "capture_start",
            SystemClock.elapsedRealtime(), System.currentTimeMillis(), SystemClock.uptimeMillis()))))
        session = current
        TimingObservation.fieldObserver = TimingObserver(::timing)
        display = Display(Status.ACTIVE, current.journal.usage())
        cycle(current)
    }

    private fun cycle(current: Session) {
        val now = SystemClock.elapsedRealtime()
        if (now - current.deadline !in -500L..300L) {
            if (now >= current.nextSample) {
                sample(current, now)
                current.nextSample = now + SAMPLE
            }
            flush(current)
        }
        worker?.schedule({ if (session === current) safely { cycle(current) } }, FLUSH, TimeUnit.MILLISECONDS)
    }

    private fun safely(action: () -> Unit) {
        try { action() } catch (error: Exception) {
            session = null
            TimingObservation.fieldObserver = null
            display = Display(Status.ERROR)
            Log.w("AhaoFieldDiag", "Capture stopped: ${error.javaClass.simpleName}")
        }
    }

    private fun sample(current: Session, now: Long) {
        val runtime = Runtime.getRuntime()
        current.offer("resource", Debug.getPss(), Process.getElapsedCpuTime(),
            (runtime.totalMemory() - runtime.freeMemory()) / 1024,
            Debug.getRuntimeStat("art.gc.blocking-gc-time")?.toLongOrNull() ?: -1,
            Debug.getNativeHeapAllocatedSize() / 1024,
            Debug.getRuntimeStat("art.gc.gc-count")?.toLongOrNull() ?: -1)
        current.offer("clock_anchor", System.currentTimeMillis(), SystemClock.uptimeMillis(), now)
        syncSummary(current)
        if (current.pingPending.compareAndSet(false, true)) {
            val sent = SystemClock.uptimeMillis()
            current.pingStarted = sent
            current.main.post {
                if (session === current) current.offer("main_probe", SystemClock.uptimeMillis() - sent)
                current.pingPending.set(false)
            }
        } else current.offer("main_probe_pending", SystemClock.uptimeMillis() - current.pingStarted)
    }

    private fun syncSummary(current: Session) {
        for (source in BuiltinTimeSource.entries) {
            val index = source.ordinal * SYNC_FIELDS
            val ok = current.sync.getAndSet(index, 0)
            val timeout = current.sync.getAndSet(index + 1, 0)
            val failed = current.sync.getAndSet(index + 2, 0)
            val cancelled = current.sync.getAndSet(index + 3, 0)
            val peak = current.sync.getAndSet(index + 4, 0)
            if (ok + timeout + failed + cancelled > 0) current.offer("sync_minute", source.ordinal.toLong(), ok, timeout, failed, cancelled, peak)
        }
    }

    private fun flush(current: Session) {
        val lines = ArrayList<String>()
        for (index in 0 until CAPACITY) lines.add(current.line(current.events.poll() ?: break))
        val lost = current.events.takeDropped()
        if (lost > 0) lines.add(current.line(Event("queue_drop", SystemClock.elapsedRealtime(), lost)))
        if (lines.isEmpty()) return
        current.journal.append(lines)
        display = Display(Status.ACTIVE, current.journal.usage())
    }

    fun record(name: String, a: Long = 0, b: Long = 0, c: Long = 0, d: Long = 0) {
        session?.offer(name, a, b, c, d)
    }

    /** result: 0 accepted, 1 timeout, 2 other failure, 3 superseded/cancelled. */
    fun sync(source: BuiltinTimeSource?, result: Int, rtt: Long = 0) {
        val current = session ?: return
        if (source == null) return
        val index = source.ordinal * SYNC_FIELDS
        current.sync.incrementAndGet(index + result)
        if (rtt > 0) current.sync.accumulateAndGet(index + 4, rtt, ::maxOf)
    }

    private fun timing(event: Int, a: Long, b: Long, c: Long, d: Long) {
        val current = session ?: return
        when (event) {
            TimingObservation.ARM, TimingObservation.REBASE_ACCEPT -> current.deadline = b
            TimingObservation.TERMINAL, TimingObservation.STOP_ALL -> current.deadline = Long.MAX_VALUE
        }
        // Keep target/deadline and result boundaries, never coordinates or network header values.
        current.offer("timing", event.toLong(), a, b, c, d)
    }

    private class Session(val id: String, dir: File) {
        val pid = Process.myPid()
        val processStart = Process.getStartElapsedRealtime()
        val events = FieldBuffer<Event>(CAPACITY)
        val journal = FieldJournal(dir)
        val sync = AtomicLongArray(BuiltinTimeSource.entries.size * SYNC_FIELDS)
        val main = HandlerCompat.createAsync(Looper.getMainLooper())
        val pingPending = AtomicBoolean()
        var pingStarted = 0L
        var nextSample = 0L
        @Volatile var deadline = Long.MAX_VALUE
        private var sequence = 0L

        fun offer(name: String, a: Long = 0, b: Long = 0, c: Long = 0, d: Long = 0, e: Long = 0, f: Long = 0) {
            events.offer(Event(name, SystemClock.elapsedRealtime(), a, b, c, d, e, f))
        }

        fun line(event: Event) = "1\t$id\t$pid\t$processStart\t${++sequence}\t${event.elapsed}" +
            "\t${event.name}\t${event.a}\t${event.b}\t${event.c}\t${event.d}\t${event.e}\t${event.f}"
    }

    private data class Event(val name: String, val elapsed: Long, val a: Long = 0, val b: Long = 0,
        val c: Long = 0, val d: Long = 0, val e: Long = 0, val f: Long = 0)
}
