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
    name = "dexlink_settings"
)

class StreamSettingsRepository(private val context: Context) {

    private object Keys {
        val WSS_URL = stringPreferencesKey("wss_url")
        val ROOM_PIN = stringPreferencesKey("room_pin")
        val RESOLUTION = stringPreferencesKey("resolution")
        val JPEG_QUALITY = intPreferencesKey("jpeg_quality")
        val SELECTED_DISPLAY_ID = intPreferencesKey("selected_display_id")
        val ALLOW_PRIMARY_TEST = booleanPreferencesKey("allow_primary_test")
    }

    val settingsFlow: Flow<StreamSettings> = context.dexLinkDataStore.data.map { prefs ->
        StreamSettings(
            wssUrl = prefs[Keys.WSS_URL] ?: "wss://meu-dex.onrender.com",
            roomPin = prefs[Keys.ROOM_PIN] ?: "1234",
            resolution = ResolutionPreset.fromName(prefs[Keys.RESOLUTION]),
            jpegQuality = (prefs[Keys.JPEG_QUALITY] ?: 80).coerceIn(60, 90),
            selectedDisplayId = prefs[Keys.SELECTED_DISPLAY_ID] ?: -1,
            allowPrimaryForTest = prefs[Keys.ALLOW_PRIMARY_TEST] ?: false
        )
    }

    suspend fun saveWssUrl(url: String) {
        context.dexLinkDataStore.edit { it[Keys.WSS_URL] = url.trim() }
    }

    suspend fun saveRoomPin(pin: String) {
        val cleaned = pin.filter(Char::isDigit).take(8)
        context.dexLinkDataStore.edit { it[Keys.ROOM_PIN] = cleaned }
    }

    suspend fun saveResolution(resolution: ResolutionPreset) {
        context.dexLinkDataStore.edit { it[Keys.RESOLUTION] = resolution.name }
    }

    suspend fun saveJpegQuality(quality: Int) {
        context.dexLinkDataStore.edit { it[Keys.JPEG_QUALITY] = quality.coerceIn(60, 90) }
    }

    suspend fun saveSelectedDisplayId(displayId: Int) {
        context.dexLinkDataStore.edit { it[Keys.SELECTED_DISPLAY_ID] = displayId }
    }

    suspend fun saveAllowPrimaryForTest(allowed: Boolean) {
        context.dexLinkDataStore.edit { it[Keys.ALLOW_PRIMARY_TEST] = allowed }
    }
}
