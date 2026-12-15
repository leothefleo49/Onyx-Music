package com.lastwave.app.diagnostics

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import com.lastwave.app.diagnostics.core.LogLevel

/**
 * Decides which records are worth writing to disk.
 *
 * Errors and warnings are always persisted — they are the reason the system
 * exists. Debug and informational output is only persisted in debuggable builds,
 * or when the user explicitly turns on verbose logging so they can reproduce a
 * problem and hand over the file.
 *
 * Reads are cheap and lock-free: the two flags are volatile and [diskMinimum]
 * is a comparison, safe to call from an audio callback.
 */
object LogConfig {

    private const val PREFS_NAME = "diagnostics"
    private const val KEY_VERBOSE = "verbose_logging"
    private const val KEY_FLIGHT_RECORDER = "flight_recorder_enabled"
    private const val KEY_AUTO_BUG_DETECTOR = "auto_bug_detector_enabled"
    private const val KEY_BUG_TOAST_ALERTS = "bug_toast_alerts_enabled"

    @Volatile
    private var debuggable: Boolean = false

    @Volatile
    private var verbose: Boolean = false

    @Volatile
    private var flightRecorder: Boolean = false

    @Volatile
    private var autoBugDetector: Boolean = false

    @Volatile
    private var bugToastAlerts: Boolean = false

    @Volatile
    private var prefs: SharedPreferences? = null

    /** Called once from the Application. Safe to skip; logging then stays minimal. */
    fun install(context: Context) {
        runCatching {
            debuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
            val appContext = context.applicationContext ?: context
            prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            // Detailed diagnostics are ON by default on every install (release
            // included) so issues that happen once in the background are still
            // on disk when the user exports a bundle. The toggles in Developer
            // Options still turn each stream off explicitly.
            verbose = prefs?.getBoolean(KEY_VERBOSE, true) ?: true
            flightRecorder = prefs?.getBoolean(KEY_FLIGHT_RECORDER, true) ?: true
            autoBugDetector = prefs?.getBoolean(KEY_AUTO_BUG_DETECTOR, true) ?: true
            bugToastAlerts = prefs?.getBoolean(KEY_BUG_TOAST_ALERTS, false) ?: false
        }
    }

    fun isVerboseEnabled(): Boolean = verbose

    fun isDebuggable(): Boolean = debuggable

    fun isFlightRecorderEnabled(): Boolean = flightRecorder

    fun isAutoBugDetectorEnabled(): Boolean = autoBugDetector

    fun isBugToastAlertsEnabled(): Boolean = bugToastAlerts

    /** Persists the user's verbose choice so it survives a restart. */
    fun setVerboseEnabled(enabled: Boolean) {
        verbose = enabled
        prefs?.edit()?.putBoolean(KEY_VERBOSE, enabled)?.apply()
    }

    fun setFlightRecorderEnabled(enabled: Boolean) {
        flightRecorder = enabled
        prefs?.edit()?.putBoolean(KEY_FLIGHT_RECORDER, enabled)?.apply()
    }

    fun setAutoBugDetectorEnabled(enabled: Boolean) {
        autoBugDetector = enabled
        prefs?.edit()?.putBoolean(KEY_AUTO_BUG_DETECTOR, enabled)?.apply()
    }

    fun setBugToastAlertsEnabled(enabled: Boolean) {
        bugToastAlerts = enabled
        prefs?.edit()?.putBoolean(KEY_BUG_TOAST_ALERTS, enabled)?.apply()
    }

    /** The least severe level that reaches disk. */
    fun diskMinimum(): LogLevel = when {
        verbose -> LogLevel.VERBOSE
        debuggable -> LogLevel.DEBUG
        else -> LogLevel.WARN
    }

    /** True when [level] is severe enough to be written to disk. */
    fun shouldPersist(level: LogLevel): Boolean = level.isAtLeast(diskMinimum())
}