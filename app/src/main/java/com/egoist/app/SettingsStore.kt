package com.egoist.app

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.net.toUri
import androidx.datastore.preferences.preferencesDataStore
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private val Context.preferenceDataStore by preferencesDataStore("egoist")

internal data class MediaSources(val preferred: Uri, val bundled: Uri)

internal class SettingsStore(context: Context) {
    private val app = context.applicationContext
    private val prefs = SettingsPreferences(app.preferenceDataStore)
    private val mediaDirectory = File(app.filesDir, "media")

    val settings get() = prefs.settings

    suspend fun setEnglish(value: Boolean) = prefs.setEnglish(value)
    suspend fun setVolume(value: Int) = prefs.setVolume(value)
    suspend fun resetCount() = prefs.resetCount()
    suspend fun incrementCount() = prefs.incrementCount()
    suspend fun acknowledge() = prefs.acknowledge()

    suspend fun importMedia(kind: MediaKind, uri: Uri): Boolean = withContext(Dispatchers.IO) {
        mediaLock.withLock {
            var temporary: File? = null
            var destination: File? = null
            var committed = false
            try {
                val name = app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0)?.take(200) else null }
                if (!mediaDirectory.isDirectory && !mediaDirectory.mkdirs()) return@withLock false
                val staged = File.createTempFile("import-", ".tmp", mediaDirectory)
                temporary = staged
                app.contentResolver.openInputStream(uri)?.use { input ->
                    staged.outputStream().use { input.copyTo(it) }
                } ?: return@withLock false
                if (!usable(Uri.fromFile(staged), kind)) return@withLock false
                val file = File(mediaDirectory, "${UUID.randomUUID()}.media")
                destination = file
                Files.move(staged.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
                withContext(NonCancellable) {
                    prefs.setMedia(kind, MediaSelection(file.name, name.orEmpty()))
                    committed = true
                    cleanObsoleteCopies()
                }
                true
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                false
            } finally {
                temporary?.delete()
                if (!committed) destination?.delete()
            }
        }
    }

    suspend fun restoreMedia(kind: MediaKind) = withContext(Dispatchers.IO) {
        mediaLock.withLock {
            prefs.setMedia(kind, null)
            cleanObsoleteCopies()
        }
    }

    suspend fun purgeObsoleteMedia() = withContext(Dispatchers.IO) {
        mediaLock.withLock { cleanObsoleteCopies() }
    }

    suspend fun mediaSources(current: Settings, kind: MediaKind): MediaSources = withContext(Dispatchers.IO) {
        val optional = if (kind == MediaKind.VIDEO) "local_video" else "local_audio"
        val demo = if (kind == MediaKind.VIDEO) R.raw.demo_video else R.raw.demo_audio
        val local = stagedResource(app, optional, "raw")
        val bundled = "android.resource://${app.packageName}/${if (local != 0) local else demo}".toUri()
        val replacement = availableMediaFile(mediaDirectory, current.media(kind))?.let(Uri::fromFile)
        MediaSources(replacement ?: bundled, bundled)
    }

    private fun usable(uri: Uri, kind: MediaKind): Boolean {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(app, uri, null)
            val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            val prefix = if (kind == MediaKind.VIDEO) "video/" else "audio/"
            return (0 until extractor.trackCount).any { index ->
                val format = extractor.getTrackFormat(index)
                if (format.getString(MediaFormat.KEY_MIME)?.startsWith(prefix) != true ||
                    !format.containsKey(MediaFormat.KEY_DURATION) ||
                    format.getLong(MediaFormat.KEY_DURATION) <= 0 ||
                    codecs.findDecoderForFormat(format) == null
                ) return@any false
                extractor.selectTrack(index)
                val hasSamples = extractor.sampleSize > 0
                extractor.unselectTrack(index)
                hasSamples
            }
        } catch (_: IOException) {
            return false
        } catch (_: IllegalArgumentException) {
            return false
        } finally {
            extractor.release()
        }
    }

    private suspend fun cleanObsoleteCopies() {
        val current = settings.first()
        // Active players can still use the pair selected at session start.
        if (AppState.state.value.mode == Mode.PLAYING) return
        val keep = setOf(current.video?.file, current.audio?.file)
        mediaDirectory.listFiles()?.filter { it.name !in keep }?.forEach { it.delete() }
    }

    private companion object {
        val mediaLock = Mutex()
    }
}

internal fun localized(context: Context, english: Boolean): Context {
    val locale = Locale.forLanguageTag(if (english) "en" else "ru")
    val config = Configuration(context.resources.configuration).apply { setLocale(locale) }
    return context.createConfigurationContext(config)
}

internal fun bundledPortrait(context: Context): Int =
    stagedResource(context, "local_portrait", "drawable").takeIf { it != 0 } ?: R.drawable.stirner_portrait

// The private inputs are optional and are absent from distribution source builds.
@SuppressLint("DiscouragedApi")
private fun stagedResource(context: Context, name: String, type: String): Int =
    context.resources.getIdentifier(name, type, context.packageName)

internal fun usesDemonstrationMedia(context: Context, kind: MediaKind): Boolean =
    stagedResource(context, if (kind == MediaKind.VIDEO) "local_video" else "local_audio", "raw") == 0

internal fun availableMediaFile(directory: File, selection: MediaSelection?): File? {
    val name = selection?.file ?: return null
    if (name != File(name).name) return null
    return File(directory, name).takeIf { it.isFile && it.length() > 0 }
}
