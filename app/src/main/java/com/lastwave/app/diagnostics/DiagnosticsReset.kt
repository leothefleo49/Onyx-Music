package com.lastwave.app.diagnostics

import android.content.Context
import java.io.File

/**
 * Resets on-device diagnostics after the current logs have been stored on the
 * Hub PC (see OnyxSyncManager.backupAndResetLogsBeforeUpdate).
 *
 * Right before an update is installed the phone saves a full redacted
 * diagnostics bundle to the Hub, then calls [resetLocalLogs] so the new
 * version starts with a clean flight timeline, operational log, crash folder
 * and auto-bug list instead of carrying the old version's noise forward.
 */
object DiagnosticsReset {

    /** Clears flight events, operational logs, crashes and detected bugs. Returns true when all steps ran. */
    fun resetLocalLogs(context: Context): Boolean {
        var ok = true
        runCatching { FlightRecorder.clearAll() }.onFailure { ok = false }
        runCatching { AppLog.resetStore() }.onFailure { ok = false }
        runCatching { AutoBugDetector.clearAll() }.onFailure { ok = false }
        runCatching { CrashRecorder.deleteAll(context) }.onFailure { ok = false }
        // Defensive sweep of the diagnostics folders in case a writer still
        // held a file handle when resetStore ran. Never touches anything
        // outside filesDir/diagnostics.
        val diagDir = File(context.filesDir, "diagnostics")
        ok = sweepDir(File(diagDir, "logs")) && ok
        ok = sweepDir(File(diagDir, "crashes")) && ok
        val flightDir = File(context.filesDir, "flight_recorder")
        if (flightDir.isDirectory) {
            flightDir.listFiles { f -> f.isFile && f.name.startsWith("flight-") || f.isFile && f.name.startsWith("auto_bugs") }
                ?.forEach { runCatching { it.delete() }.onFailure { ok = false } }
        }
        return ok
    }

    private fun sweepDir(dir: File): Boolean {
        if (!dir.isDirectory) return true
        var ok = true
        dir.listFiles { f -> f.isFile }?.forEach { file ->
            if (!file.delete() && file.exists()) ok = false
        }
        return ok
    }
}
