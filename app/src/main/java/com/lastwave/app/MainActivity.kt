package com.lastwave.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.dp
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.lifecycleScope
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lastwave.app.ui.common.ArtworkViewModel
import com.lastwave.app.ui.common.LocalArtworkViewModel
import com.lastwave.app.ui.common.LocalArtworkCellular
import com.lastwave.app.util.AppLocaleManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import com.lastwave.app.data.repository.LastFmAuthCallbackCoordinator
import com.lastwave.app.ui.navigation.LastWaveNavHost
import com.lastwave.app.ui.navigation.Screen
import com.lastwave.app.ui.player.PlayerHost
import com.lastwave.app.ui.theme.LastWaveTheme
import com.lastwave.app.ui.theme.ThemeViewModel
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

// Last.fm redirects its Custom Tab to this Activity after approval.
@AndroidEntryPoint
open class MainShellActivity : androidx.fragment.app.FragmentActivity() {

    @Inject
    lateinit var lastFmAuthCallback: LastFmAuthCallbackCoordinator

    @Inject
    lateinit var linkPlaybackResolver: dagger.Lazy<com.lastwave.app.playback.LinkPlaybackResolver>

    @Inject
    lateinit var appRouteNavigator: dagger.Lazy<com.lastwave.app.ui.navigation.AppRouteNavigator>

    @Inject
    lateinit var onyxFriendsStore: dagger.Lazy<com.lastwave.app.data.friends.OnyxFriendsStore>

    @Inject
    lateinit var settingsPreferences: com.lastwave.app.data.local.SettingsPreferences

    @Inject
    lateinit var appLocaleManager: AppLocaleManager

    @Inject
    lateinit var trackDownloadManager: dagger.Lazy<com.lastwave.app.data.download.TrackDownloadManager>

    @Inject
    lateinit var musicPlayer: dagger.Lazy<com.lastwave.app.playback.MusicPlayer>

    @Inject
    lateinit var appUpdateManager: dagger.Lazy<com.lastwave.app.data.update.AppUpdateManager>

    @Inject
    lateinit var universalHistorySyncManager: dagger.Lazy<com.lastwave.app.data.scrobble.UniversalHistorySyncManager>

    @Inject
    lateinit var screenAudioRecognitionManager: dagger.Lazy<com.lastwave.app.data.recognition.ScreenAudioRecognitionManager>

    private val audioPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { isGranted ->
        if (isGranted) {
            lifecycleScope.launch(Dispatchers.IO) {
                runCatching { trackDownloadManager.get().restoreDownloadsAfterReinstall() }
            }
        }
    }

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        // Defer READ_MEDIA_AUDIO prompt until the user opens Local Songs / Downloads
        // so new users aren't hit with stacked system permission popups on first launch.
    }

    private val unlockTouchGuard = com.lastwave.app.ui.common.UnlockTouchGuard()
    @Volatile private var armUnlockTouchGuardOnResume = false
    private var screenWakeReceiverRegistered = false
    private val screenWakeReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    armUnlockTouchGuardOnResume = true
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    armUnlockTouchGuardOnResume = true
                    unlockTouchGuard.onWakeOrUnlock(android.os.SystemClock.elapsedRealtime())
                }
            }
        }
    }

    override fun attachBaseContext(newBase: Context) {
        // FragmentActivity gets no AppCompat locale backport, so pin the
        // selected locale here on every creation (all API levels).
        super.attachBaseContext(AppLocaleManager.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        StartupTrail.mark("activity.onCreate.start")
        // Must be called before super.onCreate() and before setContent().
        val splashScreen = runCatching { installSplashScreen() }
            .onFailure { android.util.Log.e(STARTUP_TAG, "Splash compatibility layer unavailable", it) }
            .getOrNull()
        super.onCreate(savedInstanceState)
        volumeControlStream = android.media.AudioManager.STREAM_MUSIC
        runCatching {
            val wakeFilter = android.content.IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            androidx.core.content.ContextCompat.registerReceiver(
                this,
                screenWakeReceiver,
                wakeFilter,
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            screenWakeReceiverRegistered = true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Adopt choices made via system Settings -> App languages so the
            // in-app picker shows the truth. The framework recreates us itself.
            lifecycleScope.launch {
                runCatching { appLocaleManager.syncFromSystemIfNeeded() }
            }
        } else {
            // No framework per-app locales here: recreate once per language
            // change so attachBaseContext re-wraps with the new locale.
            // drop(1) skips the initial emission — recreation never loops.
            lifecycleScope.launch {
                runCatching {
                    settingsPreferences.settings
                        .map { it.appLanguageTag }
                        .distinctUntilChanged()
                        .drop(1)
                        .collect { recreate() }
                }
            }
        }
        // Launch intents (play-from-search, shared/opened links, deep nav) must
        // only be consumed on the first creation. On rotation or config-change
        // recreation (savedInstanceState != null) re-running them would re-fire
        // playback or re-navigate; subsequent intents arrive via onNewIntent.
        if (savedInstanceState == null) {
            runCatching { lastFmAuthCallback.capture(intent) }
                .onFailure { android.util.Log.e(STARTUP_TAG, "Auth callback ignored during startup", it) }
            handlePlaybackIntent(intent)
            handleNavigationIntent(intent)
        }
        runCatching {
            splashScreen?.setOnExitAnimationListener { provider ->
                runCatching {
                    provider.view.animate()
                        .alpha(0f)
                        .scaleX(1.025f)
                        .scaleY(1.025f)
                        .setDuration(260L)
                        .setInterpolator(android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f))
                        .withEndAction { runCatching { provider.remove() } }
                        .start()
                }.onFailure {
                    android.util.Log.w(STARTUP_TAG, "Splash exit animation skipped", it)
                    runCatching { provider.remove() }
                }
            }
        }.onFailure { android.util.Log.w(STARTUP_TAG, "Splash exit listener unavailable", it) }
        runCatching {
            enableEdgeToEdge(
                statusBarStyle = androidx.activity.SystemBarStyle.auto(
                    android.graphics.Color.TRANSPARENT,
                    android.graphics.Color.TRANSPARENT,
                ),
                navigationBarStyle = androidx.activity.SystemBarStyle.auto(
                    android.graphics.Color.TRANSPARENT,
                    android.graphics.Color.TRANSPARENT,
                ),
            )
        }
        requestHighestSupportedRefreshRate()
        if (savedInstanceState == null) {
            val needsNotificationPermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED

            if (needsNotificationPermission) {
                runCatching { notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS) }
                    .onFailure {
                        android.util.Log.w(STARTUP_TAG, "Notification permission request skipped", it)
                        checkAndRequestAudioPermission()
                    }
            } else {
                checkAndRequestAudioPermission()
            }

            // Never trigger an unprompted Android installer/update ownership modal on cold app open;
            // update confirmation prompts only run when an actual staged update is ready for install.
        }

        setContent {
            val themeViewModel: ThemeViewModel = hiltViewModel()
            val themeState by themeViewModel.uiState.collectAsStateWithLifecycle()

            // Keep Android Recents / Overview task icon & header color synced with
            // the user's selected App Icon and accent color.
            androidx.compose.runtime.LaunchedEffect(
                themeState.appIcon,
                themeState.colorScheme.primary,
                themeState.colorScheme.onPrimary,
            ) {
                runCatching {
                    val primaryArgb = android.graphics.Color.argb(
                        (themeState.colorScheme.primary.alpha * 255f).toInt(),
                        (themeState.colorScheme.primary.red * 255f).toInt(),
                        (themeState.colorScheme.primary.green * 255f).toInt(),
                        (themeState.colorScheme.primary.blue * 255f).toInt(),
                    )
                    val onPrimaryArgb = android.graphics.Color.argb(
                        (themeState.colorScheme.onPrimary.alpha * 255f).toInt(),
                        (themeState.colorScheme.onPrimary.red * 255f).toInt(),
                        (themeState.colorScheme.onPrimary.green * 255f).toInt(),
                        (themeState.colorScheme.onPrimary.blue * 255f).toInt(),
                    )
                    val desc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        val shellIconId = runCatching {
                            val entryName = resources.getResourceEntryName(themeState.appIcon.mipmapRes)
                            com.lastwave.app.shell.OnyxShellBridge.resolveShellMipmapId(
                                this@MainShellActivity,
                                entryName,
                                themeState.appIcon.mipmapRes,
                            )
                        }.getOrDefault(themeState.appIcon.mipmapRes)
                        android.app.ActivityManager.TaskDescription.Builder()
                            .setLabel(getString(R.string.app_name))
                            .setIcon(shellIconId)
                            .setPrimaryColor(primaryArgb)
                            .build()
                    } else {
                        val iconBmp = com.lastwave.app.ui.common.renderOnyxLogoBitmap(
                            context = this@MainShellActivity,
                            appIcon = themeState.appIcon,
                            primaryArgb = primaryArgb,
                            onPrimaryArgb = onPrimaryArgb,
                            sizePx = 192,
                        )
                        @Suppress("DEPRECATION")
                        android.app.ActivityManager.TaskDescription(
                            getString(R.string.app_name),
                            iconBmp,
                            primaryArgb,
                        )
                    }
                    setTaskDescription(desc)
                }
            }

            LastWaveTheme(themeState = themeState) {
                val currentConfig = androidx.compose.ui.platform.LocalViewConfiguration.current
                val customViewConfig = androidx.compose.runtime.remember(currentConfig) {
                    object : androidx.compose.ui.platform.ViewConfiguration by currentConfig {
                        override val touchSlop: Float
                            get() = currentConfig.touchSlop * 1.5f
                        override val minimumTouchTargetSize: androidx.compose.ui.unit.DpSize
                            get() = androidx.compose.ui.unit.DpSize(48.dp, 48.dp)
                    }
                }
                androidx.compose.runtime.CompositionLocalProvider(
                    androidx.compose.ui.platform.LocalViewConfiguration provides customViewConfig
                ) {
                    val navController = rememberNavController()
                    val backStackEntry by navController.currentBackStackEntryAsState()
                    val currentRoute = backStackEntry?.destination?.route
                    androidx.compose.runtime.LaunchedEffect(currentRoute) {
                        currentRoute?.takeIf { it.isNotBlank() }?.let {
                            com.lastwave.app.diagnostics.FlightRecorder.setCurrentScreen(it)
                        }
                    }
                    val hasBottomNavigation = currentRoute == Screen.MainShell.route && !themeState.hideNavTabs
                    val isJamScreen = currentRoute == Screen.Jam.route || currentRoute?.startsWith("jam") == true

                    val isWebLoginScreen = currentRoute == Screen.SpotifyLogin.route ||
                        currentRoute == Screen.SpotifyTokenImport.route ||
                        currentRoute == Screen.YouTubeLogin.route

                    val artworkVm: ArtworkViewModel = hiltViewModel()
                    val artworkCellular by artworkVm.isCellular.collectAsStateWithLifecycle()

                    CompositionLocalProvider(
                        LocalArtworkViewModel provides artworkVm,
                        LocalArtworkCellular provides artworkCellular,
                    ) {
                        PlayerHost(
                            hasBottomNavigation = hasBottomNavigation,
                            material3NavigationEnabled = themeState.md3NavBar,
                            hideMiniPlayer = isJamScreen,
                            webContentScreen = isWebLoginScreen,
                        ) {
                            LastWaveNavHost(navController)
                        }
                        // Desktop-style in-app update dialog, shared by every screen.
                        com.lastwave.app.ui.update.AppUpdateDialogHost()
                        // Global screen-share recognition result popup when returning from notification.
                        com.lastwave.app.ui.recognition.GlobalScreenRecognitionSheetHost()
                    }
                }
            }
        }
        StartupTrail.mark("activity.content.set")
        // First drawn frame: if the process dies between content.set and
        // here, the killer lives in first composition (theme/backdrop/mini
        // player init). Past this point the UI is alive.
        runCatching {
            window.decorView.viewTreeObserver.addOnPreDrawListener(
                object : android.view.ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        runCatching {
                            window.decorView.viewTreeObserver.removeOnPreDrawListener(this)
                        }
                        StartupTrail.mark("activity.firstFrame")
                        return true
                    }
                },
            )
        }
    }

    override fun onResume() {
        super.onResume()
        val keyguardLocked = runCatching {
            (getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager)?.isKeyguardLocked == true
        }.getOrDefault(false)
        if (armUnlockTouchGuardOnResume || keyguardLocked) {
            unlockTouchGuard.onWakeOrUnlock(android.os.SystemClock.elapsedRealtime())
            armUnlockTouchGuardOnResume = false
        }
        requestHighestSupportedRefreshRate()
        runCatching { appUpdateManager.get().onAppForegrounded(this) }
    }

    /**
     * Buffered log records are written on a 200ms cadence, so anything logged
     * just before the app leaves the foreground would otherwise sit unwritten
     * until the next launch.
     */
    override fun onStop() {
        super.onStop()
        val screenOffOrLocked = runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            val km = getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
            (pm != null && !pm.isInteractive) || (km?.isKeyguardLocked == true)
        }.getOrDefault(false)
        if (screenOffOrLocked) {
            armUnlockTouchGuardOnResume = true
        }
        runCatching { musicPlayer.get().persistPlaybackSessionNow() }
        runCatching { appUpdateManager.get().onAppBackgrounded() }
        com.lastwave.app.diagnostics.AppLog.flush()
        com.lastwave.app.diagnostics.FlightRecorder.flush()
    }

    /**
     * Marks the session as ended on purpose, so the next launch does not report
     * a phantom "ended without a clean-shutdown marker".
     *
     * `isFinishing` excludes configuration changes, which destroy and recreate
     * this activity while the session is plainly still alive.
     */
    override fun onDestroy() {
        if (screenWakeReceiverRegistered) {
            runCatching { unregisterReceiver(screenWakeReceiver) }
            screenWakeReceiverRegistered = false
        }
        if (isFinishing) {
            com.lastwave.app.diagnostics.Diagnostics.markCleanShutdown(this)
        }
        super.onDestroy()
    }

    /**
     * Ask the window scheduler for the panel's fastest supported rate. This is
     * a preference, not a forced mode: Android can still lower it for battery,
     * thermals or a user's display setting, and 60 Hz panels remain at 60 Hz.
     */
    @Suppress("DEPRECATION")
    private fun requestHighestSupportedRefreshRate() {
        runCatching {
            val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                display ?: windowManager.defaultDisplay
            } else {
                windowManager.defaultDisplay
            }
            val currentMode = display.mode
            val matchingModes = display.supportedModes.filter {
                it.physicalWidth == currentMode.physicalWidth &&
                    it.physicalHeight == currentMode.physicalHeight
            }
            val highestMode = matchingModes.maxByOrNull { it.refreshRate } ?: currentMode
            val attributes = window.attributes
            var changed = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && attributes.preferredDisplayModeId != highestMode.modeId) {
                attributes.preferredDisplayModeId = highestMode.modeId
                changed = true
            }
            if (attributes.preferredRefreshRate != highestMode.refreshRate) {
                attributes.preferredRefreshRate = highestMode.refreshRate
                changed = true
            }
            if (changed) {
                window.attributes = attributes
            }
        }
    }

    private fun handlePlaybackIntent(intent: Intent?) {
        if (intent?.action == com.lastwave.app.data.recognition.ScreenAudioRecognitionService.ACTION_OPEN_RECOGNITION_RESULT) {
            val title = intent.getStringExtra(com.lastwave.app.data.recognition.ScreenAudioRecognitionService.EXTRA_SONG_TITLE).orEmpty()
            val artist = intent.getStringExtra(com.lastwave.app.data.recognition.ScreenAudioRecognitionService.EXTRA_SONG_ARTIST).orEmpty()
            val album = intent.getStringExtra(com.lastwave.app.data.recognition.ScreenAudioRecognitionService.EXTRA_SONG_ALBUM)
            val artwork = intent.getStringExtra(com.lastwave.app.data.recognition.ScreenAudioRecognitionService.EXTRA_SONG_ARTWORK)
            val shazamUrl = intent.getStringExtra(com.lastwave.app.data.recognition.ScreenAudioRecognitionService.EXTRA_SONG_SHAZAM_URL)
            val stopSharing = intent.getBooleanExtra(com.lastwave.app.data.recognition.ScreenAudioRecognitionService.EXTRA_STOP_SHARING, true)
            val song = if (title.isNotBlank()) {
                com.lastwave.app.data.recognition.RecognizedSong(
                    title = title,
                    artist = artist,
                    album = album,
                    coverUrl = artwork,
                    shazamUrl = shazamUrl,
                )
            } else {
                null
            }
            runCatching {
                screenAudioRecognitionManager.get().onNotificationTapped(
                    context = this,
                    song = song,
                    stopSharing = stopSharing,
                )
            }
            return
        }
        if (intent?.action == com.lastwave.app.data.recognition.ScreenAudioRecognitionService.ACTION_PLAY_RECOGNIZED_SONG) {
            runCatching { screenAudioRecognitionManager.get().stopCapturePreservingResult(this) }
            val title = intent.getStringExtra(com.lastwave.app.data.recognition.ScreenAudioRecognitionService.EXTRA_SONG_TITLE).orEmpty()
            val artist = intent.getStringExtra(com.lastwave.app.data.recognition.ScreenAudioRecognitionService.EXTRA_SONG_ARTIST).orEmpty()
            val album = intent.getStringExtra(com.lastwave.app.data.recognition.ScreenAudioRecognitionService.EXTRA_SONG_ALBUM)
            val artwork = intent.getStringExtra(com.lastwave.app.data.recognition.ScreenAudioRecognitionService.EXTRA_SONG_ARTWORK)
            if (title.isNotBlank()) {
                runCatching {
                    musicPlayer.get().play(
                        track = com.lastwave.app.playback.PlayableTrack(
                            title = title,
                            artist = artist,
                            album = album,
                            artworkUrl = artwork,
                        ),
                        sourceLabel = "Screen Audio",
                    )
                    com.lastwave.app.widget.wave.WaveWidgetNavigation.requestOpen()
                }
            }
            return
        }
        if (intent?.action == android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) {
            val playbackIntent = Intent(this, com.lastwave.app.playback.MusicPlaybackService::class.java)
                .setAction(intent.action)
            intent.extras?.let { playbackIntent.putExtras(it) }
            androidx.core.content.ContextCompat.startForegroundService(this, playbackIntent)
            return
        }
        val uri = intent?.data
        val scheme = uri?.scheme.orEmpty().lowercase()
        val host = uri?.host.orEmpty().lowercase()

        // 0. Incoming history export file (Spotify Extended History ZIP / Google Takeout ZIP/TGZ/HTML/JSON)
        //    or shared Google Drive link -> stream directly into UniversalHistorySyncManager!
        if (handleHistoryExportIntent(intent)) {
            return
        }

        val isSupportedMusicLink = intent?.action == Intent.ACTION_VIEW &&
            (scheme == "http" || scheme == "https") &&
            (host == "youtube.com" || host == "www.youtube.com" ||
                host == "m.youtube.com" || host == "music.youtube.com" || host == "youtu.be" ||
                host == "open.spotify.com" || host == "spotify.link")
        val isLocalAudioIntent = intent?.action == Intent.ACTION_VIEW &&
            (scheme == "content" || scheme == "file") &&
            uri != null
        val hasPlaybackTarget = isSupportedMusicLink || isLocalAudioIntent || intent?.action == Intent.ACTION_SEND
        if (hasPlaybackTarget) {
            runCatching { linkPlaybackResolver.get().handleIntent(intent) }
        }
    }

    @Suppress("DEPRECATION")
    private fun handleHistoryExportIntent(intent: Intent?): Boolean {
        if (intent == null) return false
        val action = intent.action
        val mime = intent.type.orEmpty().lowercase()
        val dataUri = intent.data

        // Shared or opened Google Drive link -> zero-download cloud streaming import
        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
        val driveCandidate = when {
            action == Intent.ACTION_VIEW && dataUri != null &&
                com.lastwave.app.data.scrobble.GoogleDriveStreamImporter.isGoogleDriveUrl(dataUri.toString()) -> dataUri.toString()
            action == Intent.ACTION_SEND && !sharedText.isNullOrBlank() &&
                com.lastwave.app.data.scrobble.GoogleDriveStreamImporter.isGoogleDriveUrl(sharedText) -> {
                Regex("""https?://[^\s]+""").find(sharedText)?.value ?: sharedText
            }
            else -> null
        }
        if (!driveCandidate.isNullOrBlank()) {
            universalHistorySyncManager.get().importFromGoogleDriveLink(driveCandidate)
            android.widget.Toast.makeText(this, "Streaming history from Google Drive…", android.widget.Toast.LENGTH_LONG).show()
            return true
        }

        // Shared archive/JSON/HTML/CSV via ACTION_SEND_MULTIPLE or ACTION_SEND EXTRA_STREAM
        val candidateUris: List<android.net.Uri> = when {
            action == Intent.ACTION_SEND_MULTIPLE -> {
                val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, android.net.Uri::class.java)
                } else {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                list.orEmpty()
            }
            action == Intent.ACTION_SEND -> {
                val single = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, android.net.Uri::class.java)
                } else {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                listOfNotNull(single)
            }
            action == Intent.ACTION_VIEW && (dataUri?.scheme == "content" || dataUri?.scheme == "file") -> {
                listOfNotNull(dataUri)
            }
            else -> emptyList()
        }
        if (candidateUris.isEmpty()) return false

        val isAudioMime = mime.startsWith("audio/") || mime.contains("ogg") || mime.contains("flac")
        val exportUris = candidateUris.filter { streamUri ->
            val pathLower = streamUri.toString().lowercase()
            !isAudioMime && (
                mime.contains("zip") ||
                    mime.contains("gzip") ||
                    mime.contains("json") ||
                    mime.contains("csv") ||
                    mime.contains("html") ||
                    mime == "application/octet-stream" ||
                    mime == "*/*" ||
                    pathLower.endsWith(".zip") ||
                    pathLower.endsWith(".tgz") ||
                    pathLower.endsWith(".tar.gz") ||
                    pathLower.endsWith(".gz") ||
                    pathLower.endsWith(".json") ||
                    pathLower.endsWith(".jsonl") ||
                    pathLower.endsWith(".csv") ||
                    pathLower.endsWith(".html")
                )
        }
        if (exportUris.isEmpty()) return false

        if (exportUris.size == 1) {
            val single = exportUris.first()
            universalHistorySyncManager.get().importFromUri(single, single.lastPathSegment)
            android.widget.Toast.makeText(this, "Importing listening history export…", android.widget.Toast.LENGTH_LONG).show()
        } else {
            universalHistorySyncManager.get().importFromUris(exportUris)
            android.widget.Toast.makeText(this, "Importing ${exportUris.size} listening history files…", android.widget.Toast.LENGTH_LONG).show()
        }
        return true
    }

    private fun handleNavigationIntent(intent: Intent?) {
        if (intent == null) return
        if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return
        if (intent.getStringExtra("widget_navigation") == "search") {
            runCatching { appRouteNavigator.get().navigateTo(Screen.Search.createRoute()) }
            return
        }
        if (intent.action == com.lastwave.app.widget.wave.WaveWidgetNavigation.ACTION_OPEN_NOW_PLAYING ||
            intent.getBooleanExtra("open_player", false)
        ) {
            com.lastwave.app.widget.wave.WaveWidgetNavigation.requestOpen()
            return
        }
        val uri = intent.data
        val isFriendDeepLink = (uri?.scheme == "onyxmusic" || uri?.scheme == "lastwave") &&
            (uri.host == "friend" || uri.host == "friends")
        if (isFriendDeepLink && uri != null) {
            runCatching { onyxFriendsStore.get().setPendingInviteFromUri(uri) }
            runCatching { appRouteNavigator.get().navigateTo(Screen.Friends.route) }
            return
        }
        val isJamDeepLink = ((uri?.scheme == "onyxmusic" || uri?.scheme == "lastwave") && (uri.host == "jam" || uri.host == "sync")) ||
            ((uri?.scheme == "https" || uri?.scheme == "http") && (uri?.host == "jam.clashgram.org" || uri?.host == "jam.clashprojects.qd.je"))
        if (isJamDeepLink) {
            val code = uri?.getQueryParameter("code")
            runCatching { appRouteNavigator.get().navigateTo(Screen.Jam.createRoute(code)) }
            return
        }
        val isDownloadsTarget = intent.action == com.lastwave.app.data.download.TrackDownloadManager.ACTION_VIEW_DOWNLOADS ||
            intent.getStringExtra(com.lastwave.app.data.download.TrackDownloadManager.EXTRA_NAVIGATE_TO) == Screen.Downloads.route
        if (isDownloadsTarget) {
            runCatching { appRouteNavigator.get().navigateTo(Screen.Downloads.route) }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        runCatching { lastFmAuthCallback.capture(intent) }
        handlePlaybackIntent(intent)
        handleNavigationIntent(intent)
    }

    private fun checkAndRequestAudioPermission() {
        if (hasPromptedAudioThisSession) return
        hasPromptedAudioThisSession = true

        if (com.lastwave.app.data.download.TrackDownloadManager.isDownloadsScanned(this)) return

        val requiredPermission = com.lastwave.app.data.download.TrackDownloadManager.getRequiredAudioPermission()
        if (checkSelfPermission(requiredPermission) == PackageManager.PERMISSION_GRANTED) {
            lifecycleScope.launch(Dispatchers.IO) {
                runCatching { trackDownloadManager.get().restoreDownloadsAfterReinstall() }
            }
            return
        }

        runCatching {
            audioPermissionLauncher.launch(requiredPermission)
        }.onFailure {
            android.util.Log.w(STARTUP_TAG, "Audio permission request skipped", it)
        }
    }

    private var gestureDownX = 0f
    private var gestureDownY = 0f
    private var gestureDownTimeMs = 0L
    private var gestureDownTarget = ""

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (unlockTouchGuard.shouldConsumeTouch(ev.actionMasked, android.os.SystemClock.elapsedRealtime())) {
            return true
        }
        if (com.lastwave.app.diagnostics.LogConfig.isFlightRecorderEnabled()) {
            runCatching {
                val density = resources.displayMetrics.density.coerceAtLeast(1f)
                when (ev.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        gestureDownX = ev.rawX
                        gestureDownY = ev.rawY
                        gestureDownTimeMs = android.os.SystemClock.elapsedRealtime()
                        gestureDownTarget = resolveTouchTargetLabel(ev.rawX, ev.rawY)
                    }
                    android.view.MotionEvent.ACTION_UP -> {
                        val dxPx = ev.rawX - gestureDownX
                        val dyPx = ev.rawY - gestureDownY
                        val distPx = kotlin.math.hypot(dxPx.toDouble(), dyPx.toDouble())
                        val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
                        val durMs = (android.os.SystemClock.elapsedRealtime() - gestureDownTimeMs).coerceAtLeast(0L)
                        val xDp = (ev.rawX / density).toInt()
                        val yDp = (ev.rawY / density).toInt()
                        if (distPx < slop) {
                            com.lastwave.app.diagnostics.FlightRecorder.recordTap(
                                xDp = xDp,
                                yDp = yDp,
                                target = gestureDownTarget,
                                durationMs = durMs,
                            )
                        } else {
                            val dir = if (kotlin.math.abs(dxPx) > kotlin.math.abs(dyPx)) {
                                if (dxPx > 0f) "right" else "left"
                            } else {
                                if (dyPx > 0f) "down" else "up"
                            }
                            com.lastwave.app.diagnostics.FlightRecorder.recordSwipe(
                                direction = dir,
                                startXDp = (gestureDownX / density).toInt(),
                                startYDp = (gestureDownY / density).toInt(),
                                dxDp = (dxPx / density).toInt(),
                                dyDp = (dyPx / density).toInt(),
                                durationMs = durMs,
                                target = gestureDownTarget,
                            )
                        }
                    }
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun resolveTouchTargetLabel(rawX: Float, rawY: Float): String {
        val decor = window?.decorView ?: return ""
        val hit = findDeepestTouchedView(decor, rawX, rawY) ?: return ""
        val cd = hit.contentDescription?.toString()?.trim().orEmpty()
        if (cd.isNotBlank()) return cd.take(80)
        if (hit is android.widget.TextView) {
            val txt = hit.text?.toString()?.trim().orEmpty()
            if (txt.isNotBlank()) return txt.take(80)
        }
        val idName = if (hit.id != android.view.View.NO_ID) {
            runCatching { resources.getResourceEntryName(hit.id) }.getOrNull()
        } else {
            null
        }
        return idName ?: hit.javaClass.simpleName
    }

    private fun findDeepestTouchedView(view: android.view.View, rawX: Float, rawY: Float): android.view.View? {
        if (view.visibility != android.view.View.VISIBLE) return null
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        val inside = rawX >= loc[0] && rawX <= loc[0] + view.width &&
            rawY >= loc[1] && rawY <= loc[1] + view.height
        if (!inside) return null
        if (view is android.view.ViewGroup) {
            for (i in view.childCount - 1 downTo 0) {
                val child = findDeepestTouchedView(view.getChildAt(i), rawX, rawY)
                if (child != null) return child
            }
        }
        return view
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.action == android.view.KeyEvent.ACTION_DOWN) {
            if (com.lastwave.app.diagnostics.LogConfig.isFlightRecorderEnabled()) {
                com.lastwave.app.diagnostics.FlightRecorder.recordKey(
                    keyName = android.view.KeyEvent.keyCodeToString(event.keyCode),
                    actionName = "key_down",
                )
            }
            val player = runCatching { musicPlayer.get() }.getOrNull()
            if (player != null && player.state.value.isCasting) {
                when (event.keyCode) {
                    android.view.KeyEvent.KEYCODE_VOLUME_UP -> {
                        val current = player.state.value.appVolume
                        player.setAppVolume((current + 0.05f).coerceIn(0f, 1f))
                        return true
                    }
                    android.view.KeyEvent.KEYCODE_VOLUME_DOWN -> {
                        val current = player.state.value.appVolume
                        player.setAppVolume((current - 0.05f).coerceIn(0f, 1f))
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private companion object {
        const val STARTUP_TAG = "LastWaveStartup"
        @Volatile
        var hasPromptedAudioThisSession = false
    }
}

/** Legacy alias class retained for backwards compatibility with any explicit intents. */
@AndroidEntryPoint
class MainActivity : MainShellActivity()
