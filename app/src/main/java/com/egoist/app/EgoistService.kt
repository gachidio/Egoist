package com.egoist.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

class EgoistService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val machine = AppState.machine
    private lateinit var store: SettingsStore
    private lateinit var monitor: SpeechMonitor
    private lateinit var notificationManager: NotificationManager
    private lateinit var soundtrackPreloader: SoundtrackPreloader
    private var microphoneJob: Job? = null
    private val microphoneLock = Mutex()
    private var microphoneGeneration = 0L
    private var prepareJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var foreground = false
    private var english = false
    private var channelLanguage: Boolean? = null

    private data class PreparedMediaConfig(
        val settings: Settings,
        val video: MediaSources,
        val audio: MediaSources,
    )
    private var cachedMedia: PreparedMediaConfig? = null

    private val displayReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = tryPresent()
    }

    override fun onCreate() {
        super.onCreate()
        store = SettingsStore(this)
        monitor = SpeechMonitor(applicationContext)
        notificationManager = getSystemService(NotificationManager::class.java)
        soundtrackPreloader = SoundtrackPreloader(applicationContext)
        ensureNotificationChannel()
        ContextCompat.registerReceiver(
            this,
            displayReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        scope.launch {
            store.settings.collect { settings ->
                val video = store.mediaSources(settings, MediaKind.VIDEO)
                val audio = store.mediaSources(settings, MediaKind.AUDIO)
                cachedMedia = PreparedMediaConfig(settings, video, audio)
                if (english != settings.english) {
                    english = settings.english
                    ensureNotificationChannel()
                    refreshNotification()
                }
                if (machine.state.value.armed && machine.sessionId == null) {
                    soundtrackPreloader.warm(audio.preferred)
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ARM -> arm()
            PLAY -> beginEdit(automatic = false)
            STOP -> {
                val id = intent.getLongExtra(EDIT_ID, NO_EDIT_ID)
                val current = machine.sessionId
                if (current != null && (id == NO_EDIT_ID || id == current)) finishEdit(current)
                else stopIfIdle()
            }
            DISARM -> stopMonitoring()
            else -> stopMonitoring()
        }
        return START_NOT_STICKY
    }

    private fun arm() {
        if (machine.state.value.armed || machine.sessionId != null) {
            if (foreground) promote()
            return
        }
        if (!hasMicrophonePermission()) {
            fail(R.string.error_permission)
            return
        }
        if (!machine.arm()) return
        if (!promote()) return
        keepCpuAwake()
        Log.i(TAG, "stage=arm")
        cachedMedia?.let { soundtrackPreloader.warm(it.audio.preferred) }
        listen()
    }

    private fun listen() {
        val generation = ++microphoneGeneration
        microphoneJob = scope.launch {
            var unexpectedExits = 0
            while (isCurrentRecording(generation)) {
                var triggered = false
                microphoneLock.withLock {
                    if (!isCurrentRecording(generation)) return@withLock
                    if (!hasMicrophonePermission()) {
                        fail(R.string.error_permission)
                        return@withLock
                    }
                    try {
                        monitor.listen(
                            onReady = {
                                if (isCurrentRecording(generation)) {
                                    unexpectedExits = 0
                                    machine.listening()
                                    refreshNotification()
                                    Log.i(TAG, "stage=listen_ready gen=$generation")
                                }
                            },
                            onTrigger = { trace ->
                                if (isCurrentRecording(generation)) {
                                    triggered = true
                                    Log.i(TAG, "stage=trigger gen=$generation path=${trace.triggerPath}")
                                    beginEdit(automatic = true, latencyTrace = trace)
                                }
                            },
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Log.w(TAG, "stage=listen_error type=${error.javaClass.simpleName}")
                        if (isCurrentRecording(generation)) fail(R.string.error_microphone)
                        return@withLock
                    } catch (error: LinkageError) {
                        Log.w(TAG, "stage=listen_error type=${error.javaClass.simpleName}")
                        if (isCurrentRecording(generation)) fail(R.string.error_microphone)
                        return@withLock
                    }
                }
                if (triggered || !isCurrentRecording(generation)) break
                unexpectedExits++
                Log.w(TAG, "stage=listen_unexpected_exit count=$unexpectedExits")
                if (unexpectedExits >= MAX_UNEXPECTED_LISTEN_EXITS) {
                    if (isCurrentRecording(generation)) fail(R.string.error_microphone)
                    break
                }
                delay(LISTEN_RECOVERY_DELAY_MS)
            }
        }
    }

    private fun isCurrentRecording(generation: Long): Boolean =
        generation == microphoneGeneration && machine.state.value.armed && machine.sessionId == null

    private fun stopRecording() {
        microphoneGeneration++
        monitor.requestImmediateStop()
        microphoneJob?.cancel()
    }

    private fun beginEdit(automatic: Boolean, latencyTrace: ActivationLatencyTrace? = null) {
        val trace = latencyTrace ?: ActivationLatencyTrace()
        trace.markServiceBeginEdit()
        val id = machine.begin(automatic) ?: run {
            if (!automatic && foreground) promote()
            return
        }
        if (!promote()) return
        keepCpuAwake()
        Log.i(TAG, "stage=begin_edit id=$id auto=$automatic mainVisible=${AppState.mainVisible}")
        // Immediately stop AudioRecord so HAL releases within ~5-15 ms before audio focus / AudioTrack start.
        stopRecording()
        prepareJob = scope.launch {
            withTimeoutOrNull(RECORDER_RELEASE_WAIT_MS) {
                microphoneLock.withLock { }
            }
            if (machine.sessionId != id) return@launch
            try {
                val config = cachedMedia ?: run {
                    val settings = store.settings.first()
                    val video = store.mediaSources(settings, MediaKind.VIDEO)
                    val audio = store.mediaSources(settings, MediaKind.AUDIO)
                    PreparedMediaConfig(settings, video, audio).also { cachedMedia = it }
                }
                if (machine.sessionId != id) return@launch
                launchEditSession(id, config, trace)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "stage=prepare_edit type=${error.javaClass.simpleName}")
                finishEdit(id, R.string.error_playback)
            }
        }
    }

    private fun launchEditSession(id: Long, config: PreparedMediaConfig, trace: ActivationLatencyTrace) {
        val settings = config.settings
        val video = config.video
        val audio = config.audio
        if (settings.audio != null && audio.preferred == audio.bundled) {
            Log.i(TAG, "stage=fallback media=audio kind=INPUT")
        }
        if (settings.video != null && video.preferred == video.bundled) {
            Log.i(TAG, "stage=fallback media=video kind=INPUT")
        }
        if (english != settings.english) {
            english = settings.english
            ensureNotificationChannel()
        }
        val prewarmed = soundtrackPreloader.acquire(audio.preferred)
        val session = EditSession(
            applicationContext, id, english, video, audio, settings.volume,
            onStarted = {
                if (machine.audioStarted(id)) {
                    persistence.launch { runCatching { store.incrementCount() } }
                }
            },
            onSpeakerUnavailable = { unavailable ->
                machine.speakerUnavailable(id, unavailable)
                refreshNotification()
            },
            onVideoUnavailable = {
                if (machine.sessionId == id) refreshNotification()
            },
            onFinished = { failure ->
                finishEdit(id, failure?.messageResource())
            },
            prewarmedSoundtrack = prewarmed,
            latencyTrace = trace,
        )
        activeEdit = session
        // Start soundtrack immediately (before video presentation and notification IPC) so audio never waits on UI.
        session.start()
        tryPresent()
        refreshNotification()
    }

    private fun tryPresent() {
        val session = activeEdit ?: return
        if (session.id != machine.sessionId || !session.automaticPresentation) return
        if (AppState.mainVisible || AndroidSettings.canDrawOverlays(this)) {
            EditActivity.present(this, session.id)
        }
    }

    private fun finishEdit(id: Long, error: Int? = null) {
        if (machine.sessionId != id) return
        closeEdit()
        if (!machine.finish(id, error)) return
        purgeObsoleteMedia()
        if (machine.state.value.armed) {
            cachedMedia?.let { soundtrackPreloader.warm(it.audio.preferred) }
            if (promote()) listen()
        } else {
            soundtrackPreloader.release()
            stopIfIdle()
        }
    }

    private fun closeEdit() {
        prepareJob?.cancel()
        prepareJob = null
        val session = activeEdit
        activeEdit = null
        session?.close()
    }

    private fun stopMonitoring() {
        stopRecording()
        closeEdit()
        soundtrackPreloader.release()
        machine.disarm()
        purgeObsoleteMedia()
        stopIfIdle()
    }

    private fun fail(error: Int) {
        stopRecording()
        closeEdit()
        soundtrackPreloader.release()
        machine.error(error)
        purgeObsoleteMedia()
        stopIfIdle()
    }

    private fun purgeObsoleteMedia() {
        val files = store
        persistence.launch { runCatching { files.purgeObsoleteMedia() } }
    }

    private fun stopIfIdle() {
        if (machine.state.value.armed || machine.sessionId != null) return
        soundtrackPreloader.release()
        releaseWakeLock()
        if (foreground) stopForeground(STOP_FOREGROUND_REMOVE)
        foreground = false
        stopSelf()
    }

    private fun hasMicrophonePermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun promote(): Boolean {
        val current = machine.state.value
        var types = 0
        if (current.armed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        if (current.mode == Mode.PLAYING) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        val notification = buildNotification()
        return try {
            startForeground(NOTIFICATION_ID, notification, types)
            foreground = true
            true
        } catch (error: RuntimeException) {
            if (foreground) {
                // Service is already promoted in foreground; keep it alive and refresh notification
                // rather than tearing down an armed background session on FGS type-update restrictions.
                Log.w(TAG, "stage=promote_fallback type=${error.javaClass.simpleName}")
                runCatching { notificationManager.notify(NOTIFICATION_ID, notification) }
                true
            } else {
                Log.w(TAG, "stage=promote_failed type=${error.javaClass.simpleName}")
                fail(R.string.error_start)
                false
            }
        }
    }

    private fun ensureNotificationChannel() {
        if (channelLanguage == english) return
        val strings = localized(this, english)
        notificationManager.createNotificationChannel(
            NotificationChannel(CHANNEL, strings.getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW)
        )
        channelLanguage = english
    }

    private fun refreshNotification() {
        if (foreground) notificationManager.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val current = machine.state.value
        val strings = localized(this, english)
        ensureNotificationChannel()
        val message = when (current.mode) {
            Mode.PLAYING -> R.string.notification_playing
            Mode.LISTENING -> R.string.notification_listening
            else -> R.string.status_starting
        }
        val session = activeEdit
        val content = if (session != null) EditActivity.intent(this, session.id) else
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val open = PendingIntent.getActivity(
            this, (session?.id ?: 0L).toInt(), content,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(strings.getString(message))
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (current.mode == Mode.PLAYING) {
            builder.addAction(0, strings.getString(R.string.action_stop), commandIntent(STOP, machine.sessionId))
        }
        when {
            current.speakerUnavailable -> builder.setSubText(strings.getString(R.string.speaker_unavailable))
            session?.videoUnavailable?.value == true -> builder.setSubText(strings.getString(R.string.video_unavailable))
        }
        builder.addAction(0, strings.getString(R.string.action_deactivate), commandIntent(DISARM))
        return builder.build()
    }

    private fun commandIntent(command: String, editId: Long? = null): PendingIntent =
        PendingIntent.getService(
            this, editId?.toInt() ?: 0, serviceIntent(this, command, editId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    @SuppressLint("WakelockTimeout") // Explicitly owned by the active foreground session.
    private fun keepCpuAwake() {
        if (wakeLock != null) return
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:active")
            .apply {
                setReferenceCounted(false)
                acquire()
            }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    override fun onDestroy() {
        stopRecording()
        closeEdit()
        soundtrackPreloader.release()
        scope.cancel()
        releaseWakeLock()
        unregisterReceiver(displayReceiver)
        if (machine.state.value.armed || machine.sessionId != null) machine.disarm()
        persistence.launch {
            microphoneLock.withLock { monitor.close() }
        }
        super.onDestroy()
    }

    companion object {
        internal const val ARM = "com.egoist.app.ARM"
        internal const val DISARM = "com.egoist.app.DISARM"
        internal const val PLAY = "com.egoist.app.PLAY"
        internal const val STOP = "com.egoist.app.STOP"
        private const val EDIT_ID = "edit_id"
        private const val NO_EDIT_ID = -1L
        private const val TAG = "EgoistService"
        private const val CHANNEL = "egoist-active"
        private const val NOTIFICATION_ID = 1
        private const val RECORDER_RELEASE_WAIT_MS = 120L
        private const val LISTEN_RECOVERY_DELAY_MS = 250L
        private const val MAX_UNEXPECTED_LISTEN_EXITS = 3

        private val persistence = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        // The session uses application context. It detaches the view on Activity stop.
        @SuppressLint("StaticFieldLeak")
        internal var activeEdit: EditSession? = null
            private set

        private fun serviceIntent(context: Context, command: String, editId: Long?): Intent =
            Intent(context, EgoistService::class.java).setAction(command).apply {
                if (editId != null) putExtra(EDIT_ID, editId)
            }

        internal fun request(context: Context, command: String, editId: Long? = null) {
            val intent = serviceIntent(context, command, editId)
            try {
                if (command == ARM || command == PLAY) {
                    ContextCompat.startForegroundService(context, intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: RuntimeException) {
                val machine = AppState.machine
                if (!machine.state.value.armed && machine.sessionId == null) {
                    machine.error(R.string.error_start)
                }
            }
        }
    }
}

private fun PlaybackFailure.messageResource(): Int = when (this) {
    PlaybackFailure.INPUT -> R.string.error_soundtrack_input
    PlaybackFailure.FORMAT, PlaybackFailure.DECODER -> R.string.error_soundtrack_format
    PlaybackFailure.OUTPUT -> R.string.error_soundtrack_output
    PlaybackFailure.FOCUS -> R.string.error_soundtrack_focus
    PlaybackFailure.AUDIO_MODE -> R.string.error_soundtrack_audio_mode
    PlaybackFailure.STARTUP -> R.string.error_playback
}
