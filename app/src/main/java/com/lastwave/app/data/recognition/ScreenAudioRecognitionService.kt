package com.lastwave.app.data.recognition

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaMetadata
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.lastwave.app.MainShellActivity
import com.lastwave.app.R
import com.lastwave.app.data.scrobble.OnyxNotificationScrobblerService
import dagger.hilt.android.AndroidEntryPoint
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground MediaProjection service that captures internal device playback audio
 * (e.g., TikTok, Instagram Reels, YouTube Shorts, browser videos) even when sound
 * is routed exclusively to Bluetooth headphones or muted on speakers.
 *
 * Uses Android 10+ [AudioPlaybackCaptureConfiguration] excluding Onyx's own UID,
 * progressive Shazam fingerprinting via [AudioSignature.toConditionedDigitalDataUri],
 * and active external [MediaSessionManager] fallback if an app sets ALLOW_CAPTURE_BY_NONE.
 */
@AndroidEntryPoint
class ScreenAudioRecognitionService : Service() {

    @Inject lateinit var recognitionClient: RecognitionClient
    @Inject lateinit var manager: ScreenAudioRecognitionManager

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var mediaProjection: MediaProjection? = null
    private var captureJob: Job? = null
    private var autoStopJob: Job? = null
    private var projectionCallback: MediaProjection.Callback? = null
    @Volatile private var lastFoundSong: RecognizedSong? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                val preserveResult = intent.getBooleanExtra(EXTRA_PRESERVE_RESULT, false)
                val cancelResultNotif = intent.getBooleanExtra(EXTRA_CANCEL_RESULT_NOTIFICATION, true)
                stopAndRelease(preserveResult = preserveResult, cancelResultNotification = cancelResultNotif)
                return START_NOT_STICKY
            }
            ACTION_DETECT_AGAIN -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && mediaProjection != null) {
                    lastFoundSong = null
                    cancelResultNotification()
                    scheduleAutoStop(AUTO_STOP_MS)
                    startDetectionPass()
                } else {
                    stopAndRelease(preserveResult = false, cancelResultNotification = true)
                }
                return START_NOT_STICKY
            }
            ACTION_START -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    manager.updateState(ScreenRecognitionState.Failed("Requires Android 10 or newer."))
                    stopSelf()
                    return START_NOT_STICKY
                }
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (resultData == null) {
                    manager.updateState(ScreenRecognitionState.Failed("Screen audio permission was cancelled."))
                    stopSelf()
                    return START_NOT_STICKY
                }

                lastFoundSong = null
                cancelResultNotification()

                // Android 14-17 requirement:
                // 1) MUST enter foreground with MEDIA_PROJECTION BEFORE getMediaProjection().
                // 2) MUST ALSO include FOREGROUND_SERVICE_TYPE_MICROPHONE when RECORD_AUDIO is
                //    granted; otherwise Android 14+ silently zeros AudioRecord frames the moment
                //    the user switches out of Onyx to TikTok/YouTube/Reels!
                val hasRecordAudio = ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.RECORD_AUDIO,
                ) == PackageManager.PERMISSION_GRANTED
                val preferredFgsType = when {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasRecordAudio ->
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    else -> 0
                }
                val initialNotification = buildOngoingNotification(
                    title = "Listening for screen audio…",
                    text = "Still searching · Auto-stops in 30s · Tap to return to Onyx",
                    foundSong = null,
                    stopOnTap = true,
                )
                val fgStarted = runCatching {
                    ServiceCompat.startForeground(
                        this,
                        ONGOING_NOTIFICATION_ID,
                        initialNotification,
                        preferredFgsType,
                    )
                    true
                }.recoverCatching { firstErr ->
                    Log.w(TAG, "Combined FGS type ($preferredFgsType) rejected; retrying mediaProjection-only", firstErr)
                    ServiceCompat.startForeground(
                        this,
                        ONGOING_NOTIFICATION_ID,
                        initialNotification,
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                        } else {
                            0
                        },
                    )
                    true
                }.getOrDefault(false)
                if (!fgStarted) {
                    manager.updateState(ScreenRecognitionState.Failed("Couldn't start screen audio foreground service."))
                    stopSelf()
                    return START_NOT_STICKY
                }

                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
                val projection = runCatching { mpm?.getMediaProjection(resultCode, resultData) }.getOrNull()
                if (projection == null) {
                    manager.updateState(ScreenRecognitionState.Failed("Couldn't initialize screen audio capture."))
                    stopAndRelease(preserveResult = false, cancelResultNotification = true)
                    return START_NOT_STICKY
                }

                releaseProjectionOnly()
                val cb = object : MediaProjection.Callback() {
                    override fun onStop() {
                        Log.i(TAG, "MediaProjection stopped by system")
                        stopAndRelease(preserveResult = lastFoundSong != null, cancelResultNotification = false)
                    }
                }
                projection.registerCallback(cb, Handler(Looper.getMainLooper()))
                projectionCallback = cb
                mediaProjection = projection
                manager.setServiceRunning(true)
                scheduleAutoStop(AUTO_STOP_MS)
                startDetectionPass()
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    /**
     * Hard auto-stop safety timer so screen sharing never runs forever in the background.
     * Automatically releases MediaProjection after [delayMs] (30s) while keeping any found
     * result notification tappable so the user can still open Onyx to inspect it.
     */
    private fun scheduleAutoStop(delayMs: Long) {
        autoStopJob?.cancel()
        autoStopJob = serviceScope.launch {
            delay(delayMs)
            Log.i(TAG, "Auto-stopping screen audio recognition after ${delayMs}ms")
            val found = lastFoundSong
            if (found != null) {
                stopAndRelease(preserveResult = true, cancelResultNotification = false)
            } else {
                val cur = manager.state.value
                if (cur !is ScreenRecognitionState.Found && cur !is ScreenRecognitionState.Failed) {
                    manager.updateState(
                        ScreenRecognitionState.Failed("Stopped screen sharing automatically after 30 seconds."),
                    )
                }
                stopAndRelease(preserveResult = true, cancelResultNotification = false)
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun startDetectionPass() {
        val projection = mediaProjection ?: return
        captureJob?.cancel()
        captureJob = serviceScope.launch {
            try {
                if (ContextCompat.checkSelfPermission(
                        this@ScreenAudioRecognitionService,
                        Manifest.permission.RECORD_AUDIO,
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    manager.updateState(ScreenRecognitionState.Failed("Microphone permission is required by Android for internal audio capture."))
                    stopAndRelease(preserveResult = true, cancelResultNotification = true)
                    return@launch
                }
                manager.updateState(ScreenRecognitionState.WaitingForAudio("Listening for screen / Bluetooth audio…"))
                updateOngoingNotification(
                    title = "Listening for screen audio…",
                    text = "Still searching · Play your video or song (auto-stops in 30s)",
                    foundSong = null,
                    stopOnTap = true,
                )

                val outcome = runInternalAudioCapture(projection)
                when (outcome) {
                    is CaptureOutcome.Matched -> {
                        lastFoundSong = outcome.song
                        manager.updateState(ScreenRecognitionState.Found(outcome.song))
                        postFoundNotification(outcome.song)
                        updateOngoingNotification(
                            title = "Found: ${outcome.song.title}",
                            text = "${outcome.song.artist} · Tap to view & stop screen sharing",
                            foundSong = outcome.song,
                            stopOnTap = true,
                        )
                    }
                    is CaptureOutcome.NoAudioOrBlocked -> {
                        // Try active external MediaSession metadata fallback (handles DRM apps that set ALLOW_CAPTURE_BY_NONE)
                        val sessionFallback = queryActiveExternalMediaSession()
                        if (sessionFallback != null) {
                            lastFoundSong = sessionFallback
                            manager.updateState(ScreenRecognitionState.Found(sessionFallback))
                            postFoundNotification(sessionFallback)
                            updateOngoingNotification(
                                title = "Found: ${sessionFallback.title}",
                                text = "${sessionFallback.artist} · Tap to view & stop screen sharing",
                                foundSong = sessionFallback,
                                stopOnTap = true,
                            )
                        } else {
                            val msg = "No capturable audio detected. Some DRM apps block screen audio capture; try tapping Detect Again while the video plays."
                            manager.updateState(ScreenRecognitionState.Failed(msg))
                            updateOngoingNotification(
                                title = "No song matched yet",
                                text = "Tap to return to Onyx · Auto-stops shortly",
                                foundSong = null,
                                stopOnTap = true,
                            )
                        }
                    }
                    is CaptureOutcome.Failed -> {
                        manager.updateState(ScreenRecognitionState.Failed(outcome.reason))
                        updateOngoingNotification(
                            title = "Couldn't match song",
                            text = "Tap to return to Onyx or Detect Again",
                            foundSong = null,
                            stopOnTap = true,
                        )
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                Log.w(TAG, "Screen audio recognition error", e)
                manager.updateState(ScreenRecognitionState.Failed(e.message ?: "Screen audio capture error"))
                stopAndRelease(preserveResult = true, cancelResultNotification = false)
            }
        }
    }

    private sealed interface CaptureOutcome {
        data class Matched(val song: RecognizedSong) : CaptureOutcome
        data object NoAudioOrBlocked : CaptureOutcome
        data class Failed(val reason: String) : CaptureOutcome
    }

    private data class CaptureFormat(
        val sampleRate: Int,
        val channelCount: Int,
    ) {
        val channelMask: Int
            get() = if (channelCount == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    @SuppressLint("MissingPermission")
    private suspend fun runInternalAudioCapture(projection: MediaProjection): CaptureOutcome = coroutineScope {
        // Pre-warm DNS + TLS socket to Shazam while waiting for/recording the first 1.6s of audio.
        recognitionClient.warmConnection()

        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .excludeUid(Process.myUid())
            .build()

        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val initialOpened = openCaptureRecordFrom(config, startIndex = 0)
            ?: return@coroutineScope CaptureOutcome.Failed("Device could not open internal audio capture.")

        val sessionUuid = UUID.randomUUID().toString()
        val ringBuffer = ShortArray(MAX_CAPTURE_SAMPLES)
        var filled = 0
        var maxPeakSeen = 0
        var nextProbeIdx = 0
        var earliestRetryAtSamples = 0
        var audioStarted = false
        val matched = AtomicBoolean(false)
        val outcomeChannel = Channel<CaptureOutcome>(capacity = Channel.UNLIMITED)
        val probeJobs = ArrayList<Job>(PROBE_CHECKPOINTS_MS.size + 1)
        var lastError: Throwable? = null

        val readerJob = launch(Dispatchers.IO) {
            var currentRecord = initialOpened.first
            var currentFormat = initialOpened.second
            var currentFormatIdx = initialOpened.third
            var readBuf = ShortArray(if (currentFormat.channelCount == 2) 4096 else 2048)
            val waitDeadlineMs = System.currentTimeMillis() + WAIT_FOR_AUDIO_MS
            var musicActiveSilentSinceMs = 0L
            try {
                Log.i(TAG, "Opened screen audio capture: ${currentFormat.sampleRate}Hz ${currentFormat.channelCount}ch")
                currentRecord.startRecording()
                if (currentRecord.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    outcomeChannel.trySend(CaptureOutcome.Failed("Internal audio recorder did not start."))
                    return@launch
                }
                while (isActive && !matched.get() && filled < MAX_CAPTURE_SAMPLES) {
                    val count = currentRecord.read(readBuf, 0, readBuf.size, AudioRecord.READ_NON_BLOCKING)
                    if (count < 0) {
                        Log.w(TAG, "AudioRecord.read failed ($count) on ${currentFormat.sampleRate}Hz ${currentFormat.channelCount}ch")
                        break
                    }
                    if (count == 0) {
                        val now = System.currentTimeMillis()
                        if (!audioStarted && now > waitDeadlineMs) break
                        delay(15L)
                        continue
                    }
                    val monoRaw = if (currentFormat.channelCount == 2) {
                        PcmResampler.stereoToMono(readBuf, count)
                    } else {
                        readBuf.copyOf(count)
                    }
                    if (monoRaw.isEmpty()) continue
                    val chunk16k = if (currentFormat.sampleRate != AudioSignature.SAMPLE_RATE) {
                        PcmResampler.resample(monoRaw, currentFormat.sampleRate, AudioSignature.SAMPLE_RATE)
                    } else {
                        monoRaw
                    }
                    var chunkPeak = 0
                    for (sample in chunk16k) {
                        val a = abs(sample.toInt())
                        if (a > chunkPeak) chunkPeak = a
                    }
                    if (chunkPeak > maxPeakSeen) maxPeakSeen = chunkPeak
                    val level = (chunkPeak / 12_000f).coerceIn(0f, 1f)

                    if (!audioStarted) {
                        if (chunkPeak < DIGITAL_PEAK_FLOOR) {
                            val now = System.currentTimeMillis()
                            if (now > waitDeadlineMs) break
                            // If system audio IS actively playing yet this HAL format is producing
                            // pure zeros for > 2.2s, cycle to the next mixer format (e.g. 48k stereo -> 44.1k stereo -> 48k mono).
                            val systemPlaying = runCatching { audioManager?.isMusicActive == true }.getOrDefault(false)
                            if (systemPlaying) {
                                if (musicActiveSilentSinceMs == 0L) {
                                    musicActiveSilentSinceMs = now
                                } else if (now - musicActiveSilentSinceMs >= FORMAT_SILENCE_FALLBACK_MS) {
                                    musicActiveSilentSinceMs = 0L
                                    val nextCandidate = openCaptureRecordFrom(config, startIndex = currentFormatIdx + 1)
                                    if (nextCandidate != null) {
                                        Log.i(
                                            TAG,
                                            "Format ${currentFormat.sampleRate}Hz/${currentFormat.channelCount}ch returned silence while music active -> switching to ${nextCandidate.second.sampleRate}Hz/${nextCandidate.second.channelCount}ch",
                                        )
                                        runCatching { currentRecord.stop() }
                                        runCatching { currentRecord.release() }
                                        currentRecord = nextCandidate.first
                                        currentFormat = nextCandidate.second
                                        currentFormatIdx = nextCandidate.third
                                        readBuf = ShortArray(if (currentFormat.channelCount == 2) 4096 else 2048)
                                        currentRecord.startRecording()
                                        if (currentRecord.recordingState != AudioRecord.RECORDSTATE_RECORDING) break
                                    } else {
                                        // Exhausted all formats while system audio is active: app likely set
                                        // ALLOW_CAPTURE_BY_NONE — bail quickly to MediaSession metadata fallback!
                                        Log.i(TAG, "All AudioPlaybackCapture formats returned silence while music active; falling back to MediaSession")
                                        break
                                    }
                                }
                            } else {
                                musicActiveSilentSinceMs = 0L
                            }
                            continue
                        }
                        audioStarted = true
                        Log.i(TAG, "Screen audio detected (peak=$chunkPeak on ${currentFormat.sampleRate}Hz/${currentFormat.channelCount}ch)")
                        updateOngoingNotification(
                            title = "Searching for song…",
                            text = "Analyzing screen audio · Tap to return to Onyx",
                            foundSong = null,
                            stopOnTap = true,
                        )
                    }

                    val copyLen = minOf(chunk16k.size, MAX_CAPTURE_SAMPLES - filled)
                    if (copyLen > 0) {
                        System.arraycopy(chunk16k, 0, ringBuffer, filled, copyLen)
                        filled += copyLen
                    }
                    val elapsedSec = filled.toFloat() / AudioSignature.SAMPLE_RATE
                    manager.updateState(ScreenRecognitionState.Listening(elapsedSec, level))

                    val targetMs = PROBE_CHECKPOINTS_MS.getOrNull(nextProbeIdx) ?: continue
                    val targetSamples = (targetMs * AudioSignature.SAMPLE_RATE / 1000L).toInt()
                    if (filled >= targetSamples && filled >= earliestRetryAtSamples) {
                        nextProbeIdx++
                        val snapshot = ringBuffer.copyOf(filled)
                        val sampleMs = snapshot.size * 1000L / AudioSignature.SAMPLE_RATE
                        probeJobs += launch(Dispatchers.Default) {
                            if (matched.get()) return@launch
                            try {
                                val sigUri = AudioSignature.toConditionedDigitalDataUri(snapshot)
                                val probe = recognitionClient.recognizeProbe(sigUri, sampleMs, sessionUuid)
                                val song = probe.song
                                if (song != null && matched.compareAndSet(false, true)) {
                                    outcomeChannel.trySend(CaptureOutcome.Matched(song))
                                } else if (probe.retryMs != null && probe.retryMs > 0L) {
                                    val cappedRetryMs = probe.retryMs.coerceAtMost(MAX_RETRY_DELAY_MS)
                                    val extra = (cappedRetryMs * AudioSignature.SAMPLE_RATE / 1000L).toInt()
                                    earliestRetryAtSamples = maxOf(earliestRetryAtSamples, snapshot.size + extra)
                                }
                            } catch (c: CancellationException) {
                                throw c
                            } catch (err: Throwable) {
                                lastError = err
                            }
                        }
                    }
                }
            } finally {
                runCatching { currentRecord.stop() }
                runCatching { currentRecord.release() }
            }
        }

        val watcher = launch {
            readerJob.join()
            if (!matched.get() && audioStarted && filled >= (AudioSignature.SAMPLE_RATE * 1.5).toInt()) {
                manager.updateState(ScreenRecognitionState.Identifying("Checking full screen audio clip…"))
                updateOngoingNotification(
                    title = "Searching for song…",
                    text = "Still searching · Checking full audio clip…",
                    foundSong = null,
                    stopOnTap = true,
                )
                val finalSnap = ringBuffer.copyOf(filled)
                val finalMs = finalSnap.size * 1000L / AudioSignature.SAMPLE_RATE
                val finalJob = launch(Dispatchers.Default) {
                    try {
                        val sigUri = AudioSignature.toConditionedDigitalDataUri(finalSnap)
                        val probe = recognitionClient.recognizeProbe(sigUri, finalMs, sessionUuid)
                        val song = probe.song
                        if (song != null && matched.compareAndSet(false, true)) {
                            outcomeChannel.trySend(CaptureOutcome.Matched(song))
                        }
                    } catch (c: CancellationException) {
                        throw c
                    } catch (err: Throwable) {
                        lastError = err
                    }
                }
                probeJobs += finalJob
            }
            probeJobs.forEach { it.join() }
            if (!matched.get()) {
                val failure = when {
                    !audioStarted || maxPeakSeen < DIGITAL_PEAK_FLOOR -> CaptureOutcome.NoAudioOrBlocked
                    lastError is RecognitionFailure.RateLimited -> CaptureOutcome.Failed("Too many requests. Wait a moment and tap Detect Again.")
                    lastError is RecognitionFailure.Network -> CaptureOutcome.Failed("Network error while matching screen audio.")
                    else -> CaptureOutcome.Failed("Couldn't identify that song. Tap Detect Again while music is playing.")
                }
                outcomeChannel.trySend(failure)
            }
        }

        val result = outcomeChannel.receive()
        readerJob.cancel()
        watcher.cancel()
        probeJobs.forEach { it.cancel() }
        outcomeChannel.close()
        result
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    @SuppressLint("MissingPermission")
    private fun openCaptureRecordFrom(
        config: AudioPlaybackCaptureConfiguration,
        startIndex: Int,
    ): Triple<AudioRecord, CaptureFormat, Int>? {
        for (idx in startIndex until CAPTURE_FORMATS.size) {
            val candidate = CAPTURE_FORMATS[idx]
            val minBuf = AudioRecord.getMinBufferSize(
                candidate.sampleRate,
                candidate.channelMask,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) continue
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(candidate.sampleRate)
                .setChannelMask(candidate.channelMask)
                .build()
            val bytesPerSec = candidate.sampleRate * candidate.channelCount * 2
            val record = runCatching {
                AudioRecord.Builder()
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(maxOf(minBuf * 2, bytesPerSec / 4))
                    .setAudioPlaybackCaptureConfig(config)
                    .build()
            }.getOrNull()
            if (record != null && record.state == AudioRecord.STATE_INITIALIZED) {
                return Triple(record, candidate, idx)
            }
            runCatching { record?.release() }
        }
        return null
    }

    private fun queryActiveExternalMediaSession(): RecognizedSong? {
        if (!OnyxNotificationScrobblerService.isNotificationAccessGranted(this)) return null
        return runCatching {
            val msm = getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager ?: return null
            val component = ComponentName(this, OnyxNotificationScrobblerService::class.java)
            val controllers = msm.getActiveSessions(component)
            for (controller in controllers) {
                if (controller.packageName == packageName) continue
                val pb = controller.playbackState?.state
                if (pb != PlaybackState.STATE_PLAYING && pb != PlaybackState.STATE_BUFFERING) continue
                val meta = controller.metadata ?: continue
                val title = meta.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty()
                val artist = (meta.getString(MediaMetadata.METADATA_KEY_ARTIST)
                    ?: meta.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST))?.trim().orEmpty()
                if (title.isNotBlank() && artist.isNotBlank()) {
                    return RecognizedSong(
                        title = title,
                        artist = artist,
                        album = meta.getString(MediaMetadata.METADATA_KEY_ALBUM)?.trim(),
                        coverUrl = meta.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)
                            ?: meta.getString(MediaMetadata.METADATA_KEY_ART_URI),
                        shazamUrl = null,
                    )
                }
            }
            null
        }.getOrNull()
    }

    private fun ensureNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ONGOING,
                "Screen Audio Recognition",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Active while Onyx identifies music playing on your screen or Bluetooth"
                setShowBadge(false)
            },
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_RESULT,
                "Recognized Songs",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "Shows songs identified from screen & Bluetooth audio"
            },
        )
    }

    private fun buildOpenResultIntent(
        song: RecognizedSong?,
        stopSharing: Boolean,
    ): Intent = Intent(this, MainShellActivity::class.java).apply {
        action = ACTION_OPEN_RECOGNITION_RESULT
        putExtra(EXTRA_STOP_SHARING, stopSharing)
        if (song != null) {
            putExtra(EXTRA_SONG_TITLE, song.title)
            putExtra(EXTRA_SONG_ARTIST, song.artist)
            putExtra(EXTRA_SONG_ALBUM, song.album)
            putExtra(EXTRA_SONG_ARTWORK, song.coverUrl)
            putExtra(EXTRA_SONG_SHAZAM_URL, song.shazamUrl)
        }
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }

    private fun buildOngoingNotification(
        title: String,
        text: String,
        foundSong: RecognizedSong? = lastFoundSong,
        stopOnTap: Boolean = true,
    ): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            10,
            buildOpenResultIntent(song = foundSong, stopSharing = stopOnTap),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val detectAgainIntent = PendingIntent.getService(
            this,
            11,
            Intent(this, ScreenAudioRecognitionService::class.java).setAction(ACTION_DETECT_AGAIN),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            12,
            Intent(this, ScreenAudioRecognitionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ONGOING)
            .setSmallIcon(R.drawable.ic_lastwave_logo_mono)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent)
            .addAction(0, "Detect Again", detectAgainIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    private fun updateOngoingNotification(
        title: String,
        text: String,
        foundSong: RecognizedSong? = lastFoundSong,
        stopOnTap: Boolean = true,
    ) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching {
            nm.notify(
                ONGOING_NOTIFICATION_ID,
                buildOngoingNotification(title, text, foundSong = foundSong, stopOnTap = stopOnTap),
            )
        }
    }

    private fun postFoundNotification(song: RecognizedSong) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val openResultPending = PendingIntent.getActivity(
            this,
            20,
            buildOpenResultIntent(song = song, stopSharing = true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val playIntent = Intent(this, MainShellActivity::class.java).apply {
            action = ACTION_PLAY_RECOGNIZED_SONG
            putExtra(EXTRA_SONG_TITLE, song.title)
            putExtra(EXTRA_SONG_ARTIST, song.artist)
            putExtra(EXTRA_SONG_ALBUM, song.album)
            putExtra(EXTRA_SONG_ARTWORK, song.coverUrl)
            putExtra(EXTRA_SONG_SHAZAM_URL, song.shazamUrl)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val playPending = PendingIntent.getActivity(
            this,
            22,
            playIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopPending = PendingIntent.getService(
            this,
            23,
            Intent(this, ScreenAudioRecognitionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val subtitle = buildString {
            append(song.artist)
            song.album?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
        }
        val notification = NotificationCompat.Builder(this, CHANNEL_RESULT)
            .setSmallIcon(R.drawable.ic_lastwave_logo_mono)
            .setContentTitle("Found: ${song.title}")
            .setContentText(subtitle.ifBlank { "Tap to view in Onyx & stop sharing" })
            .setSubText("Tap to view & stop screen sharing")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openResultPending)
            .addAction(0, "View in Onyx", openResultPending)
            .addAction(0, "Play Now", playPending)
            .addAction(0, "Stop", stopPending)
            .build()
        runCatching { nm.notify(RESULT_NOTIFICATION_ID, notification) }
    }

    private fun cancelResultNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { nm.cancel(RESULT_NOTIFICATION_ID) }
    }

    private fun releaseProjectionOnly() {
        val cb = projectionCallback
        projectionCallback = null
        val proj = mediaProjection
        mediaProjection = null
        if (proj != null) {
            if (cb != null) runCatching { proj.unregisterCallback(cb) }
            runCatching { proj.stop() }
        }
    }

    private fun stopAndRelease(
        preserveResult: Boolean = false,
        cancelResultNotification: Boolean = true,
    ) {
        autoStopJob?.cancel()
        autoStopJob = null
        captureJob?.cancel()
        captureJob = null
        releaseProjectionOnly()
        if (cancelResultNotification) {
            cancelResultNotification()
        }
        manager.setServiceRunning(false)
        if (!preserveResult) {
            lastFoundSong = null
            manager.clearResult()
        }
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        stopAndRelease(preserveResult = false, cancelResultNotification = true)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        autoStopJob?.cancel()
        captureJob?.cancel()
        releaseProjectionOnly()
        manager.setServiceRunning(false)
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "ScreenAudioRecog"
        private const val CHANNEL_ONGOING = "onyx_screen_audio_recog"
        private const val CHANNEL_RESULT = "onyx_screen_audio_result"
        private const val ONGOING_NOTIFICATION_ID = 4910
        internal const val RESULT_NOTIFICATION_ID = 4911

        const val ACTION_START = "com.lastwave.app.action.START_SCREEN_AUDIO_RECOG"
        const val ACTION_DETECT_AGAIN = "com.lastwave.app.action.DETECT_AGAIN_SCREEN_AUDIO"
        const val ACTION_STOP = "com.lastwave.app.action.STOP_SCREEN_AUDIO_RECOG"
        const val ACTION_OPEN_RECOGNITION_RESULT = "com.lastwave.app.action.OPEN_RECOGNITION_RESULT"
        const val ACTION_PLAY_RECOGNIZED_SONG = "com.lastwave.app.action.PLAY_RECOGNIZED_SONG"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_SONG_TITLE = "song_title"
        const val EXTRA_SONG_ARTIST = "song_artist"
        const val EXTRA_SONG_ALBUM = "song_album"
        const val EXTRA_SONG_ARTWORK = "song_artwork"
        const val EXTRA_SONG_SHAZAM_URL = "song_shazam_url"
        const val EXTRA_STOP_SHARING = "stop_sharing"
        const val EXTRA_PRESERVE_RESULT = "preserve_result"
        const val EXTRA_CANCEL_RESULT_NOTIFICATION = "cancel_result_notification"

        // Prefer native Android AudioFlinger mixer formats (48 kHz / 44.1 kHz stereo) first;
        // Samsung/Android 14-17 HALs often deliver silence if 16 kHz mono is opened first.
        private val CAPTURE_FORMATS = listOf(
            CaptureFormat(48_000, 2),
            CaptureFormat(44_100, 2),
            CaptureFormat(48_000, 1),
            CaptureFormat(44_100, 1),
            CaptureFormat(AudioSignature.SAMPLE_RATE, 1),
        )

        internal val PROBE_CHECKPOINTS_MS = longArrayOf(1_600L, 2_800L, 4_200L, 6_000L, 8_200L)
        internal const val AUTO_STOP_MS = 30_000L
        private const val MAX_RETRY_DELAY_MS = 1_200L
        private const val FORMAT_SILENCE_FALLBACK_MS = 2_200L
        private const val WAIT_FOR_AUDIO_MS = 26_000L
        private const val MAX_CAPTURE_SAMPLES = AudioSignature.SAMPLE_RATE * 10
        private const val DIGITAL_PEAK_FLOOR = 6
    }
}
