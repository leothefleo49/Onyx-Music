package com.lastwave.app.data.jam

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** A Jam room announced by a host on the same local network. */
data class NearbyJamRoom(
    val code: String,
    val hostName: String = "",
    val roomName: String = "",
    val roomMode: String = JamProtocolConstants.MODE_COLLABORATIVE,
    val serverUrl: String = JamRepository.DEFAULT_JAM_SERVER_WS,
)

/**
 * Local-network Jam discovery.
 *
 * The host broadcasts a tiny UDP beacon on the LAN while its room is live and
 * answers probe datagrams from other Onyx devices on the same Wi-Fi. That lets
 * the Jam screen list nearby rooms and auto-join when exactly one is found,
 * while the cloud room code keeps working across networks.
 */
@Singleton
class JamNearbyDiscovery @Inject constructor() {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * Starts announcing [room] on the local network until the returned Job is
     * cancelled. Runs on the caller's [scope]; all socket work is on IO.
     */
    fun advertise(scope: CoroutineScope, room: NearbyJamRoom): Job = scope.launch(Dispatchers.IO) {
        var socket: DatagramSocket? = null
        try {
            socket = openHostSocket()
            val beacon = encodeBeacon(room)
            val beaconBytes = beacon.toByteArray(Charsets.UTF_8)
            val buffer = ByteArray(1024)
            var lastBroadcastAt = 0L
            while (isActive) {
                val now = System.currentTimeMillis()
                if (now - lastBroadcastAt >= BROADCAST_INTERVAL_MS) {
                    lastBroadcastAt = now
                    sendBroadcast(socket, beaconBytes)
                }
                // Wait briefly for a probe from a nearby device; reply unicast so
                // discovery takes milliseconds instead of waiting for the beacon.
                try {
                    socket.soTimeout = 250
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8).trim()
                    if (text == PROBE_MESSAGE) {
                        val reply = beaconBytes
                        runCatching { socket.send(DatagramPacket(reply, reply.size, packet.address, packet.port)) }
                    }
                } catch (_: java.net.SocketTimeoutException) {
                    // normal poll timeout
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: IOException) {
                    // keep advertising even if one read failed
                }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Throwable) {
            // Discovery is best-effort: never disturb an active Jam room.
        } finally {
            runCatching { socket?.close() }
        }
    }

    /**
     * Sends a probe broadcast and collects nearby room replies until [timeoutMs]
     * elapses. Returns an empty list when broadcast is unavailable (e.g. VPN-only
     * network) or when no Onyx host answers.
     */
    suspend fun scan(timeoutMs: Long = DEFAULT_SCAN_TIMEOUT_MS): List<NearbyJamRoom> =
        withContext(Dispatchers.IO) {
            val found = ConcurrentHashMap<String, NearbyJamRoom>()
            val socket = runCatching {
                DatagramSocket(null).apply {
                    broadcast = true
                    reuseAddress = true
                    soTimeout = 200
                    bind(InetSocketAddress(0))
                }
            }.getOrNull() ?: return@withContext emptyList()
            try {
                withTimeoutOrNull(timeoutMs.coerceAtLeast(400L)) {
                    val probe = PROBE_MESSAGE.toByteArray(Charsets.UTF_8)
                    var lastProbeAt = 0L
                    val buffer = ByteArray(2048)
                    while (isActive) {
                        val now = System.currentTimeMillis()
                        if (now - lastProbeAt >= PROBE_RETRY_MS) {
                            lastProbeAt = now
                            sendBroadcast(socket, probe)
                        }
                        try {
                            val packet = DatagramPacket(buffer, buffer.size)
                            socket.receive(packet)
                            val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                            parseBeacon(text)?.let { room -> found.putIfAbsent(room.code, room) }
                        } catch (_: java.net.SocketTimeoutException) {
                            // keep listening until timeout
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (_: IOException) {
                            // ignore transient socket errors
                        }
                    }
                }
            } catch (_: Throwable) {
                // fall through with whatever was discovered
            } finally {
                runCatching { socket.close() }
            }
            found.values.sortedWith(compareBy({ it.roomName.ifBlank { it.hostName } }, { it.code }))
        }

    private fun openHostSocket(): DatagramSocket {
        return try {
            DatagramSocket(null).apply {
                broadcast = true
                reuseAddress = true
                bind(InetSocketAddress(NEARBY_PORT))
            }
        } catch (_: Throwable) {
            // Port busy or restricted: an ephemeral broadcaster still reaches
            // listeners that bind the discovery port.
            DatagramSocket(null).apply {
                broadcast = true
                bind(InetSocketAddress(0))
            }
        }
    }

    private fun sendBroadcast(socket: DatagramSocket, payload: ByteArray) {
        val targets = linkedSetOf<InetAddress>()
        runCatching { targets += InetAddress.getByName("255.255.255.255") }
        runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.interfaceAddresses }
                .mapNotNull { it.broadcast }
                .forEach { targets += it }
        }
        for (target in targets) {
            runCatching {
                socket.send(DatagramPacket(payload, payload.size, target, NEARBY_PORT))
            }
        }
    }

    companion object {
        const val NEARBY_PORT = 3767
        const val PROBE_MESSAGE = "ONYX_JAM_PROBE_V1"
        const val BEACON_MAGIC = "ONYX_JAM_ROOM_V1"
        const val DEFAULT_SCAN_TIMEOUT_MS = 1_600L
        private const val BROADCAST_INTERVAL_MS = 2_500L
        private const val PROBE_RETRY_MS = 450L

        fun encodeBeacon(room: NearbyJamRoom): String = buildJsonObject {
            put("magic", BEACON_MAGIC)
            put("code", room.code)
            put("host", room.hostName)
            put("room", room.roomName)
            put("mode", room.roomMode)
            put("server", room.serverUrl)
        }.toString()

        fun parseBeacon(raw: String): NearbyJamRoom? {
            val text = raw.trim()
            if (!text.startsWith("{")) return null
            return runCatching {
                val obj = Json.parseToJsonElement(text) as? JsonObject ?: return null
                if (obj["magic"]?.jsonPrimitive?.contentOrNull != BEACON_MAGIC) return null
                val code = obj["code"]?.jsonPrimitive?.contentOrNull
                    ?.trim()?.uppercase()?.takeIf { it.length in 3..16 } ?: return null
                NearbyJamRoom(
                    code = code,
                    hostName = obj["host"]?.jsonPrimitive?.contentOrNull.orEmpty().take(48),
                    roomName = obj["room"]?.jsonPrimitive?.contentOrNull.orEmpty().take(48),
                    roomMode = obj["mode"]?.jsonPrimitive?.contentOrNull
                        ?.takeIf { it == JamProtocolConstants.MODE_HOST_ONLY || it == JamProtocolConstants.MODE_COLLABORATIVE }
                        ?: JamProtocolConstants.MODE_COLLABORATIVE,
                    serverUrl = obj["server"]?.jsonPrimitive?.contentOrNull
                        ?.takeIf { it.startsWith("wss://") || it.startsWith("ws://") }
                        ?: JamRepository.DEFAULT_JAM_SERVER_WS,
                )
            }.getOrNull()
        }
    }
}
