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
    private var projectionCallback: MediaProjection.Callback? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopAndRelease()
                return START_NOT_STICKY
            }
            ACTION_DETECT_AGAIN -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && mediaProjection != null) {
                    startDetectionPass()
                } else {
                    stopAndRelease()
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

                // Android 14/15 requirement: MUST enter foreground with MEDIA_PROJECTION type
                // BEFORE calling MediaProjectionManager.getMediaProjection().
                val fgStarted = runCatching {
                    ServiceCompat.startForeground(
                        this,
                        ONGOING_NOTIFICATION_ID,
                        buildOngoingNotification("Listening to screen & Bluetooth audio…", "Switch to any app playing music"),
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
                    stopAndRelease()
                    return START_NOT_STICKY
                }

                releaseProjectionOnly()
                val cb = object : MediaProjection.Callback() {
                    override fun onStop() {
                        Log.i(TAG, "MediaProjection stopped by system")
                        stopAndRelease()
                    }
                }
                projection.registerCallback(cb, Handler(Looper.getMainLooper()))
                projectionCallback = cb
                mediaProjection = projection
                manager.setServiceRunning(true)
                startDetectionPass()
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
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
                    return@launch
                }
                manager.updateState(ScreenRecognitionState.WaitingForAudio("Listening for screen / Bluetooth audio…"))
                updateOngoingNotification("Listening to screen & Bluetooth audio…", "Play your reel, video, or track now")

                val outcome = runInternalAudioCapture(projection)
                when (outcome) {
                    is CaptureOutcome.Matched -> {
                        manager.updateState(ScreenRecognitionState.Found(outcome.song))
                        postFoundNotification(outcome.song)
                        updateOngoingNotification(
                            "Found: ${outcome.song.title}",
                            "${outcome.song.artist} · Tap Detect Again for another song",
                        )
                    }
                    is CaptureOutcome.NoAudioOrBlocked -> {
                        // Try active external MediaSession metadata fallback (handles DRM apps that set ALLOW_CAPTURE_BY_NONE)
                        val sessionFallback = queryActiveExternalMediaSession()
                        if (sessionFallback != null) {
                            manager.updateState(ScreenRecognitionState.Found(sessionFallback))
                            postFoundNotification(sessionFallback)
                            updateOngoingNotification(
                                "Found: ${sessionFallback.title}",
                                "${sessionFallback.artist} · Detected from active media session",
                            )
                        } else {
                            val msg = "No capturable audio detected. Some DRM apps block screen audio capture; try tapping Detect Again while the video plays."
                            manager.updateState(ScreenRecognitionState.Failed(msg))
                            updateOngoingNotification("No match yet", "Tap Detect Again while audio is playing")
                        }
                    }
                    is CaptureOutcome.Failed -> {
                        manager.updateState(ScreenRecognitionState.Failed(outcome.reason))
                        updateOngoingNotification("Couldn't match song", "Tap Detect Again to retry")
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                Log.w(TAG, "Screen audio recognition error", e)
                manager.updateState(ScreenRecognitionState.Failed(e.message ?: "Screen audio capture error"))
            }
        }
    }

    private sealed interface CaptureOutcome {
        data class Matched(val song: RecognizedSong) : CaptureOutcome
        data object NoAudioOrBlocked : CaptureOutcome
        data class Failed(val reason: String) : CaptureOutcome
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    @SuppressLint("MissingPermission")
    private suspend fun runInternalAudioCapture(projection: MediaProjection): CaptureOutcome = coroutineScope {
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .excludeUid(Process.myUid())
            .build()

        val (record, sampleRate) = openCaptureRecord(config)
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
            val readBuf = ShortArray(2048)
            val waitDeadlineMs = System.currentTimeMillis() + WAIT_FOR_AUDIO_MS
            try {
                record.startRecording()
                if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    outcomeChannel.trySend(CaptureOutcome.Failed("Internal audio recorder did not start."))
                    return@launch
                }
                while (isActive && !matched.get() && filled < MAX_CAPTURE_SAMPLES) {
                    val count = record.read(readBuf, 0, readBuf.size)
                    if (count <= 0) {
                        if (!audioStarted && System.currentTimeMillis() > waitDeadlineMs) break
                        continue
                    }
                    val rawChunk = readBuf.copyOf(count)
                    val chunk16k = if (sampleRate != AudioSignature.SAMPLE_RATE) {
                        PcmResampler.resample(rawChunk, sampleRate, AudioSignature.SAMPLE_RATE)
                    } else {
                        rawChunk
                    }
                    var chunkPeak = 0
                    for (sample in chunk16k) {
                        val a = abs(sample.toInt())
                        if (a > chunkPeak) chunkPeak = a
                    }
                    if (chunkPeak > maxPeakSeen) maxPeakSeen = chunkPeak
                    val level = (chunkPeak / 14_000f).coerceIn(0f, 1f)

                    if (!audioStarted) {
                        if (chunkPeak < DIGITAL_PEAK_FLOOR) {
                            if (System.currentTimeMillis() > waitDeadlineMs) break
                            continue
                        }
                        audioStarted = true
                        updateOngoingNotification("Matching screen audio…", "Analyzing internal audio stream")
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
                                    val extra = (probe.retryMs * AudioSignature.SAMPLE_RATE / 1000L).toInt()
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
                runCatching { record.stop() }
                runCatching { record.release() }
            }
        }

        val watcher = launch {
            readerJob.join()
            if (!matched.get() && audioStarted && filled >= AudioSignature.SAMPLE_RATE * 2) {
                manager.updateState(ScreenRecognitionState.Identifying("Checking full screen audio clip…"))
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
    private fun openCaptureRecord(config: AudioPlaybackCaptureConfiguration): Pair<AudioRecord, Int>? {
        for (rate in intArrayOf(AudioSignature.SAMPLE_RATE, 48_000, 44_100)) {
            val minBuf = AudioRecord.getMinBufferSize(
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) continue
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()
            val record = runCatching {
                AudioRecord.Builder()
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(maxOf(minBuf * 2, rate))
                    .setAudioPlaybackCaptureConfig(config)
                    .build()
            }.getOrNull()
            if (record != null && record.state == AudioRecord.STATE_INITIALIZED) {
                return record to rate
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

    private fun buildOngoingNotification(title: String, text: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainShellActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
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

    private fun updateOngoingNotification(title: String, text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { nm.notify(ONGOING_NOTIFICATION_ID, buildOngoingNotification(title, text)) }
    }

    private fun postFoundNotification(song: RecognizedSong) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val playIntent = Intent(this, MainShellActivity::class.java).apply {
            action = ACTION_PLAY_RECOGNIZED_SONG
            putExtra(EXTRA_SONG_TITLE, song.title)
            putExtra(EXTRA_SONG_ARTIST, song.artist)
            putExtra(EXTRA_SONG_ALBUM, song.album)
            putExtra(EXTRA_SONG_ARTWORK, song.coverUrl)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val playPending = PendingIntent.getActivity(
            this,
            20,
            playIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val detectAgainPending = PendingIntent.getService(
            this,
            21,
            Intent(this, ScreenAudioRecognitionService::class.java).setAction(ACTION_DETECT_AGAIN),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_RESULT)
            .setSmallIcon(R.drawable.ic_lastwave_logo_mono)
            .setContentTitle(song.title)
            .setContentText(song.artist)
            .setSubText("Identified from screen audio")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(playPending)
            .addAction(0, "Play in Onyx", playPending)
            .addAction(0, "Detect Again", detectAgainPending)
            .build()
        runCatching { nm.notify(RESULT_NOTIFICATION_ID, notification) }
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

    private fun stopAndRelease() {
        captureJob?.cancel()
        releaseProjectionOnly()
        manager.setServiceRunning(false)
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    override fun onDestroy() {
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
        private const val RESULT_NOTIFICATION_ID = 4911

        const val ACTION_START = "com.lastwave.app.action.START_SCREEN_AUDIO_RECOG"
        const val ACTION_DETECT_AGAIN = "com.lastwave.app.action.DETECT_AGAIN_SCREEN_AUDIO"
        const val ACTION_STOP = "com.lastwave.app.action.STOP_SCREEN_AUDIO_RECOG"
        const val ACTION_PLAY_RECOGNIZED_SONG = "com.lastwave.app.action.PLAY_RECOGNIZED_SONG"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_SONG_TITLE = "song_title"
        const val EXTRA_SONG_ARTIST = "song_artist"
        const val EXTRA_SONG_ALBUM = "song_album"
        const val EXTRA_SONG_ARTWORK = "song_artwork"

        private val PROBE_CHECKPOINTS_MS = longArrayOf(2_800L, 5_000L, 7_500L, 10_500L)
        private const val WAIT_FOR_AUDIO_MS = 60_000L
        private const val MAX_CAPTURE_SAMPLES = AudioSignature.SAMPLE_RATE * 12
        private const val DIGITAL_PEAK_FLOOR = 8
    }
}
