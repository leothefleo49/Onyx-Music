package com.lastwave.app.data.recognition

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface ScreenRecognitionState {
    data object Idle : ScreenRecognitionState
    data class WaitingForAudio(val hint: String = "Switch to any app playing music…") : ScreenRecognitionState
    data class Listening(val elapsedSec: Float, val audioLevel: Float) : ScreenRecognitionState
    data class Identifying(val hint: String = "Matching screen audio…") : ScreenRecognitionState
    data class Found(val song: RecognizedSong) : ScreenRecognitionState
    data class Failed(val message: String) : ScreenRecognitionState
}

/**
 * Process-wide state holder and launcher for internal screen/Bluetooth audio recognition.
 */
@Singleton
class ScreenAudioRecognitionManager @Inject constructor() {

    private val _state = MutableStateFlow<ScreenRecognitionState>(ScreenRecognitionState.Idle)
    val state: StateFlow<ScreenRecognitionState> = _state.asStateFlow()

    private val _isServiceRunning = MutableStateFlow(false)
    val isServiceRunning: StateFlow<Boolean> = _isServiceRunning.asStateFlow()

    /**
     * Non-zero monotonic token requesting the root UI to display the recognition popup
     * (e.g. when the user taps a screen-share notification to view the found song).
     */
    private val _openSheetRequest = MutableStateFlow(0L)
    val openSheetRequest: StateFlow<Long> = _openSheetRequest.asStateFlow()

    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    fun updateState(newState: ScreenRecognitionState) {
        _state.value = newState
    }

    fun setServiceRunning(running: Boolean) {
        _isServiceRunning.value = running
        if (!running && (_state.value is ScreenRecognitionState.WaitingForAudio ||
                _state.value is ScreenRecognitionState.Listening ||
                _state.value is ScreenRecognitionState.Identifying)
        ) {
            _state.value = ScreenRecognitionState.Idle
        }
    }

    fun startCapture(context: Context, resultCode: Int, data: Intent) {
        if (!isSupported()) {
            _state.value = ScreenRecognitionState.Failed("Internal screen audio capture requires Android 10 or newer.")
            return
        }
        val intent = Intent(context, ScreenAudioRecognitionService::class.java).apply {
            action = ScreenAudioRecognitionService.ACTION_START
            putExtra(ScreenAudioRecognitionService.EXTRA_RESULT_CODE, resultCode)
            putExtra(ScreenAudioRecognitionService.EXTRA_RESULT_DATA, data)
        }
        ContextCompat.startForegroundService(context, intent)
    }

    fun detectAgain(context: Context) {
        if (!_isServiceRunning.value) return
        val intent = Intent(context, ScreenAudioRecognitionService::class.java).apply {
            action = ScreenAudioRecognitionService.ACTION_DETECT_AGAIN
        }
        // Service is already running in the foreground; startService avoids Android 12+
        // ForegroundServiceDidNotStartInTimeException if the service stopped just before click.
        runCatching { context.startService(intent) }
    }

    fun stopCapture(context: Context) {
        val intent = Intent(context, ScreenAudioRecognitionService::class.java).apply {
            action = ScreenAudioRecognitionService.ACTION_STOP
            putExtra(ScreenAudioRecognitionService.EXTRA_PRESERVE_RESULT, false)
            putExtra(ScreenAudioRecognitionService.EXTRA_CANCEL_RESULT_NOTIFICATION, true)
        }
        runCatching { context.startService(intent) }
        cancelResultNotification(context)
        _isServiceRunning.value = false
        _state.value = ScreenRecognitionState.Idle
    }

    /**
     * Stops screen sharing / MediaProjection immediately while preserving any Found/Failed
     * recognition result so the in-app popup can display it cleanly.
     */
    fun stopCapturePreservingResult(context: Context) {
        val intent = Intent(context, ScreenAudioRecognitionService::class.java).apply {
            action = ScreenAudioRecognitionService.ACTION_STOP
            putExtra(ScreenAudioRecognitionService.EXTRA_PRESERVE_RESULT, true)
            putExtra(ScreenAudioRecognitionService.EXTRA_CANCEL_RESULT_NOTIFICATION, true)
        }
        runCatching { context.startService(intent) }
        cancelResultNotification(context)
        _isServiceRunning.value = false
    }

    /**
     * Called when the user taps the screen-share status or result notification.
     * Brings Onyx forward into the recognition popup showing what was found and stops
     * screen sharing immediately when requested (or once a song is found).
     */
    fun onNotificationTapped(
        context: Context,
        song: RecognizedSong? = null,
        stopSharing: Boolean = true,
    ) {
        if (song != null) {
            _state.value = ScreenRecognitionState.Found(song)
        }
        if (stopSharing || song != null) {
            stopCapturePreservingResult(context)
        } else {
            cancelResultNotification(context)
        }
        val next = System.currentTimeMillis()
        _openSheetRequest.value = if (next <= _openSheetRequest.value) _openSheetRequest.value + 1L else next
    }

    fun consumeOpenSheetRequest() {
        _openSheetRequest.value = 0L
    }

    private fun cancelResultNotification(context: Context) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(ScreenAudioRecognitionService.RESULT_NOTIFICATION_ID)
        }
    }

    fun clearResult() {
        if (_state.value is ScreenRecognitionState.Found || _state.value is ScreenRecognitionState.Failed) {
            _state.value = ScreenRecognitionState.Idle
        }
    }
}
