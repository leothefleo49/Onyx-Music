package com.lastwave.app.data.onyx

import com.lastwave.app.BuildConfig
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Tiny typed client for the self-hosted Onyx Hub. The Hub is deliberately
 * boring HTTP + JSON so the Android app, the Windows app and a browser can all
 * speak it without a shared SDK.
 */
@Singleton
class OnyxHubApi @Inject constructor(
    okHttpClient: OkHttpClient,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
    private val client = okHttpClient.newBuilder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val sseClient = client.newBuilder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val probeClient = client.newBuilder()
        .connectTimeout(1500, TimeUnit.MILLISECONDS)
        .readTimeout(1500, TimeUnit.MILLISECONDS)
        .callTimeout(2500, TimeUnit.MILLISECONDS)
        .build()
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val userAgent = "Onyx-Android/${BuildConfig.VERSION_NAME}"

    /** Cheap health check used to pick LAN or remote (Tailscale) addresses. */
    suspend fun isReachable(baseUrl: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val request = Request.Builder()
                .url("${normalizeBaseUrl(baseUrl)}/api/health")
                .header("User-Agent", userAgent)
                .get()
                .build()
            probeClient.newCall(request).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    /**
     * Broadcasts on the current Wi-Fi. The Hub answers with its LAN and
     * Tailscale URLs plus a short-lived pairing code, which lets the phone
     * pair without typing anything.
     */
    suspend fun discoverNearby(): OnyxNearbyHub? = withContext(Dispatchers.IO) {
        val payload = "ONYX_DISCOVER_V1".toByteArray()
        val targets = linkedSetOf<InetAddress>()
        runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }
        runCatching {
            Collections.list(NetworkInterface.getNetworkInterfaces()).forEach { iface ->
                if (!iface.isUp || iface.isLoopback) return@forEach
                iface.interfaceAddresses.forEach { address ->
                    val ip = address.address
                    if (ip is Inet4Address && !ip.isLoopbackAddress) {
                        address.broadcast?.let { targets.add(it) }
                    }
                }
            }
        }
        val socket = runCatching { DatagramSocket().apply { broadcast = true; soTimeout = 450 } }.getOrNull()
            ?: return@withContext null
        try {
            targets.forEach { target ->
                runCatching {
                    socket.send(DatagramPacket(payload, payload.size, target, 3768))
                }
            }
            val deadline = System.currentTimeMillis() + 2600
            val buffer = ByteArray(4096)
            var seenHub: OnyxNearbyHub? = null
            while (System.currentTimeMillis() < deadline) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                val hub = runCatching { json.decodeFromString<OnyxNearbyHub>(text) }.getOrNull()
                    ?: continue
                val normalized = hub.copy(
                    urls = hub.urls.map(::normalizeBaseUrl).filter { it.isNotBlank() }.distinct(),
                )
                if (normalized.pair && normalized.code.isNotBlank()) {
                    return@withContext normalized
                }
                seenHub = normalized
            }
            seenHub
        } finally {
            runCatching { socket.close() }
        }
    }

    fun normalizeBaseUrl(raw: String): String {
        var value = raw.trim()
        if (value.isEmpty()) return ""
        if (!value.startsWith("http://") && !value.startsWith("https://")) {
            value = "http://$value"
        }
        return value.trimEnd('/')
    }

    suspend fun register(
        baseUrl: String,
        username: String,
        password: String,
        displayName: String,
        deviceName: String,
    ): OnyxSessionDto = post(
        baseUrl = baseUrl,
        path = "/api/v1/register",
        token = null,
        body = json.encodeToString(
            mapOf(
                "username" to username,
                "password" to password,
                "displayName" to displayName,
                "deviceName" to deviceName,
                "platform" to "android",
            ),
        ),
        decode = { json.decodeFromString<OnyxSessionDto>(it) },
    )

    suspend fun login(
        baseUrl: String,
        username: String,
        password: String,
        deviceName: String,
    ): OnyxSessionDto = post(
        baseUrl = baseUrl,
        path = "/api/v1/login",
        token = null,
        body = json.encodeToString(
            mapOf(
                "username" to username,
                "password" to password,
                "deviceName" to deviceName,
                "platform" to "android",
            ),
        ),
        decode = { json.decodeFromString<OnyxSessionDto>(it) },
    )

    /**
     * Quick Pair only works over LAN. To pair from anywhere, the Hub publishes
     * its public HTTPS address under the temporary 8-digit code. Poll the
     * rendezvous a few times because the Hub's publish and the phone's lookup
     * can race.
     */
    suspend fun resolvePairServer(code: String): List<String> = withContext(Dispatchers.IO) {
        val clean = code.filter(Char::isDigit)
        if (clean.length != 8) return@withContext emptyList()
        repeat(3) { attempt ->
            val urls = runCatching { fetchPairRendezvous(clean) }.getOrDefault(emptyList())
            if (urls.isNotEmpty()) return@withContext urls
            if (attempt < 2) delay(1_200L)
        }
        emptyList()
    }

    private suspend fun fetchPairRendezvous(code: String): List<String> = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("https://ntfy.sh/onyx-pair-$code/json?poll=1")
            .header("User-Agent", userAgent)
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use emptyList()
            val body = response.body?.string().orEmpty()
            body.lineSequence()
                .mapNotNull { line ->
                    runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull()
                }
                .filter { it["event"]?.jsonPrimitive?.contentOrNull == "message" }
                .flatMap { obj ->
                    obj["message"]?.jsonPrimitive?.contentOrNull
                        ?.lineSequence()
                        ?.map(String::trim)
                        ?.filter { it.startsWith("http://") || it.startsWith("https://") }
                        ?: emptySequence()
                }
                .map(::normalizeBaseUrl)
                .filter { it.isNotBlank() }
                .distinct()
                .toList()
        }
    }

    suspend fun claimPair(
        baseUrl: String,
        code: String,
        deviceName: String,
    ): OnyxSessionDto = post(
        baseUrl = baseUrl,
        path = "/api/v1/pair/claim",
        token = null,
        body = json.encodeToString(
            mapOf(
                "code" to code.trim(),
                "deviceName" to deviceName,
                "platform" to "android",
            ),
        ),
        decode = { json.decodeFromString<OnyxSessionDto>(it) },
    )

    suspend fun me(baseUrl: String, token: String): OnyxMeResponse = get(
        baseUrl = baseUrl,
        path = "/api/v1/me",
        token = token,
        decode = { json.decodeFromString<OnyxMeResponse>(it) },
    )

    suspend fun changes(
        baseUrl: String,
        token: String,
        since: Long,
        limit: Int = 500,
    ): OnyxChangesResponse = get(
        baseUrl = baseUrl,
        path = "/api/v1/sync/changes?since=$since&limit=$limit",
        token = token,
        decode = { json.decodeFromString<OnyxChangesResponse>(it) },
    )

    suspend fun push(
        baseUrl: String,
        token: String,
        docs: List<OnyxDocDto>,
    ): OnyxPushResponse = post(
        baseUrl = baseUrl,
        path = "/api/v1/sync/push",
        token = token,
        body = json.encodeToString(OnyxPushRequest(docs)),
        decode = { json.decodeFromString<OnyxPushResponse>(it) },
    )

    /**
     * Uploads a redacted diagnostics zip to the paired Hub. The Hub stores it
     * for the PC owner to read locally; nothing is exposed through Funnel.
     */
    suspend fun uploadDiagnostics(
        baseUrl: String,
        token: String,
        bundle: java.io.File,
        callTimeoutSeconds: Long = 120L,
    ) = withContext(Dispatchers.IO) {
        val callTimeout = callTimeoutSeconds.coerceIn(5L, 120L)
        val request = Request.Builder()
            .url("${normalizeBaseUrl(baseUrl)}/api/v1/diagnostics")
            .header("Authorization", "Bearer $token")
            .header("User-Agent", userAgent)
            .post(bundle.asRequestBody("application/zip".toMediaType()))
            .build()
        client.newBuilder()
            .readTimeout(minOf(60L, callTimeout), TimeUnit.SECONDS)
            .callTimeout(callTimeout, TimeUnit.SECONDS)
            .build()
            .newCall(request)
            .execute()
            .use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw OnyxHubException(response.code, errorMessage(body))
                }
            }
    }

    /** Fire-and-forget live playback beacon; the Hub keeps it in memory only. */
    suspend fun postNowPlaying(baseUrl: String, token: String, payload: String) {
        post(
            baseUrl = baseUrl,
            path = "/api/v1/playback/now",
            token = token,
            body = payload,
            decode = { },
        )
    }

    suspend fun startPairing(baseUrl: String, token: String): OnyxPairCodeResponse = post(
        baseUrl = baseUrl,
        path = "/api/v1/pair/start",
        token = token,
        body = "{}",
        decode = { json.decodeFromString<OnyxPairCodeResponse>(it) },
    )

    suspend fun blobInit(
        baseUrl: String,
        token: String,
        request: OnyxBlobInitRequest,
    ): OnyxBlobInitResponse = post(
        baseUrl = baseUrl,
        path = "/api/v1/blobs/init",
        token = token,
        body = json.encodeToString(request),
        decode = { json.decodeFromString<OnyxBlobInitResponse>(it) },
    )

    suspend fun uploadBlob(
        baseUrl: String,
        token: String,
        uploadId: String,
        file: File,
        contentType: String,
    ) = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${normalizeBaseUrl(baseUrl)}/api/v1/blobs/upload/$uploadId?offset=0")
            .header("Authorization", "Bearer $token")
            .header("User-Agent", userAgent)
            .put(file.asRequestBody(contentType.toMediaType()))
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw OnyxHubException(response.code, errorMessage(response.body?.string()))
            }
        }
    }

    suspend fun downloadBlob(
        baseUrl: String,
        token: String,
        sha256: String,
        destination: File,
    ) = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${normalizeBaseUrl(baseUrl)}/api/v1/blobs/$sha256")
            .header("Authorization", "Bearer $token")
            .header("User-Agent", userAgent)
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw OnyxHubException(response.code, errorMessage(response.body?.string()))
            }
            val body = response.body ?: throw OnyxHubException(500, "empty response")
            destination.parentFile?.mkdirs()
            val temp = File(destination.parentFile, destination.name + ".part")
            temp.outputStream().use { output -> body.byteStream().use { it.copyTo(output) } }
            if (!temp.renameTo(destination)) {
                temp.copyTo(destination, overwrite = true)
                temp.delete()
            }
        }
    }

    /**
     * Server-sent events. The Hub pushes a cursor whenever any device changes
     * the account; the manager then pulls the actual docs.
     */
    fun events(baseUrl: String, token: String): Flow<Long> = flow {
        val request = Request.Builder()
            .url("${normalizeBaseUrl(baseUrl)}/api/v1/events?token=$token")
            .header("Accept", "text/event-stream")
            .header("User-Agent", userAgent)
            .build()
        sseClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw OnyxHubException(response.code, errorMessage(response.body?.string()))
            }
            val source = response.body?.source() ?: return@use
            while (currentCoroutineContext().isActive) {
                val line = source.readUtf8Line() ?: break
                if (!line.startsWith("data:")) continue
                val data = line.substring(5).trim()
                if (data.isEmpty()) continue
                val cursor = runCatching {
                    json.parseToJsonElement(data).jsonObject["cursor"]?.jsonPrimitive?.longOrNull
                }.getOrNull() ?: continue
                emit(cursor)
            }
        }
    }.flowOn(Dispatchers.IO)

    private suspend fun <T> get(
        baseUrl: String,
        path: String,
        token: String,
        decode: (String) -> T,
    ): T = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${normalizeBaseUrl(baseUrl)}$path")
            .header("Authorization", "Bearer $token")
            .header("User-Agent", userAgent)
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw OnyxHubException(response.code, errorMessage(body))
            decode(body)
        }
    }

    private suspend fun <T> post(
        baseUrl: String,
        path: String,
        token: String?,
        body: String,
        decode: (String) -> T,
    ): T = withContext(Dispatchers.IO) {
        val builder = Request.Builder()
            .url("${normalizeBaseUrl(baseUrl)}$path")
            .header("User-Agent", userAgent)
            .post(body.toRequestBody(jsonMedia))
        if (!token.isNullOrBlank()) builder.header("Authorization", "Bearer $token")
        client.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw OnyxHubException(response.code, errorMessage(text))
            decode(text)
        }
    }

    private fun errorMessage(raw: String?): String {
        if (raw.isNullOrBlank()) return "Onyx Hub request failed"
        return runCatching {
            json.parseToJsonElement(raw).jsonObject["error"]?.jsonPrimitive?.content
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: raw.take(300)
    }
}
