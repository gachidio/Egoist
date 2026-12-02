package com.egoist.app

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.Log as Media3Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

@OptIn(UnstableApi::class)
internal class EditSession(
    private val context: Context,
    val id: Long,
    val english: Boolean,
    private val videoSources: MediaSources,
    private val audioSources: MediaSources,
    private val volume: Int,
    private val onStarted: () -> Unit,
    private val onSpeakerUnavailable: (Boolean) -> Unit,
    private val onVideoUnavailable: () -> Unit,
    private val onFinished: (PlaybackFailure?) -> Unit,
    private var prewarmedSoundtrack: PreparedSoundtrack? = null,
    private val latencyTrace: ActivationLatencyTrace? = null,
) {
    private val main = Handler(Looper.getMainLooper())
    private var soundtrack: Soundtrack? = null
    private var soundtrackAttempt = 0
    private var player: ExoPlayer? = null
    private var view: VideoViewport? = null
    private var videoUri = videoSources.preferred
    private val mutableVideoUnavailable = MutableStateFlow(false)
    val videoUnavailable = mutableVideoUnavailable.asStateFlow()
    private var audioStarted = false
    private var needsAlignment = true
    private var closed = false
    var automaticPresentation = true
        private set

    fun dismissPresentation() {
        automaticPresentation = false
    }

    fun start() {
        if (soundtrackAttempt == 0) startSoundtrack(audioSources.preferred)
    }

    private fun startSoundtrack(uri: Uri) {
        if (closed) return
        val attempt = ++soundtrackAttempt
        val usingBundled = uri == audioSources.bundled
        val warm = if (attempt == 1) prewarmedSoundtrack?.also { prewarmedSoundtrack = null } else null
        val audio = Soundtrack(
            context, uri, volume,
            onStarted = {
                if (isCurrentSoundtrack(attempt) && !audioStarted) {
                    audioStarted = true
                    onStarted()
                    alignAndPlay()
                }
            },
            onSpeakerUnavailable = { unavailable ->
                if (isCurrentSoundtrack(attempt)) onSpeakerUnavailable(unavailable)
            },
            onFinished = finished@ { failure ->
                if (!isCurrentSoundtrack(attempt)) return@finished
                soundtrack = null
                if (failure?.retryBundledSoundtrack(usingBundled, audioStarted) == true) {
                    onSpeakerUnavailable(false)
                    Log.i(TAG, "stage=fallback media=audio kind=$failure")
                    startSoundtrack(audioSources.bundled)
                } else {
                    onFinished(failure)
                }
            },
            prewarmed = warm,
            latencyTrace = if (attempt == 1) latencyTrace else null,
        )
        soundtrack = audio
        audio.start()
    }

    private fun isCurrentSoundtrack(attempt: Int): Boolean = !closed && soundtrackAttempt == attempt

    fun attach(newView: VideoViewport) {
        if (closed || videoUnavailable.value || view === newView) return
        releaseVideo()
        view = newView
        startVideo()
    }

    fun detach(oldView: VideoViewport) {
        if (view !== oldView) return
        releaseVideo()
        view = null
    }

    private fun startVideo() {
        val attached = view ?: return
        val uri = videoUri
        try {
            val renderers = DefaultRenderersFactory(context).setEnableDecoderFallback(true)
            val video = ExoPlayer.Builder(context, renderers).build()
            player = video
            needsAlignment = true
            video.repeatMode = Player.REPEAT_MODE_ONE
            video.volume = 0f
            video.trackSelectionParameters = video.trackSelectionParameters.buildUpon()
                .setDisabledTrackTypes(setOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_TEXT, C.TRACK_TYPE_METADATA, C.TRACK_TYPE_IMAGE))
                .build()
            video.addListener(object : Player.Listener {
                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (player === video) attached.setVideoSize(videoSize)
                }

                override fun onRenderedFirstFrame() {
                    if (player === video) {
                        latencyTrace?.markFirstVideoFrame()
                        attached.showVideo()
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (player !== video || playbackState != Player.STATE_READY) return
                    if (video.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) {
                        alignAndPlay()
                    } else {
                        scheduleVideoFailure(video, uri, PlaybackFailure.FORMAT)
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    scheduleVideoFailure(video, uri, playbackFailureForCode(error.errorCode), error.errorCode)
                }
            })
            video.setMediaItem(MediaItem.fromUri(uri))
            video.setVideoTextureView(attached.texture)
            video.prepare()
        } catch (error: RuntimeException) {
            Log.w(TAG, "stage=start media=video type=${error.javaClass.simpleName}")
            failVideo(uri, PlaybackFailure.STARTUP)
        }
    }

    private fun scheduleVideoFailure(video: ExoPlayer, uri: Uri, failure: PlaybackFailure, code: Int? = null) {
        // A destroyed surface or a newer player invalidates callbacks from this decoder.
        main.post {
            if (!closed && player === video) failVideo(uri, failure, code)
        }
    }

    private fun failVideo(uri: Uri, failure: PlaybackFailure, code: Int? = null) {
        val usingBundled = uri == videoSources.bundled
        Log.w(TAG, "stage=player media=video bundled=$usingBundled kind=$failure code=$code")
        releaseVideo()
        if (!usingBundled) {
            videoUri = videoSources.bundled
            startVideo()
        } else {
            mutableVideoUnavailable.value = true
            onVideoUnavailable()
        }
    }

    private fun releaseVideo() {
        val video = player
        player = null
        view?.let { viewport ->
            runCatching { video?.clearVideoTextureView(viewport.texture) }
            viewport.resetVideo()
        }
        if (video != null) runCatching { video.release() }
    }

    private fun alignAndPlay() {
        val video = player ?: return
        if (closed || view == null || !audioStarted || video.playbackState != Player.STATE_READY) return
        if (needsAlignment) {
            needsAlignment = false
            val position = soundtrack?.positionMs ?: 0L
            video.seekTo(videoPosition(position, video.duration))
        }
        video.play()
    }

    fun close() {
        if (closed) return
        closed = true
        prewarmedSoundtrack?.release()
        prewarmedSoundtrack = null
        soundtrack?.close()
        soundtrack = null
        releaseVideo()
        view = null
    }

    private companion object {
        const val TAG = "EgoistEdit"

        init {
            // Media3 exceptions can contain local URIs. Log their numeric codes at our listeners.
            Media3Log.setLogLevel(Media3Log.LOG_LEVEL_OFF)
        }
    }
}
