package com.lastwave.app.diagnostics

import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class DetectedBug(
    val id: String,
    val tsMs: Long,
    val severity: String, // CRITICAL, HIGH, MEDIUM, LOW
    val code: String,
    val title: String,
    val detail: String,
    val screen: String,
    val contextTrail: List<String> = emptyList(),
)

/**
 * Automated real-time & retrospective bug detector inspecting user actions,
 * app responses, network errors, playback stalls, import failures, and logs.
 */
object AutoBugDetector {

    private const val MAX_BUGS = 200
    private const val COOLDOWN_MS = 10_000L
    private const val RAGE_TAP_WINDOW_MS = 2_500L
    private const val RAGE_TAP_THRESHOLD = 4
    private const val DEAD_TAP_WINDOW_MS = 1_800L
    private const val NET_ERROR_WINDOW_MS = 15_000L
    private const val NET_ERROR_THRESHOLD = 4

    /** Generic Jetpack Compose / video host containers whose clicks handle state inside Compose without emitting separate Android View responses. */
    private val GENERIC_COMPOSE_TARGETS = setOf(
        "AndroidViewsHandler",
        "AndroidComposeView",
        "TextureView",
        "SurfaceView",
        "DecorView",
        "ContentFrameLayout",
    )

    internal fun isBenignNetworkCancellation(event: FlightEvent): Boolean {
        if (event.result != "ERR") return false
        val detail = event.detail.lowercase(Locale.US)
        // Hub LAN/Tailscale candidate health probes routinely fail while away
        // from home; they are discovery attempts, not app errors.
        if (event.target.equals("/api/health", ignoreCase = true)) return true
        return detail.contains("canceled") ||
            detail.contains("cancelled") ||
            detail.contains("cancellationexception") ||
            detail.contains("socket closed") ||
            // Expected while the phone has no connectivity: every request
            // fails with UnknownHostException until the network returns.
            detail.contains("device offline") ||
            detail.contains("network is unreachable") ||
            detail.contains("no address associated with hostname") ||
            detail.contains("unable to resolve host")
    }

    /**
     * Playback telemetry "errors" that are just a cancelled resolve: skipping a
     * track (or switching source/quality) cancels the in-flight coroutine, which
     * surfaces as `error=InterruptedException` / CancellationException on the
     * abandoned Stream event (seen in the 22:55 phone log as a phantom HIGH
     * PLAYBACK_FAULT right after an external Play + skip). Normal control flow,
     * never a fault.
     */
    internal fun isBenignPlaybackCancellation(event: FlightEvent): Boolean {
        if (event.category != FlightRecorder.CAT_PLAYBACK) return false
        val detail = "${event.detail} ${event.result}".lowercase(Locale.US)
        if (detail.contains("error=interruptedexception") ||
            detail.contains("error=cancellationexception") ||
            detail.contains("error=staleresolveexception") ||
            detail.contains("error=stale_resolve") ||
            detail.contains("jobcancellationexception")
        ) return true
        return event.result.equals("cancelled", ignoreCase = true) ||
            event.result.equals("canceled", ignoreCase = true)
    }

    /**
     * Third-party APIs that routinely answer 401/402/403/404/429/5xx (Spotify
     * rate limits, keyless lyrics mirrors, Last.fm key scopes, Apple lookup
     * misses). Those are expected upstream conditions, not app network storms.
     */
    internal fun isExpectedThirdPartyFailure(event: FlightEvent): Boolean {
        val code = event.result.toIntOrNull() ?: return false
        if (code != 401 && code != 402 && code != 403 && code != 404 && code != 429 && code < 500) return false
        val action = event.action.lowercase(Locale.US)
        return EXPECTED_THIRD_PARTY_HOSTS.any { action.contains(it) }
    }

    private val EXPECTED_THIRD_PARTY_HOSTS = listOf(
        "api.spotify.com", "api-partner.spotify.com", "spclient.wg.spotify.com",
        "ws.audioscrobbler.com", "api.deezer.com", "itunes.apple.com", "genius.com",
        "musixmatch", "lyrics", "simpmusic", "paxsenix", "boidu", "binimum",
        "kugou", "lrc.red", "lrclib",
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()
    private val recentTaps = ArrayDeque<FlightEvent>()
    private val recentNetErrors = ArrayDeque<FlightEvent>()
    private val lastBugByFingerprint = ConcurrentHashMap<String, Long>()
    private val bugList = ArrayDeque<DetectedBug>(MAX_BUGS)
    private var lastUnansweredTap: FlightEvent? = null
    private var storageFile: File? = null

    private val _bugs = MutableStateFlow<List<DetectedBug>>(emptyList())
    val bugs: StateFlow<List<DetectedBug>> = _bugs.asStateFlow()

    fun install(flightDir: File) {
        synchronized(lock) {
            storageFile = File(flightDir, "detected-bugs.jsonl")
            loadPersistedLocked()
        }
    }

    fun observe(event: FlightEvent) {
        val now = event.tsMs
        synchronized(lock) {
            when (event.category) {
                FlightRecorder.CAT_UI_TAP -> {
                    // Check if a previous tap on a named control went unanswered before the user tapped again.
                    // Skip generic Compose root views (AndroidViewsHandler, TextureView) because Compose
                    // handles toggles/clicks internally without firing Android-level app_response events.
                    val prevUnanswered = lastUnansweredTap
                    if (prevUnanswered != null &&
                        prevUnanswered.target !in GENERIC_COMPOSE_TARGETS &&
                        prevUnanswered.screen == event.screen &&
                        (now - prevUnanswered.tsMs) >= DEAD_TAP_WINDOW_MS &&
                        (now - prevUnanswered.tsMs) <= 8_000L
                    ) {
                        reportLocked(
                            severity = "MEDIUM",
                            code = "DEAD_TAP",
                            title = "Unresponsive button or tap",
                            detail = "Tap on '${prevUnanswered.target}' on ${prevUnanswered.screen} produced no app response for ${now - prevUnanswered.tsMs}ms.",
                            screen = prevUnanswered.screen,
                            fingerprint = "DEAD_TAP:${prevUnanswered.screen}:${prevUnanswered.target}",
                            tsMs = now,
                        )
                    }
                    lastUnansweredTap = if (event.target in GENERIC_COMPOSE_TARGETS) null else event

                    // Generic Compose containers handle list scrolling, keyboard
                    // resizes and taps internally; counting them as "rage taps on an
                    // unresponsive control" produced false positives while typing.
                    if (event.target !in GENERIC_COMPOSE_TARGETS) {
                        recentTaps.addLast(event)
                        while (recentTaps.isNotEmpty() && now - recentTaps.first().tsMs > RAGE_TAP_WINDOW_MS) {
                            recentTaps.removeFirst()
                        }
                        if (recentTaps.size >= RAGE_TAP_THRESHOLD) {
                            val sameScreen = recentTaps.all { it.screen == event.screen }
                            if (sameScreen) {
                                reportLocked(
                                    severity = "HIGH",
                                    code = "RAGE_TAP",
                                    title = "Repeated taps detected (${recentTaps.size}x)",
                                    detail = "User tapped ${recentTaps.size} times within ${RAGE_TAP_WINDOW_MS}ms on ${event.screen} (target: ${event.target}). Possible frozen or unresponsive control.",
                                    screen = event.screen,
                                    fingerprint = "RAGE_TAP:${event.screen}:${event.target}",
                                    tsMs = now,
                                )
                                recentTaps.clear()
                            }
                        }
                    }
                }

                FlightRecorder.CAT_NAV,
                FlightRecorder.CAT_APP_RESPONSE -> {
                    lastUnansweredTap = null
                    recentTaps.clear()
                }

                FlightRecorder.CAT_PLAYBACK -> {
                    lastUnansweredTap = null
                    val actionLower = event.action.lowercase(Locale.US)
                    val resultLower = event.result.lowercase(Locale.US)
                    // Normal external/route telemetry carries fields like "statePlaying=false"
                    // and "error=false". Those are healthy states, never playback faults.
                    val benignAction = actionLower == "external_play" || actionLower == "external_toggle" ||
                        actionLower == "volume_changed" || actionLower == "audio_route_changed" ||
                        actionLower.startsWith("bt_device_") || actionLower == "bt_broadcast" ||
                        actionLower == "next-prepared" || actionLower == "qualityswitch"
                    val lower = "${event.action} ${event.detail} ${event.result}".lowercase(Locale.US)
                    // Strip benign key-value fields like "error=", "error=false" or "statePlaying=false" from
                    // PlaybackDiagnostics telemetry so normal playbacks/preloads aren't flagged as faults.
                    val sanitized = lower
                        .replace(Regex("""\b(?:error|buffering|pendingrequest|stateplaying|paused|muted)=(?:false|true|0|none|null)?(?=\s|$)"""), " ")
                    val explicitFailure = resultLower == "error" || resultLower == "failed" || resultLower == "stall" ||
                        sanitized.contains("stall") ||
                        sanitized.contains("failed") ||
                        sanitized.contains("unable to resolve") ||
                        sanitized.contains("timeout") ||
                        Regex("""\berror=(?!false\b|0\b|none\b|null\b)\S+""").containsMatchIn(lower)
                    val shouldReport = !isBenignPlaybackCancellation(event) &&
                        (if (benignAction) explicitFailure else (sanitized.contains("error") || explicitFailure))
                    if (shouldReport) {
                        reportLocked(
                            severity = "HIGH",
                            code = "PLAYBACK_FAULT",
                            title = "Playback stall or resolution error",
                            detail = "${event.action}: ${event.detail.ifBlank { event.result }}",
                            screen = event.screen,
                            fingerprint = "PLAYBACK:${event.action}:${event.detail.take(60)}",
                            tsMs = now,
                        )
                    }
                }

                FlightRecorder.CAT_IMPORT_SYNC -> {
                    lastUnansweredTap = null
                    val lower = "${event.action} ${event.detail} ${event.result}".lowercase(Locale.US)
                    if (lower.contains("fail") || lower.contains("error") || lower.contains("invalid")) {
                        reportLocked(
                            severity = "HIGH",
                            code = "IMPORT_SYNC_BUG",
                            title = "Import or sync failure",
                            detail = "${event.action}: ${event.detail.ifBlank { event.result }}",
                            screen = event.screen,
                            fingerprint = "IMPORT:${event.action}:${event.detail.take(60)}",
                            tsMs = now,
                        )
                    }
                }

                FlightRecorder.CAT_NETWORK -> {
                    if (isBenignNetworkCancellation(event)) return@synchronized
                    if (isExpectedThirdPartyFailure(event)) return@synchronized
                    val codeNum = event.result.toIntOrNull()
                    val isFailure = event.result == "ERR" || (codeNum != null && (codeNum == 429 || codeNum >= 500 || codeNum == 401 || codeNum == 403))
                    if (isFailure) {
                        recentNetErrors.addLast(event)
                        while (recentNetErrors.isNotEmpty() && now - recentNetErrors.first().tsMs > NET_ERROR_WINDOW_MS) {
                            recentNetErrors.removeFirst()
                        }
                        if (recentNetErrors.size >= NET_ERROR_THRESHOLD) {
                            val hosts = recentNetErrors.map { it.action }.distinct().take(3).joinToString(", ")
                            reportLocked(
                                severity = "MEDIUM",
                                code = "HTTP_ERROR_STORM",
                                title = "Repeated network failures (${recentNetErrors.size}x)",
                                detail = "Hosts: $hosts (latest result=${event.result}, ${event.detail})",
                                screen = event.screen,
                                fingerprint = "NET_STORM:$hosts",
                                tsMs = now,
                            )
                            recentNetErrors.clear()
                        }
                    }
                }

                FlightRecorder.CAT_ERROR -> {
                    val lower = "${event.action} ${event.detail}".lowercase(Locale.US)
                    val isFreeze = lower.contains("anr") || lower.contains("stalled for")
                    reportLocked(
                        severity = if (isFreeze) "CRITICAL" else "HIGH",
                        code = if (isFreeze) "UI_FREEZE_ANR" else "RUNTIME_ERROR",
                        title = if (isFreeze) "UI freeze / ANR stall" else "Runtime error in ${event.action}",
                        detail = event.detail.ifBlank { event.action },
                        screen = event.screen,
                        fingerprint = "ERR:${event.action}:${event.detail.take(60)}",
                        tsMs = now,
                    )
                }
            }
        }
    }

    /**
     * Scans raw log text (e.g. operational logs or logcat) for well-known bug signatures
     * so historical errors are also flagged automatically.
     */
    fun scanLogText(rawText: String): List<DetectedBug> {
        if (rawText.isBlank()) return emptyList()
        val found = mutableListOf<DetectedBug>()
        val seenKeys = mutableSetOf<String>()
        val lines = rawText.lineSequence()
        val now = System.currentTimeMillis()
        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isBlank()) continue
            // Expected, self-healing sync retries: a timed-out owned YT Music
            // playlist fetch logs its exception once and retries on the next
            // pass. It used to surface as a phantom HIGH "Exception logged" bug.
            if (line.contains("retrying next pass", ignoreCase = true) ||
                line.contains("fetchOwnedPlaylist failed", ignoreCase = true) ||
                line.contains("Could not read linked YouTube Music playlist", ignoreCase = true)
            ) continue
            val hit: Triple<String, String, String>? = when {
                line.contains("OutOfMemoryError", ignoreCase = true) ->
                    Triple("CRITICAL", "OOM_CRASH", "Out-of-memory error")
                line.contains("Main thread stalled", ignoreCase = true) || line.contains("ANR", ignoreCase = false) ->
                    Triple("CRITICAL", "UI_FREEZE_ANR", "Main thread freeze / ANR")
                line.contains("ZipException", ignoreCase = true) || line.contains("invalid block lengths", ignoreCase = true) ->
                    Triple("HIGH", "ARCHIVE_PARSE_BUG", "Archive / ZIP parse error")
                line.contains("NullPointerException", ignoreCase = true) ||
                    line.contains("IllegalStateException", ignoreCase = true) ||
                    line.contains("IndexOutOfBoundsException", ignoreCase = true) ->
                    Triple("HIGH", "EXCEPTION_LOGGED", "Exception logged")
                line.contains("Unable to resolve", ignoreCase = true) ||
                    line.contains("playback stall", ignoreCase = true) ->
                    Triple("HIGH", "PLAYBACK_FAULT", "Playback resolution or stall")
                line.contains("PersistedQueryNotFound", ignoreCase = true) ->
                    Triple("MEDIUM", "API_HASH_ROTATED", "Spotify GraphQL hash rotated")
                else -> null
            }
            if (hit != null) {
                val key = "${hit.second}:${line.take(80)}"
                if (seenKeys.add(key)) {
                    found += DetectedBug(
                        id = "scan_${found.size + 1}",
                        tsMs = now,
                        severity = hit.first,
                        code = hit.second,
                        title = hit.third,
                        detail = DiagnosticsRedactor.redact(line.take(260)),
                        screen = "LogScan",
                    )
                }
            }
        }
        return found
    }

    fun clearAll() {
        synchronized(lock) {
            bugList.clear()
            recentTaps.clear()
            recentNetErrors.clear()
            lastBugByFingerprint.clear()
            lastUnansweredTap = null
            _bugs.value = emptyList()
            storageFile?.let { runCatching { it.delete() } }
        }
    }

    fun resetForTest() {
        synchronized(lock) {
            storageFile = null
            bugList.clear()
            recentTaps.clear()
            recentNetErrors.clear()
            lastBugByFingerprint.clear()
            lastUnansweredTap = null
            _bugs.value = emptyList()
        }
    }

    fun formatBugReport(bugs: List<DetectedBug>): String {
        if (bugs.isEmpty()) {
            return "Auto-Bug Detector Report: No bugs detected in current session logs.\n"
        }
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        val sb = StringBuilder()
        sb.appendLine("=== ONYX MUSIC AUTO-BUG DETECTOR REPORT ===")
        sb.appendLine("Detected issues: ${bugs.size}")
        sb.appendLine()
        bugs.forEachIndexed { idx, b ->
            sb.appendLine("${idx + 1}. [${b.severity}] ${b.code} — ${b.title}")
            sb.appendLine("   Time: ${fmt.format(Date(b.tsMs))} | Screen: ${b.screen}")
            sb.appendLine("   Detail: ${b.detail}")
            if (b.contextTrail.isNotEmpty()) {
                sb.appendLine("   Preceding actions:")
                b.contextTrail.forEach { step -> sb.appendLine("     - $step") }
            }
            sb.appendLine()
        }
        return sb.toString()
    }

    private fun reportLocked(
        severity: String,
        code: String,
        title: String,
        detail: String,
        screen: String,
        fingerprint: String,
        tsMs: Long,
    ) {
        val prevAt = lastBugByFingerprint[fingerprint] ?: 0L
        if (tsMs - prevAt < COOLDOWN_MS) return
        lastBugByFingerprint[fingerprint] = tsMs

        val trail = FlightRecorder.snapshotAllMemoryEvents()
            .takeLast(6)
            .map { "[${it.category}] ${it.action}${if (it.target.isNotBlank()) " -> ${it.target}" else ""}" }

        val bug = DetectedBug(
            id = "bug_${tsMs}_${bugList.size}",
            tsMs = tsMs,
            severity = severity,
            code = code,
            title = title,
            detail = DiagnosticsRedactor.redact(detail).take(400),
            screen = screen,
            contextTrail = trail,
        )
        if (bugList.size >= MAX_BUGS) bugList.removeFirst()
        bugList.addLast(bug)
        _bugs.value = bugList.toList().reversed()
        persistBugLocked(bug)
    }

    private fun persistBugLocked(bug: DetectedBug) {
        val file = storageFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            BufferedWriter(FileWriter(file, true)).use { bw ->
                bw.write(json.encodeToString(bug))
                bw.newLine()
            }
        }
    }

    private fun loadPersistedLocked() {
        val file = storageFile ?: return
        if (!file.exists()) return
        runCatching {
            val loaded = file.readLines().takeLast(MAX_BUGS).mapNotNull { line ->
                runCatching { json.decodeFromString<DetectedBug>(line) }.getOrNull()
            }
            bugList.clear()
            loaded.forEach { bugList.addLast(it) }
            _bugs.value = bugList.toList().reversed()
        }
    }
}
