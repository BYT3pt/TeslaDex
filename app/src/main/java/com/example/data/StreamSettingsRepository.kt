package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.model.ResolutionPreset
import com.example.model.StreamSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dexLinkDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "dexlink_webrtc_settings"
)

class StreamSettingsRepository(private val context: Context) {

    private object Keys {
        val ROOM_PIN = stringPreferencesKey("room_pin")
        val RESOLUTION = stringPreferencesKey("resolution")
        val SELECTED_DISPLAY_ID = intPreferencesKey("selected_display_id")
        val ALLOW_PRIMARY_TEST = booleanPreferencesKey("allow_primary_test")
        val METERED_API_URL = stringPreferencesKey("metered_api_url")
        val MANUAL_TURN_URL = stringPreferencesKey("manual_turn_url")
        val MANUAL_TURN_USERNAME = stringPreferencesKey("manual_turn_username")
        val MANUAL_TURN_PASSWORD = stringPreferencesKey("manual_turn_password")
    }

    val settingsFlow: Flow<StreamSettings> = context.dexLinkDataStore.data.map { prefs ->
        StreamSettings(
            roomPin = prefs[Keys.ROOM_PIN] ?: "1234",
            resolution = ResolutionPreset.fromName(prefs[Keys.RESOLUTION]),
            selectedDisplayId = prefs[Keys.SELECTED_DISPLAY_ID] ?: -1,
            allowPrimaryForTest = prefs[Keys.ALLOW_PRIMARY_TEST] ?: false,
            meteredApiUrl = prefs[Keys.METERED_API_URL] ?: "",
            manualTurnUrl = prefs[Keys.MANUAL_TURN_URL] ?: "",
            manualTurnUsername = prefs[Keys.MANUAL_TURN_USERNAME] ?: "",
            manualTurnPassword = prefs[Keys.MANUAL_TURN_PASSWORD] ?: ""
        )
    }

    suspend fun saveRoomPin(pin: String) {
        val cleaned = pin.filter(Char::isDigit).take(4)
        context.dexLinkDataStore.edit { it[Keys.ROOM_PIN] = cleaned }
    }

    suspend fun saveResolution(resolution: ResolutionPreset) {
        context.dexLinkDataStore.edit { it[Keys.RESOLUTION] = resolution.name }
    }

    suspend fun saveSelectedDisplayId(displayId: Int) {
        context.dexLinkDataStore.edit { it[Keys.SELECTED_DISPLAY_ID] = displayId }
    }

    suspend fun saveAllowPrimaryForTest(allowed: Boolean) {
        context.dexLinkDataStore.edit { it[Keys.ALLOW_PRIMARY_TEST] = allowed }
    }

    suspend fun saveMeteredApiUrl(url: String) {
        context.dexLinkDataStore.edit { it[Keys.METERED_API_URL] = url.trim() }
    }

    suspend fun saveManualTurnUrl(url: String) {
        context.dexLinkDataStore.edit { it[Keys.MANUAL_TURN_URL] = url.trim() }
    }

    suspend fun saveManualTurnUsername(username: String) {
        context.dexLinkDataStore.edit { it[Keys.MANUAL_TURN_USERNAME] = username.trim() }
    }

    suspend fun saveManualTurnPassword(password: String) {
        context.dexLinkDataStore.edit { it[Keys.MANUAL_TURN_PASSWORD] = password.trim() }
    }
}
