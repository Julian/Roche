package com.grayvines.roche.ui.settings

import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.SettingsRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.onStart

internal class SettingsFeatureModel(private val settingsRepository: SettingsRepository) {
    val settingsForUi: Flow<Settings> =
        settingsRepository.settings
            .onStart { emit(settingsRepository.latestSettings ?: Settings()) }
            .distinctUntilChanged()

    fun latestSettings(): Settings = settingsRepository.latestSettings ?: Settings()

    suspend fun readSavedBearerToken(): String = settingsRepository.readBearerToken()
}
