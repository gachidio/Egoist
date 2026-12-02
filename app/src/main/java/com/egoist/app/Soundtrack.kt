package com.egoist.app

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioRouting
import android.media.AudioTrack
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import kotlin.math.roundToInt

@OptIn(UnstableApi::class)
internal class SoundtrackTrackHook {
    private val lock = Any()
    private var installer: ((AudioTrack) -> AudioTrack)? = null
    private var pendingTrack: AudioTrack? = null

    fun onTrackCreated(output: AudioTrack): AudioTrack {
        // Every AudioTrack starts strictly muted until exclusive speaker routing is verified.
        check(output.setVolume(0f) == AudioTrack.SUCCESS)
        val active = synchronized(lock) {
            val fn = installer
            if (fn == null) pendingTrack = output
            fn
        }
        return if (active != null) active(output) else output
    }

    fun attach(onTrack: (AudioTrack) -> AudioTrack) {
        val pending = synchronized(lock) {
            installer = onTrack
            val t = pendingTrack
            pendingTrack = null
            t
        }
        if (pending != null) {
            runCatching { onTrack(pending) }
        }
    }

    fun detach() {
        synchronized(lock) {
            installer = null
            pendingTrack = null
        }
    }
}

@OptIn(UnstableApi::class)
internal class PreparedSoundtrack(
    val uri: Uri,
    val player: ExoPlayer,
    val trackHook: SoundtrackTrackHook,
    private val standbyListener: Player.Listener,
) {
    @Volatile var failed: Boolean = false

    fun detachStandbyListener() {
        player.removeListener(standbyListener)
    }

    fun release() {
        trackHook.detach()
        runCatching { player.removeListener(standbyListener) }
        runCatching { player.release() }
    }
}

/**
 * Safely pre-initializes and pre-prepares a silent ExoPlayer while the service is armed so
 * soundtrack startup avoids cold MediaCodec/container initialization after a trigger.
 *
 * Safety invariants while standing by:
 *  - `handleAudioFocus = false`: NEVER requests audio focus before a confirmed trigger.
 *  - `playWhenReady = false` and `volume = 0f`: NEVER emits sound or interferes with other apps.
 *  - NEVER modifies system volume or audio routing before activation.
 *  - Released immediately upon disarm, error, or service destruction.
 */
@OptIn(UnstableApi::class)
internal class SoundtrackPreloader(context: Context) {
    private val app = context.applicationContext
    private val audioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .build()
    private var prepared: PreparedSoundtrack? = null

    fun warm(uri: Uri) {
        val existing = prepared
        if (existing != null) {
            if (!existing.failed && existing.uri == uri && existing.player.playbackState != Player.STATE_ENDED) {
                return
            }
            release()
        }
        try {
            val hook = SoundtrackTrackHook()
            val renderers = object : DefaultRenderersFactory(app) {
                @Suppress("DEPRECATION")
                override fun buildAudioSink(
                    context: Context,
                    enableFloatOutput: Boolean,
                    enableAudioTrackPlaybackParams: Boolean,
                ): AudioSink = DefaultAudioSink.Builder()
                    .setAudioTrackProvider { config, attributes, sessionId, trackContext ->
                        val output = DefaultAudioSink.AudioTrackProvider.DEFAULT
                            .getAudioTrack(config, attributes, sessionId, trackContext)
                        hook.onTrackCreated(output)
                    }
                    .build()
            }.setEnableDecoderFallback(true)

            // Pre-initialize ExoPlayer, playback thread, renderers, and MediaItem WITHOUT calling
            // prepare() while standing by so zero MediaCodec or AudioTrack resources are held idle
            // in the background across screen-off or other apps.
            val playback = ExoPlayer.Builder(app, renderers)
                .setAudioAttributes(audioAttributes, false)
                .setWakeMode(C.WAKE_MODE_NONE)
                .build()

            lateinit var holder: PreparedSoundtrack
            val listener = object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    holder.failed = true
                    if (prepared === holder) {
                        prepared = null
                        holder.release()
                    }
                }
            }
            holder = PreparedSoundtrack(uri, playback, hook, listener)
            playback.addListener(listener)
            playback.volume = 0f
            playback.playWhenReady = false
            playback.trackSelectionParameters = playback.trackSelectionParameters.buildUpon()
                .setDisabledTrackTypes(setOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_IMAGE, C.TRACK_TYPE_TEXT, C.TRACK_TYPE_METADATA))
                .build()
            playback.setMediaItem(MediaItem.fromUri(uri))
            prepared = holder
        } catch (_: RuntimeException) {
            release()
        }
    }

    fun acquire(uri: Uri): PreparedSoundtrack? {
        val current = prepared ?: return null
        prepared = null
        if (current.failed || current.uri != uri || current.player.playbackState == Player.STATE_ENDED) {
            current.release()
            return null
        }
        current.detachStandbyListener()
        return current
    }

    fun release() {
        val current = prepared ?: return
        prepared = null
        current.release()
    }
}

@OptIn(UnstableApi::class)
internal class Soundtrack(
    context: Context,
    private val uri: Uri,
    private val volumePercent: Int,
    private val onStarted: () -> Unit,
    private val onSpeakerUnavailable: (Boolean) -> Unit,
    private val onFinished: (PlaybackFailure?) -> Unit,
    private val prewarmed: PreparedSoundtrack? = null,
    private val latencyTrace: ActivationLatencyTrace? = null,
) {
    private val context = context.applicationContext
    private val audioManager = this.context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val audioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .build()
    private val platformAttributes = audioAttributes.audioAttributesV21.audioAttributes
    private val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(platformAttributes)
        .setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener({ change -> if (change < 0) finish(PlaybackFailure.FOCUS) }, main)
        .build()

    private val outputLock = Any()
    private val ownership = SpeakerVolumeOwnership()
    private var monitorThread: HandlerThread? = null
    private var monitor: Handler? = null
    private var track: AudioTrack? = null
    private var pendingSpeaker: Int? = null
    private var speakerSinceMs = 0L
    private var volumeSpeaker: Int? = null
    private var volumeReady = false
    private var trackGain = 0f
    private var unavailable: Boolean? = null
    private var interrupted = false
    private var terminating = false
    private var closed = false

    private var player: ExoPlayer? = null
    private var unusedPrewarmed: PreparedSoundtrack? = prewarmed
    private var activeTrackHook: SoundtrackTrackHook? = null
    private var retriedColdAfterPrewarm = false
    private var hasFocus = false
    private var hasStarted = false
    private var lastPositionMs = 0L
    private var devicesRegistered = false
    private var unregisterModeListener: (() -> Unit)? = null

    val positionMs: Long
        get() {
            if (hasStarted) {
                // The Media3 audio renderer supplies the media clock from the AudioTrack sink.
                lastPositionMs = maxOf(lastPositionMs, player?.currentPosition ?: 0L)
            }
            return lastPositionMs
        }

    private val routingListener = AudioRouting.OnRoutingChangedListener { routing ->
        synchronized(outputLock) {
            if (closed || terminating || routing !== track) return@OnRoutingChangedListener
            muteAndResetRoute()
        }
        checkRoute()
    }

    private val deviceListener = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = onDevicesChanged()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = onDevicesChanged()
    }

    private val poll = object : Runnable {
        override fun run() {
            checkRoute()
            val delayMs = synchronized(outputLock) {
                if (trackGain > 0f || volumePercent <= 0) ROUTE_CHECK_INTERVAL_MS else STARTUP_POLL_INTERVAL_MS
            }
            monitor?.postDelayed(this, delayMs)
        }
    }

    fun start() {
        if (closed || terminating || player != null) return
        latencyTrace?.markSoundtrackStart()
        try {
            if (audioManager.mode != AudioManager.MODE_NORMAL) {
                finish(PlaybackFailure.AUDIO_MODE)
                return
            }
            if (audioManager.requestAudioFocus(focusRequest) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                finish(PlaybackFailure.FOCUS)
                return
            }
            hasFocus = true
            latencyTrace?.markAudioFocusGranted()

            val thread = HandlerThread("Egoist Audio Route", Process.THREAD_PRIORITY_AUDIO).apply { start() }
            monitorThread = thread
            val handler = Handler(thread.looper)
            monitor = handler
            audioManager.registerAudioDeviceCallback(deviceListener, handler)
            devicesRegistered = true
            if (Build.VERSION.SDK_INT >= 31) runCatching {
                val modeListener = AudioManager.OnModeChangedListener { mode ->
                    if (mode != AudioManager.MODE_NORMAL) {
                        synchronized(outputLock) { interruptForAudioMode() }
                    }
                }
                audioManager.addOnModeChangedListener({ work -> handler.post(work) }, modeListener)
                unregisterModeListener = { audioManager.removeOnModeChangedListener(modeListener) }
            }

            val warm = unusedPrewarmed?.takeIf {
                !it.failed && it.uri == uri && it.player.playbackState != Player.STATE_ENDED
            }
            unusedPrewarmed?.let { if (it !== warm) it.release() }
            unusedPrewarmed = null

            attachAndPlay(handler, warm)
            handler.post(poll)
        } catch (error: RuntimeException) {
            Log.w(TAG, "stage=start type=${error.javaClass.simpleName}")
            finish(PlaybackFailure.STARTUP)
        }
    }

    private fun attachAndPlay(handler: Handler, warm: PreparedSoundtrack?) {
        val usedPrewarm = warm != null
        val playback = if (warm != null) {
            activeTrackHook = warm.trackHook
            warm.trackHook.attach { output -> installTrack(output, handler) }
            warm.player.apply { setWakeMode(C.WAKE_MODE_LOCAL) }
        } else {
            val renderers = object : DefaultRenderersFactory(context) {
                // PCM-only sink, so one tracked AudioTrack controls every decoded soundtrack.
                @Suppress("DEPRECATION")
                override fun buildAudioSink(
                    context: Context,
                    enableFloatOutput: Boolean,
                    enableAudioTrackPlaybackParams: Boolean,
                ): AudioSink = DefaultAudioSink.Builder()
                    .setAudioTrackProvider { config, attributes, sessionId, trackContext ->
                        val output = DefaultAudioSink.AudioTrackProvider.DEFAULT
                            .getAudioTrack(config, attributes, sessionId, trackContext)
                        installTrack(output, handler)
                    }
                    .build()
            }.setEnableDecoderFallback(true)

            ExoPlayer.Builder(context, renderers)
                .setAudioAttributes(audioAttributes, false)
                .setWakeMode(C.WAKE_MODE_LOCAL)
                .build()
        }
        player = playback
        playback.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (player !== playback) return
                when (playbackState) {
                    Player.STATE_IDLE, Player.STATE_BUFFERING -> Unit
                    Player.STATE_READY -> if (!playback.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO)) {
                        finish(PlaybackFailure.FORMAT)
                    }
                    Player.STATE_ENDED -> {
                        // A very short file can end before the first position notification.
                        if (playback.duration > 0 && playback.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO)) {
                            notifyStarted()
                        }
                        finish(if (hasStarted) null else PlaybackFailure.FORMAT)
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (player !== playback) return
                Log.w(TAG, "stage=player prewarm=$usedPrewarm code=${error.errorCode}")
                if (usedPrewarm && !hasStarted && !retriedColdAfterPrewarm) {
                    retriedColdAfterPrewarm = true
                    main.post {
                        if (closed || terminating || player !== playback) return@post
                        activeTrackHook?.detach()
                        activeTrackHook = null
                        player = null
                        runCatching { playback.release() }
                        runCatching { attachAndPlay(handler, warm = null) }
                            .onFailure { finish(playbackFailureForCode(error.errorCode)) }
                    }
                    return
                }
                finish(playbackFailureForCode(error.errorCode))
            }
        })
        playback.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioPositionAdvancing(eventTime: AnalyticsListener.EventTime, playoutStartSystemTimeMs: Long) {
                if (player !== playback) return
                latencyTrace?.markAudioPositionAdvancing()
                monitor?.post { checkRoute() }
                notifyStarted()
            }
        })

        // Keep the sink gain at zero. Only the verified native AudioTrack receives audible gain.
        playback.volume = 0f
        if (!usedPrewarm) {
            playback.trackSelectionParameters = playback.trackSelectionParameters.buildUpon()
                .setDisabledTrackTypes(setOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_IMAGE, C.TRACK_TYPE_TEXT, C.TRACK_TYPE_METADATA))
                .build()
            playback.setMediaItem(MediaItem.fromUri(uri))
        } else if (playback.currentPosition != 0L) {
            playback.seekTo(0L)
        }
        playback.prepare()
        playback.play()
        latencyTrace?.markPlayerPlayCalled(prewarmed = usedPrewarm)
        Log.i(TAG, "stage=play_called prewarm=$usedPrewarm")
    }

    fun close() {
        synchronized(outputLock) {
            if (closed) return
            closed = true
            muteAndResetRoute(force = true)
            restoreVolume()
            track?.let { output -> runCatching { output.removeOnRoutingChangedListener(routingListener) } }
            track = null
        }
        activeTrackHook?.detach()
        activeTrackHook = null
        unusedPrewarmed?.release()
        unusedPrewarmed = null
        if (devicesRegistered) runCatching { audioManager.unregisterAudioDeviceCallback(deviceListener) }
        runCatching { unregisterModeListener?.invoke() }
        monitor?.removeCallbacksAndMessages(null)
        monitorThread?.quitSafely()
        if (hasFocus) runCatching { audioManager.abandonAudioFocusRequest(focusRequest) }
        val playback = player
        if (hasStarted && playback != null) runCatching {
            lastPositionMs = maxOf(lastPositionMs, playback.currentPosition)
        }
        player = null
        if (playback != null) runCatching { playback.release() }
    }

    private fun finish(failure: PlaybackFailure?) {
        val outcome = synchronized(outputLock) {
            if (closed || terminating) return
            terminating = true
            muteAndResetRoute(force = true)
            if (interrupted) PlaybackFailure.AUDIO_MODE else failure
        }
        // Leave Media3's listener dispatch before release or creating a replacement player.
        main.post {
            if (closed) return@post
            close()
            if (outcome != null) Log.w(TAG, "stage=end kind=$outcome")
            onFinished(outcome)
        }
    }

    private fun notifyStarted() {
        if (hasStarted || synchronized(outputLock) { closed || terminating || interrupted }) return
        hasStarted = true
        onStarted()
    }

    private fun installTrack(output: AudioTrack, handler: Handler): AudioTrack = synchronized(outputLock) {
        try {
            check(output.setVolume(0f) == AudioTrack.SUCCESS)
            if (!closed && !terminating && !interrupted) {
                muteAndResetRoute()
                track?.let { previous -> runCatching { previous.removeOnRoutingChangedListener(routingListener) } }
                preferSpeaker(output)
                output.addOnRoutingChangedListener(routingListener, handler)
                track = output
            }
            output
        } catch (error: RuntimeException) {
            output.release()
            throw error
        }
    }

    private fun onDevicesChanged() {
        synchronized(outputLock) {
            if (closed || terminating || interrupted) return
            muteAndResetRoute()
            track?.let(::preferSpeaker)
        }
        checkRoute()
    }

    private fun preferSpeaker(output: AudioTrack) {
        runCatching {
            val outputs = availableOutputs()
            val speaker = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                ?: outputs.firstOrNull { isBuiltInSpeaker(it.type) }
            if (speaker != null && output.preferredDevice?.id != speaker.id) output.setPreferredDevice(speaker)
        }
    }

    private fun checkRoute() {
        synchronized(outputLock) {
            if (closed || terminating || interrupted) return
            if (runCatching { audioManager.mode }.getOrNull() != AudioManager.MODE_NORMAL) {
                interruptForAudioMode()
                return
            }

            val output = track ?: return
            val speaker = runCatching { speakerFor(output) }.getOrNull()
            if (speaker == null) {
                muteAndResetRoute()
                if (output.playState == AudioTrack.PLAYSTATE_PLAYING) reportAvailability(false)
                return
            }

            val now = SystemClock.elapsedRealtime()
            if (pendingSpeaker != speaker) {
                muteAndResetRoute()
                pendingSpeaker = speaker
                speakerSinceMs = now
                return
            }
            if (now - speakerSinceMs < ROUTE_SETTLE_MS) return

            val completeRoute = Build.VERSION.SDK_INT >= 36
            val systemVolumeReady = runCatching {
                musicVolumeTargets(speaker) && prepareVolume(output, speaker)
            }.getOrDefault(false)
            val gain = soundtrackTrackGain(volumePercent, systemVolumeReady, completeRoute)
            if (gain == null) {
                muteAndResetRoute()
                reportAvailability(false)
                return
            }
            if (trackGain != gain) {
                val updated = runCatching {
                    // Recheck actual and volume routes independently after any global write.
                    if (speakerFor(output) != speaker) return@runCatching false
                    val verifiedGain = soundtrackTrackGain(
                        volumePercent,
                        systemVolumeReady && musicVolumeTargets(speaker),
                        completeRoute,
                    ) ?: return@runCatching false
                    if (output.setVolume(verifiedGain) != AudioTrack.SUCCESS) return@runCatching false
                    trackGain = verifiedGain
                    true
                }.getOrDefault(false)
                if (!updated) {
                    muteAndResetRoute(force = true)
                    reportAvailability(false)
                    return
                }
                if (trackGain > 0f || volumePercent <= 0) {
                    latencyTrace?.markSpeakerRouteVerified()
                }
            }
            reportAvailability(true)
        }
    }

    private fun interruptForAudioMode() {
        if (closed || terminating || interrupted) return
        interrupted = true
        muteAndResetRoute(force = true)
        main.post { finish(PlaybackFailure.AUDIO_MODE) }
    }

    private fun speakerFor(output: AudioTrack): Int? {
        if (output.playState != AudioTrack.PLAYSTATE_PLAYING) return null
        val completeRoute = Build.VERSION.SDK_INT >= 36
        val actualRoutes = if (Build.VERSION.SDK_INT >= 36) {
            output.routedDevices.map { it.id }
        } else {
            listOfNotNull(output.routedDevice?.id)
        }
        val outputs = availableOutputs()
        return verifiedSpeakerId(
            actualRoutes,
            speakerIds(outputs),
            if (completeRoute) null else musicRouteIds(),
            !completeRoute && hasOnlySpeakerMediaOutput(outputs),
            actualRouteIsComplete = completeRoute,
        )
    }

    private fun prepareVolume(output: AudioTrack, speaker: Int): Boolean {
        val previousSpeaker = volumeSpeaker
        if (previousSpeaker != null) {
            if (previousSpeaker != speaker) return false
            val current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            val volumeWasSet = ownership.hasChange
            val original = ownership.originalIfOwned(current)
            // If the route changed during our write, wait to read its result on the same speaker.
            if (!volumeReady && volumeWasSet) volumeReady = original != null
            return volumeReady
        }

        val min = audioManager.getStreamMinVolume(AudioManager.STREAM_MUSIC)
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val desired = min + ((max - min) * (volumePercent.coerceIn(0, 100) / 100f)).roundToInt()
        if (!musicVolumeTargets(speaker)) return false
        val current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (current == desired || audioManager.isStreamMute(AudioManager.STREAM_MUSIC)) {
            // A pre-existing system mute has an underlying index that public APIs do not expose.
            volumeSpeaker = speaker
            volumeReady = true
            return true
        }
        if (audioManager.isVolumeFixed || speakerFor(output) != speaker || !musicVolumeTargets(speaker)) return false
        volumeSpeaker = speaker
        val beforeWrite = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (beforeWrite != current) {
            // Honor a user adjustment that arrived while the initial volume was being prepared.
            volumeReady = true
            return true
        }
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, desired, 0)
        ownership.recordChange(beforeWrite, desired)
        if (musicVolumeTargets(speaker)) {
            volumeReady = ownership.originalIfOwned(audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)) != null
        }
        return volumeReady
    }

    private fun restoreVolume() {
        val speaker = volumeSpeaker ?: return
        if (!ownership.hasChange) return
        runCatching {
            if (!musicVolumeTargets(speaker)) return
            val current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            val original = ownership.originalIfOwned(current) ?: return
            if (musicVolumeTargets(speaker)) audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, original, 0)
        }.onFailure { Log.w(TAG, "stage=restore_volume type=${it.javaClass.simpleName}") }
    }

    private fun musicVolumeTargets(speaker: Int): Boolean {
        val outputs = availableOutputs()
        return audioManager.mode == AudioManager.MODE_NORMAL && speaker in speakerIds(outputs) &&
            musicVolumeTargetsSpeaker(speaker, musicRouteIds(), hasOnlySpeakerMediaOutput(outputs))
    }

    private fun availableOutputs(): Array<AudioDeviceInfo> = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)

    private fun speakerIds(outputs: Array<AudioDeviceInfo>): Set<Int> = outputs
        .filter { isBuiltInSpeaker(it.type) }
        .mapTo(mutableSetOf()) { it.id }

    private fun musicRouteIds(): List<Int>? = if (Build.VERSION.SDK_INT >= 33) {
        audioManager.getAudioDevicesForAttributes(platformAttributes).map { it.id }
    } else {
        null
    }

    private fun hasOnlySpeakerMediaOutput(outputs: Array<AudioDeviceInfo>): Boolean {
        val mediaOutputs = outputs.filterNot {
            it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE || it.type == AudioDeviceInfo.TYPE_TELEPHONY
        }
        // Some handsets expose their speaker and its protected-volume mode as two logical ports.
        return mediaOutputs.isNotEmpty() && mediaOutputs.all { isBuiltInSpeaker(it.type) } &&
            mediaOutputs.distinctBy { it.type }.size == mediaOutputs.size
    }

    private fun isBuiltInSpeaker(type: Int): Boolean = type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ||
        (Build.VERSION.SDK_INT >= 30 && type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE)

    private fun muteAndResetRoute(force: Boolean = false) {
        if (trackGain != 0f || force) track?.let { output ->
            val muted = runCatching { output.setVolume(0f) == AudioTrack.SUCCESS }.getOrDefault(false)
            if (!muted) runCatching { output.pause() }
        }
        trackGain = 0f
        pendingSpeaker = null
    }

    private fun reportAvailability(available: Boolean) {
        val nowUnavailable = !available
        if (unavailable == nowUnavailable) return
        unavailable = nowUnavailable
        main.post {
            val isCurrent = synchronized(outputLock) { !closed && !terminating && !interrupted && unavailable == nowUnavailable }
            if (isCurrent) onSpeakerUnavailable(nowUnavailable)
        }
    }

    private companion object {
        const val TAG = "EgoistSoundtrack"
        const val STARTUP_POLL_INTERVAL_MS = 10L
        const val ROUTE_SETTLE_MS = 20L
        const val ROUTE_CHECK_INTERVAL_MS = 35L
    }
}

internal enum class PlaybackFailure {
    INPUT, FORMAT, DECODER, OUTPUT, FOCUS, AUDIO_MODE, STARTUP;

    fun retryBundledSoundtrack(usingBundled: Boolean, audioStarted: Boolean): Boolean =
        !usingBundled && !audioStarted && (this == INPUT || this == FORMAT || this == DECODER)
}

internal fun playbackFailureForCode(code: Int): PlaybackFailure = when (code) {
    PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
    PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
    PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
    PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
    -> PlaybackFailure.INPUT

    PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
    PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
    PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
    PlaybackException.ERROR_CODE_DRM_CONTENT_ERROR,
    -> PlaybackFailure.FORMAT

    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
    PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
    -> PlaybackFailure.DECODER

    PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED,
    PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
    PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
    PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_INIT_FAILED,
    PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_WRITE_FAILED,
    -> PlaybackFailure.OUTPUT

    else -> PlaybackFailure.STARTUP
}

internal fun verifiedSpeakerId(
    actualRoutes: List<Int>,
    builtInSpeakerIds: Set<Int>,
    reportedMusicRoute: List<Int>?,
    onlySpeakerMediaOutput: Boolean,
    actualRouteIsComplete: Boolean = false,
): Int? {
    val speaker = actualRoutes.singleOrNull()?.takeIf { it in builtInSpeakerIds } ?: return null
    // Older Android releases expose only the primary AudioTrack route, so corroborate it.
    return speaker.takeIf {
        actualRouteIsComplete || musicVolumeTargetsSpeaker(speaker, reportedMusicRoute, onlySpeakerMediaOutput)
    }
}

internal fun musicVolumeTargetsSpeaker(
    speaker: Int,
    reportedMusicRoute: List<Int>?,
    onlySpeakerMediaOutput: Boolean,
): Boolean = if (reportedMusicRoute == null) onlySpeakerMediaOutput else reportedMusicRoute.singleOrNull() == speaker

internal fun soundtrackTrackGain(
    volumePercent: Int,
    systemVolumeReady: Boolean,
    actualRouteIsComplete: Boolean,
): Float? = when {
    volumePercent <= 0 -> 0f
    systemVolumeReady -> 1f
    actualRouteIsComplete -> volumePercent.coerceAtMost(100) / 100f
    else -> null
}

internal class SpeakerVolumeOwnership {
    private data class Change(val original: Int, val applied: Int)

    private var change: Change? = null
    val hasChange: Boolean get() = change != null

    fun recordChange(previous: Int, applied: Int) {
        if (previous != applied) change = Change(previous, applied)
    }

    fun originalIfOwned(current: Int): Int? {
        val recorded = change ?: return null
        if (current == recorded.applied) return recorded.original
        change = null
        return null
    }
}
