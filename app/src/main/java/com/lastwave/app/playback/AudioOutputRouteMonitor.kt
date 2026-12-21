package com.lastwave.app.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRouter
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import com.lastwave.app.diagnostics.FlightRecorder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

enum class AudioRouteKind(val label: String) {
    SPEAKER("Phone Speakers"),
    BLUETOOTH("Bluetooth Audio"),
    WIRED("Wired Headphones"),
    USB_DAC("USB DAC"),
}

/**
 * True when the phone's STREAM_MUSIC level is NOT what controls the sound the
 * listener hears. Bluetooth sinks (earbuds, speakers, car head units), Android
 * Auto / car mode and anything else projected to a car own their own volume —
 * the phone stream can sit at 0 while the car plays loudly. The zero-volume
 * guard must stay completely out of the way on these routes.
 */
internal fun isRemoteVolumeRoute(
    routeKind: AudioRouteKind,
    carMode: Boolean,
    bluetoothActive: Boolean,
    /** Android Auto / projection exposes a remote-submix audio device (TYPE_REMOTE_SUBMIX). */
    remoteSubmixActive: Boolean = false,
): Boolean = carMode ||
    bluetoothActive ||
    remoteSubmixActive ||
    routeKind == AudioRouteKind.BLUETOOTH

@Immutable
data class ActiveAudioOutput(
    val routeKind: AudioRouteKind = AudioRouteKind.SPEAKER,
    val deviceKey: String = "speaker:built_in",
    val deviceName: String = "Phone Speakers",
    val maxSampleRateHz: Int = 48_000,
    val maxBitDepth: Int = 16,
    val supportsHiRes: Boolean = false,
    val recommendedQualityTier: Int = 5,
    val recommendedClarityPreset: Int = 1,
    val summaryLine: String = "Phone Speakers · 48 kHz",
)

/**
 * Monitors the active hardware audio output route (Bluetooth A2DP/BLE — including
 * multipoint / Media Output switcher handoffs between two connected Bluetooth sinks,
 * USB DAC, Wired 3.5mm/USB-C analog headphones, or Built-in Speakers) and computes
 * automatic optimal playback recommendations for Smart Auto-Best Output Mode.
 */
@Singleton
class AudioOutputRouteMonitor @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val mediaRouter = context.getSystemService(Context.MEDIA_ROUTER_SERVICE) as? MediaRouter
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _activeOutput = MutableStateFlow(detectCurrentOutput())
    val activeOutput: StateFlow<ActiveAudioOutput> = _activeOutput.asStateFlow()

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            addedDevices?.forEach { info ->
                FlightRecorder.recordPlayback("bt_device_added", deviceLabel(info), "connected")
            }
            refresh()
            mainHandler.postDelayed({ refresh() }, 180L)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            removedDevices?.forEach { info ->
                FlightRecorder.recordPlayback("bt_device_removed", deviceLabel(info), "disconnected")
            }
            refresh()
            mainHandler.postDelayed({ refresh() }, 180L)
        }
    }

    private fun deviceLabel(info: AudioDeviceInfo): String {
        val kind = when (info.type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "BT_A2DP"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BT_SCO"
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "USB"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "WIRED"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "SPEAKER"
            else -> "TYPE_${info.type}"
        }
        val name = runCatching { info.productName?.toString()?.trim().orEmpty() }.getOrDefault("")
        return "$kind:${name.ifBlank { "unknown" }}"
    }

    private val mediaRouterCallback = object : MediaRouter.SimpleCallback() {
        override fun onRouteSelected(router: MediaRouter?, type: Int, info: MediaRouter.RouteInfo?) {
            refresh()
        }

        override fun onRouteUnselected(router: MediaRouter?, type: Int, info: MediaRouter.RouteInfo?) {
            refresh()
        }

        override fun onRouteChanged(router: MediaRouter?, info: MediaRouter.RouteInfo?) {
            refresh()
        }
    }

    private val btActiveDeviceReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            FlightRecorder.recordPlayback("bt_broadcast", intent?.action.orEmpty(), "received")
            refresh()
            mainHandler.postDelayed({ refresh() }, 250L)
        }
    }

    init {
        runCatching {
            audioManager?.registerAudioDeviceCallback(deviceCallback, mainHandler)
        }
        mainHandler.post {
            runCatching {
                mediaRouter?.addCallback(
                    MediaRouter.ROUTE_TYPE_LIVE_AUDIO,
                    mediaRouterCallback,
                    MediaRouter.CALLBACK_FLAG_UNFILTERED_EVENTS,
                )
            }
        }
        runCatching {
            val filter = IntentFilter().apply {
                addAction("android.bluetooth.a2dp.profile.action.ACTIVE_DEVICE_CHANGED")
                addAction("android.bluetooth.action.LE_AUDIO_ACTIVE_DEVICE_CHANGED")
                addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            }
            ContextCompat.registerReceiver(
                context,
                btActiveDeviceReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED,
            )
        }
    }

    fun refresh() {
        val previous = _activeOutput.value
        val next = detectCurrentOutput()
        if (previous != next) {
            _activeOutput.value = next
            FlightRecorder.recordPlayback(
                action = "audio_route_changed",
                detail = "${previous.routeKind.name}:${previous.deviceName} -> ${next.routeKind.name}:${next.deviceName}",
                result = next.routeKind.name.lowercase(),
            )
        }
    }

    private fun isUsbOutputType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            type == AudioDeviceInfo.TYPE_USB_ACCESSORY

    private fun isWiredOutputType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_LINE_ANALOG ||
            type == AudioDeviceInfo.TYPE_AUX_LINE

    private fun isBluetoothOutputType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && (
                type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                    type == AudioDeviceInfo.TYPE_BLE_BROADCAST
                ))

    private fun detectCurrentOutput(): ActiveAudioOutput {
        val am = audioManager ?: return ActiveAudioOutput()

        // 1. On Android 13+ (API 33+), AudioManager reports the exact device(s) actively routed
        // for USAGE_MEDIA — catching Output Switcher changes between two connected BT sinks!
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val routed = runCatching {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                am.getAudioDevicesForAttributes(attrs)
            }.getOrDefault(emptyList())
            routed.firstOrNull { isUsbOutputType(it.type) }?.let { return buildOutputFor(it, AudioRouteKind.USB_DAC) }
            routed.firstOrNull { isWiredOutputType(it.type) }?.let { return buildOutputFor(it, AudioRouteKind.WIRED) }
            routed.firstOrNull { isBluetoothOutputType(it.type) }?.let { return buildOutputFor(it, AudioRouteKind.BLUETOOTH) }
            routed.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }?.let {
                return buildOutputFor(it, AudioRouteKind.SPEAKER)
            }
        }

        val devices = runCatching {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        }.getOrDefault(emptyList())

        val selectedRoute = runCatching {
            mediaRouter?.getSelectedRoute(MediaRouter.ROUTE_TYPE_LIVE_AUDIO)
        }.getOrNull()
        val selectedRouteName = runCatching {
            selectedRoute?.getName(context)?.toString()?.trim().orEmpty()
        }.getOrDefault("")
        val selectedIsBluetooth = runCatching {
            selectedRoute?.deviceType == MediaRouter.RouteInfo.DEVICE_TYPE_BLUETOOTH
        }.getOrDefault(false)

        // Priority: USB DAC > Wired Headphones > Active Bluetooth A2DP/BLE > Built-in Speaker
        val usbDevice = devices.firstOrNull { isUsbOutputType(it.type) }
        if (usbDevice != null && !selectedIsBluetooth) {
            return buildOutputFor(usbDevice, AudioRouteKind.USB_DAC)
        }

        val wiredDevice = devices.firstOrNull { isWiredOutputType(it.type) }
        if (wiredDevice != null && !selectedIsBluetooth) {
            return buildOutputFor(wiredDevice, AudioRouteKind.WIRED)
        }

        val btCandidates = devices.filter { isBluetoothOutputType(it.type) }
        if (btCandidates.isNotEmpty()) {
            // When two Bluetooth devices are simultaneously connected (e.g. earbuds + car/speaker),
            // match MediaRouter's active route name so switching devices emits a distinct deviceKey!
            val matchedBt = if (selectedRouteName.isNotBlank()) {
                btCandidates.firstOrNull { info ->
                    val prod = runCatching { info.productName?.toString()?.trim().orEmpty() }.getOrDefault("")
                    prod.isNotBlank() && (
                        prod.equals(selectedRouteName, ignoreCase = true) ||
                            selectedRouteName.contains(prod, ignoreCase = true) ||
                            prod.contains(selectedRouteName, ignoreCase = true)
                        )
                }
            } else null
            return buildOutputFor(matchedBt ?: btCandidates.last(), AudioRouteKind.BLUETOOTH, selectedRouteName.takeIf { selectedIsBluetooth })
        }

        val speakerDevice = devices.firstOrNull { info ->
            info.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        }
        return if (speakerDevice != null) {
            buildOutputFor(speakerDevice, AudioRouteKind.SPEAKER)
        } else {
            ActiveAudioOutput()
        }
    }

    private fun buildOutputFor(
        info: AudioDeviceInfo,
        kind: AudioRouteKind,
        preferredRouteName: String? = null,
    ): ActiveAudioOutput {
        val rawName = preferredRouteName?.takeIf { it.isNotBlank() }
            ?: runCatching { info.productName?.toString()?.trim().orEmpty() }.getOrDefault("")
        val cleanName = if (rawName.isBlank() || rawName.equals(Build.MODEL, ignoreCase = true) && kind == AudioRouteKind.SPEAKER) {
            kind.label
        } else {
            rawName
        }
        val sampleRates = runCatching { info.sampleRates }.getOrNull()
        val maxRate = sampleRates?.maxOrNull()?.takeIf { it > 0 } ?: when (kind) {
            AudioRouteKind.USB_DAC -> 192_000
            AudioRouteKind.WIRED -> 96_000
            AudioRouteKind.BLUETOOTH -> 48_000
            AudioRouteKind.SPEAKER -> 48_000
        }
        val encodings = runCatching { info.encodings }.getOrNull() ?: IntArray(0)
        val maxBitDepth = when {
            encodings.contains(android.media.AudioFormat.ENCODING_PCM_FLOAT) ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && encodings.contains(android.media.AudioFormat.ENCODING_PCM_32BIT)) -> 32
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && encodings.contains(android.media.AudioFormat.ENCODING_PCM_24BIT_PACKED) -> 24
            kind == AudioRouteKind.USB_DAC || kind == AudioRouteKind.WIRED -> 24
            else -> 16
        }
        val supportsHiRes = maxRate >= 88_200 || kind == AudioRouteKind.USB_DAC || kind == AudioRouteKind.WIRED
        val recQuality = when {
            kind == AudioRouteKind.USB_DAC || kind == AudioRouteKind.WIRED -> 27 // Hi-Res 24/192
            kind == AudioRouteKind.BLUETOOTH && maxRate >= 88_200 -> 27 // LDAC / aptX HD / LHDC Hi-Res
            kind == AudioRouteKind.BLUETOOTH -> 6 // CD Lossless 16/44.1
            else -> 6 // Built-in speakers: keep CD Lossless (never cap down to 320k mid-song)
        }
        val recClarityPreset = when (kind) {
            AudioRouteKind.SPEAKER -> 1 // Speaker curve
            AudioRouteKind.BLUETOOTH, AudioRouteKind.WIRED -> 2 // Headphone curve
            AudioRouteKind.USB_DAC -> 3 // DAC Reference curve
        }
        val rateKhz = if (maxRate % 1000 == 0) "${maxRate / 1000} kHz" else "%.1f kHz".format(maxRate / 1000.0)
        val tierLabel = when (recQuality) {
            27 -> "Hi-Res"
            6 -> "CD Lossless"
            else -> "320 kbps"
        }
        return ActiveAudioOutput(
            routeKind = kind,
            deviceKey = "${kind.name.lowercase()}:${cleanName.lowercase()}",
            deviceName = cleanName,
            maxSampleRateHz = maxRate,
            maxBitDepth = maxBitDepth,
            supportsHiRes = supportsHiRes,
            recommendedQualityTier = recQuality,
            recommendedClarityPreset = recClarityPreset,
            summaryLine = "$cleanName · ${maxBitDepth}-bit / $rateKhz · Best: $tierLabel",
        )
    }
}
