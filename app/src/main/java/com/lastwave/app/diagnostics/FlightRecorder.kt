package com.lastwave.app.diagnostics

import android.content.Context
import android.os.SystemClock
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Redacts credentials, tokens, cookies, API keys, and auth headers before any
 * diagnostic record hits disk or leaves the device in a debug bundle.
 */
object DiagnosticsRedactor {
    private val REDACT_RULES = listOf(
        Regex("""(?i)(Authorization\s*[:=]\s*)(?:Bearer\s+|Basic\s+)?[^\s,;'"&]+""") to "$1[REDACTED]",
        Regex("""(?i)(Cookie\s*[:=]\s*)[^\r\n]+""") to "$1[REDACTED]",
        Regex("""(?i)((?:access_token|refresh_token|client_token|api_key|api_sig|sk|token|password|secret|sp_dc|sapisid|psid)\s*[:=]\s*["']?)[^\s&'",;}\]]+""") to "$1[REDACTED]",
        Regex("""\bBearer\s+[A-Za-z0-9._~+/=-]{12,}""") to "Bearer [REDACTED]",
        Regex("""\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b""") to "[EMAIL_REDACTED]",
    )

    fun redact(input: String): String {
        if (input.isBlank()) return input
        var out = input
        for ((regex, replacement) in REDACT_RULES) {
            out = regex.replace(out, replacement)
        }
        return out
    }
}

@Serializable
data class FlightEvent(
    val seq: Long,
    val tsMs: Long,
    val monoMs: Long,
    val category: String,
    val screen: String,
    val action: String,
    val target: String = "",
    val detail: String = "",
    val result: String = "",
    /** What the app intended/expected to happen (compared with [actual]). */
    val expected: String = "",
    /** What actually happened after the operation completed or failed. */
    val actual: String = "",
    val durationMs: Long? = null,
    val thread: String = "",
)

/**
 * Process-wide action, response, navigation, network, background work & error recorder.
 *
 * Captures every tap, swipe, key press, route change, app response, background sync/worker
 * step, HTTP outcome, and error into a fast bounded ring buffer plus rotating JSONL files
 * (`filesDir/diagnostics/flight/`), feeding every event into [AutoBugDetector].
 */
object FlightRecorder {

    const val CAT_UI_TAP = "UI_TAP"
    const val CAT_UI_SWIPE = "UI_SWIPE"
    const val CAT_UI_KEY = "UI_KEY"
    const val CAT_NAV = "NAV"
    const val CAT_APP_RESPONSE = "APP_RESPONSE"
    const val CAT_PLAYBACK = "PLAYBACK"
    const val CAT_NETWORK = "NETWORK"
    const val CAT_BACKGROUND = "BACKGROUND"
    const val CAT_IMPORT_SYNC = "IMPORT_SYNC"
    const val CAT_ERROR = "ERROR"
    const val CAT_LIFECYCLE = "LIFECYCLE"

    private const val MAX_MEMORY_EVENTS = 2_000
    private const val MAX_FILE_BYTES = 1_024 * 1_024L
    private const val MAX_ROTATED_FILES = 20
    private const val DIR_PATH = "diagnostics/flight"

    private val json = Json { encodeDefaults = false; ignoreUnknownKeys = true }
    private val seqGen = AtomicLong(0L)
    private val installed = AtomicBoolean(false)
    private val diskQueue = LinkedBlockingQueue<String>(4096)
    private val ringLock = Any()
    private val ring = ArrayDeque<FlightEvent>(MAX_MEMORY_EVENTS)

    @Volatile private var flightDir: File? = null
    @Volatile private var currentScreen: String = "Launch"
    @Volatile private var writerThread: Thread? = null

    private val _recentEvents = MutableStateFlow<List<FlightEvent>>(emptyList())
    val recentEvents: StateFlow<List<FlightEvent>> = _recentEvents.asStateFlow()

    private val _totalEvents = MutableStateFlow(0L)
    val totalEvents: StateFlow<Long> = _totalEvents.asStateFlow()

    fun install(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        runCatching {
            val appCtx = context.applicationContext ?: context
            val dir = File(appCtx.filesDir, DIR_PATH).apply { mkdirs() }
            flightDir = dir
            AutoBugDetector.install(dir)
            startWriterThread()
            record(
                category = CAT_LIFECYCLE,
                action = "session_start",
                detail = "FlightRecorder active",
            )
        }
    }

    fun setCurrentScreen(screen: String) {
        val clean = screen.trim().ifBlank { return }
        val prev = currentScreen
        if (prev == clean) return
        currentScreen = clean
        record(
            category = CAT_NAV,
            action = "screen_change",
            target = clean,
            detail = "$prev -> $clean",
        )
    }

    fun currentScreenName(): String = currentScreen

    fun recordTap(xDp: Int, yDp: Int, target: String = "", durationMs: Long? = null) {
        record(
            category = CAT_UI_TAP,
            action = if ((durationMs ?: 0L) >= 450L) "long_press" else "tap",
            target = target.ifBlank { "(${xDp}dp,${yDp}dp)" },
            detail = "pos=(${xDp}dp,${yDp}dp)",
            durationMs = durationMs,
        )
    }

    fun recordSwipe(
        direction: String,
        startXDp: Int,
        startYDp: Int,
        dxDp: Int,
        dyDp: Int,
        durationMs: Long,
        target: String = "",
    ) {
        record(
            category = CAT_UI_SWIPE,
            action = "swipe_$direction",
            target = target,
            detail = "from=(${startXDp},${startYDp}) delta=(${dxDp}dp,${dyDp}dp)",
            durationMs = durationMs,
        )
    }

    fun recordKey(keyName: String, actionName: String) {
        record(
            category = CAT_UI_KEY,
            action = actionName,
            target = keyName,
        )
    }

    fun recordResponse(action: String, detail: String = "", result: String = "ok", durationMs: Long? = null) {
        record(
            category = CAT_APP_RESPONSE,
            action = action,
            detail = detail,
            result = result,
            durationMs = durationMs,
        )
    }

    /**
     * Records an operation's intended/expected outcome next to the verified
     * outcome. Use this whenever code knows what it was supposed to do (play
     * track X, upload N changed docs, return results for query Q) so the log
     * never stops at "trying" or "requested".
     */
    fun recordOutcome(
        category: String,
        action: String,
        expected: String,
        actual: String,
        target: String = "",
        detail: String = "",
        result: String = "",
        durationMs: Long? = null,
    ) {
        record(
            category = category,
            action = action,
            target = target,
            detail = detail,
            result = result,
            durationMs = durationMs,
            expected = expected,
            actual = actual,
        )
    }

    fun recordPlayback(action: String, detail: String = "", result: String = "") {
        record(
            category = CAT_PLAYBACK,
            action = action,
            detail = detail,
            result = result,
        )
    }

    fun recordNetwork(
        method: String,
        host: String,
        path: String,
        code: Int?,
        durationMs: Long,
        error: String? = null,
    ) {
        val safePath = path.substringBefore('?').take(120)
        record(
            category = CAT_NETWORK,
            action = "$method $host",
            target = safePath,
            detail = error.orEmpty().take(200),
            result = code?.toString() ?: "ERR",
            durationMs = durationMs,
        )
    }

    fun recordBackground(source: String, action: String, detail: String = "", result: String = "") {
        record(
            category = CAT_BACKGROUND,
            action = "$source.$action",
            detail = detail,
            result = result,
        )
    }

    fun recordImportOrSync(source: String, action: String, detail: String = "", result: String = "") {
        record(
            category = CAT_IMPORT_SYNC,
            action = "$source.$action",
            detail = detail,
            result = result,
        )
    }

    fun recordError(tag: String, message: String, throwable: Throwable? = null) {
        val errDetail = buildString {
            append(message)
            if (throwable != null) {
                append(" | ")
                append(throwable.javaClass.simpleName)
                throwable.message?.let { append(": ").append(it) }
            }
        }
        record(
            category = CAT_ERROR,
            action = tag,
            detail = errDetail.take(500),
            result = "ERROR",
        )
    }

    fun record(
        category: String,
        action: String,
        target: String = "",
        detail: String = "",
        result: String = "",
        durationMs: Long? = null,
        expected: String = "",
        actual: String = "",
    ) {
        if (!LogConfig.isFlightRecorderEnabled()) return
        val nowMs = System.currentTimeMillis()
        val monoMs = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(nowMs)
        val event = FlightEvent(
            seq = seqGen.incrementAndGet(),
            tsMs = nowMs,
            monoMs = monoMs,
            category = category,
            screen = currentScreen,
            action = DiagnosticsRedactor.redact(action).take(140),
            target = DiagnosticsRedactor.redact(target).take(160),
            detail = DiagnosticsRedactor.redact(detail).take(420),
            result = DiagnosticsRedactor.redact(result).take(80),
            expected = if (expected.isBlank()) "" else DiagnosticsRedactor.redact(expected).take(180),
            actual = if (actual.isBlank()) "" else DiagnosticsRedactor.redact(actual).take(180),
            durationMs = durationMs,
            thread = Thread.currentThread().name.take(40),
        )

        val hasUiObserver = _recentEvents.subscriptionCount.value > 0
        synchronized(ringLock) {
            if (ring.size >= MAX_MEMORY_EVENTS) ring.removeFirst()
            ring.addLast(event)
            if (hasUiObserver) {
                _recentEvents.value = if (ring.size <= 150) ring.toList() else ring.toList().takeLast(150)
            }
        }
        _totalEvents.value = event.seq

        runCatching {
            val line = json.encodeToString(event)
            if (!diskQueue.offer(line)) {
                diskQueue.poll()
                diskQueue.offer(line)
            }
        }

        if (LogConfig.isAutoBugDetectorEnabled()) {
            AutoBugDetector.observe(event)
        }
    }

    fun snapshotAllMemoryEvents(): List<FlightEvent> = synchronized(ringLock) { ring.toList() }

    fun persistedFlightFiles(): List<File> {
        val dir = flightDir ?: return emptyList()
        return dir.listFiles { f -> f.isFile && f.name.startsWith("flight-") && f.name.endsWith(".jsonl") }
            ?.sortedBy { it.lastModified() }
            .orEmpty()
    }

    fun flush() {
        val dir = flightDir ?: return
        drainQueueToDisk(dir)
    }

    fun clearAll() {
        synchronized(ringLock) { ring.clear() }
        diskQueue.clear()
        // Reset the sequence too. Without this, zeroing the displayed total was
        // immediately undone by the next event, whose seq continued from the
        // old pre-reset count.
        seqGen.set(0L)
        _recentEvents.value = emptyList()
        _totalEvents.value = 0L
        flightDir?.listFiles { f -> f.isFile && f.name.startsWith("flight-") }?.forEach { runCatching { it.delete() } }
    }

    fun formatReadableTimeline(events: List<FlightEvent>): String {
        val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        val sb = StringBuilder(events.size * 96)
        for (e in events) {
            sb.append(fmt.format(Date(e.tsMs)))
                .append(" [").append(e.category).append("]")
                .append(" @").append(e.screen)
                .append(" | ").append(e.action)
            if (e.target.isNotBlank()) sb.append(" -> ").append(e.target)
            if (e.result.isNotBlank()) sb.append(" [").append(e.result).append("]")
            if (e.durationMs != null) sb.append(" (").append(e.durationMs).append("ms)")
            if (e.expected.isNotBlank() || e.actual.isNotBlank()) {
                sb.append(" (expected=").append(e.expected.ifBlank { "?" })
                    .append(" | actual=").append(e.actual.ifBlank { "?" }).append(")")
            }
            if (e.detail.isNotBlank()) sb.append(" :: ").append(e.detail)
            sb.append('\n')
        }
        return sb.toString()
    }

    private fun startWriterThread() {
        if (writerThread != null) return
        val thread = Thread({
            while (true) {
                try {
                    val first = diskQueue.take()
                    val dir = flightDir ?: continue
                    writeLines(dir, buildList {
                        add(first)
                        diskQueue.drainTo(this, 128)
                    })
                } catch (_: InterruptedException) {
                    break
                } catch (_: Throwable) {
                }
            }
        }, "onyx-flight-writer").apply {
            isDaemon = true
            start()
        }
        writerThread = thread
    }

    private fun drainQueueToDisk(dir: File) {
        val batch = ArrayList<String>()
        diskQueue.drainTo(batch)
        if (batch.isNotEmpty()) {
            writeLines(dir, batch)
        }
    }

    @Synchronized
    private fun writeLines(dir: File, lines: List<String>) {
        if (lines.isEmpty()) return
        runCatching {
            dir.mkdirs()
            val active = File(dir, "flight-current.jsonl")
            if (active.exists() && active.length() > MAX_FILE_BYTES) {
                rotateFiles(dir, active)
            }
            BufferedWriter(FileWriter(active, true)).use { bw ->
                for (line in lines) {
                    bw.write(line)
                    bw.newLine()
                }
            }
        }
    }

    private fun rotateFiles(dir: File, active: File) {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        active.renameTo(File(dir, "flight-$stamp.jsonl"))
        val archived = dir.listFiles { f ->
            f.isFile && f.name.startsWith("flight-") && f.name != "flight-current.jsonl"
        }?.sortedByDescending { it.lastModified() }.orEmpty()
        archived.drop(MAX_ROTATED_FILES - 1).forEach { runCatching { it.delete() } }
    }
}
