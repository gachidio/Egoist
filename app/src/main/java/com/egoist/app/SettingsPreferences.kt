package com.egoist.app

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.IOException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

internal enum class MediaKind { VIDEO, AUDIO }

internal data class MediaSelection(val file: String, val name: String)

internal data class Settings(
    val english: Boolean = false,
    val volume: Int = 100,
    val count: Long = 0,
    val video: MediaSelection? = null,
    val audio: MediaSelection? = null,
    val acknowledged: Boolean = false,
) {
    val videoName get() = video?.name
    val audioName get() = audio?.name

    fun media(kind: MediaKind) = if (kind == MediaKind.VIDEO) video else audio
}

internal class SettingsPreferences(private val store: DataStore<Preferences>) {
    val settings = store.data.catch { error ->
        if (error is IOException) emit(emptyPreferences()) else throw error
    }.map { prefs ->
        Settings(
            english = prefs[ENGLISH] ?: false,
            volume = (prefs[VOLUME] ?: 100).coerceIn(0, 100),
            count = prefs[COUNT] ?: 0L,
            video = prefs.selection(MediaKind.VIDEO),
            audio = prefs.selection(MediaKind.AUDIO),
            acknowledged = prefs[ACKNOWLEDGED] ?: false,
        )
    }

    suspend fun setEnglish(value: Boolean) { store.edit { it[ENGLISH] = value } }
    suspend fun setVolume(value: Int) { store.edit { it[VOLUME] = value.coerceIn(0, 100) } }
    suspend fun resetCount() { store.edit { it[COUNT] = 0L } }
    suspend fun incrementCount() { store.edit { it[COUNT] = (it[COUNT] ?: 0L) + 1 } }
    suspend fun acknowledge() { store.edit { it[ACKNOWLEDGED] = true } }

    suspend fun setMedia(kind: MediaKind, selection: MediaSelection?) {
        val fileKey = fileKey(kind)
        val nameKey = nameKey(kind)
        store.edit {
            if (selection == null) {
                it.remove(fileKey)
                it.remove(nameKey)
            } else {
                it[fileKey] = selection.file
                it[nameKey] = selection.name
            }
        }
    }

    private fun Preferences.selection(kind: MediaKind): MediaSelection? {
        val file = this[fileKey(kind)] ?: return null
        return MediaSelection(file, this[nameKey(kind)] ?: file)
    }

    private companion object {
        val ENGLISH = booleanPreferencesKey("english")
        val VOLUME = intPreferencesKey("volume")
        val COUNT = longPreferencesKey("count")
        val ACKNOWLEDGED = booleanPreferencesKey("acknowledged")
        val VIDEO = stringPreferencesKey("video")
        val AUDIO = stringPreferencesKey("audio")
        val VIDEO_NAME = stringPreferencesKey("video_name")
        val AUDIO_NAME = stringPreferencesKey("audio_name")

        fun fileKey(kind: MediaKind) = if (kind == MediaKind.VIDEO) VIDEO else AUDIO
        fun nameKey(kind: MediaKind) = if (kind == MediaKind.VIDEO) VIDEO_NAME else AUDIO_NAME
    }
}
