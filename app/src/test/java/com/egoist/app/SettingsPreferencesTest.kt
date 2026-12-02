package com.egoist.app

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.core.okio.OkioStorage
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toOkioPath
import okio.FileSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SettingsPreferencesTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun preferencesPersistAfterReopeningAndResetOnlyClearsCount() {
        val file = File(temp.root, "test.preferences_pb")
        runBlocking {
            open(file) {
                val defaults = settings.first()
                assertFalse(defaults.english)
                assertEquals(100, defaults.volume)
                assertEquals(0L, defaults.count)
                setEnglish(true)
                setVolume(27)
                acknowledge()
                coroutineScope { repeat(20) { launch { incrementCount() } } }
                setMedia(MediaKind.VIDEO, MediaSelection("first.mp4", "Edit.mp4"))
                setMedia(MediaKind.AUDIO, MediaSelection("second.mp3", "Music.mp3"))
            }
            open(file) {
                val saved = settings.first()
                assertTrue(saved.english)
                assertTrue(saved.acknowledged)
                assertEquals(27, saved.volume)
                assertEquals(20L, saved.count)
                assertEquals("Edit.mp4", saved.videoName)
                assertEquals("Music.mp3", saved.audioName)
                resetCount()
                setMedia(MediaKind.VIDEO, null)
            }
            open(file) {
                val saved = settings.first()
                assertEquals(0L, saved.count)
                assertNull(saved.videoName)
                assertEquals("Music.mp3", saved.audioName)
                assertEquals(27, saved.volume)
                assertTrue(saved.english)
            }
        }
    }

    @Test
    fun volumeSettingStaysInRange() {
        runBlocking {
            open(File(temp.root, "test.preferences_pb")) {
                setVolume(-5)
                assertEquals(0, settings.first().volume)
                setVolume(102)
                assertEquals(100, settings.first().volume)
            }
        }
    }

    private suspend fun open(file: File, use: suspend SettingsPreferences.() -> Unit) {
        val job = SupervisorJob()
        val scope = CoroutineScope(Dispatchers.IO + job)
        // File.renameTo cannot replace an existing file on the Windows test host.
        val storage = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer) { file.toOkioPath() }
        val prefs = PreferenceDataStoreFactory.create(storage = storage, scope = scope)
        try {
            SettingsPreferences(prefs).use()
        } finally {
            job.cancelAndJoin()
        }
    }
}
