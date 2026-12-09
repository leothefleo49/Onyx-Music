package com.lastwave.app.data.onyx

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

data class OnyxAccountState(
    val baseUrl: String = "",
    val serverUrls: List<String> = emptyList(),
    val session: OnyxSessionDto? = null,
    val cursor: Long = 0L,
    val enabled: Boolean = true,
    val syncMusic: Boolean = true,
    val wifiOnly: Boolean = true,
    val lastSyncAt: Long = 0L,
    val docStateJson: String = "",
    val blobMapJson: String = "",
) {
    val isSignedIn: Boolean get() = !session?.token.isNullOrBlank()
    val token: String get() = session?.token.orEmpty()
    val accountName: String get() = session?.account?.displayName.orEmpty()
    val username: String get() = session?.account?.username.orEmpty()
}

@Singleton
class OnyxAccountStore @Inject constructor(
    private val dataStore: DataStore<Preferences>,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    private object Keys {
        val baseUrl = stringPreferencesKey("onyx_hub_base_url")
        val serverUrls = stringPreferencesKey("onyx_hub_server_urls")
        val session = stringPreferencesKey("onyx_hub_session")
        val cursor = longPreferencesKey("onyx_hub_cursor")
        val enabled = booleanPreferencesKey("onyx_hub_enabled")
        val syncMusic = booleanPreferencesKey("onyx_hub_sync_music")
        val wifiOnly = booleanPreferencesKey("onyx_hub_wifi_only")
        val lastSyncAt = longPreferencesKey("onyx_hub_last_sync_at")
        val docState = stringPreferencesKey("onyx_hub_doc_state")
        val blobMap = stringPreferencesKey("onyx_hub_blob_map")
    }

    val state: Flow<OnyxAccountState> = dataStore.data.map { prefs ->
        val session = prefs[Keys.session]?.let {
            runCatching { json.decodeFromString<OnyxSessionDto>(it) }.getOrNull()
        }
        val serverUrls = prefs[Keys.serverUrls]?.let {
            runCatching { json.decodeFromString<List<String>>(it) }.getOrNull()
        }.orEmpty()
        OnyxAccountState(
            baseUrl = prefs[Keys.baseUrl].orEmpty(),
            serverUrls = serverUrls,
            session = session,
            cursor = prefs[Keys.cursor] ?: 0L,
            enabled = prefs[Keys.enabled] ?: true,
            syncMusic = prefs[Keys.syncMusic] ?: true,
            wifiOnly = prefs[Keys.wifiOnly] ?: true,
            lastSyncAt = prefs[Keys.lastSyncAt] ?: 0L,
            docStateJson = prefs[Keys.docState].orEmpty(),
            blobMapJson = prefs[Keys.blobMap].orEmpty(),
        )
    }

    suspend fun saveSession(
        baseUrl: String,
        session: OnyxSessionDto,
        serverUrls: List<String> = emptyList(),
    ) {
        val urls = (listOf(baseUrl) + serverUrls)
            .map { it.trim().trimEnd('/') }
            .filter { it.isNotBlank() }
            .distinct()
        dataStore.edit { prefs ->
            prefs[Keys.baseUrl] = baseUrl
            prefs[Keys.serverUrls] = json.encodeToString(urls)
            prefs[Keys.session] = json.encodeToString(session)
            prefs[Keys.enabled] = true
            prefs[Keys.cursor] = 0L
            prefs.remove(Keys.docState)
        }
    }

    suspend fun setBaseUrl(baseUrl: String) {
        dataStore.edit { it[Keys.baseUrl] = baseUrl }
    }

    suspend fun updateDevices(devices: List<OnyxDeviceDto>) {
        dataStore.edit { prefs ->
            val current = prefs[Keys.session]?.let {
                runCatching { json.decodeFromString<OnyxSessionDto>(it) }.getOrNull()
            } ?: return@edit
            prefs[Keys.session] = json.encodeToString(current.copy(devices = devices))
        }
    }

    suspend fun setCursor(cursor: Long) {
        dataStore.edit { it[Keys.cursor] = cursor }
    }

    suspend fun setLastSync(at: Long) {
        dataStore.edit { it[Keys.lastSyncAt] = at }
    }

    suspend fun setDocState(value: String) {
        dataStore.edit { it[Keys.docState] = value }
    }

    suspend fun setBlobMap(value: String) {
        dataStore.edit { it[Keys.blobMap] = value }
    }

    suspend fun setEnabled(enabled: Boolean) {
        dataStore.edit { it[Keys.enabled] = enabled }
    }

    suspend fun setSyncMusic(enabled: Boolean) {
        dataStore.edit { it[Keys.syncMusic] = enabled }
    }

    suspend fun setWifiOnly(enabled: Boolean) {
        dataStore.edit { it[Keys.wifiOnly] = enabled }
    }

    suspend fun clearSession() {
        dataStore.edit { prefs ->
            prefs.remove(Keys.session)
            prefs.remove(Keys.serverUrls)
            prefs[Keys.cursor] = 0L
            prefs.remove(Keys.docState)
        }
    }
}
