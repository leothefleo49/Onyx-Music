package com.lastwave.app.data.onyx

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
data class OnyxAccountDto(
    val id: String = "",
    val username: String = "",
    val displayName: String = "",
    val createdAt: Long = 0L,
)

@Serializable
data class OnyxDeviceDto(
    val id: String = "",
    val name: String = "",
    val platform: String = "",
    val createdAt: Long = 0L,
    val lastSeenAt: Long = 0L,
)

@Serializable
data class OnyxServerDto(
    val name: String = "Onyx Hub",
    val version: String = "",
    val urls: List<String> = emptyList(),
)

@Serializable
data class OnyxSessionDto(
    val token: String = "",
    val account: OnyxAccountDto = OnyxAccountDto(),
    val device: OnyxDeviceDto = OnyxDeviceDto(),
    val devices: List<OnyxDeviceDto> = emptyList(),
    val server: OnyxServerDto? = null,
)

@Serializable
data class OnyxDocDto(
    val collection: String,
    val id: String,
    val rev: Long = 0L,
    val updatedAt: Long,
    val deviceId: String? = null,
    val deleted: Boolean = false,
    val payload: JsonElement? = null,
)

@Serializable
data class OnyxPushRequest(val docs: List<OnyxDocDto>)

@Serializable
data class OnyxPushResult(
    val collection: String = "",
    val id: String = "",
    val status: String = "",
    val rev: Long = 0L,
    val updatedAt: Long = 0L,
    val deleted: Boolean = false,
    val payload: JsonElement? = null,
    val error: String? = null,
)

@Serializable
data class OnyxPushResponse(
    val results: List<OnyxPushResult> = emptyList(),
    val cursor: Long = 0L,
)

@Serializable
data class OnyxChangesResponse(
    val changes: List<OnyxDocDto> = emptyList(),
    val cursor: Long = 0L,
    val hasMore: Boolean = false,
)

@Serializable
data class OnyxBlobDto(
    val sha256: String = "",
    val size: Long = 0L,
    val contentType: String = "",
    val filename: String = "",
    val createdAt: Long = 0L,
)

@Serializable
data class OnyxBlobInitRequest(
    val sha256: String,
    val size: Long,
    val contentType: String,
    val filename: String,
)

@Serializable
data class OnyxBlobInitResponse(
    val exists: Boolean = false,
    val uploadId: String? = null,
    val offset: Long = 0L,
    val size: Long = 0L,
    val blob: OnyxBlobDto? = null,
)

@Serializable
data class OnyxNearbyHub(
    val name: String = "Onyx Hub",
    val version: String = "",
    val urls: List<String> = emptyList(),
    val pair: Boolean = false,
    val code: String = "",
    val expiresAt: Long = 0L,
    val accountName: String = "",
    val username: String = "",
)

@Serializable
data class OnyxMeResponse(
    val account: OnyxAccountDto = OnyxAccountDto(),
    val device: OnyxDeviceDto = OnyxDeviceDto(),
    val devices: List<OnyxDeviceDto> = emptyList(),
    val cursor: Long = 0L,
)

@Serializable
data class OnyxPairCodeResponse(
    val code: String = "",
    val expiresAt: Long = 0L,
    val account: OnyxAccountDto = OnyxAccountDto(),
    val urls: List<String> = emptyList(),
    val pairUri: String = "",
)

@Serializable
data class OnyxDocMeta(
    val hash: String = "",
    val updatedAt: Long = 0L,
)

class OnyxHubException(
    val statusCode: Int,
    message: String,
) : Exception(message)
