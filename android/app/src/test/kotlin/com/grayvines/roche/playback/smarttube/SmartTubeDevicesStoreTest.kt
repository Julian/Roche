package com.grayvines.roche.playback.smarttube

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.grayvines.roche.data.settings.AesGcmSecretKeyTokenCipher
import com.grayvines.roche.data.settings.ENCRYPTED_TOKEN_PREFIX
import com.grayvines.roche.data.settings.TokenCipher
import java.io.File
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SmartTubeDevicesStoreTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `loungeToken is encrypted at rest and decrypted on read`() = runTest {
        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val dataStore =
                PreferenceDataStoreFactory.create(
                    scope = dataStoreScope,
                    produceFile = { File(tempDir, "smarttube_enc.preferences_pb") },
                )
            val cipher = createTestAesCipher()
            val store = SmartTubeDevicesStore(dataStore = dataStore, tokenCipher = cipher)
            val device =
                PairedSmartTubeDevice(
                    id = "st-scr-1",
                    name = "Living Room TV",
                    screenId = "scr-1",
                    loungeToken = "super-secret-lounge-token",
                    tokenExpiresAtMs = 9_999_999L,
                )

            store.upsertDevice(device)
            store.setConnectedDeviceId(device.id)

            val rawJson =
                dataStore.data.first()[stringPreferencesKey("paired_devices_json")].orEmpty()
            assertFalse(rawJson.contains("super-secret-lounge-token"))
            assertTrue(rawJson.contains(ENCRYPTED_TOKEN_PREFIX))

            val restored = store.state.first()
            assertEquals(1, restored.devices.size)
            assertEquals("super-secret-lounge-token", restored.devices.single().loungeToken)
            assertEquals("st-scr-1", restored.connectedDeviceId)
        } finally {
            dataStoreScope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    fun `corrupt encrypted token recovers gracefully to blank token instead of crashing`() =
        runTest {
            val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val dataStore =
                    PreferenceDataStoreFactory.create(
                        scope = dataStoreScope,
                        produceFile = { File(tempDir, "smarttube_corrupt.preferences_pb") },
                    )
                val cipherA = createTestAesCipher()
                val cipherB = createTestAesCipher()
                val writerStore =
                    SmartTubeDevicesStore(dataStore = dataStore, tokenCipher = cipherA)
                writerStore.upsertDevice(
                    PairedSmartTubeDevice(
                        id = "st-scr-2",
                        name = "Bedroom TV",
                        screenId = "scr-2",
                        loungeToken = "secret-under-key-a",
                        tokenExpiresAtMs = 1_000L,
                    )
                )

                val readerStore =
                    SmartTubeDevicesStore(dataStore = dataStore, tokenCipher = cipherB)
                val restored = readerStore.state.first()
                assertEquals(1, restored.devices.size)
                assertEquals("", restored.devices.single().loungeToken)
                assertEquals("scr-2", restored.devices.single().screenId)
            } finally {
                dataStoreScope.coroutineContext[Job]?.cancelAndJoin()
            }
        }

    @Test
    fun `removing connected device clears connectedDeviceId and malformed json yields empty list`() =
        runTest {
            val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val dataStore =
                    PreferenceDataStoreFactory.create(
                        scope = dataStoreScope,
                        produceFile = { File(tempDir, "smarttube_remove.preferences_pb") },
                    )
                val store =
                    SmartTubeDevicesStore(
                        dataStore = dataStore,
                        tokenCipher = createTestAesCipher(),
                    )
                val device =
                    PairedSmartTubeDevice(
                        id = "st-scr-3",
                        name = "Den TV",
                        screenId = "scr-3",
                        loungeToken = "tok-3",
                        tokenExpiresAtMs = 5_000L,
                    )

                store.upsertDevice(device)
                store.setConnectedDeviceId(device.id)
                store.removeDevice(device.id)

                val afterRemove = store.state.first()
                assertTrue(afterRemove.devices.isEmpty())
                assertNull(afterRemove.connectedDeviceId)

                dataStore.edit {
                    it[stringPreferencesKey("paired_devices_json")] = "not-valid-json"
                }
                val afterCorruptJson = store.state.first()
                assertTrue(afterCorruptJson.devices.isEmpty())
            } finally {
                dataStoreScope.coroutineContext[Job]?.cancelAndJoin()
            }
        }

    @Test
    fun `updateDeviceIfPresent updates existing device and never resurrects removed device`() =
        runTest {
            val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val dataStore =
                    PreferenceDataStoreFactory.create(
                        scope = dataStoreScope,
                        produceFile = {
                            File(tempDir, "smarttube_update_if_present.preferences_pb")
                        },
                    )
                val store =
                    SmartTubeDevicesStore(
                        dataStore = dataStore,
                        tokenCipher = createTestAesCipher(),
                    )
                val original =
                    PairedSmartTubeDevice(
                        id = "st-scr-4",
                        name = "Kitchen TV",
                        screenId = "scr-4",
                        loungeToken = "tok-old",
                        tokenExpiresAtMs = 1_000L,
                    )

                store.upsertDevice(original)
                store.updateDeviceIfPresent(
                    original.copy(loungeToken = "tok-refreshed", tokenExpiresAtMs = 9_000L)
                )
                val updated = store.state.first()
                assertEquals(1, updated.devices.size)
                assertEquals("tok-refreshed", updated.devices.single().loungeToken)

                store.removeDevice(original.id)
                store.updateDeviceIfPresent(
                    original.copy(loungeToken = "tok-stale", tokenExpiresAtMs = 12_000L)
                )
                assertTrue(store.state.first().devices.isEmpty())
            } finally {
                dataStoreScope.coroutineContext[Job]?.cancelAndJoin()
            }
        }

    internal fun createTestAesCipher(): TokenCipher {
        val generator = KeyGenerator.getInstance("AES").apply { init(256) }
        return AesGcmSecretKeyTokenCipher(generator.generateKey())
    }
}
