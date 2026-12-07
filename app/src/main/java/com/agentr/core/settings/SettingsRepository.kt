package com.agentr.core.settings

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.agentr.core.AppJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.runBlocking

private val Context.settingsStore by preferencesDataStore("settings")
private val KEY = stringPreferencesKey("settings_json")

class SettingsRepository(private val context: Context, scope: CoroutineScope) {

    private fun decode(raw: String?): AppSettings =
        raw?.let { runCatching { AppJson.decodeFromString(AppSettings.serializer(), it) }.getOrNull() } ?: AppSettings()

    /** Current settings; the first value is read synchronously so consumers never see defaults by mistake. */
    val settings: StateFlow<AppSettings> = context.settingsStore.data
        .map { decode(it[KEY]) }
        .stateIn(scope, SharingStarted.Eagerly, runBlocking { decode(context.settingsStore.data.first()[KEY]) })

    val current: AppSettings get() = settings.value

    suspend fun update(transform: (AppSettings) -> AppSettings) {
        context.settingsStore.edit { prefs ->
            prefs[KEY] = AppJson.encodeToString(AppSettings.serializer(), transform(decode(prefs[KEY])))
        }
    }
}
