package com.lastwave.app.diagnostics

import android.content.Context

/**
 * Assembles the whole diagnostics subsystem, in the only order that works.
 *
 * Order matters more than it looks:
 *
 * 1. The previous session's [SessionMarker] is read *before* this session
 *    overwrites it, otherwise a clean launch would erase the evidence that the
 *    last one died.
 * 2. [AppLog] installs before anything can report a failure, so the rest of
 *    startup is already covered.
 * 3. [ExitReasonReader] runs after logging exists, because its findings are
 *    themselves crash records.
 *
 * Installed from `Application.attachBaseContext`, which is the earliest point
 * where a Context exists — ContentProviders are created before `onCreate`, and
 * failures in that phase were previously invisible.
 */
object Diagnostics {

    private const val TAG = "Diagnostics"

    @Volatile
    private var watchdog: AnrWatchdog? = null

    fun install(context: Context) {
        runCatching {
            val uncleanSession = SessionMarker.takeUncleanSession(context)
            SessionMarker.markRunning(context)

            AppLog.install(context)
            FlightRecorder.install(context)
            CrashHandler.install(context)

            AppLog.i(TAG, "Diagnostics starting (pid=${android.os.Process.myPid()})")

            // Off the startup path: the exit-history binder query, and after a crash
            // decoding its tombstone or ANR trace, ran here before the first frame.
            Thread({ recordPreviousSessionEnd(context, uncleanSession) }, "lastwave-exit-reasons").apply {
                isDaemon = true
                start()
            }

            startAnrWatchdog()
        }.onFailure {
            android.util.Log.e(TAG, "Diagnostics unavailable; continuing without it", it)
        }
    }

    private fun recordPreviousSessionEnd(context: Context, uncleanSession: String?) {
        runCatching {
            // A native crash, a low-memory kill, or a system-recorded ANR leave
            // no Java stack trace for the crash handler to see. Android 11+
            // records them itself and this surfaces them as crash files.
            runCatching { ExitReasonReader.recordHistoricalExits(context) }

            if (uncleanSession != null) {
                val markerVersion = Regex("""\bversionCode=(\d+)""").find(uncleanSession)
                    ?.groupValues?.getOrNull(1)?.toIntOrNull()
                val packageUpdateTime = runCatching {
                    context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
                }.getOrNull()
                if (shouldRecordUncleanSessionCrash(uncleanSession, com.lastwave.app.BuildConfig.VERSION_CODE, packageUpdateTime)) {
                    CrashRecorder.record(
                        type = CrashType.UNKNOWN_TERMINATION,
                        detail = buildString {
                            appendLine("The previous session ended without a clean-shutdown marker.")
                            appendLine("Music WAS playing: the system stopped an active playback session.")
                            appendLine("Recorded marker: $uncleanSession")
                        },
                    )
                } else {
                    // Swiping from recents, routine background reclaims, OS kills while
                    // idle and package-replacement during an update are normal Android
                    // lifecycle; recording them as crash reports made the app look like
                    // it crashed "for no reason".
                    AppLog.i(
                        TAG,
                        "Previous session ended normally/at update (marker v=${markerVersion ?: "?"}, now v=${com.lastwave.app.BuildConfig.VERSION_CODE}); not a crash: $uncleanSession",
                    )
                }
            }
        }.onFailure {
            android.util.Log.e(TAG, "Previous session exit records unavailable", it)
        }
    }

    /**
     * Marks the session as ended deliberately. Called when the last activity
     * finishes for good — not on a configuration change.
     */
    fun markCleanShutdown(context: Context) {
        runCatching { SessionMarker.markClean(context) }
    }

    /**
     * Only an active playback session killed out from under the user is worth
     * reporting as an unclean session. Updates (package installer kills the old
     * process), idle background reclaims and swipes from recents are not crashes.
     */
    internal fun shouldRecordUncleanSessionCrash(
        uncleanSession: String,
        currentVersionCode: Int,
        packageUpdateTime: Long?,
    ): Boolean {
        val markerAt = Regex("""\bat=(\d+)""").find(uncleanSession)
            ?.groupValues?.getOrNull(1)?.toLongOrNull()
        val markerVersion = Regex("""\bversionCode=(\d+)""").find(uncleanSession)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (markerVersion != null && markerVersion != currentVersionCode) return false
        if (markerAt != null && packageUpdateTime != null && packageUpdateTime > markerAt) return false
        return uncleanSession.contains("playing=true")
    }

    /** Writes everything queued right now. Called when the app goes to the background. */
    fun flush() {
        runCatching { AppLog.flush() }
        runCatching { FlightRecorder.flush() }
    }

    private fun startAnrWatchdog() {
        if (watchdog != null) return
        val started = AnrWatchdog { stalledMillis, mainStack ->
            runCatching {
                AppLog.e(
                    TAG,
                    buildString {
                        appendLine("Main thread stalled for ${stalledMillis}ms")
                        appendLine("--- main thread stack ---")
                        mainStack.forEach { appendLine("  at $it") }
                    },
                )
                FlightRecorder.recordError("AnrWatchdog", "Main thread stalled for ${stalledMillis}ms")
                CrashRecorder.record(
                    type = CrashType.ANR,
                    detail = buildString {
                        appendLine("Main thread unresponsive for ${stalledMillis}ms.")
                        appendLine()
                        appendLine("--- main thread stack ---")
                        mainStack.forEach { appendLine("  at $it") }
                    },
                )
            }
        }
        watchdog = started
        started.start()
    }
}