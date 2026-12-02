package com.lastwave.app.data.update

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import com.lastwave.app.BuildConfig
import com.lastwave.app.MainShellActivity
import com.lastwave.app.R
import com.lastwave.app.data.repository.ThemeRepository
import com.lastwave.app.playback.MusicPlayer
import com.lastwave.app.ui.common.renderOnyxLogoBitmap
import com.lastwave.app.util.AppVisibility
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

data class UpdateInfo(
    val isChecking: Boolean = false,
    val isUpdateAvailable: Boolean = false,
    val latestVersion: String = "",
    val currentVersion: String = "",
    val releaseNotes: String = "",
    val releaseUrl: String = "",
    val downloadUrl: String? = null,
    val downloadFileName: String? = null,
    val isDismissed: Boolean = false,
    val message: String? = null,
    /** Release title and publish date, shown in the update dialog. */
    val releaseTitle: String = "",
    val publishedAt: String = "",
    val downloadSizeBytes: Long = 0L,
    /** The in-app update dialog is open (on launch, or from Settings / the banner). */
    val showDialog: Boolean = false,
    /** Download / install progress; -1 = idle. */
    val installProgress: Float = -1f,
    val isInstalling: Boolean = false,
    val installMessage: String? = null,
    /** Background automatic updates — enabled by default unless manually disabled. */
    val autoInstallUpdates: Boolean = true,
    /** Whether Android grants REQUEST_INSTALL_PACKAGES to Onyx Music. */
    val canInstallUnknownApps: Boolean = false,
    /** Whether Android recognizes Onyx Music as its own installer / update owner (silent zero-tap ready). */
    val isSelfOwnedInstaller: Boolean = false,
    /** True when a verified update APK is already downloaded in filesDir/updates/ and ready to install. */
    val isStagedReady: Boolean = false,
    /** True when Android returned STATUS_PENDING_USER_ACTION for system confirmation. */
    val hasPendingConfirmation: Boolean = false,
    /** Custom GitHub Releases API URL override (blank = default leothefleo49/Onyx-Music). */
    val customReleaseApiUrl: String = "",
    /** Installed Shell/app API level (kept for release compatibility). */
    val shellVersion: Int = BuildConfig.SHELL_VERSION,
    val isShellUpgradeRequired: Boolean = false,
    val isRunningHotSwapPayload: Boolean = false,
    val hasPreviousPayload: Boolean = false,
    val previousPayloadVersion: String = "",
    val isPayloadReadyToRestart: Boolean = false,
    val lastRollbackReason: String? = null,
)

data class ReleaseAsset(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long = 0L,
)

enum class ApkVariant {
    UNCOMPRESSED,
    ANDROID7,
    UNIVERSAL,
    /** vivo Origin Island build (separate package); never mixed with the others. */
    VIVO_ORIGIN,
}

@Singleton
class AppUpdateManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val okHttpClient: OkHttpClient,
    private val themeRepository: dagger.Lazy<ThemeRepository>,
    private val musicPlayer: dagger.Lazy<MusicPlayer>,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile private var lastAutoAttemptedVersion: String? = null
    @Volatile private var lastCheckElapsedMs = 0L
    @Volatile private var pendingConfirmationIntent: Intent? = null
    @Volatile private var pendingConfirmationAutoLaunched = false
    @Volatile private var pendingOwnershipClaimAfterPermission = false
    @Volatile private var pendingManualInstallAfterPermission = false
    @Volatile private var stagedVersion: String? = null
    @Volatile private var manualSessionAwaitingCallback = false
    @Volatile private var dialogDismissedByUser = false
    private var deferredCommitWatcher: Job? = null
    private var manualFallbackJob: Job? = null

    private val _updateInfo = MutableStateFlow(
        UpdateInfo(
            currentVersion = getCurrentVersion(),
            autoInstallUpdates = prefs.getBoolean(KEY_AUTO_INSTALL, true),
            canInstallUnknownApps = hasInstallPermission(),
            isSelfOwnedInstaller = isSelfOwnedInstaller(),
            customReleaseApiUrl = prefs.getString(KEY_CUSTOM_FEED_URL, "").orEmpty(),
        ),
    )
    val updateInfo: StateFlow<UpdateInfo> = _updateInfo.asStateFlow()

    init {
        activeInstance = this
        OnyxAutoUpdateJobService.syncSchedule(context)
        cleanupStaleUpdatesIfCurrent()
        checkForUpdate(isSilent = true)
        startPeriodicCheckLoop()
    }

    private fun startPeriodicCheckLoop() {
        scope.launch {
            while (isActive) {
                delay(PERIODIC_CHECK_INTERVAL_MS)
                val info = _updateInfo.value
                if (!info.isInstalling && !info.isChecking && !info.hasPendingConfirmation) {
                    checkForUpdate(isSilent = true)
                }
            }
        }
    }

    fun isAutoInstallEnabled(): Boolean = prefs.getBoolean(KEY_AUTO_INSTALL, true)

    fun setAutoInstallUpdates(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_INSTALL, enabled).apply()
        _updateInfo.update { it.copy(autoInstallUpdates = enabled) }
        if (enabled) {
            // Reset throttles & dismissals so re-enabling immediately checks and starts updating in background.
            lastAutoAttemptedVersion = null
            lastCheckElapsedMs = 0L
            prefs.edit()
                .remove("dismissed_version")
                .remove(KEY_LAST_NOTIFIED_VERSION)
                .remove(KEY_CACHED_ETAG)
                .apply()
            OnyxAutoUpdateJobService.schedule(context)
            showToast("Auto-update enabled — checking for updates in background…")
            checkForUpdate(isSilent = true, forceAutoInstall = true)
        } else {
            deferredCommitWatcher?.cancel()
            OnyxAutoUpdateJobService.cancel(context)
            showToast("Background auto-updates turned off")
        }
    }

    fun getCustomReleaseApiUrl(): String = prefs.getString(KEY_CUSTOM_FEED_URL, "").orEmpty()

    fun setCustomReleaseApiUrl(rawInput: String): String {
        val normalized = normalizeReleaseApiUrl(rawInput)
        prefs.edit()
            .putString(KEY_CUSTOM_FEED_URL, normalized)
            .remove(KEY_CACHED_ETAG)
            .remove(KEY_CACHED_RELEASE_JSON)
            .apply()
        lastAutoAttemptedVersion = null
        stagedVersion = null
        _updateInfo.update {
            it.copy(
                customReleaseApiUrl = normalized,
                isStagedReady = false,
                message = if (normalized.isBlank()) {
                    "Reset to default Onyx Music release feed"
                } else {
                    "Update feed set to $normalized"
                },
            )
        }
        checkForUpdate(isSilent = false)
        return normalized
    }

    fun hasInstallPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    fun isSelfOwnedInstaller(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return runCatching {
            val source = context.packageManager.getInstallSourceInfo(context.packageName)
            val updateOwner = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                source.updateOwnerPackageName
            } else {
                null
            }
            isSelfOwnedInstallerResult(
                sdkInt = Build.VERSION.SDK_INT,
                packageName = context.packageName,
                installingPkg = source.installingPackageName,
                updateOwnerPkg = updateOwner,
            )
        }.getOrDefault(false)
    }

    fun refreshInstallCapabilities() {
        val canInstall = hasInstallPermission()
        val selfOwned = isSelfOwnedInstaller()
        val current = getCurrentVersion()
        val stagedFile = existingStagedApk()
        val stagedStillNewer = stagedFile != null &&
            isNewerVersion(stagedVersion ?: _updateInfo.value.latestVersion, current)
        _updateInfo.update {
            it.copy(
                currentVersion = current,
                canInstallUnknownApps = canInstall,
                isSelfOwnedInstaller = selfOwned,
                shellVersion = BuildConfig.SHELL_VERSION,
                isStagedReady = stagedStillNewer,
                isRunningHotSwapPayload = false,
                hasPreviousPayload = false,
                isPayloadReadyToRestart = false,
            )
        }
    }

    /**
     * Called from [MainShellActivity.onResume]. Refreshes permissions, announces any
     * completed update, resumes a pending manual install or ownership transfer right after
     * returning from Settings ("Install unknown apps"), and runs a throttled ETag update check.
     */
    fun onAppForegrounded(activity: Activity? = AppVisibility.resumedActivity) {
        cleanupStaleUpdatesIfCurrent()
        OnyxAutoUpdateJobService.syncSchedule(context)
        refreshInstallCapabilities()

        val autoUpdatedTo = prefs.getString(KEY_JUST_AUTO_UPDATED_TO, null)
        if (!autoUpdatedTo.isNullOrBlank()) {
            prefs.edit().remove(KEY_JUST_AUTO_UPDATED_TO).apply()
            showToast("Onyx Music updated to v$autoUpdatedTo")
        }

        // User just returned from "Install unknown apps" after tapping Update now: resume immediately!
        if (pendingManualInstallAfterPermission && hasInstallPermission()) {
            pendingManualInstallAfterPermission = false
            val host = activity ?: context
            val staged = existingStagedApk()
            if (staged != null) {
                applyStagedUpdateNow(host)
            } else if (_updateInfo.value.isUpdateAvailable) {
                downloadAndInstall(host, silentBackground = false)
            }
            return
        }

        // User just returned from "Install unknown apps" after tapping Claim Silent Ownership.
        if (pendingOwnershipClaimAfterPermission && hasInstallPermission()) {
            pendingOwnershipClaimAfterPermission = false
            if (!isSelfOwnedInstaller()) {
                claimSilentUpdateOwnership(activity ?: context)
                return
            }
        }

        // Deliver pending OS confirmation prompt from live foreground Activity.
        val pending = pendingConfirmationIntent
        if (pending != null && !pendingConfirmationAutoLaunched && activity != null && !activity.isFinishing) {
            pendingConfirmationAutoLaunched = true
            runCatching { activity.startActivity(pending) }
            return
        }

        // An update was staged silently while the app was closed and Android would need a
        // confirmation tap (not the update owner). This is the one moment we show that prompt:
        // the user just opened Onyx, so it never pops over another app. Once per version.
        val stagedForPrompt = existingStagedApk()
        val stagedTarget = stagedVersion ?: _updateInfo.value.latestVersion
        if (stagedForPrompt != null && activity != null && !activity.isFinishing &&
            shouldPromptStagedUpdateOnOpen(
                isAutoInstallEnabled = isAutoInstallEnabled(),
                isSelfOwned = isSelfOwnedInstaller(),
                hasInstallPermission = hasInstallPermission(),
                isNewer = isNewerVersion(stagedTarget, getCurrentVersion()),
                alreadyPromptedVersion = prefs.getString(KEY_PROMPTED_ON_OPEN_VERSION, null),
                targetVersion = stagedTarget,
                isInstalling = _updateInfo.value.isInstalling,
            )
        ) {
            prefs.edit().putString(KEY_PROMPTED_ON_OPEN_VERSION, stagedTarget).apply()
            applyStagedUpdateNow(activity)
            return
        }

        // Throttled resume check (10 min cooldown, zero GitHub quota cost via ETag 304).
        val now = SystemClock.elapsedRealtime()
        if (lastCheckElapsedMs == 0L || now - lastCheckElapsedMs >= RESUME_CHECK_COOLDOWN_MS) {
            checkForUpdate(isSilent = true)
        }
    }

    /**
     * Called from [MainShellActivity.onStop]. If a verified update APK is already downloaded
     * and background auto-update is enabled, commits it silently the moment you leave the app
     * (when music is not actively playing) so the next open is already on the new version.
     */
    fun onAppBackgrounded() {
        if (!isAutoInstallEnabled() || _updateInfo.value.isInstalling) return
        val staged = existingStagedApk() ?: return
        val targetVer = stagedVersion ?: _updateInfo.value.latestVersion
        if (!isNewerVersion(targetVer, getCurrentVersion())) return
        if (!hasInstallPermission()) return
        // Not the update owner: Android would answer a background commit with a confirmation
        // prompt over whatever app is in front. Keep the APK staged; prompt on next open.
        if (!isSelfOwnedInstaller()) return
        if (isMusicActivelyPlaying()) {
            watchForIdlePlaybackAndCommit(staged, targetVer)
            return
        }
        scope.launch {
            commitApkFiles(
                apkFiles = listOf(staged),
                targetVersion = targetVer,
                silentBackground = true,
            )
        }
    }

    /**
     * Runs a full check → download → verify → background install pass from
     * [OnyxAutoUpdateJobService] while the app is closed or idle in the background.
     * Returns true if the run completed cleanly (even if already up to date).
     */
    suspend fun runBackgroundAutoUpdatePass(): Boolean = withContext(Dispatchers.IO) {
        if (!isAutoInstallEnabled()) return@withContext true
        cleanupStaleUpdatesIfCurrent()
        val ok = checkForUpdateBlocking(
            isSilent = true,
            forceAutoInstall = true,
            launchDownloadAfterCheck = false,
        )
        if (!ok) return@withContext false

        val info = _updateInfo.value
        val targetVer = info.latestVersion
        if (!info.isUpdateAvailable || targetVer.isBlank()) return@withContext true
        if (!isNewerVersion(targetVer, getCurrentVersion())) return@withContext true
        val downloadUrl = info.downloadUrl?.takeIf { it.isNotBlank() } ?: return@withContext true

        val existing = stagedApkFile(targetVer).takeIf { it.isFile && it.length() > MIN_APK_BYTES && verifyApkAndSignature(it) }
        val apkFile = existing ?: downloadAndVerifyApkBlocking(
            url = downloadUrl,
            targetVersion = targetVer,
            silentBackground = true,
        ) ?: return@withContext false

        stagedVersion = targetVer
        _updateInfo.update { it.copy(isStagedReady = true) }

        if (!hasInstallPermission()) {
            notifyPreDownloadedUpdateOnce(targetVer, needsPermission = true)
            return@withContext true
        }
        // Staged and verified; the confirmation prompt waits for the next app open.
        if (!isSelfOwnedInstaller()) return@withContext true
        if (isMusicActivelyPlaying() || AppVisibility.isVisible) {
            watchForIdlePlaybackAndCommit(apkFile, targetVer)
            return@withContext true
        }
        commitApkFiles(
            apkFiles = listOf(apkFile),
            targetVersion = targetVer,
            silentBackground = true,
        )
        true
    }

    fun isUncompressedBuild(): Boolean {
        val pref = prefs.getString("preferred_variant", null)
        if (pref != null) {
            return pref.equals("uncompressed", ignoreCase = true) || pref.equals("raw", ignoreCase = true)
        }
        val buildType = runCatching { BuildConfig.BUILD_TYPE }.getOrDefault("")
        return buildType.equals("rawRelease", ignoreCase = true) ||
            buildType.contains("raw", ignoreCase = true) ||
            buildType.contains("uncompressed", ignoreCase = true)
    }

    fun getPreferredVariant(): String? = prefs.getString("preferred_variant", null)

    fun setPreferredVariant(variant: String?) {
        if (variant == null) {
            prefs.edit().remove("preferred_variant").apply()
        } else {
            prefs.edit().putString("preferred_variant", variant).apply()
        }
        checkForUpdate(isSilent = true)
    }

    fun getCurrentVersion(): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: BuildConfig.VERSION_NAME
    } catch (_: Exception) {
        BuildConfig.VERSION_NAME
    }

    fun checkForUpdate(isSilent: Boolean = false, forceAutoInstall: Boolean = false) {
        scope.launch {
            checkForUpdateBlocking(isSilent = isSilent, forceAutoInstall = forceAutoInstall)
        }
    }

    private suspend fun checkForUpdateBlocking(
        isSilent: Boolean,
        forceAutoInstall: Boolean,
        launchDownloadAfterCheck: Boolean = true,
    ): Boolean = withContext(Dispatchers.IO) {
        refreshInstallCapabilities()
        _updateInfo.update {
            it.copy(
                isChecking = true,
                message = if (!isSilent) "Checking for updates…" else it.message,
            )
        }
        try {
            val release = fetchLatestRelease(bypassCache = !isSilent || forceAutoInstall)
            if (release == null) {
                _updateInfo.update {
                    it.copy(
                        isChecking = false,
                        message = if (!isSilent) "Could not check GitHub releases right now" else null,
                    )
                }
                return@withContext false
            }

            lastCheckElapsedMs = SystemClock.elapsedRealtime()
            val bestAsset = selectBestAsset(
                assets = release.assets,
                isUncompressed = isUncompressedBuild(),
                sdkInt = Build.VERSION.SDK_INT,
                isVivoOrigin = BuildConfig.VIVO_ORIGIN,
            )
            val downloadUrl = bestAsset?.downloadUrl ?: release.fallbackApkUrl ?: release.releaseUrl
            val downloadFileName = bestAsset?.name ?: release.fallbackFileName

            val currentVersion = getCurrentVersion()
            val customFeedActive = getCustomReleaseApiUrl().isNotBlank()
            val cleanTag = release.tagName.removePrefix("v").removePrefix("V")
            val hasNewer = isNewerVersion(release.tagName, currentVersion) ||
                (customFeedActive && cleanTag.isNotBlank() &&
                    cleanTag != currentVersion.removePrefix("v").removePrefix("V"))
            val dismissedVersion = prefs.getString("dismissed_version", null)
            val isDismissed = !forceAutoInstall && dismissedVersion == cleanTag
            val canInstall = hasInstallPermission()
            val selfOwned = isSelfOwnedInstaller()

            val alreadyStagedApk = hasNewer &&
                stagedApkFile(cleanTag).let { it.isFile && it.length() > MIN_APK_BYTES }
            if (alreadyStagedApk) stagedVersion = cleanTag

            val autoEnabled = isAutoInstallEnabled()
            val alreadyAttemptedForTag = !forceAutoInstall &&
                lastAutoAttemptedVersion == cleanTag && cleanTag.isNotBlank()
            val shouldStartBackgroundAuto = (isSilent || forceAutoInstall) &&
                hasNewer && !isDismissed && autoEnabled &&
                !downloadUrl.isBlank() && downloadUrl.endsWith(".apk", ignoreCase = true)
            val autoOpenDialog = isSilent && hasNewer && !isDismissed &&
                !alreadyAttemptedForTag && !shouldStartBackgroundAuto
            if (autoOpenDialog) lastAutoAttemptedVersion = cleanTag

            val statusMsg = if (!isSilent) {
                if (hasNewer) {
                    "Update v$cleanTag available!"
                } else {
                    "You're on the latest version (v$currentVersion)"
                }
            } else null

            _updateInfo.update {
                it.copy(
                    isChecking = false,
                    isUpdateAvailable = hasNewer,
                    latestVersion = cleanTag,
                    currentVersion = currentVersion,
                    releaseNotes = release.releaseNotes,
                    releaseTitle = release.releaseTitle,
                    publishedAt = release.publishedAt,
                    downloadSizeBytes = bestAsset?.sizeBytes ?: 0L,
                    showDialog = it.showDialog || autoOpenDialog,
                    releaseUrl = release.releaseUrl,
                    downloadUrl = downloadUrl,
                    downloadFileName = downloadFileName,
                    isDismissed = isDismissed,
                    autoInstallUpdates = autoEnabled,
                    canInstallUnknownApps = canInstall,
                    isSelfOwnedInstaller = selfOwned,
                    isShellUpgradeRequired = isShellUpgradeRequired(release.releaseNotes, BuildConfig.SHELL_VERSION),
                    isStagedReady = alreadyStagedApk,
                    message = statusMsg,
                )
            }
            if (!isSilent && !statusMsg.isNullOrBlank()) {
                showToast(statusMsg)
            }

            if (launchDownloadAfterCheck && shouldStartBackgroundAuto && !alreadyAttemptedForTag) {
                lastAutoAttemptedVersion = cleanTag
                downloadAndInstall(context, silentBackground = true)
            }
            true
        } catch (e: Exception) {
            _updateInfo.update {
                it.copy(
                    isChecking = false,
                    message = if (!isSilent) "Check failed: ${e.message ?: "Network error"}" else null,
                )
            }
            false
        }
    }

    private data class ParsedRelease(
        val tagName: String,
        val releaseUrl: String,
        val releaseNotes: String,
        val releaseTitle: String,
        val publishedAt: String,
        val assets: List<ReleaseAsset>,
        val fallbackApkUrl: String? = null,
        val fallbackFileName: String? = null,
    )

    private fun fetchLatestRelease(bypassCache: Boolean): ParsedRelease? {
        val feedUrl = activeReleaseApiUrl()
        val cachedEtag = if (bypassCache) null else prefs.getString(KEY_CACHED_ETAG, null)
        val cachedBody = prefs.getString(KEY_CACHED_RELEASE_JSON, null)

        val requestBuilder = Request.Builder()
            .url(feedUrl)
            .header("Accept", "application/vnd.github.v3+json")
            .header("User-Agent", "OnyxMusic-Android/${BuildConfig.VERSION_NAME}")
        if (!cachedEtag.isNullOrBlank() && !cachedBody.isNullOrBlank()) {
            requestBuilder.header("If-None-Match", cachedEtag)
        }

        val apiBody = runCatching {
            okHttpClient.newCall(requestBuilder.build()).execute().use { response ->
                when {
                    response.code == 304 && !cachedBody.isNullOrBlank() -> cachedBody
                    response.isSuccessful -> {
                        val raw = response.body?.string().orEmpty()
                        val etag = response.header("ETag")
                        if (raw.isNotBlank()) {
                            prefs.edit()
                                .putString(KEY_CACHED_RELEASE_JSON, raw)
                                .apply {
                                    if (!etag.isNullOrBlank()) putString(KEY_CACHED_ETAG, etag)
                                }
                                .apply()
                        }
                        raw.takeIf { it.isNotBlank() }
                    }
                    else -> null
                }
            }
        }.getOrNull()

        if (!apiBody.isNullOrBlank()) {
            return parseReleaseJson(apiBody)
        }

        // Fallback when api.github.com hits 60/hr rate limits: follow /releases/latest HTML redirect
        // (same technique as MiniMuse's AppUpdate.kt).
        if (getCustomReleaseApiUrl().isBlank()) {
            return fetchLatestReleaseViaWebRedirect()
        }
        return null
    }

    private fun parseReleaseJson(body: String): ParsedRelease? = runCatching {
        val json = JSONObject(body)
        val tagName = json.optString("tag_name", "")
        if (tagName.isBlank()) return null
        val releaseUrl = json.optString("html_url", DEFAULT_RELEASES_HTML_URL)
        val releaseNotes = json.optString("body", "")
        val releaseTitle = json.optString("name", "")
        val publishedAt = json.optString("published_at", "")
        val apkAssets = mutableListOf<ReleaseAsset>()
        val assets = json.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name", "").trim()
                val download = asset.optString("browser_download_url", "").trim()
                if (name.endsWith(".apk", ignoreCase = true) && download.isNotBlank()) {
                    apkAssets.add(
                        ReleaseAsset(
                            name = name,
                            downloadUrl = download,
                            sizeBytes = asset.optLong("size", 0L),
                        ),
                    )
                }
            }
        }
        ParsedRelease(
            tagName = tagName,
            releaseUrl = releaseUrl,
            releaseNotes = releaseNotes,
            releaseTitle = releaseTitle,
            publishedAt = publishedAt,
            assets = apkAssets,
        )
    }.getOrNull()

    private fun fetchLatestReleaseViaWebRedirect(): ParsedRelease? = runCatching {
        val req = Request.Builder()
            .url(DEFAULT_RELEASES_LATEST_WEB_URL)
            .header("User-Agent", "OnyxMusic-Android/${BuildConfig.VERSION_NAME}")
            .build()
        okHttpClient.newCall(req).execute().use { resp ->
            val finalUrl = resp.request.url.toString()
            val match = Regex("""/releases/tag/v?(\d+(?:\.\d+)+)""").find(finalUrl) ?: return@use null
            val ver = match.groupValues[1]
            val fileName = "Onyx-Music-$ver-universal.apk"
            val apkUrl = "https://github.com/leothefleo49/Onyx-Music/releases/download/v$ver/$fileName"
            ParsedRelease(
                tagName = "v$ver",
                releaseUrl = finalUrl,
                releaseNotes = "",
                releaseTitle = "Onyx Music v$ver",
                publishedAt = "",
                assets = listOf(ReleaseAsset(name = fileName, downloadUrl = apkUrl)),
                fallbackApkUrl = apkUrl,
                fallbackFileName = fileName,
            )
        }
    }.getOrNull()

    fun dismissUpdate(version: String) {
        val clean = version.removePrefix("v").removePrefix("V")
        prefs.edit().putString("dismissed_version", clean).apply()
        _updateInfo.update { it.copy(isDismissed = true) }
    }

    /** Settings' "Update Ready" and the banner open the in-app dialog, not the browser. */
    fun openUpdate(context: Context) = showDialog()

    fun showDialog() {
        dialogDismissedByUser = false
        _updateInfo.update { it.copy(showDialog = true) }
    }

    fun hideDialog() {
        dialogDismissedByUser = true
        pendingConfirmationIntent = null
        pendingConfirmationAutoLaunched = false
        manualSessionAwaitingCallback = false
        manualFallbackJob?.cancel()
        _updateInfo.update {
            it.copy(
                showDialog = false,
                hasPendingConfirmation = false,
            )
        }
    }

    /** Opens the GitHub release page in the browser. */
    fun openReleasePage(context: Context) {
        val targetUrl = _updateInfo.value.releaseUrl.ifBlank { DEFAULT_RELEASES_HTML_URL }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    fun openDownload(context: Context) {
        val targetUrl = _updateInfo.value.downloadUrl?.takeIf { it.isNotBlank() }
            ?: return openReleasePage(context)
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    /** Opens Android's per-app "Install unknown apps" toggle for Onyx Music. */
    fun openUnknownSourcesSettings(hostContext: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        ).apply {
            if (hostContext !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { hostContext.startActivity(intent) }
    }

    /**
     * One-time zero-download ownership claim:
     * Streams Onyx Music's own already-installed APK into a PackageInstaller session with
     * `setRequestUpdateOwnership(true)`. Confirming that ONE prompt transfers Android's
     * installer-of-record & update owner to Onyx Music so future background updates can
     * apply silently via `USER_ACTION_NOT_REQUIRED`.
     */
    fun claimSilentUpdateOwnership(hostContext: Context) {
        refreshInstallCapabilities()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !hasInstallPermission()) {
            pendingOwnershipClaimAfterPermission = true
            _updateInfo.update {
                it.copy(installMessage = "Step 1 of 2: Enable 'Allow from this source', then press Back to finish.")
            }
            openUnknownSourcesSettings(hostContext)
            return
        }
        if (_updateInfo.value.isInstalling) return
        scope.launch {
            val appInfo = context.applicationInfo
            val files = buildList {
                appInfo.sourceDir?.let(::File)?.takeIf { it.isFile && it.canRead() }?.let(::add)
                appInfo.splitSourceDirs?.forEach { path ->
                    File(path).takeIf { it.isFile && it.canRead() }?.let(::add)
                }
            }
            if (files.isEmpty()) {
                _updateInfo.update {
                    it.copy(installMessage = "Could not locate installed APK to claim ownership.")
                }
                return@launch
            }
            _updateInfo.update {
                it.copy(
                    isInstalling = true,
                    installProgress = 0.5f,
                    installMessage = "Preparing one-time silent update ownership transfer…",
                )
            }
            commitApkFiles(
                apkFiles = files,
                targetVersion = getCurrentVersion(),
                silentBackground = false,
            )
        }
    }

    /** Launches a pending OS confirmation intent from a foreground Activity/Context. */
    fun launchPendingConfirmation(hostContext: Context): Boolean {
        val pending = pendingConfirmationIntent ?: return false
        val target = (hostContext as? Activity) ?: AppVisibility.resumedActivity
        return runCatching {
            if (target != null && !target.isFinishing) {
                target.startActivity(pending)
            } else {
                pending.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                hostContext.startActivity(pending)
            }
            pendingConfirmationAutoLaunched = true
            true
        }.getOrDefault(false)
    }

    /**
     * Installs an already-downloaded verified APK (or downloads it first if missing) using
     * the normal, reliable Android/Samsung installer prompt.
     */
    fun applyStagedUpdateNow(hostContext: Context) {
        val staged = existingStagedApk()
        if (staged == null) {
            downloadAndInstall(hostContext, silentBackground = false)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !hasInstallPermission()) {
            pendingManualInstallAfterPermission = true
            _updateInfo.update {
                it.copy(
                    showDialog = true,
                    canInstallUnknownApps = false,
                    installMessage = "Enable 'Allow from this source', then press Back — install starts automatically.",
                )
            }
            openUnknownSourcesSettings(hostContext)
            return
        }
        deferredCommitWatcher?.cancel()
        val targetVer = stagedVersion ?: _updateInfo.value.latestVersion
        scope.launch {
            commitApkFiles(
                apkFiles = listOf(staged),
                targetVersion = targetVer,
                silentBackground = false,
                fallbackHostContext = hostContext,
            )
        }
    }

    /** Legacy compatibility no-ops (DEX hot-swap removed in v1.3.3). */
    fun rollbackToPreviousPayload(hostContext: Context): Boolean = false
    fun resetToBundledShell(hostContext: Context) {
        com.lastwave.app.shell.OnyxShellBridge.resetToBundledShell(context)
    }

    /** Direct manual install via normal Android/Samsung APK installer. */
    fun installViaSystemInstaller(hostContext: Context) {
        downloadAndInstall(hostContext = hostContext, silentBackground = false)
    }

    /**
     * Downloads, cryptographically verifies (RSA-4096 certificate match + valid DEX), and installs
     * the release APK:
     * - **Manual update (`silentBackground = false`):** Normal reliable Samsung/Android installer
     *   prompt via `PackageInstaller` (which also grants update ownership to Onyx!) with automatic
     *   fallback to standard `FileProvider` `ACTION_VIEW` APK installer so manual updates NEVER fail.
     * - **Background auto-update (`silentBackground = true`):** Downloads silently into persistent
     *   `filesDir/updates/`, waits until playback is idle & app is backgrounded, and commits via
     *   Android's native `USER_ACTION_NOT_REQUIRED` silent self-update (or posts a 1-tap ready
     *   notification if OS/One UI confirmation is still required).
     */
    fun downloadAndInstall(
        hostContext: Context,
        silentBackground: Boolean = false,
        @Suppress("UNUSED_PARAMETER") forceSystemInstaller: Boolean = false,
    ) {
        val info = _updateInfo.value
        val url = info.downloadUrl?.takeIf { it.isNotBlank() }
            ?: return openReleasePage(hostContext)

        if (!silentBackground && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !hasInstallPermission()) {
            pendingManualInstallAfterPermission = true
            _updateInfo.update {
                it.copy(
                    showDialog = true,
                    canInstallUnknownApps = false,
                    installMessage = "Enable 'Allow from this source', then press Back — update resumes automatically.",
                )
            }
            openUnknownSourcesSettings(hostContext)
            return
        }
        if (_updateInfo.value.isInstalling) return

        val targetVersion = info.latestVersion.ifBlank { "latest" }
        val existingStaged = stagedApkFile(targetVersion)
            .takeIf { it.isFile && it.length() > MIN_APK_BYTES && verifyApkAndSignature(it) }
        if (existingStaged != null) {
            stagedVersion = targetVersion
            scope.launch {
                handleVerifiedApkReady(existingStaged, targetVersion, silentBackground, hostContext)
            }
            return
        }

        scope.launch {
            val verifiedFile = downloadAndVerifyApkBlocking(
                url = url,
                targetVersion = targetVersion,
                silentBackground = silentBackground,
            ) ?: return@launch
            stagedVersion = targetVersion
            handleVerifiedApkReady(verifiedFile, targetVersion, silentBackground, hostContext)
        }
    }

    private suspend fun downloadAndVerifyApkBlocking(
        url: String,
        targetVersion: String,
        silentBackground: Boolean,
    ): File? = withContext(Dispatchers.IO) {
        if (_updateInfo.value.isInstalling) return@withContext null
        _updateInfo.update {
            it.copy(
                isInstalling = true,
                installProgress = 0f,
                hasPendingConfirmation = false,
                installMessage = "Downloading v$targetVersion…",
            )
        }
        val updatesDir = updatesDirectory()
        val tempFile = File(updatesDir, "onyx_dl_tmp_${System.currentTimeMillis()}.apk")
        try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "OnyxMusic-Android/${BuildConfig.VERSION_NAME}")
                .build()
            okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) error("HTTP ${response.code}")
                val body = response.body ?: error("Empty update file")
                val total = body.contentLength()
                var copied = 0L
                body.byteStream().use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            copied += read
                            if (total > 0L) {
                                _updateInfo.update {
                                    it.copy(installProgress = (copied.toFloat() / total).coerceIn(0f, 0.92f))
                                }
                            }
                        }
                        output.flush()
                    }
                }
                if (total > 0L && copied != total) {
                    error("Incomplete download ($copied / $total bytes)")
                }
                if (copied < MIN_APK_BYTES) {
                    error("Downloaded file is too small to be a valid APK")
                }
            }

            _updateInfo.update {
                it.copy(installProgress = 0.94f, installMessage = "Verifying v$targetVersion APK…")
            }
            if (!verifyApkAndSignature(tempFile)) {
                error("Downloaded APK failed integrity or signature verification")
            }

            val finalStaged = stagedApkFile(targetVersion)
            if (finalStaged.exists()) finalStaged.delete()
            if (!tempFile.isFile) {
                error("Downloaded temporary APK disappeared before staging")
            }
            if (!tempFile.renameTo(finalStaged)) {
                tempFile.copyTo(finalStaged, overwrite = true)
                runCatching { tempFile.delete() }
            }
            if (!finalStaged.isFile || finalStaged.length() < MIN_APK_BYTES) {
                error("Failed to stage verified update APK")
            }
            // Clean up older staged/temp APKs ONLY AFTER tempFile has been moved to finalStaged!
            // (Calling cleanup before renameTo previously matched onyx_dl_tmp_* and deleted tempFile!)
            cleanupOldStagedApks(keepNames = setOf(finalStaged.name))
            finalStaged
        } catch (error: Exception) {
            runCatching { tempFile.delete() }
            if (silentBackground) lastAutoAttemptedVersion = null
            _updateInfo.update {
                it.copy(
                    isInstalling = false,
                    installProgress = -1f,
                    showDialog = it.showDialog && !dialogDismissedByUser,
                    installMessage = "Update download failed: ${error.message ?: "unknown error"}",
                )
            }
            null
        }
    }

    private suspend fun handleVerifiedApkReady(
        apkFile: File,
        targetVersion: String,
        silentBackground: Boolean,
        hostContext: Context? = null,
    ) {
        if (silentBackground && !hasInstallPermission()) {
            _updateInfo.update {
                it.copy(
                    isInstalling = false,
                    installProgress = 1f,
                    isStagedReady = true,
                    installMessage = "v$targetVersion downloaded — allow 'Install unknown apps' once to enable background updates.",
                )
            }
            notifyPreDownloadedUpdateOnce(targetVersion, needsPermission = true)
            return
        }

        if (silentBackground && !isSelfOwnedInstaller()) {
            // Android would show a confirmation prompt for this commit, so never commit from the
            // background. The verified APK stays staged and onAppForegrounded() prompts on open.
            _updateInfo.update {
                it.copy(
                    isInstalling = false,
                    installProgress = 1f,
                    isStagedReady = true,
                    installMessage = "v$targetVersion downloaded — it will ask to install the next time you open Onyx Music.",
                )
            }
            stagedVersion = targetVersion
            return
        }

        val playerState = runCatching { musicPlayer.get().state.value }.getOrNull()
        val commitNow = shouldAutoCommitNow(
            silentBackground = silentBackground,
            isPlaying = playerState?.isPlaying == true,
            isBuffering = playerState?.isBuffering == true,
        ) && (!silentBackground || !AppVisibility.isVisible)

        if (!commitNow) {
            _updateInfo.update {
                it.copy(
                    isInstalling = false,
                    installProgress = 1f,
                    isStagedReady = true,
                    installMessage = "v$targetVersion downloaded & ready — will auto-install when you leave the app (or tap Install now).",
                )
            }
            watchForIdlePlaybackAndCommit(apkFile, targetVersion)
            return
        }

        commitApkFiles(
            apkFiles = listOf(apkFile),
            targetVersion = targetVersion,
            silentBackground = silentBackground,
            fallbackHostContext = hostContext,
        )
    }

    private fun watchForIdlePlaybackAndCommit(apkFile: File, targetVersion: String) {
        deferredCommitWatcher?.cancel()
        deferredCommitWatcher = scope.launch {
            var idleSinceMs = 0L
            while (isActive) {
                delay(1_500L)
                if (!apkFile.isFile || !isAutoInstallEnabled() || !hasInstallPermission()) return@launch
                // Without update ownership the commit shows a system prompt; never from the background.
                if (!isSelfOwnedInstaller()) return@launch
                if (!isMusicActivelyPlaying() && !AppVisibility.isVisible) {
                    if (idleSinceMs == 0L) {
                        idleSinceMs = SystemClock.elapsedRealtime()
                    } else if (SystemClock.elapsedRealtime() - idleSinceMs >= PLAYBACK_IDLE_SETTLE_MS) {
                        commitApkFiles(
                            apkFiles = listOf(apkFile),
                            targetVersion = targetVersion,
                            silentBackground = true,
                        )
                        return@launch
                    }
                } else {
                    idleSinceMs = 0L
                }
            }
        }
    }

    /**
     * Launches the standard Android/Samsung APK installer directly via [FileProvider] +
     * `Intent.ACTION_VIEW` (`application/vnd.android.package-archive`). Rock-solid fallback
     * identical to MiniMuse's `UpdateChecker.installApk()`.
     */
    private fun launchSystemApkInstallerViaFileProvider(hostContext: Context?, apkFile: File): Boolean {
        if (!apkFile.isFile) return false
        return runCatching {
            val authority = "${context.packageName}.provider"
            val uri = FileProvider.getUriForFile(context, authority, apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val target = (hostContext as? Activity) ?: AppVisibility.resumedActivity
            if (target != null && !target.isFinishing) {
                target.startActivity(intent)
            } else {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            }
            true
        }.onFailure { err ->
            Log.w(TAG, "FileProvider APK installer launch failed: ${err.message}")
        }.getOrDefault(false)
    }

    private suspend fun commitApkFiles(
        apkFiles: List<File>,
        targetVersion: String,
        silentBackground: Boolean,
        fallbackHostContext: Context? = null,
    ) {
        var session: PackageInstaller.Session? = null
        try {
            val installer = context.packageManager.packageInstaller
            abandonStaleSessions(installer)

            val totalSize = apkFiles.sumOf { it.length() }
            val params = PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL,
            ).apply {
                setAppPackageName(context.packageName)
                setAppLabel("Onyx Music")
                runCatching {
                    val tState = themeRepository.get().uiState.value
                    val p = tState.colorScheme.primary
                    val op = tState.colorScheme.onPrimary
                    val pArgb = Color.argb(
                        (p.alpha * 255f).toInt(), (p.red * 255f).toInt(), (p.green * 255f).toInt(), (p.blue * 255f).toInt(),
                    )
                    val opArgb = Color.argb(
                        (op.alpha * 255f).toInt(), (op.red * 255f).toInt(), (op.green * 255f).toInt(), (op.blue * 255f).toInt(),
                    )
                    setAppIcon(
                        renderOnyxLogoBitmap(
                            context = context,
                            appIcon = tState.appIcon,
                            primaryArgb = pArgb,
                            onPrimaryArgb = opArgb,
                            sizePx = 192,
                        ),
                    )
                }
                if (totalSize > 0L) setSize(totalSize)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    // Manual tap -> ALWAYS show the normal Samsung/Android install prompt right away.
                    // Background auto-update -> request silent install with zero prompt when permitted.
                    setRequireUserAction(
                        if (silentBackground) {
                            PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED
                        } else {
                            PackageInstaller.SessionParams.USER_ACTION_REQUIRED
                        },
                    )
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    setPackageSource(PackageInstaller.PACKAGE_SOURCE_STORE)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    setRequestUpdateOwnership(true)
                }
            }

            _updateInfo.update {
                it.copy(
                    isInstalling = true,
                    installProgress = 0.96f,
                    installMessage = if (silentBackground) "Installing update in background…" else "Opening Samsung/Android installer…",
                )
            }

            val sessionId = installer.createSession(params)
            session = installer.openSession(sessionId)
            apkFiles.forEachIndexed { idx, file ->
                val splitName = if (idx == 0) "base.apk" else "split_$idx.apk"
                FileInputStream(file).use { input ->
                    session.openWrite(splitName, 0L, file.length()).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                        }
                        output.flush()
                        runCatching { session.fsync(output) }
                    }
                }
            }

            prefs.edit()
                .putBoolean(KEY_RELAUNCH_AFTER_UPDATE, !silentBackground || AppVisibility.isVisible)
                .putString(KEY_PENDING_TARGET_VERSION, targetVersion)
                .apply()

            val callbackFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val callback = PendingIntent.getBroadcast(
                context,
                sessionId,
                Intent(context, UpdateInstallReceiver::class.java)
                    .setAction(UpdateInstallReceiver.ACTION_INSTALL_RESULT)
                    .setPackage(context.packageName),
                callbackFlags,
            )
            pendingConfirmationIntent = null
            pendingConfirmationAutoLaunched = false
            manualSessionAwaitingCallback = !silentBackground
            session.commit(callback.intentSender)

            _updateInfo.update {
                it.copy(
                    isInstalling = false,
                    installProgress = 1f,
                    isStagedReady = true,
                    installMessage = if (silentBackground) "Installing v$targetVersion…" else "Confirm update in system prompt…",
                )
            }

            // Safety net for manual updates: if Android/Samsung doesn't deliver the PackageInstaller
            // confirmation callback within 4.5s, fall back directly to classic FileProvider ACTION_VIEW!
            if (!silentBackground && apkFiles.size == 1) {
                val primaryApk = apkFiles.first()
                manualFallbackJob?.cancel()
                manualFallbackJob = scope.launch {
                    delay(MANUAL_INSTALLER_FALLBACK_DELAY_MS)
                    if (manualSessionAwaitingCallback && primaryApk.isFile) {
                        manualSessionAwaitingCallback = false
                        mainHandler.post {
                            launchSystemApkInstallerViaFileProvider(fallbackHostContext, primaryApk)
                        }
                    }
                }
            }
        } catch (error: Exception) {
            runCatching { session?.abandon() }
            manualSessionAwaitingCallback = false
            // If manual PackageInstaller session failed, immediately fall back to classic FileProvider installer!
            if (!silentBackground && apkFiles.size == 1) {
                val fallbackLaunched = launchSystemApkInstallerViaFileProvider(fallbackHostContext, apkFiles.first())
                if (fallbackLaunched) {
                    _updateInfo.update {
                        it.copy(
                            isInstalling = false,
                            installProgress = 1f,
                            isStagedReady = true,
                            installMessage = "Opened Android APK installer for v$targetVersion.",
                        )
                    }
                    return
                }
            }
            _updateInfo.update {
                it.copy(
                    isInstalling = false,
                    installProgress = -1f,
                    showDialog = it.showDialog && !dialogDismissedByUser,
                    installMessage = "Install session failed: ${error.message ?: "unknown error"}",
                )
            }
        } finally {
            runCatching { session?.close() }
        }
    }

    private fun abandonStaleSessions(installer: PackageInstaller) {
        runCatching {
            installer.mySessions.forEach { info ->
                if (!info.isActive) {
                    runCatching { installer.abandonSession(info.sessionId) }
                }
            }
        }
    }

    private fun isMusicActivelyPlaying(): Boolean {
        val state = runCatching { musicPlayer.get().state.value }.getOrNull() ?: return false
        return state.isPlaying || state.isBuffering
    }

    private fun updatesDirectory(): File =
        File(context.filesDir, UPDATES_DIR_NAME).apply { mkdirs() }

    private fun stagedApkFile(version: String): File {
        val safe = version.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "latest" }
        return File(updatesDirectory(), "$STAGED_APK_PREFIX$safe.apk")
    }

    private fun existingStagedApk(): File? {
        val v = stagedVersion ?: _updateInfo.value.latestVersion.takeIf { it.isNotBlank() } ?: return null
        return stagedApkFile(v).takeIf { it.isFile && it.length() > MIN_APK_BYTES }
    }

    private fun cleanupStaleUpdatesIfCurrent() {
        runCatching {
            val current = getCurrentVersion()
            updatesDirectory().listFiles()?.forEach { file ->
                if (file.isFile && file.name.startsWith(STAGED_APK_PREFIX) && file.name.endsWith(".apk")) {
                    val ver = file.name.removePrefix(STAGED_APK_PREFIX).removeSuffix(".apk")
                    if (!isNewerVersion(ver, current)) {
                        runCatching { file.delete() }
                    }
                }
            }
        }
    }

    private fun cleanupOldStagedApks(keepNames: Set<String> = emptySet()) {
        runCatching {
            updatesDirectory().listFiles { f ->
                f.isFile &&
                    (f.name.startsWith(STAGED_APK_PREFIX) || f.name.startsWith("onyx_dl_tmp_")) &&
                    f.name !in keepNames
            }?.forEach { runCatching { it.delete() } }
            context.cacheDir.listFiles { f ->
                f.isFile && (f.name.startsWith(STAGED_APK_PREFIX) || f.name.startsWith("onyx_update_tmp_"))
            }?.forEach { runCatching { it.delete() } }
        }
    }

    private fun verifyApkFile(file: File): Boolean {
        if (!file.isFile || file.length() < MIN_APK_BYTES) return false
        return runCatching {
            val header = ByteArray(4)
            FileInputStream(file).use { input ->
                if (input.read(header) != 4) return@runCatching false
            }
            isValidApkMagic(header)
        }.getOrDefault(false)
    }

    private fun verifyApkAndSignature(file: File): Boolean {
        if (!verifyApkFile(file)) return false
        val verify = com.lastwave.app.shell.OnyxShellBridge.verifyPayloadSignatureMatchesShell(context, file)
        return verify.valid
    }

    private fun notifyPreDownloadedUpdateOnce(version: String, needsPermission: Boolean) {
        if (prefs.getString(KEY_LAST_NOTIFIED_VERSION, null) == version) return
        prefs.edit().putString(KEY_LAST_NOTIFIED_VERSION, version).apply()
        postUpdateReadyNotification(context, version, needsPermission)
    }

    private fun showToast(text: String) {
        if (text.isBlank()) return
        mainHandler.post {
            runCatching {
                Toast.makeText(context.applicationContext, text, Toast.LENGTH_LONG).show()
            }
        }
    }

    internal fun onInstallerPendingUserAction(confirmIntent: Intent?) {
        val userStartedInstall = manualSessionAwaitingCallback
        manualSessionAwaitingCallback = false
        manualFallbackJob?.cancel()
        pendingConfirmationIntent = confirmIntent
        pendingConfirmationAutoLaunched = false
        _updateInfo.update {
            it.copy(
                isInstalling = false,
                hasPendingConfirmation = confirmIntent != null,
                showDialog = (AppVisibility.isVisible && !dialogDismissedByUser) || it.showDialog,
                installMessage = "Tap Confirm to install update (also enables silent future updates).",
            )
        }
        if (confirmIntent == null) return

        val activity = AppVisibility.resumedActivity
        if (activity != null && !activity.isFinishing) {
            pendingConfirmationAutoLaunched = true
            mainHandler.post {
                val launched = runCatching { activity.startActivity(confirmIntent) }.isSuccess
                if (!launched) {
                    val staged = existingStagedApk()
                    if (staged == null || !launchSystemApkInstallerViaFileProvider(activity, staged)) {
                        postUpdateConfirmationNotification(context, confirmIntent)
                    }
                }
            }
            return
        }

        // App is backgrounded. Only a install the user started by tapping Update may post a
        // notification; an automatic one keeps the intent pending and shows it on next app open
        // (onAppForegrounded delivers pendingConfirmationIntent) instead of interrupting the screen.
        if (userStartedInstall) postUpdateConfirmationNotification(context, confirmIntent)
    }

    internal fun onInstallerStatus(status: Int, statusText: String) {
        manualSessionAwaitingCallback = false
        manualFallbackJob?.cancel()
        if (status == PackageInstaller.STATUS_SUCCESS) {
            pendingConfirmationIntent = null
            pendingConfirmationAutoLaunched = false
            cleanupOldStagedApks()
            cancelUpdateNotification(context)
        }
        refreshInstallCapabilities()
        _updateInfo.update {
            it.copy(
                isInstalling = false,
                installProgress = if (status == PackageInstaller.STATUS_SUCCESS) 1f else -1f,
                hasPendingConfirmation = if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) it.hasPendingConfirmation else false,
                installMessage = statusText,
            )
        }
    }

    private fun activeReleaseApiUrl(): String =
        getCustomReleaseApiUrl().ifBlank { DEFAULT_RELEASE_API_URL }

    fun isNewerVersion(remote: String, local: String): Boolean {
        if (remote.isBlank() || local.isBlank()) return false
        val cleanRemote = remote.removePrefix("v").removePrefix("V").substringBefore("-")
        val cleanLocal = local.removePrefix("v").removePrefix("V").substringBefore("-")
        if (cleanRemote == cleanLocal) return false

        val rParts = cleanRemote.split(".").mapNotNull { it.toIntOrNull() }
        val cParts = cleanLocal.split(".").mapNotNull { it.toIntOrNull() }

        val maxLen = maxOf(rParts.size, cParts.size)
        for (i in 0 until maxLen) {
            val r = rParts.getOrElse(i) { 0 }
            val c = cParts.getOrElse(i) { 0 }
            if (r > c) return true
            if (r < c) return false
        }
        return false
    }

    companion object {
        private const val TAG = "AppUpdateManager"
        internal const val PREFS_NAME = "onyx_updates"
        internal const val KEY_AUTO_INSTALL = "auto_install_updates"
        internal const val KEY_CUSTOM_FEED_URL = "custom_release_api_url"
        internal const val KEY_CACHED_ETAG = "github_release_etag"
        internal const val KEY_CACHED_RELEASE_JSON = "github_release_json"
        internal const val KEY_RELAUNCH_AFTER_UPDATE = "relaunch_after_update"
        internal const val KEY_PENDING_TARGET_VERSION = "pending_target_version"
        internal const val KEY_JUST_AUTO_UPDATED_TO = "just_auto_updated_to"
        internal const val KEY_LAST_NOTIFIED_VERSION = "last_notified_version"
        internal const val KEY_PROMPTED_ON_OPEN_VERSION = "prompted_on_open_version"
        internal const val UPDATES_DIR_NAME = "updates"
        internal const val STAGED_APK_PREFIX = "onyx_staged_update_"
        internal const val UPDATE_CHANNEL_ID = "onyx_updates_v1"
        internal const val UPDATE_NOTIFICATION_ID = 4190

        const val DEFAULT_RELEASE_API_URL = "https://api.github.com/repos/leothefleo49/Onyx-Music/releases/latest"
        const val DEFAULT_RELEASES_HTML_URL = "https://github.com/leothefleo49/Onyx-Music/releases"
        const val DEFAULT_RELEASES_LATEST_WEB_URL = "https://github.com/leothefleo49/Onyx-Music/releases/latest"

        private const val MIN_APK_BYTES = 100L * 1024L
        private const val RESUME_CHECK_COOLDOWN_MS = 10L * 60L * 1000L
        private const val PERIODIC_CHECK_INTERVAL_MS = 30L * 60L * 1000L
        private const val PLAYBACK_IDLE_SETTLE_MS = 2_000L
        private const val MANUAL_INSTALLER_FALLBACK_DELAY_MS = 4_500L
        private val SHELL_TAG_REGEX = Regex("""<!--\s*onyx-shell:\s*(\d+)\s*-->""", RegexOption.IGNORE_CASE)

        /** Parses optional `<!-- onyx-shell: N -->` from GitHub release notes. */
        fun parseRequiredShellVersion(releaseBody: String?): Int? {
            if (releaseBody.isNullOrBlank()) return null
            return SHELL_TAG_REGEX.find(releaseBody)?.groupValues?.getOrNull(1)?.toIntOrNull()
        }

        fun isShellUpgradeRequired(releaseBody: String?, installedShellVersion: Int): Boolean {
            val declared = parseRequiredShellVersion(releaseBody) ?: return false
            return declared > installedShellVersion
        }

        /** Selects an explicit payload asset (`*payload*.apk`) if attached to a release. */
        fun selectPayloadAsset(assets: List<ReleaseAsset>): ReleaseAsset? =
            assets.firstOrNull { asset ->
                val lower = asset.name.lowercase()
                lower.endsWith(".apk") && lower.contains("payload") && asset.downloadUrl.isNotBlank()
            }

        @Volatile internal var activeInstance: AppUpdateManager? = null

        /** Checks ZIP/APK magic header `PK\x03\x04`. */
        fun isValidApkMagic(header: ByteArray): Boolean =
            header.size >= 4 &&
                header[0] == 0x50.toByte() &&
                header[1] == 0x4B.toByte() &&
                header[2] == 0x03.toByte() &&
                header[3] == 0x04.toByte()

        fun normalizeReleaseApiUrl(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isBlank()) return ""
            val githubWebRegex = Regex("""^https?://github\.com/([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)(?:/.*)?$""", RegexOption.IGNORE_CASE)
            githubWebRegex.matchEntire(trimmed)?.let { m ->
                val owner = m.groupValues[1]
                val repo = m.groupValues[2].removeSuffix(".git")
                return "https://api.github.com/repos/$owner/$repo/releases/latest"
            }
            val shorthandRegex = Regex("""^([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)$""")
            shorthandRegex.matchEntire(trimmed)?.let { m ->
                val owner = m.groupValues[1]
                val repo = m.groupValues[2].removeSuffix(".git")
                return "https://api.github.com/repos/$owner/$repo/releases/latest"
            }
            return if (trimmed.startsWith("https://", ignoreCase = true)) trimmed else ""
        }

        fun shouldAutoCommitNow(
            silentBackground: Boolean,
            isPlaying: Boolean,
            isBuffering: Boolean,
        ): Boolean = !silentBackground || (!isPlaying && !isBuffering)

        /**
         * A background commit is only invisible when Onyx is the update owner. Otherwise
         * Android answers it with a confirmation prompt over whatever app is in front.
         */
        fun canCommitUpdateInBackground(isSelfOwned: Boolean): Boolean = isSelfOwned

        /** True once per version, when the user opens the app with a staged update that needs a confirmation tap. */
        fun shouldPromptStagedUpdateOnOpen(
            isAutoInstallEnabled: Boolean,
            isSelfOwned: Boolean,
            hasInstallPermission: Boolean,
            isNewer: Boolean,
            alreadyPromptedVersion: String?,
            targetVersion: String,
            isInstalling: Boolean,
        ): Boolean = isAutoInstallEnabled && !isSelfOwned && hasInstallPermission && isNewer &&
            !isInstalling && targetVersion.isNotBlank() && alreadyPromptedVersion != targetVersion

        fun isSelfOwnedInstallerResult(
            sdkInt: Int,
            packageName: String,
            installingPkg: String?,
            updateOwnerPkg: String?,
        ): Boolean {
            if (sdkInt < Build.VERSION_CODES.S) return false
            if (installingPkg != packageName) return false
            return if (sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                updateOwnerPkg == null || updateOwnerPkg == packageName
            } else {
                true
            }
        }

        internal fun ensureUpdateNotificationChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (nm.getNotificationChannel(UPDATE_CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                UPDATE_CHANNEL_ID,
                "App Updates",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "Onyx Music automatic update confirmations and status"
            }
            runCatching { nm.createNotificationChannel(channel) }
        }

        internal fun postUpdateConfirmationNotification(context: Context, confirmIntent: Intent) {
            ensureUpdateNotificationChannel(context)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pendingIntent = PendingIntent.getActivity(
                context,
                UPDATE_NOTIFICATION_ID,
                confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                piFlags,
            )
            val notification = NotificationCompat.Builder(context, UPDATE_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_lastwave_logo_mono)
                .setContentTitle("Onyx Music update ready")
                .setContentText("Tap once to finish updating")
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(pendingIntent)
                .build()
            runCatching { nm.notify(UPDATE_NOTIFICATION_ID, notification) }
        }

        internal fun postUpdateReadyNotification(context: Context, versionName: String, needsPermission: Boolean) {
            ensureUpdateNotificationChannel(context)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val launch = Intent(context, MainShellActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
            val pendingIntent = PendingIntent.getActivity(context, UPDATE_NOTIFICATION_ID + 2, launch, piFlags)
            val text = if (needsPermission) {
                "v$versionName downloaded — tap to allow updates & install"
            } else {
                "v$versionName downloaded & ready to install"
            }
            val notification = NotificationCompat.Builder(context, UPDATE_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_lastwave_logo_mono)
                .setContentTitle("Onyx Music v$versionName ready")
                .setContentText(text)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setContentIntent(pendingIntent)
                .build()
            runCatching { nm.notify(UPDATE_NOTIFICATION_ID, notification) }
        }

        internal fun postUpdatedSuccessNotification(context: Context, versionName: String) {
            ensureUpdateNotificationChannel(context)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val launch = Intent(context, MainShellActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
            val pendingIntent = PendingIntent.getActivity(context, UPDATE_NOTIFICATION_ID + 1, launch, piFlags)
            val notification = NotificationCompat.Builder(context, UPDATE_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_lastwave_logo_mono)
                .setContentTitle("Onyx Music updated")
                .setContentText("Updated to v$versionName")
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setContentIntent(pendingIntent)
                .build()
            runCatching { nm.notify(UPDATE_NOTIFICATION_ID, notification) }
        }

        internal fun cancelUpdateNotification(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            runCatching { nm.cancel(UPDATE_NOTIFICATION_ID) }
        }

        fun classifyAsset(name: String): ApkVariant {
            val lower = name.lowercase()
            return when {
                lower.contains("vivo") -> ApkVariant.VIVO_ORIGIN
                lower.contains("uncompressed") || lower.contains("-raw") || lower.contains("_raw") -> ApkVariant.UNCOMPRESSED
                lower.contains("android7") || lower.contains("legacy") -> ApkVariant.ANDROID7
                else -> ApkVariant.UNIVERSAL
            }
        }

        fun selectBestAsset(
            assets: List<ReleaseAsset>,
            isUncompressed: Boolean,
            sdkInt: Int,
            isVivoOrigin: Boolean = false,
        ): ReleaseAsset? {
            val apkAssets = assets.filter {
                val lower = it.name.lowercase()
                lower.endsWith(".apk") && it.downloadUrl.isNotBlank() &&
                    !lower.contains("quest") && !lower.contains("vr") &&
                    (classifyAsset(it.name) == ApkVariant.VIVO_ORIGIN) == isVivoOrigin
            }
            if (apkAssets.isEmpty()) return null
            if (isVivoOrigin) return apkAssets.first()

            val target = when {
                sdkInt < 29 -> ApkVariant.ANDROID7
                isUncompressed -> ApkVariant.UNCOMPRESSED
                else -> ApkVariant.UNIVERSAL
            }

            val matches = apkAssets.filter { classifyAsset(it.name) == target }
            if (matches.isNotEmpty()) {
                return matches.maxByOrNull { asset ->
                    val lower = asset.name.lowercase()
                    when (target) {
                        ApkVariant.UNIVERSAL -> when {
                            lower.contains("universal") -> 3
                            lower.contains("arm64") || lower.contains("armeabi") || lower.contains("x86") -> 1
                            else -> 2
                        }
                        ApkVariant.UNCOMPRESSED -> if (lower.contains("universal")) 2 else 1
                        ApkVariant.ANDROID7 -> if (lower.contains("android7")) 2 else 1
                        ApkVariant.VIVO_ORIGIN -> 1
                    }
                }
            }

            return when (target) {
                ApkVariant.UNCOMPRESSED -> {
                    apkAssets.firstOrNull { classifyAsset(it.name) == ApkVariant.UNIVERSAL }
                        ?: apkAssets.firstOrNull { classifyAsset(it.name) == ApkVariant.ANDROID7 }
                        ?: apkAssets.firstOrNull()
                }
                ApkVariant.UNIVERSAL -> {
                    apkAssets.firstOrNull { classifyAsset(it.name) == ApkVariant.UNCOMPRESSED }
                        ?: apkAssets.firstOrNull { classifyAsset(it.name) == ApkVariant.ANDROID7 }
                        ?: apkAssets.firstOrNull()
                }
                ApkVariant.ANDROID7 -> {
                    apkAssets.firstOrNull { classifyAsset(it.name) == ApkVariant.UNIVERSAL }
                        ?: apkAssets.firstOrNull()
                }
                ApkVariant.VIVO_ORIGIN -> apkAssets.firstOrNull()
            }
        }
    }
}

/** Receives PackageInstaller's result for the in-app update session. */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(
            PackageInstaller.EXTRA_STATUS,
            PackageInstaller.STATUS_FAILURE,
        )
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirm: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_INTENT)
            }
            val manager = AppUpdateManager.activeInstance
            if (manager != null) {
                manager.onInstallerPendingUserAction(confirm)
            } else if (confirm != null) {
                AppUpdateManager.postUpdateConfirmationNotification(context.applicationContext, confirm)
            }
            return
        }

        val text = when (status) {
            PackageInstaller.STATUS_SUCCESS -> "Onyx Music updated!"
            PackageInstaller.STATUS_FAILURE_ABORTED -> "Update cancelled"
            PackageInstaller.STATUS_FAILURE_STORAGE -> "Update failed: not enough storage space"
            PackageInstaller.STATUS_FAILURE_CONFLICT,
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "Update failed: APK signature or version conflict"
            else -> "Update failed${message?.let { ": $it" }.orEmpty()}"
        }
        AppUpdateManager.activeInstance?.onInstallerStatus(status, text)
        if (status != PackageInstaller.STATUS_FAILURE_ABORTED) {
            Toast.makeText(context.applicationContext, text, Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        const val ACTION_INSTALL_RESULT = "com.leothefleo49.onyxmusic.INSTALL_RESULT"
    }
}

/**
 * Triggered by Android immediately after Onyx Music finishes replacing itself.
 * Cleans up staged APK files, re-schedules background auto-updates, records the
 * post-update toast marker, and relaunches if the user initiated the update in-app.
 */
class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(AppUpdateManager.PREFS_NAME, Context.MODE_PRIVATE)
        val newVersion = runCatching {
            appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
        }.getOrNull().orEmpty().ifBlank { BuildConfig.VERSION_NAME }

        // Clean up staged APK files from both filesDir/updates/ and legacy cacheDir + onyx_runtime.
        runCatching {
            File(appContext.filesDir, AppUpdateManager.UPDATES_DIR_NAME).listFiles()?.forEach {
                runCatching { it.delete() }
            }
            appContext.cacheDir.listFiles { f ->
                f.isFile && (f.name.startsWith(AppUpdateManager.STAGED_APK_PREFIX) || f.name.startsWith("onyx_update_tmp_"))
            }?.forEach { runCatching { it.delete() } }
            com.lastwave.app.shell.OnyxShellBridge.resetToBundledShell(appContext)
        }

        OnyxAutoUpdateJobService.syncSchedule(appContext)

        val shouldRelaunch = prefs.getBoolean(AppUpdateManager.KEY_RELAUNCH_AFTER_UPDATE, false)
        prefs.edit()
            .remove(AppUpdateManager.KEY_RELAUNCH_AFTER_UPDATE)
            .remove(AppUpdateManager.KEY_PENDING_TARGET_VERSION)
            .remove(AppUpdateManager.KEY_LAST_NOTIFIED_VERSION)
            .putString(AppUpdateManager.KEY_JUST_AUTO_UPDATED_TO, newVersion)
            .apply()

        AppUpdateManager.postUpdatedSuccessNotification(appContext, newVersion)
        if (shouldRelaunch) {
            runCatching {
                val launch = Intent(appContext, MainShellActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                appContext.startActivity(launch)
            }
        }
    }
}
