package com.grayvines.roche.playback.smarttube

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import com.grayvines.roche.core.coreJson
import com.grayvines.roche.data.settings.AndroidKeystoreTokenCipher
import com.grayvines.roche.data.settings.ENCRYPTED_TOKEN_PREFIX
import com.grayvines.roche.data.settings.TokenCipher
import com.grayvines.roche.data.settings.createDefaultTokenCipher
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable

internal data class SmartTubeStoredState(
    val devices: List<PairedSmartTubeDevice> = emptyList(),
    val connectedDeviceId: String? = null,
)

@Serializable
private data class StoredSmartTubeDeviceRecord(
    val id: String,
    val name: String,
    val screenId: String,
    val encryptedLoungeToken: String,
    val tokenExpiresAtMs: Long,
)

/**
 * Persists paired SmartTube TV devices and the active TV selection in DataStore, encrypting every
 * `loungeToken` at rest via [TokenCipher].
 */
internal class SmartTubeDevicesStore(
    private val dataStore: DataStore<Preferences>,
    private val tokenCipher: TokenCipher = createDefaultTokenCipher(),
) {
    val state: Flow<SmartTubeStoredState> =
        dataStore.data
            .catch { err ->
                if (err is IOException) {
                    emit(emptyPreferences())
                } else {
                    throw err
                }
            }
            .map(::decodeState)

    suspend fun upsertDevice(device: PairedSmartTubeDevice) {
        dataStore.edit { prefs ->
            val current = decodeDevices(prefs[KEY_DEVICES_JSON])
            val updated =
                current.filterNot { it.id == device.id || it.screenId == device.screenId } + device
            prefs[KEY_DEVICES_JSON] = encodeDevices(updated)
        }
    }

    suspend fun updateDeviceIfPresent(device: PairedSmartTubeDevice) {
        dataStore.edit { prefs ->
            val current = decodeDevices(prefs[KEY_DEVICES_JSON])
            if (current.any { it.id == device.id }) {
                val updated = current.map { existing ->
                    if (existing.id == device.id) device else existing
                }
                prefs[KEY_DEVICES_JSON] = encodeDevices(updated)
            }
        }
    }

    suspend fun removeDevice(deviceId: String) {
        dataStore.edit { prefs ->
            val current = decodeDevices(prefs[KEY_DEVICES_JSON])
            val updated = current.filterNot { it.id == deviceId }
            prefs[KEY_DEVICES_JSON] = encodeDevices(updated)
            if (prefs[KEY_CONNECTED_DEVICE_ID] == deviceId) {
                prefs.remove(KEY_CONNECTED_DEVICE_ID)
            }
        }
    }

    suspend fun setConnectedDeviceId(deviceId: String?) {
        dataStore.edit { prefs ->
            if (deviceId.isNullOrBlank()) {
                prefs.remove(KEY_CONNECTED_DEVICE_ID)
            } else {
                prefs[KEY_CONNECTED_DEVICE_ID] = deviceId
            }
        }
    }

    private fun decodeState(prefs: Preferences): SmartTubeStoredState {
        val devices = decodeDevices(prefs[KEY_DEVICES_JSON])
        val connectedId =
            prefs[KEY_CONNECTED_DEVICE_ID]?.takeIf { id -> devices.any { it.id == id } }
        return SmartTubeStoredState(devices = devices, connectedDeviceId = connectedId)
    }

    private fun decodeDevices(rawJson: String?): List<PairedSmartTubeDevice> {
        if (rawJson.isNullOrBlank()) return emptyList()
        val records = runCatching {
            coreJson.decodeFromString<List<StoredSmartTubeDeviceRecord>>(rawJson)
        }
            .getOrDefault(emptyList())
        return records.map { rec ->
            val decrypted =
                if (rec.encryptedLoungeToken.startsWith(ENCRYPTED_TOKEN_PREFIX)) {
                    tokenCipher.decrypt(rec.encryptedLoungeToken)
                } else {
                    rec.encryptedLoungeToken
                }
            PairedSmartTubeDevice(
                id = rec.id,
                name = rec.name,
                screenId = rec.screenId,
                loungeToken = decrypted,
                tokenExpiresAtMs = rec.tokenExpiresAtMs,
            )
        }
    }

    private fun encodeDevices(devices: List<PairedSmartTubeDevice>): String {
        val records = devices.map { dev ->
            StoredSmartTubeDeviceRecord(
                id = dev.id,
                name = dev.name,
                screenId = dev.screenId,
                encryptedLoungeToken = tokenCipher.encrypt(dev.loungeToken),
                tokenExpiresAtMs = dev.tokenExpiresAtMs,
            )
        }
        return coreJson.encodeToString(records)
    }

    companion object {
        private const val STORE_NAME = "roche_smarttube_devices"
        private const val SMARTTUBE_KEY_ALIAS = "roche_smarttube_token_v1"
        private val KEY_DEVICES_JSON = stringPreferencesKey("paired_devices_json")
        private val KEY_CONNECTED_DEVICE_ID = stringPreferencesKey("connected_device_id")

        fun create(context: Context): SmartTubeDevicesStore {
            val appContext = context.applicationContext
            val store =
                PreferenceDataStoreFactory.create(
                    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
                    produceFile = { appContext.preferencesDataStoreFile(STORE_NAME) },
                )
            return SmartTubeDevicesStore(
                dataStore = store,
                tokenCipher = AndroidKeystoreTokenCipher(keyAlias = SMARTTUBE_KEY_ALIAS),
            )
        }
    }
}
