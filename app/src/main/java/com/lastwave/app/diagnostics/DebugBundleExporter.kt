package com.lastwave.app.diagnostics

import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import com.lastwave.app.StartupTrail
import com.lastwave.app.data.scrobble.OnyxNotificationScrobblerService
import com.lastwave.app.playback.PlaybackDiagnostics
import com.lastwave.app.util.BatteryOptimizationHelper
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Builds a complete, privacy-redacted `.zip` debug bundle containing:
 * - Auto-Bug Detector report (live + log scan findings)
 * - System, device, permissions & playback snapshot
 * - Full human-readable & JSONL Flight Recorder timeline (taps, swipes, responses, background, network, errors)
 * - Operational disk logs & crash/ANR reports
 * - Redacted process-only logcat tail
 */
object DebugBundleExporter {

    private val prettyJson = Json { prettyPrint = true; encodeDefaults = true }
    // Serialising exports prevents two fast taps writing the same archive at
    // once (which can leave a 0-byte or corrupt file).
    private val exportMutex = Mutex()

    data class ExportedBundle(
        val file: File,
        val shareUri: Uri,
        val sizeBytes: Long,
        val eventCount: Int,
        val bugCount: Int,
    )

    suspend fun exportBundle(context: Context): ExportedBundle = exportMutex.withLock {
        withContext(Dispatchers.IO) {
        FlightRecorder.flush()
        AppLog.flush()

        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
        val sharedDir = File(context.cacheDir, "shared").apply { mkdirs() }
        // Clean old debug bundles so cache never grows unbounded. Never touch
        // the archive being built right now.
        sharedDir.listFiles { f -> f.isFile && f.name.startsWith("onyx-debug-bundle-") }
            ?.filter { it.name.endsWith(".zip") }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(3)
            ?.forEach { runCatching { it.delete() } }
        sharedDir.listFiles { f -> f.isFile && f.name.endsWith(".tmp") }
            ?.filter { System.currentTimeMillis() - it.lastModified() > 10L * 60_000L }
            ?.forEach { runCatching { it.delete() } }

        val outFile = File(sharedDir, "onyx-debug-bundle-$stamp.zip")
        val tempFile = File(sharedDir, "${outFile.name}.tmp")
        val memEvents = FlightRecorder.snapshotAllMemoryEvents()
        val logcatText = captureProcessLogcat()
        val liveBugs = AutoBugDetector.bugs.value
        val scannedBugs = AutoBugDetector.scanLogText(logcatText)
        val combinedBugs = (liveBugs + scannedBugs).distinctBy { "${it.code}:${it.detail.take(80)}" }

        try {
            FileOutputStream(tempFile).use { fileOut ->
                ZipOutputStream(BufferedOutputStream(fileOut)).use { zos ->
                    // 1. Auto-Bug Detector Report
                    writeTextEntry(zos, "00_AUTO_BUG_REPORT.txt", AutoBugDetector.formatBugReport(combinedBugs))

                    // 2. System, Permissions & Playback Snapshot
                    writeTextEntry(zos, "01_SYSTEM_SNAPSHOT.json", buildSystemSnapshot(context, memEvents.size, combinedBugs.size))

                    // 3. Human-readable chronological Flight Timeline
                    writeTextEntry(zos, "02_FLIGHT_TIMELINE_READABLE.txt", FlightRecorder.formatReadableTimeline(memEvents))

                    // 4. Full persisted + memory JSONL Flight Events
                    val persistedFlight = FlightRecorder.persistedFlightFiles()
                    if (persistedFlight.isNotEmpty()) {
                        persistedFlight.forEach { file ->
                            writeRedactedFileEntry(zos, "03_FLIGHT_LOGS/${file.name}", file)
                        }
                    } else {
                        val jsonl = memEvents.joinToString("\n") { Json.encodeToString(it) }
                        writeTextEntry(zos, "03_FLIGHT_LOGS/flight-memory.jsonl", jsonl)
                    }

                    // 5. Playback Diagnostics + Startup Trail
                    val playbackSnap = runCatching { PlaybackDiagnostics.snapshot().joinToString("\n") }.getOrElse { "unavailable" }
                    writeTextEntry(zos, "04_PLAYBACK_DIAGNOSTICS.txt", DiagnosticsRedactor.redact(playbackSnap))
                    val startupSnap = runCatching { StartupTrail.readTail(context, maxLines = 200) }.getOrElse { "unavailable" }
                    writeTextEntry(zos, "04_STARTUP_TRAIL.txt", DiagnosticsRedactor.redact(startupSnap))

                    // 6. Operational Disk Logs
                    val logsDir = File(context.filesDir, "diagnostics/logs")
                    logsDir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }?.take(6)
                        ?.forEach { f -> writeRedactedFileEntry(zos, "05_APP_LOGS/${f.name}", f) }

                    // 7. Crash & ANR Records
                    val crashesDir = File(context.filesDir, "diagnostics/crashes")
                    crashesDir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }?.take(12)
                        ?.forEach { f -> writeRedactedFileEntry(zos, "06_CRASHES/${f.name}", f) }

                    // 8. Process-only Redacted Logcat
                    writeTextEntry(zos, "07_LOGCAT_PROCESS.txt", logcatText)
                    zos.finish()
                    zos.flush()
                    // fsync before close: a 0-byte file after a process kill is
                    // exactly what this export exists to prevent.
                    fileOut.fd.sync()
                }
            }
            // A ZIP that did not get at least a header and one entry is never
            // handed to the user as a "success".
            check(tempFile.length() > 0L) { "Debug bundle was empty" }
            val entryCount = ZipFile(tempFile).use { zip -> zip.size() }
            check(entryCount > 0) { "Debug bundle had no entries" }
            if (outFile.exists()) outFile.delete()
            check(tempFile.renameTo(outFile)) { "Could not finalize debug bundle" }
        } catch (error: Throwable) {
            runCatching { tempFile.delete() }
            throw error
        }

        val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", outFile)
        ExportedBundle(
            file = outFile,
            shareUri = uri,
            sizeBytes = outFile.length(),
            eventCount = memEvents.size,
            bugCount = combinedBugs.size,
        )
        }
    }

    /**
     * Builds a redacted diagnostic zip for automatic upload to the paired Onyx
     * Hub (see OnyxSyncManager.diagnosticsLoop). Unlike [exportBundle] this
     * needs no user interaction or FileProvider URI: the paired device uploads
     * it in the background after an update and every few hours so logs from
     * before an update/reinstall are still readable on the Hub PC.
     */
    suspend fun buildAutoUploadBundle(context: Context): File? = exportMutex.withLock {
        withContext(Dispatchers.IO) {
            runCatching {
                FlightRecorder.flush()
                AppLog.flush()
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
                val uploadDir = File(context.cacheDir, "diag-upload").apply { mkdirs() }
                // Only the newest pending bundle is ever needed.
                uploadDir.listFiles()?.filter { it.isFile }?.forEach { runCatching { it.delete() } }
                val outFile = File(uploadDir, "onyx-diagnostics-$stamp.zip")
                val tempFile = File(uploadDir, "${outFile.name}.tmp")
                val memEvents = FlightRecorder.snapshotAllMemoryEvents()
                val logcatText = captureProcessLogcat()
                val liveBugs = AutoBugDetector.bugs.value
                val scannedBugs = AutoBugDetector.scanLogText(logcatText)
                val combinedBugs = (liveBugs + scannedBugs).distinctBy { "${it.code}:${it.detail.take(80)}" }
                FileOutputStream(tempFile).use { fileOut ->
                    ZipOutputStream(BufferedOutputStream(fileOut)).use { zos ->
                        writeTextEntry(zos, "00_AUTO_BUG_REPORT.txt", AutoBugDetector.formatBugReport(combinedBugs))
                        writeTextEntry(zos, "01_SYSTEM_SNAPSHOT.json", buildSystemSnapshot(context, memEvents.size, combinedBugs.size))
                        writeTextEntry(zos, "02_FLIGHT_TIMELINE_READABLE.txt", FlightRecorder.formatReadableTimeline(memEvents))
                        val persistedFlight = FlightRecorder.persistedFlightFiles()
                        if (persistedFlight.isNotEmpty()) {
                            persistedFlight.forEach { file ->
                                writeRedactedFileEntry(zos, "03_FLIGHT_LOGS/${file.name}", file)
                            }
                        } else {
                            val jsonl = memEvents.joinToString("\n") { Json.encodeToString(it) }
                            writeTextEntry(zos, "03_FLIGHT_LOGS/flight-memory.jsonl", jsonl)
                        }
                        val playbackSnap = runCatching { PlaybackDiagnostics.snapshot().joinToString("\n") }.getOrElse { "unavailable" }
                        writeTextEntry(zos, "04_PLAYBACK_DIAGNOSTICS.txt", DiagnosticsRedactor.redact(playbackSnap))
                        val startupSnap = runCatching { StartupTrail.readTail(context, maxLines = 300) }.getOrElse { "unavailable" }
                        writeTextEntry(zos, "04_STARTUP_TRAIL.txt", DiagnosticsRedactor.redact(startupSnap))
                        val logsDir = File(context.filesDir, "diagnostics/logs")
                        logsDir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }?.take(4)
                            ?.forEach { f -> writeRedactedFileEntry(zos, "05_APP_LOGS/${f.name}", f) }
                        val crashesDir = File(context.filesDir, "diagnostics/crashes")
                        crashesDir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }?.take(8)
                            ?.forEach { f -> writeRedactedFileEntry(zos, "06_CRASHES/${f.name}", f) }
                        writeTextEntry(zos, "07_LOGCAT_PROCESS.txt", logcatText)
                        zos.finish()
                        zos.flush()
                        fileOut.fd.sync()
                    }
                }
                if (tempFile.length() <= 0L) {
                    tempFile.delete()
                    return@runCatching null
                }
                if (outFile.exists()) outFile.delete()
                if (!tempFile.renameTo(outFile)) {
                    tempFile.delete()
                    return@runCatching null
                }
                outFile
            }.getOrNull()
        }
    }

    private fun buildSystemSnapshot(context: Context, eventCount: Int, bugCount: Int): String {
        val pkgInfo = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
        val rt = Runtime.getRuntime()
        val obj = buildJsonObject {
            put("appPackage", context.packageName)
            put("versionName", pkgInfo?.versionName ?: "unknown")
            put("versionCode", if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pkgInfo?.longVersionCode ?: 0L else 0L)
            put("sdkInt", Build.VERSION.SDK_INT)
            put("androidRelease", Build.VERSION.RELEASE ?: "unknown")
            put("deviceManufacturer", Build.MANUFACTURER ?: "unknown")
            put("deviceModel", Build.MODEL ?: "unknown")
            put("timestampIso", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).format(Date()))
            put("flightRecorderEnabled", LogConfig.isFlightRecorderEnabled())
            put("autoBugDetectorEnabled", LogConfig.isAutoBugDetectorEnabled())
            put("verboseLoggingEnabled", LogConfig.isVerboseEnabled())
            put("recordedMemoryEvents", eventCount)
            put("detectedBugCount", bugCount)
            put("heapUsedMb", (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024))
            put("heapMaxMb", rt.maxMemory() / (1024 * 1024))
            put("notificationAccessGranted", OnyxNotificationScrobblerService.isNotificationAccessGranted(context))
            put("batteryUnrestricted", BatteryOptimizationHelper.isIgnoringBatteryOptimizations(context))
        }
        return prettyJson.encodeToString(obj)
    }

    private fun captureProcessLogcat(): String = runCatching {
        val pid = android.os.Process.myPid()
        val process = ProcessBuilder("logcat", "-d", "-v", "threadtime", "--pid=$pid", "-t", "1500")
            .redirectErrorStream(true)
            .start()
        val output = StringBuilder()
        val reader = Thread {
            runCatching {
                val raw = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                synchronized(output) { output.append(raw) }
            }
        }.apply {
            isDaemon = true
            start()
        }
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            runCatching { process.destroyForcibly() }
        }
        reader.join(3_000L)
        DiagnosticsRedactor.redact(synchronized(output) { output.toString() })
    }.getOrElse { err ->
        "Logcat capture unavailable: ${err.message}"
    }

    internal fun sanitizeZipEntryName(name: String): String =
        name.replace(Regex("""[:*?"<>|]"""), "-")

    private fun writeTextEntry(zos: ZipOutputStream, name: String, content: String) {
        zos.putNextEntry(ZipEntry(sanitizeZipEntryName(name)))
        zos.write(content.toByteArray(Charsets.UTF_8))
        zos.closeEntry()
    }

    private fun writeRedactedFileEntry(zos: ZipOutputStream, name: String, file: File) {
        runCatching {
            val content = DiagnosticsRedactor.redact(file.readText(Charsets.UTF_8))
            writeTextEntry(zos, name, content)
        }
    }
}
