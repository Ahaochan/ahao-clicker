package com.ahao.clicker

import android.app.Application
import android.content.Context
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
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLongArray

/** Optional local offline diagnostics built into all APKs. Persistence and sampling stay on one worker. */
internal object FieldDiagnostics {
    enum class Status { OFF, STARTING, ACTIVE, ERROR }
    data class Display(val status: Status, val usage: FieldJournalUsage? = null)
    private const val FLUSH = 5_000L
    private const val SAMPLE = 60_000L
    private const val CAPACITY = 512
    private const val SYNC_FIELDS = 5
    private val lock = Any()
    private var appContext: Application? = null
    private var worker: ScheduledThreadPoolExecutor? = null
    private var scheduled: ScheduledFuture<*>? = null
    private var generation = 0L
    private var starting = false
    @Volatile private var session: Session? = null
    @Volatile var display = Display(Status.OFF)
        private set
    val enabled get() = session != null

    fun initialize(app: Application) {
        val token: Long
        synchronized(lock) {
            appContext = app
            if (SettingsStore(app).fieldDiagnosticsEnabled()) {
                startLocked(app)
                return
            }
            token = ++generation
            scheduled?.cancel(false)
            scheduled = null
            session = null
            starting = false
            TimingObservation.fieldObserver = null
            display = Display(Status.OFF)
        }
        val dir = diagnosticsDir(app)
        if (dir.isDirectory) {
            ensureWorker().execute {
                val usage = runCatching { FieldJournal(dir).usage() }.getOrNull()
                synchronized(lock) {
                    if (token == generation && session == null && !starting) display = Display(Status.OFF, usage)
                }
            }
        }
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        val app = (context.applicationContext as? Application) ?: appContext
        if (enabled) {
            checkNotNull(app) { "Missing application context for diagnostics" }
            synchronized(lock) { startLocked(app) }
            return
        }
        TimingObservation.fieldObserver = null
        val previous: Session?
        val token: Long
        val activeWorker: ScheduledThreadPoolExecutor?
        synchronized(lock) {
            starting = false
            token = ++generation
            scheduled?.cancel(false)
            scheduled = null
            previous = session
            session = null
            display = Display(Status.OFF, display.usage)
            activeWorker = if (previous != null) worker else null
        }
        if (previous == null) return
        activeWorker?.execute {
            runCatching {
                previous.offer("capture_stop")
                flush(previous, token, updateActiveDisplay = false)
                val finalUsage = previous.journal.usage()
                synchronized(lock) {
                    if (token == generation && session == null && !starting) {
                        display = Display(Status.OFF, finalUsage)
                    }
                }
            }
        }
    }

    private fun diagnosticsDir(context: Context): File = context.noBackupFilesDir.resolve("field-diagnostics")

    private fun ensureWorker(): ScheduledThreadPoolExecutor = synchronized(lock) {
        worker ?: ScheduledThreadPoolExecutor(1) { action ->
            Thread({ runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }; action.run() }, "field-diagnostics")
        }.apply { setKeepAliveTime(15, TimeUnit.SECONDS); allowCoreThreadTimeOut(true) }.also { worker = it }
    }

    private fun startLocked(app: Application) {
        if (session != null || starting) return
        starting = true
        val token = ++generation
        val dir = diagnosticsDir(app)
        display = Display(Status.STARTING, display.usage)
        ensureWorker().execute {
            safely(token) {
                synchronized(lock) { if (token != generation) return@safely }
                val markerFile = AtomicFile(dir.resolve("active.tsv"))
                val saved = try { markerFile.readFully().decodeToString().trimEnd().split('\t') }
                    catch (_: FileNotFoundException) { emptyList() }
                val started = saved.getOrNull(1)?.toLongOrNull()
                val id = if (started != null) saved[0] else UUID.randomUUID().toString()
                val resumed = started != null
                check(dir.isDirectory || dir.mkdirs())
                val current = Session(id, dir)
                if (!resumed) {
                    val timestamp = System.currentTimeMillis()
                    val output = markerFile.startWrite()
                    try {
                        output.write("$id\t$timestamp\n".toByteArray(Charsets.UTF_8))
                        markerFile.finishWrite(output)
                    } catch (error: Exception) { markerFile.failWrite(output); throw error }
                }
                current.journal.append(listOf(current.line(Event(if (resumed) "capture_resume" else "capture_start",
                    SystemClock.elapsedRealtime(), System.currentTimeMillis(), SystemClock.uptimeMillis()))))
                val initialUsage = current.journal.usage()
                synchronized(lock) {
                    if (token != generation) return@safely
                    session = current
                    starting = false
                    TimingObservation.fieldObserver = TimingObserver(::timing)
                    display = Display(Status.ACTIVE, initialUsage)
                    cycleLocked(current, token)
                }
            }
        }
    }

    private fun cycle(current: Session, token: Long) {
        val now = SystemClock.elapsedRealtime()
        if (now - current.deadline !in -500L..300L) {
            if (now >= current.nextSample) {
                sample(current, now)
                current.nextSample = now + SAMPLE
            }
            flush(current, token, updateActiveDisplay = true)
        }
        synchronized(lock) {
            if (session === current && token == generation) cycleLocked(current, token)
        }
    }

    private fun cycleLocked(current: Session, token: Long) {
        scheduled = worker?.schedule({
            if (session === current && token == generation) safely(token) { cycle(current, token) }
        }, FLUSH, TimeUnit.MILLISECONDS)
    }

    private fun safely(token: Long, action: () -> Unit) {
        try { action() } catch (error: Exception) {
            TimingObservation.fieldObserver = null
            synchronized(lock) {
                if (token != generation) return
                starting = false
                scheduled?.cancel(false)
                scheduled = null
                session = null
                display = Display(Status.ERROR, display.usage)
            }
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

    private fun flush(current: Session, token: Long, updateActiveDisplay: Boolean) {
        val lines = ArrayList<String>()
        for (index in 0 until CAPACITY) lines.add(current.line(current.events.poll() ?: break))
        val lost = current.events.takeDropped()
        if (lost > 0) lines.add(current.line(Event("queue_drop", SystemClock.elapsedRealtime(), lost)))
        if (lines.isEmpty()) return
        current.journal.append(lines)
        if (updateActiveDisplay) {
            val updated = current.journal.usage()
            synchronized(lock) {
                if (token == generation && session === current) display = Display(Status.ACTIVE, updated)
            }
        }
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
