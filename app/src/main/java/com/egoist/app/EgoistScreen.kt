package com.egoist.app

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.NumberFormat
import kotlin.math.roundToInt

private val Black = Color.Black
private val Ink = Color(0xFFF2F2F2)
private val SecondaryInk = Color(0xFFB4B4B4)
private val QuietInk = Color(0xFF919191)
private val Panel = Color(0xFF111111)
private val Edge = Color(0xFF2C2C2C)
private val ControlEdge = Color(0xFF707070)
private val StopRed = Color(0xFFBE172B)
private val Corners = RoundedCornerShape(12.dp)
private val GrayPortrait = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) })

private val EgoistColors = darkColorScheme(
    primary = Ink,
    onPrimary = Black,
    primaryContainer = Color(0xFF282828),
    onPrimaryContainer = Ink,
    inversePrimary = Panel,
    secondary = SecondaryInk,
    onSecondary = Black,
    secondaryContainer = Color(0xFF303030),
    onSecondaryContainer = Ink,
    tertiary = SecondaryInk,
    onTertiary = Black,
    tertiaryContainer = Panel,
    onTertiaryContainer = Ink,
    background = Black,
    onBackground = Ink,
    surface = Black,
    onSurface = Ink,
    surfaceVariant = Panel,
    onSurfaceVariant = SecondaryInk,
    surfaceTint = Ink,
    inverseSurface = Ink,
    inverseOnSurface = Black,
    error = Ink,
    onError = Black,
    errorContainer = Panel,
    onErrorContainer = Ink,
    outline = ControlEdge,
    outlineVariant = Edge,
    surfaceBright = Color(0xFF303030),
    surfaceDim = Black,
    surfaceContainer = Panel,
    surfaceContainerHigh = Color(0xFF1B1B1B),
    surfaceContainerHighest = Color(0xFF282828),
    surfaceContainerLow = Color(0xFF0A0A0A),
    surfaceContainerLowest = Black
)

@Composable
internal fun EgoistTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = EgoistColors, content = content)
}

@Composable
internal fun EgoistLoading() {
    Box(
        modifier = Modifier.fillMaxSize().background(Black),
        contentAlignment = Alignment.Center
    ) {
        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
    }
}

@Composable
internal fun EgoistPage(snackbar: SnackbarHostState, content: @Composable () -> Unit) {
    Scaffold(
        containerColor = Black,
        contentColor = Ink,
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = { SnackbarHost(snackbar) }
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.fillMaxHeight().widthIn(max = 520.dp).fillMaxWidth()) {
                content()
            }
        }
    }
}

@Composable
internal fun HomeScreen(
    uiState: UiState,
    activationCount: Long,
    @DrawableRes portrait: Int,
    onSettings: () -> Unit,
    onToggle: () -> Unit,
    onPlayOrStop: () -> Unit
) {
    val playing = uiState.mode == Mode.PLAYING
    val active = uiState.armed || uiState.mode == Mode.STARTING
    val windowHeight = LocalWindowInfo.current.containerSize.height
    val portraitWidth = with(LocalDensity.current) { windowHeight.toDp() * 0.33f }
        .coerceIn(148.dp, 264.dp)
    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 16.dp).heightIn(min = 58.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = stringResource(R.string.app_wordmark),
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 5.sp
            )
            IconButton(onClick = onSettings) {
                Icon(
                    painter = painterResource(R.drawable.ic_settings),
                    contentDescription = stringResource(R.string.settings_title)
                )
            }
        }

        Column(
            modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Portrait(portrait, portraitWidth)
            Spacer(Modifier.height(8.dp))
            ActivationCount(activationCount)
            Spacer(Modifier.height(20.dp))
            CurrentStatus(uiState.mode)

            uiState.error?.let { problem ->
                StatusHelp(stringResource(problem))
            }
            if (uiState.speakerUnavailable) {
                StatusHelp(stringResource(R.string.speaker_unavailable))
            }

            Spacer(Modifier.height(26.dp))
            if (playing) {
                ActionButton(R.string.action_stop, onPlayOrStop, color = StopRed, textColor = Color.White)
                if (active) {
                    Spacer(Modifier.height(10.dp))
                    SecondaryAction(R.string.action_deactivate, onToggle)
                }
            } else {
                if (active) {
                    SecondaryAction(R.string.action_deactivate, onToggle)
                } else {
                    ActionButton(R.string.action_activate, onToggle)
                }
                Spacer(Modifier.height(10.dp))
                SecondaryAction(R.string.action_start_edit, onPlayOrStop, enabled = uiState.canStartEdit)
            }
        }
    }
}

@Composable
private fun Portrait(@DrawableRes portrait: Int, width: Dp) {
    Image(
        painter = painterResource(portrait),
        contentDescription = stringResource(R.string.portrait_description),
        modifier = Modifier.widthIn(max = width).fillMaxWidth().aspectRatio(0.8f)
            .clip(RoundedCornerShape(4.dp)),
        contentScale = ContentScale.Fit,
        colorFilter = GrayPortrait
    )
}

@Composable
private fun ActivationCount(count: Long) {
    val locale = LocalConfiguration.current.locales[0]
    val formatted = remember(count, locale) { NumberFormat.getIntegerInstance(locale).format(count) }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = formatted,
            style = MaterialTheme.typography.displayMedium.copy(fontFeatureSettings = "tnum"),
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center
        )
        Text(
            text = stringResource(R.string.activation_count),
            color = SecondaryInk,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun CurrentStatus(mode: Mode) {
    val label = when (mode) {
        Mode.DISARMED -> R.string.status_disarmed
        Mode.STARTING -> R.string.status_starting
        Mode.LISTENING -> R.string.status_listening
        Mode.PLAYING -> R.string.status_playing
        Mode.ERROR -> R.string.status_error
    }
    Row(
        modifier = Modifier.border(1.dp, Edge, CircleShape)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (mode == Mode.STARTING) {
            CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.5.dp)
        } else {
            val dot = if (mode == Mode.LISTENING || mode == Mode.PLAYING) Ink else QuietInk
            Box(Modifier.size(7.dp).background(dot, CircleShape))
        }
        Text(stringResource(label), style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun StatusHelp(message: String) {
    Text(
        text = message,
        modifier = Modifier.padding(top = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
        color = SecondaryInk,
        style = MaterialTheme.typography.bodyMedium,
        textAlign = TextAlign.Center
    )
}

@Composable
private fun ActionButton(
    @StringRes label: Int,
    onClick: () -> Unit,
    color: Color = Ink,
    textColor: Color = Black
) {
    Button(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
        shape = Corners,
        colors = ButtonDefaults.buttonColors(containerColor = color, contentColor = textColor)
    ) {
        Text(stringResource(label), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
    }
}

@Composable
private fun SecondaryAction(@StringRes label: Int, onClick: () -> Unit, enabled: Boolean = true) {
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
        enabled = enabled,
        shape = Corners
    ) {
        Text(stringResource(label), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
    }
}

@Composable
internal fun SettingsScreen(
    settings: Settings,
    version: String,
    microphoneAllowed: Boolean,
    notificationsAllowed: Boolean,
    overlayAllowed: Boolean,
    demonstrationVideo: Boolean,
    demonstrationAudio: Boolean,
    importingKind: MediaKind?,
    onBack: () -> Unit,
    onLanguage: (Boolean) -> Unit,
    onVolume: (Int) -> Unit,
    onPickMedia: (MediaKind) -> Unit,
    onRestore: (MediaKind) -> Unit,
    onReset: () -> Unit,
    onPermissionSettings: (PermissionKind) -> Unit
) {
    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 9.dp, end = 24.dp).heightIn(min = 58.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            IconButton(onClick = onBack) {
                Icon(painterResource(R.drawable.ic_back), stringResource(R.string.action_back))
            }
            Text(stringResource(R.string.settings_title), style = MaterialTheme.typography.headlineSmall)
        }

        Column(
            modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp).padding(top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(22.dp)
        ) {
            SettingGroup(R.string.language_title) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    LanguageChoice(R.string.language_russian, !settings.english, Modifier.weight(1f)) {
                        onLanguage(false)
                    }
                    LanguageChoice(R.string.language_english, settings.english, Modifier.weight(1f)) {
                        onLanguage(true)
                    }
                }
            }

            var volume by remember(settings.volume) { mutableFloatStateOf(settings.volume.toFloat()) }
            SettingGroup(R.string.volume_title, suffix = stringResource(R.string.volume_value, volume.roundToInt())) {
                Slider(
                    value = volume,
                    onValueChange = { volume = it },
                    onValueChangeFinished = { onVolume(volume.roundToInt()) },
                    modifier = Modifier.fillMaxWidth(),
                    valueRange = 0f..100f
                )
            }

            SettingGroup(R.string.media_title) {
                MediaSetting(
                    title = R.string.media_video,
                    actionChange = R.string.action_change_video,
                    actionRestore = R.string.action_restore_video,
                    fileName = settings.videoName,
                    demonstration = demonstrationVideo,
                    busy = importingKind == MediaKind.VIDEO,
                    controlsEnabled = importingKind == null,
                    onPick = { onPickMedia(MediaKind.VIDEO) },
                    onRestore = { onRestore(MediaKind.VIDEO) }
                )
                HorizontalDivider(Modifier.padding(vertical = 10.dp))
                MediaSetting(
                    title = R.string.media_audio,
                    actionChange = R.string.action_change_audio,
                    actionRestore = R.string.action_restore_audio,
                    fileName = settings.audioName,
                    demonstration = demonstrationAudio,
                    busy = importingKind == MediaKind.AUDIO,
                    controlsEnabled = importingKind == null,
                    onPick = { onPickMedia(MediaKind.AUDIO) },
                    onRestore = { onRestore(MediaKind.AUDIO) }
                )
            }

            SettingGroup(R.string.counter_title) {
                OutlinedButton(onClick = onReset, modifier = Modifier.fillMaxWidth(), shape = Corners) {
                    Text(stringResource(R.string.action_reset_count), textAlign = TextAlign.Center)
                }
            }

            SettingGroup(R.string.permissions_title) {
                PermissionSetting(R.string.permission_microphone, R.string.permission_microphone_help, microphoneAllowed) {
                    onPermissionSettings(PermissionKind.MICROPHONE)
                }
                HorizontalDivider(Modifier.padding(vertical = 10.dp))
                PermissionSetting(
                    R.string.permission_notifications,
                    R.string.permission_notifications_help,
                    notificationsAllowed
                ) {
                    onPermissionSettings(PermissionKind.NOTIFICATIONS)
                }
                HorizontalDivider(Modifier.padding(vertical = 10.dp))
                PermissionSetting(R.string.permission_overlay, R.string.permission_overlay_help, overlayAllowed) {
                    onPermissionSettings(PermissionKind.OVERLAY)
                }
            }

            Text(
                text = stringResource(R.string.version_title, version),
                modifier = Modifier.fillMaxWidth(),
                color = QuietInk,
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun SettingGroup(
    @StringRes title: Int,
    suffix: String? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 1.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(stringResource(title), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            if (suffix != null) Text(suffix, color = SecondaryInk, style = MaterialTheme.typography.labelLarge)
        }
        Column(
            modifier = Modifier.fillMaxWidth().background(Panel, Corners)
                .border(1.dp, Edge, Corners).padding(horizontal = 14.dp, vertical = 10.dp),
            content = content
        )
    }
}

@Composable
private fun LanguageChoice(
    @StringRes label: Int,
    isSelected: Boolean,
    modifier: Modifier,
    onClick: () -> Unit
) {
    val choice = modifier.semantics { selected = isSelected }
    if (isSelected) {
        Button(onClick = onClick, modifier = choice, shape = Corners) {
            Text(stringResource(label))
        }
    } else {
        OutlinedButton(onClick = onClick, modifier = choice, shape = Corners) {
            Text(stringResource(label))
        }
    }
}

@Composable
private fun MediaSetting(
    @StringRes title: Int,
    @StringRes actionChange: Int,
    @StringRes actionRestore: Int,
    fileName: String?,
    demonstration: Boolean,
    busy: Boolean,
    controlsEnabled: Boolean,
    onPick: () -> Unit,
    onRestore: () -> Unit
) {
    Text(stringResource(title), style = MaterialTheme.typography.titleSmall)
    Text(
        text = when {
            busy -> stringResource(R.string.media_importing)
            fileName != null -> fileName.ifBlank { stringResource(R.string.media_selected) }
            demonstration -> stringResource(R.string.media_demo)
            else -> stringResource(R.string.media_default)
        },
        color = SecondaryInk,
        style = MaterialTheme.typography.bodyMedium,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis
    )
    OutlinedButton(
        onClick = onPick,
        enabled = controlsEnabled,
        shape = Corners,
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
    ) {
        Text(stringResource(actionChange), textAlign = TextAlign.Center)
    }
    TextButton(
        onClick = onRestore,
        enabled = controlsEnabled && fileName != null,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(stringResource(actionRestore), textAlign = TextAlign.Center)
    }
}

@Composable
private fun PermissionSetting(
    @StringRes title: Int,
    @StringRes description: Int,
    granted: Boolean,
    onOpen: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(stringResource(title), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        val status = if (granted) R.string.permission_allowed else R.string.permission_denied
        Text(stringResource(status), color = SecondaryInk, style = MaterialTheme.typography.labelLarge)
    }
    Text(
        text = stringResource(description),
        modifier = Modifier.padding(top = 4.dp),
        color = SecondaryInk,
        style = MaterialTheme.typography.bodyMedium
    )
    TextButton(onClick = onOpen) { Text(stringResource(R.string.action_permission_settings)) }
}

@Composable
internal fun EgoistDialog(
    @StringRes title: Int,
    @StringRes message: Int,
    @StringRes confirm: Int,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = { Text(stringResource(message)) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(confirm)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
        shape = Corners,
        containerColor = Panel
    )
}
