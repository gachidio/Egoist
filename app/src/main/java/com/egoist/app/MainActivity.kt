package com.egoist.app

import android.Manifest
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.withResumed
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.BLACK),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.BLACK)
        )
        val store = SettingsStore(applicationContext)
        lifecycleScope.launch { runCatching { store.purgeObsoleteMedia() } }
        @Suppress("DEPRECATION")
        val version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        setContent {
            val settings by store.settings.collectAsStateWithLifecycle<Settings?>(initialValue = null)
            val uiState by AppState.state.collectAsStateWithLifecycle()
            EgoistTheme {
                val current = settings
                if (current == null) {
                    EgoistLoading()
                } else {
                    val configuration = LocalConfiguration.current
                    val languageContext = remember(configuration, current.english) {
                        localized(this, current.english)
                    }
                    CompositionLocalProvider(
                        LocalConfiguration provides languageContext.resources.configuration,
                        LocalResources provides languageContext.resources
                    ) {
                        EgoistApp(this, store, current, uiState, version)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        AppState.mainVisible = true
        EgoistService.activeEdit?.takeIf { it.automaticPresentation }?.let {
            EditActivity.present(this, it.id)
        }
    }

    override fun onPause() {
        AppState.mainVisible = false
        super.onPause()
    }
}

private const val NOTIFICATION_REQUESTED = "notification_permission_requested"

internal enum class PermissionKind { MICROPHONE, NOTIFICATIONS, OVERLAY }

@Composable
private fun EgoistApp(
    activity: MainActivity,
    store: SettingsStore,
    settings: Settings,
    uiState: UiState,
    version: String
) {
    val resources = LocalResources.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val permissionPreferences = remember(activity) { activity.getPreferences(Context.MODE_PRIVATE) }
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    var firstUseCommand by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingCommand by rememberSaveable { mutableStateOf<String?>(null) }
    var notificationsOff by rememberSaveable { mutableStateOf(false) }
    var microphoneDenied by rememberSaveable { mutableStateOf(false) }
    var resetConfirmation by rememberSaveable { mutableStateOf(false) }
    var microphoneAllowed by remember { mutableStateOf(activity.hasPermission(Manifest.permission.RECORD_AUDIO)) }
    var notificationsAllowed by remember { mutableStateOf(activity.notificationsEnabled()) }
    var overlayAllowed by remember { mutableStateOf(AndroidSettings.canDrawOverlays(activity)) }
    var pickerKind by rememberSaveable { mutableStateOf<String?>(null) }
    var importingKind by remember { mutableStateOf<MediaKind?>(null) }

    BackHandler(settingsOpen) { settingsOpen = false }

    DisposableEffect(lifecycle, activity) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                microphoneAllowed = activity.hasPermission(Manifest.permission.RECORD_AUDIO)
                notificationsAllowed = activity.notificationsEnabled()
                overlayAllowed = AndroidSettings.canDrawOverlays(activity)
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    fun startPendingCommand() {
        val command = pendingCommand ?: return
        pendingCommand = null
        scope.launch {
            lifecycle.withResumed { EgoistService.request(activity, command) }
        }
    }

    val notificationRequest = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        notificationsAllowed = activity.notificationsEnabled()
        if (granted) startPendingCommand()
        else notificationsOff = pendingCommand != null
    }

    fun requestNotificationsThenStart() {
        if (Build.VERSION.SDK_INT >= 33 &&
            !activity.hasPermission(Manifest.permission.POST_NOTIFICATIONS) &&
            !permissionPreferences.getBoolean(NOTIFICATION_REQUESTED, false)
        ) {
            permissionPreferences.edit { putBoolean(NOTIFICATION_REQUESTED, true) }
            notificationRequest.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startPendingCommand()
        }
    }

    val microphoneRequest = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        microphoneAllowed = granted
        if (granted) {
            requestNotificationsThenStart()
        } else {
            pendingCommand = null
            microphoneDenied = true
        }
    }

    fun start(command: String) {
        pendingCommand = command
        if (command == EgoistService.ARM && !activity.hasPermission(Manifest.permission.RECORD_AUDIO)) {
            microphoneRequest.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            requestNotificationsThenStart()
        }
    }

    fun requestStart(command: String) {
        if (settings.acknowledged) start(command)
        else firstUseCommand = command
    }

    val documentPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val kind = pickerKind?.let(MediaKind::valueOf)
        pickerKind = null
        if (uri != null && kind != null) {
            importingKind = kind
            scope.launch {
                val imported = try {
                    store.importMedia(kind, uri)
                } finally {
                    importingKind = null
                }
                if (!imported) snackbar.showSnackbar(resources.getString(R.string.error_media_import))
            }
        }
    }

    fun pickMedia(kind: MediaKind) {
        pickerKind = kind.name
        val type = if (kind == MediaKind.VIDEO) "video/*" else "audio/*"
        try {
            documentPicker.launch(arrayOf(type))
        } catch (_: ActivityNotFoundException) {
            pickerKind = null
            scope.launch { snackbar.showSnackbar(resources.getString(R.string.error_media_import)) }
        }
    }

    fun openAppSettings(kind: PermissionKind) {
        val appUri = Uri.fromParts("package", activity.packageName, null)
        val appDetails = Intent(
            AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS,
            appUri
        )
        val intent = when (kind) {
            PermissionKind.MICROPHONE -> appDetails
            PermissionKind.NOTIFICATIONS -> Intent(AndroidSettings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(AndroidSettings.EXTRA_APP_PACKAGE, activity.packageName)
            PermissionKind.OVERLAY -> Intent(AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION, appUri)
        }
        try {
            activity.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            activity.startActivity(appDetails)
        }
    }

    EgoistPage(snackbar) {
        if (settingsOpen) {
            SettingsScreen(
                settings = settings,
                version = version,
                microphoneAllowed = microphoneAllowed,
                notificationsAllowed = notificationsAllowed,
                overlayAllowed = overlayAllowed,
                demonstrationVideo = remember(activity) { usesDemonstrationMedia(activity, MediaKind.VIDEO) },
                demonstrationAudio = remember(activity) { usesDemonstrationMedia(activity, MediaKind.AUDIO) },
                importingKind = importingKind,
                onBack = { settingsOpen = false },
                onLanguage = { english -> scope.launch { store.setEnglish(english) } },
                onVolume = { volume -> scope.launch { store.setVolume(volume) } },
                onPickMedia = ::pickMedia,
                onRestore = { kind -> scope.launch { store.restoreMedia(kind) } },
                onReset = { resetConfirmation = true },
                onPermissionSettings = ::openAppSettings
            )
        } else {
            HomeScreen(
                uiState = uiState,
                activationCount = settings.count,
                portrait = remember(activity) { bundledPortrait(activity) },
                onSettings = { settingsOpen = true },
                onToggle = {
                    if (uiState.armed || uiState.mode == Mode.STARTING) {
                        EgoistService.request(activity, EgoistService.DISARM)
                    } else {
                        requestStart(EgoistService.ARM)
                    }
                },
                onPlayOrStop = {
                    if (uiState.mode == Mode.PLAYING) {
                        EgoistService.request(activity, EgoistService.STOP)
                    } else {
                        requestStart(EgoistService.PLAY)
                    }
                }
            )
        }
    }

    firstUseCommand?.let { command ->
        EgoistDialog(
            title = R.string.first_use_title,
            message = R.string.first_use_message,
            confirm = R.string.action_agree,
            onDismiss = { firstUseCommand = null },
            onConfirm = {
                firstUseCommand = null
                scope.launch {
                    store.acknowledge()
                    start(command)
                }
            }
        )
    }

    if (microphoneDenied) {
        EgoistDialog(
            title = R.string.permission_required,
            message = R.string.error_permission,
            confirm = R.string.action_permission_settings,
            onDismiss = { microphoneDenied = false },
            onConfirm = {
                microphoneDenied = false
                openAppSettings(PermissionKind.MICROPHONE)
            }
        )
    }

    if (notificationsOff) {
        EgoistDialog(
            title = R.string.notifications_off,
            message = R.string.notification_denied,
            confirm = R.string.action_continue,
            onDismiss = {
                notificationsOff = false
                pendingCommand = null
            },
            onConfirm = {
                notificationsOff = false
                startPendingCommand()
            }
        )
    }

    if (resetConfirmation) {
        EgoistDialog(
            title = R.string.action_reset_count,
            message = R.string.reset_count_confirmation,
            confirm = R.string.action_reset,
            onDismiss = { resetConfirmation = false },
            onConfirm = {
                resetConfirmation = false
                scope.launch { store.resetCount() }
            }
        )
    }
}

private fun Context.hasPermission(permission: String): Boolean =
    checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

private fun Context.notificationsEnabled(): Boolean =
    getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true
