package com.grayvines.roche.ui.player

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.core.youtubeThumbnailUrlForVideoId
import com.grayvines.roche.playback.cast.CastDiscoveryStatus
import com.grayvines.roche.playback.cast.CastRemoteMediaState
import com.grayvines.roche.playback.cast.CastRouteInfo
import com.grayvines.roche.playback.cast.ChromecastUiState
import com.grayvines.roche.playback.smarttube.PairedSmartTubeDevice
import com.grayvines.roche.playback.smarttube.SmartTubeLoungeParser
import com.grayvines.roche.playback.smarttube.SmartTubePlaybackState
import com.grayvines.roche.playback.smarttube.SmartTubePlayerStatus
import com.grayvines.roche.playback.smarttube.SmartTubeUiState
import com.grayvines.roche.ui.components.CastIcon
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.PlayPauseIcon
import com.grayvines.roche.ui.components.RocheActionPillVisual
import com.grayvines.roche.ui.components.RocheAlertDialog
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheFormModalBottomSheet
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheOutlinedTextField
import com.grayvines.roche.ui.components.RocheSectionHeader
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.TrackUnsavedChanges
import com.grayvines.roche.ui.components.rememberDeArrowUiByVideoId
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private const val LABEL_DISCONNECT = "Disconnect"
private const val CAST_SEEK_BACK_MS = -15_000L
private const val CAST_SEEK_FORWARD_MS = 30_000L

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CastPickerBottomSheet(
    castState: ChromecastUiState,
    smartTubeState: SmartTubeUiState,
    onAction: (MainAction) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalRocheColors.current
    RocheFormModalBottomSheet(
        hasUnsavedChanges = false,
        onDismiss = onDismiss,
    ) { _ ->
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 8.dp)
                    .testTag("cast_picker_sheet"),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = "Cast & TVs",
                color = colors.textPrimary,
                fontFamily = currentHeadlineFontFamily(),
                fontSize = 20.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.semantics { heading() },
            )
            CastDevicesPanel(
                castState = castState,
                smartTubeState = smartTubeState,
                onAction = onAction,
            )
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
internal fun CastDevicesPanel(
    castState: ChromecastUiState,
    smartTubeState: SmartTubeUiState,
    onAction: (MainAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val currentOnAction by rememberUpdatedState(onAction)
    var permissionDeniedOnce by rememberSaveable { mutableStateOf(false) }
    val localNetworkPermissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            permissionDeniedOnce = !granted
            currentOnAction(MainAction.RestartCastDiscovery)
        }
    CastDiscoveryLifecycleEffect(onAction = currentOnAction)
    val shouldOpenPermissionSettings =
        permissionDeniedOnce &&
            activity?.shouldShowRequestPermissionRationale(
                Manifest.permission.ACCESS_LOCAL_NETWORK
            ) == false
    val onRequestLocalNetworkPermission = {
        if (shouldOpenPermissionSettings) {
            openAppSettings(context)
        } else {
            localNetworkPermissionLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        }
    }
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        SmartTubeSection(
            smartTubeState = smartTubeState,
            onAction = onAction,
        )
        ChromecastSection(
            castState = castState,
            shouldOpenPermissionSettings = shouldOpenPermissionSettings,
            onRequestLocalNetworkPermission = onRequestLocalNetworkPermission,
            onAction = onAction,
        )
    }
}

@Composable
private fun CastDiscoveryLifecycleEffect(onAction: (MainAction) -> Unit) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentOnAction by rememberUpdatedState(onAction)
    DisposableEffect(lifecycleOwner) {
        var discoveryStarted = false
        val startIfNeeded = {
            if (!discoveryStarted) {
                discoveryStarted = true
                currentOnAction(MainAction.StartCastDiscovery)
                currentOnAction(MainAction.RefreshSmartTubeAvailability)
            }
        }
        val stopIfNeeded = {
            if (discoveryStarted) {
                discoveryStarted = false
                currentOnAction(MainAction.StopCastDiscovery)
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) {
                startIfNeeded()
            } else if (event == Lifecycle.Event.ON_STOP) {
                stopIfNeeded()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            startIfNeeded()
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            stopIfNeeded()
        }
    }
}

@Composable
private fun ChromecastSection(
    castState: ChromecastUiState,
    shouldOpenPermissionSettings: Boolean,
    onRequestLocalNetworkPermission: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val needsPermission =
        castState.discoveryStatus == CastDiscoveryStatus.NEEDS_LOCAL_NETWORK_PERMISSION
    val isScanning = castState.discoveryStatus == CastDiscoveryStatus.SCANNING
    val canRescan =
        castState.isAvailable &&
            !castState.isConnected &&
            !castState.isConnecting &&
            !needsPermission &&
            !isScanning
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        RocheSectionHeader(
            label = "Podcast Audio (Chromecast)",
            actionLabel = if (canRescan) "Scan again" else null,
            actionTestTag = if (canRescan) "cast_rescan_btn" else null,
            onActionClick =
                if (canRescan) {
                    { onAction(MainAction.RestartCastDiscovery) }
                } else {
                    null
                },
        )
        Text(
            text =
                "Plays podcast audio only. To cast YouTube videos to a TV, use Linked TVs above.",
            color = colors.textMuted,
            fontSize = 12.sp,
            lineHeight = 17.sp,
        )
        RocheSurfaceCard {
            if (!castState.isAvailable) {
                Text(
                    text = "Chromecast is not available on this device.",
                    color = colors.textMuted,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(14.dp),
                )
            } else {
                ChromecastRoutesBody(
                    castState = castState,
                    shouldOpenPermissionSettings = shouldOpenPermissionSettings,
                    onRequestLocalNetworkPermission = onRequestLocalNetworkPermission,
                    onAction = onAction,
                )
            }
        }
    }
}

@Composable
private fun ChromecastRoutesBody(
    castState: ChromecastUiState,
    shouldOpenPermissionSettings: Boolean,
    onRequestLocalNetworkPermission: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    var pendingBusyRoute by remember { mutableStateOf<CastRouteInfo?>(null) }
    val isActiveSession = castState.isConnected || castState.isConnecting
    val unselectedRoutes = castState.availableRoutes.filterNot { it.isSelected }
    if (isActiveSession) {
        ConnectedChromecastBlock(castState = castState, onAction = onAction)
        if (unselectedRoutes.isNotEmpty()) {
            HorizontalDivider(color = colors.border, thickness = 1.dp)
        }
    }
    ChromecastUnselectedRoutesContent(
        castState = castState,
        isActiveSession = isActiveSession,
        unselectedRoutes = unselectedRoutes,
        shouldOpenPermissionSettings = shouldOpenPermissionSettings,
        onRequestLocalNetworkPermission = onRequestLocalNetworkPermission,
        onSelectRoute = { route ->
            if (route.isBusy && !route.isDefaultMediaReceiver) {
                pendingBusyRoute = route
            } else {
                onAction(MainAction.SelectCastRoute(route.id))
            }
        },
    )
    pendingBusyRoute?.let { busyRoute ->
        ChromecastBusyRouteConfirmDialog(
            deviceName = busyRoute.name,
            activeAppStatus = busyRoute.activeAppStatus.orEmpty(),
            onDismiss = { pendingBusyRoute = null },
            onConfirm = {
                pendingBusyRoute = null
                onAction(MainAction.SelectCastRoute(busyRoute.id))
            },
        )
    }
}

@Composable
private fun ChromecastUnselectedRoutesContent(
    castState: ChromecastUiState,
    isActiveSession: Boolean,
    unselectedRoutes: List<CastRouteInfo>,
    shouldOpenPermissionSettings: Boolean,
    onRequestLocalNetworkPermission: () -> Unit,
    onSelectRoute: (CastRouteInfo) -> Unit,
) {
    val colors = LocalRocheColors.current
    val needsPermission =
        castState.discoveryStatus == CastDiscoveryStatus.NEEDS_LOCAL_NETWORK_PERMISSION
    when {
        needsPermission && !isActiveSession ->
            ChromecastPermissionBlock(
                shouldOpenSettings = shouldOpenPermissionSettings,
                onRequestPermission = onRequestLocalNetworkPermission,
            )
        unselectedRoutes.isEmpty() && !isActiveSession ->
            if (castState.discoveryStatus == CastDiscoveryStatus.NO_DEVICES_FOUND) {
                ChromecastNoDevicesBlock()
            } else {
                ChromecastSearchingRow()
            }
        else ->
            unselectedRoutes.forEachIndexed { idx, route ->
                if (idx > 0) {
                    HorizontalDivider(color = colors.border, thickness = 1.dp)
                }
                ChromecastRouteRow(route = route, onSelect = { onSelectRoute(route) })
            }
    }
}

@Composable
private fun ChromecastPermissionBlock(
    shouldOpenSettings: Boolean,
    onRequestPermission: () -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(
        modifier =
            Modifier.fillMaxWidth().padding(14.dp).testTag("cast_local_network_permission_block"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text =
                "Allow local network access to find Chromecast devices on your Wi-Fi for podcast audio.",
            color = colors.textSecondary,
            fontSize = 13.sp,
            lineHeight = 18.sp,
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            HeaderActionButton(
                label = if (shouldOpenSettings) "Open Settings" else "Allow",
                style = RocheButtonStyle.PRIMARY,
                onClick = onRequestPermission,
                modifier = Modifier.testTag("cast_local_network_permission_btn"),
            )
        }
    }
}

@Composable
private fun ChromecastSearchingRow() {
    val colors = LocalRocheColors.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(14.dp).testTag("cast_searching_row"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        CircularProgressIndicator(
            color = colors.accentBlue,
            strokeWidth = 2.dp,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = "Searching for Chromecast devices…",
            color = colors.textMuted,
            fontSize = 13.sp,
        )
    }
}

@Composable
private fun ChromecastNoDevicesBlock() {
    val colors = LocalRocheColors.current
    Column(
        modifier = Modifier.fillMaxWidth().padding(14.dp).testTag("cast_no_devices_found"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = "No Chromecast devices found.",
            color = colors.textPrimary,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
        )
        Text(
            text =
                "Make sure this phone and your Chromecast device are on the same Wi-Fi network. " +
                    "For YouTube videos on a TV, use Linked TVs above.",
            color = colors.textMuted,
            fontSize = 12.sp,
            lineHeight = 17.sp,
        )
    }
}

private fun openAppSettings(context: Context) {
    val intent =
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
        )
    runCatchingIgnoring { context.startActivity(intent) }
}

@Composable
private fun ConnectedChromecastBlock(
    castState: ChromecastUiState,
    onAction: (MainAction) -> Unit,
) {
    val remoteMedia = castState.remoteMedia?.takeIf { it.isActive }
    Column(
        modifier = Modifier.fillMaxWidth().padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        ConnectedChromecastHeaderRow(
            castState = castState,
            remoteMedia = remoteMedia,
            onAction = onAction,
        )
        if (remoteMedia != null && castState.isConnected) {
            ConnectedChromecastMediaRow(remoteMedia = remoteMedia, onAction = onAction)
            ConnectedChromecastScrubberRow(remoteMedia = remoteMedia, onAction = onAction)
        }
        if (castState.isConnected) {
            ChromecastVolumeRow(volume = castState.volume, onAction = onAction)
        }
        if (remoteMedia != null) {
            ConnectedChromecastActionRow(onAction = onAction)
        }
    }
}

@Composable
private fun ConnectedChromecastHeaderRow(
    castState: ChromecastUiState,
    remoteMedia: CastRemoteMediaState?,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val statusLine =
        when {
            castState.isConnecting -> "Connecting…"
            remoteMedia != null && remoteMedia.isPlaying -> "Connected · Playing audio"
            remoteMedia != null -> "Connected · Paused"
            else -> "Connected · Idle · Podcast audio only"
        }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.weight(1f),
        ) {
            CastIcon(tint = colors.accentBlue, isConnected = true, size = 18.dp)
            Column {
                Text(
                    text = castState.connectedDeviceName ?: "Chromecast",
                    color = colors.textPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(text = statusLine, color = colors.accentBlue, fontSize = 12.sp)
            }
        }
        if (remoteMedia == null) {
            HeaderActionButton(
                label = LABEL_DISCONNECT,
                style = RocheButtonStyle.SECONDARY,
                onClick = { onAction(MainAction.DisconnectCast) },
                modifier = Modifier.testTag("cast_disconnect_btn"),
            )
        }
    }
}

@Composable
private fun ConnectedChromecastActionRow(onAction: (MainAction) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HeaderActionButton(
            label = "Stop",
            style = RocheButtonStyle.DANGER,
            onClick = { onAction(MainAction.CastRemoteStop) },
            modifier = Modifier.testTag("cast_stop_btn"),
        )
        HeaderActionButton(
            label = "Disconnect (keep playing)",
            style = RocheButtonStyle.SECONDARY,
            onClick = { onAction(MainAction.DetachCastKeepPlaying) },
            modifier = Modifier.weight(1f).testTag("cast_disconnect_btn"),
        )
    }
}

@Composable
private fun ConnectedChromecastMediaRow(
    remoteMedia: CastRemoteMediaState,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val stateWord = if (remoteMedia.isPlaying) "Playing" else "Paused"
    val subLine =
        listOfNotNull(
                stateWord,
                remoteMedia.subtitle.takeIf { it.isNotBlank() },
                remoteMedia.formattedClockSummary,
            )
            .joinToString(" · ")
    Row(
        modifier = Modifier.fillMaxWidth().testTag("cast_connected_media_row"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = remoteMedia.title,
                color = colors.textPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subLine,
                color = colors.textMuted,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        ConnectedChromecastTransportButtons(remoteMedia = remoteMedia, onAction = onAction)
    }
}

@Composable
private fun ConnectedChromecastTransportButtons(
    remoteMedia: CastRemoteMediaState,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        RocheIconActionButton(
            contentDescription = "Rewind Chromecast 15 seconds",
            onClick = { onAction(MainAction.CastRemoteSeekBy(CAST_SEEK_BACK_MS)) },
            outlined = true,
            modifier = Modifier.testTag("cast_connected_seek_back_btn"),
        ) {
            Text(
                text = "-15",
                color = colors.textPrimary,
                fontSize = 11.sp,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
        RocheIconActionButton(
            contentDescription =
                if (remoteMedia.isPlaying) "Pause Chromecast" else "Play Chromecast",
            onClick = { onAction(MainAction.CastRemoteTogglePlayPause) },
            outlined = true,
            modifier = Modifier.testTag("cast_connected_play_pause_btn"),
        ) {
            PlayPauseIcon(
                isPlaying = remoteMedia.isPlaying,
                tint = colors.textPrimary,
                size = 14.dp,
            )
        }
        RocheIconActionButton(
            contentDescription = "Forward Chromecast 30 seconds",
            onClick = { onAction(MainAction.CastRemoteSeekBy(CAST_SEEK_FORWARD_MS)) },
            outlined = true,
            modifier = Modifier.testTag("cast_connected_seek_fwd_btn"),
        ) {
            Text(
                text = "+30",
                color = colors.textPrimary,
                fontSize = 11.sp,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

@Composable
private fun ConnectedChromecastScrubberRow(
    remoteMedia: CastRemoteMediaState,
    onAction: (MainAction) -> Unit,
) {
    if (remoteMedia.durationMs <= 0L) return
    val colors = LocalRocheColors.current
    var previewFraction by remember(remoteMedia.contentId) { mutableStateOf<Float?>(null) }
    val activeFraction = (previewFraction ?: remoteMedia.progressFraction).coerceIn(0f, 1f)
    val pct = (activeFraction * 100f).roundToInt()
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = remoteMedia.formattedElapsed,
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
        )
        RocheInteractiveSlider(
            fraction = remoteMedia.progressFraction,
            onDragPreviewChange = { previewFraction = it },
            onFractionChangeFinished = { nextFrac ->
                previewFraction = null
                val targetMs = (nextFrac.coerceIn(0f, 1f) * remoteMedia.durationMs).roundToLong()
                onAction(MainAction.CastRemoteSeekTo(targetMs))
            },
            contentDescription = "Seek Chromecast playback",
            stateDescription = "$pct percent",
            modifier = Modifier.weight(1f).testTag("cast_connected_scrubber"),
        )
        Text(
            text = remoteMedia.formattedDuration,
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
        )
    }
}

@Composable
private fun ChromecastVolumeRow(volume: Float, onAction: (MainAction) -> Unit) {
    val colors = LocalRocheColors.current
    var previewVol by remember(volume) { mutableStateOf<Float?>(null) }
    val pct = ((previewVol ?: volume).coerceIn(0f, 1f) * 100f).roundToInt()
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "Vol $pct%",
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.5.sp,
        )
        RocheInteractiveSlider(
            fraction = volume.coerceIn(0f, 1f),
            onDragPreviewChange = { previewVol = it },
            onFractionChangeFinished = { nextVol ->
                previewVol = null
                onAction(MainAction.SetCastVolume(nextVol))
            },
            contentDescription = "Chromecast volume",
            stateDescription = "$pct percent",
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun ChromecastRouteRow(
    route: CastRouteInfo,
    onSelect: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val isForeignBusy = route.isBusy && !route.isDefaultMediaReceiver
    val actionLabel =
        when {
            route.isDefaultMediaReceiver -> "Join"
            route.isBusy -> "Switch"
            else -> "Connect"
        }
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(onClick = onSelect)
                .semantics { role = Role.Button }
                .padding(horizontal = 14.dp, vertical = 12.dp)
                .testTag("cast_route_${route.id}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        CastIcon(
            tint = if (route.isBusy) colors.accentIndianRed else colors.textSecondary,
            isConnected = false,
            size = 18.dp,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = route.name,
                color = colors.textPrimary,
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            ChromecastRouteSubtitle(route = route)
        }
        Text(
            text = actionLabel,
            color = if (isForeignBusy) colors.accentIndianRed else colors.accentBlue,
            fontSize = 12.5.sp,
            fontWeight = if (route.isBusy) FontWeight.Medium else FontWeight.Normal,
        )
    }
}

@Composable
private fun ChromecastRouteSubtitle(route: CastRouteInfo) {
    val colors = LocalRocheColors.current
    val subtitleText =
        when {
            route.isDefaultMediaReceiver -> "Media active · Tap to join"
            route.isBusy -> "In use · ${route.activeAppStatus}"
            else -> route.description?.takeIf { it.isNotBlank() }
        }
    if (subtitleText != null) {
        val color =
            when {
                route.isDefaultMediaReceiver -> colors.accentBlue
                route.isBusy -> colors.accentIndianRed
                else -> colors.textMuted
            }
        Text(
            text = subtitleText,
            color = color,
            fontSize = 12.sp,
            fontWeight = if (route.isBusy) FontWeight.Medium else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SmartTubeSection(
    smartTubeState: SmartTubeUiState,
    onAction: (MainAction) -> Unit,
) {
    var pendingRemoveDevice by remember { mutableStateOf<PairedSmartTubeDevice?>(null) }
    val canRefresh = smartTubeState.devices.isNotEmpty() && !smartTubeState.isRefreshingAvailability
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        RocheSectionHeader(
            label = "Linked TVs (YouTube Videos)",
            badgeText = if (smartTubeState.isRefreshingAvailability) "Checking…" else null,
            actionLabel = "Refresh",
            onActionClick =
                if (canRefresh) {
                    { onAction(MainAction.RefreshSmartTubeAvailability) }
                } else {
                    null
                },
        )
        if (smartTubeState.devices.isNotEmpty()) {
            SmartTubeDevicesListCard(
                smartTubeState = smartTubeState,
                onRemoveDevice = { pendingRemoveDevice = it },
                onAction = onAction,
            )
        }
        SmartTubePairFormCard(smartTubeState = smartTubeState, onAction = onAction)
    }
    pendingRemoveDevice?.let { target ->
        RemoveSmartTubeConfirmDialog(
            deviceName = target.name,
            onDismiss = { pendingRemoveDevice = null },
            onConfirm = {
                pendingRemoveDevice = null
                onAction(MainAction.RemoveSmartTubeDevice(target.id))
            },
        )
    }
}

@Composable
private fun SmartTubeDevicesListCard(
    smartTubeState: SmartTubeUiState,
    onRemoveDevice: (PairedSmartTubeDevice) -> Unit,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    RocheSurfaceCard {
        smartTubeState.devices.forEachIndexed { idx, device ->
            if (idx > 0) {
                HorizontalDivider(color = colors.border, thickness = 1.dp)
            }
            val isConnected = device.id == smartTubeState.connectedDeviceId
            val rowPlayback = resolveSmartTubeRowPlayback(smartTubeState, device.id, isConnected)
            SmartTubeDeviceRow(
                device = device,
                isConnected = isConnected,
                isOnline = smartTubeState.availabilityByDeviceId[device.id],
                playback = rowPlayback,
                isBusy = smartTubeState.isConnecting,
                onConnect = { onAction(MainAction.ConnectSmartTube(device.id)) },
                onDisconnect = { onAction(MainAction.DisconnectSmartTube) },
                onRemove = { onRemoveDevice(device) },
                onAction = onAction,
            )
        }
    }
}

private fun resolveSmartTubeRowPlayback(
    smartTubeState: SmartTubeUiState,
    deviceId: String,
    isConnected: Boolean,
): SmartTubePlaybackState? {
    val candidate =
        if (isConnected) {
            smartTubeState.playback
        } else {
            smartTubeState.playbackByDeviceId[deviceId]
        }
    return candidate?.takeIf { it.isActive }
}

@Composable
private fun RemoveSmartTubeConfirmDialog(
    deviceName: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val colors = LocalRocheColors.current
    RocheAlertDialog(
        title = "Remove \"$deviceName\"?",
        onDismissRequest = onDismiss,
        text = {
            Text(
                text = "You will need a new 12-digit TV code to link this TV again.",
                color = colors.textSecondary,
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(text = "Remove", color = colors.accentIndianRed)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = "Cancel", color = colors.textSecondary)
            }
        },
    )
}

@Composable
private fun SmartTubeDeviceRow(
    device: PairedSmartTubeDevice,
    isConnected: Boolean,
    isOnline: Boolean?,
    playback: SmartTubePlaybackState?,
    isBusy: Boolean,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onRemove: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        SmartTubeDeviceHeaderLine(
            device = device,
            isConnected = isConnected,
            isOnline = isOnline,
            playback = playback,
            isBusy = isBusy,
            onToggleConnect = if (isConnected) onDisconnect else onConnect,
            onRemove = onRemove,
        )
        if (isConnected && playback != null && playback.isActive) {
            SmartTubeInlineControlsRow(playback = playback, onAction = onAction)
        }
    }
}

@Composable
private fun SmartTubeDeviceHeaderLine(
    device: PairedSmartTubeDevice,
    isConnected: Boolean,
    isOnline: Boolean?,
    playback: SmartTubePlaybackState?,
    isBusy: Boolean,
    onToggleConnect: () -> Unit,
    onRemove: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val toggleLabel = if (isConnected) LABEL_DISCONNECT else "Connect"
    val pillStyle = if (isConnected) RocheButtonStyle.SECONDARY else RocheButtonStyle.PRIMARY
    val removeColor =
        if (isBusy) {
            colors.textMuted
        } else {
            colors.accentIndianRed.copy(alpha = 0.85f)
        }
    Row(
        modifier = Modifier.fillMaxWidth().padding(end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier =
                Modifier.weight(1f)
                    .heightIn(min = 56.dp)
                    .clickable(
                        enabled = !isBusy,
                        role = Role.Button,
                        onClickLabel = "$toggleLabel ${device.name}",
                        onClick = onToggleConnect,
                    )
                    .padding(start = 14.dp, top = 12.dp, bottom = 12.dp, end = 8.dp)
                    .testTag("smarttube_toggle_${device.id}"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SmartTubeDeviceStatusHeader(
                deviceName = device.name,
                isConnected = isConnected,
                isOnline = isOnline,
                playback = playback,
                modifier = Modifier.weight(1f),
            )
            RocheActionPillVisual(
                label = toggleLabel,
                style = pillStyle,
                horizontalPadding = 10.dp,
                enabled = !isBusy,
                clearSemantics = true,
            )
        }
        RocheIconActionButton(
            contentDescription = "Remove ${device.name}",
            outlined = false,
            enabled = !isBusy,
            onClick = onRemove,
            modifier = Modifier.testTag("smarttube_remove_${device.id}"),
        ) {
            Text(
                text = "✕",
                color = removeColor,
                fontSize = 13.sp,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

@Composable
private fun SmartTubeInlineControlsRow(
    playback: SmartTubePlaybackState,
    onAction: (MainAction) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HeaderActionButton(
            label = if (playback.isPlaying) "Pause" else "Play",
            style = RocheButtonStyle.SECONDARY,
            onClick = { onAction(MainAction.SmartTubeTogglePlayPause) },
            modifier = Modifier.testTag("smarttube_picker_play_pause_btn"),
        )
        HeaderActionButton(
            label = "Remote",
            style = RocheButtonStyle.SECONDARY,
            onClick = { onAction(MainAction.OpenSmartTubeRemote) },
            modifier = Modifier.testTag("smarttube_picker_remote_btn"),
        )
        HeaderActionButton(
            label = "Stop TV",
            style = RocheButtonStyle.DANGER,
            onClick = { onAction(MainAction.SmartTubeStop) },
            modifier = Modifier.testTag("smarttube_picker_stop_btn"),
        )
    }
}

@Composable
private fun SmartTubeDeviceStatusHeader(
    deviceName: String,
    isConnected: Boolean,
    isOnline: Boolean?,
    playback: SmartTubePlaybackState?,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val statusDotColor =
        when (isOnline) {
            true -> colors.accentVerdigris
            false -> colors.textMuted
            null -> colors.accentEcru
        }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier,
    ) {
        Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(statusDotColor))
        Column {
            Text(
                text = deviceName,
                color = colors.textPrimary,
                fontSize = 14.sp,
                fontWeight = if (isConnected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = resolveSmartTubeStatusText(isConnected, isOnline),
                color = if (isConnected) colors.accentBlue else colors.textMuted,
                fontSize = 12.sp,
            )
            playback?.let { activePlayback ->
                SmartTubeNowPlayingSubtitle(playback = activePlayback)
            }
        }
    }
}

@Composable
private fun SmartTubeNowPlayingSubtitle(playback: SmartTubePlaybackState) {
    val colors = LocalRocheColors.current
    val rawTitle = playback.title.ifBlank { "YouTube Video" }
    val ytThumb = remember(playback.videoId) { youtubeThumbnailUrlForVideoId(playback.videoId) }
    val deArrow = rememberDeArrowUiByVideoId(playback.videoId, rawTitle, ytThumb)
    val verb = if (playback.status == SmartTubePlayerStatus.PAUSED) "Paused" else "Playing"
    val originTag = if (playback.isExternal) " · Started outside Roche" else ""
    val clock = playback.formattedClockSummary?.let { " · $it" }.orEmpty()
    Text(
        text = "$verb: ${deArrow.displayTitle}$originTag$clock",
        color = colors.accentVerdigris,
        fontSize = 11.5.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.testTag("smarttube_now_playing_label"),
    )
}

internal fun resolveSmartTubeStatusText(isConnected: Boolean, isOnline: Boolean?): String =
    when {
        isConnected && isOnline == true -> "Connected · Online"
        isConnected && isOnline == false -> "Connected · Offline"
        isConnected -> "Connected · Tap any YouTube video to cast"
        isOnline == true -> "Online"
        isOnline == false -> "Offline"
        else -> "Checking status…"
    }

@Composable
private fun SmartTubePairFormCard(
    smartTubeState: SmartTubeUiState,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    var code by rememberSaveable { mutableStateOf("") }
    var customName by rememberSaveable { mutableStateOf("") }
    var lastHandledPairCount by rememberSaveable {
        mutableLongStateOf(smartTubeState.pairSuccessCount)
    }
    val hasDraft = code.trim().isNotEmpty() || customName.trim().isNotEmpty()
    TrackUnsavedChanges("smarttube_pair_draft", hasDraft)
    LaunchedEffect(smartTubeState.pairSuccessCount) {
        if (smartTubeState.pairSuccessCount > lastHandledPairCount) {
            lastHandledPairCount = smartTubeState.pairSuccessCount
            code = ""
            customName = ""
        }
    }
    val isCodeValid = SmartTubeLoungeParser.parsePairingCode(code) != null

    RocheSurfaceCard {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SmartTubePairFormFields(
                code = code,
                customName = customName,
                onCodeChange = { code = it },
                onNameChange = { customName = it },
            )
            if (!smartTubeState.lastError.isNullOrBlank()) {
                Text(
                    text = smartTubeState.lastError,
                    color = colors.accentIndianRed,
                    fontSize = 12.sp,
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                HeaderActionButton(
                    label = if (smartTubeState.isPairing) "Linking…" else "Link TV",
                    style = RocheButtonStyle.PRIMARY,
                    enabled = isCodeValid && !smartTubeState.isPairing,
                    onClick = {
                        onAction(
                            MainAction.PairSmartTube(
                                code = code,
                                name = customName.trim().takeIf { it.isNotEmpty() },
                            )
                        )
                    },
                    modifier = Modifier.testTag("smarttube_pair_submit_btn"),
                )
            }
        }
    }
}

@Composable
private fun SmartTubePairFormFields(
    code: String,
    customName: String,
    onCodeChange: (String) -> Unit,
    onNameChange: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    Text(
        text = "Link with TV code",
        color = colors.textPrimary,
        fontSize = 14.sp,
        fontWeight = FontWeight.Medium,
    )
    Text(
        text = "Open Settings → Link with TV code in your TV video app.",
        color = colors.textMuted,
        fontSize = 12.sp,
        lineHeight = 17.sp,
    )
    RocheOutlinedTextField(
        value = code,
        onValueChange = onCodeChange,
        label = { Text("12-digit TV code") },
        placeholder = { Text("123 456 789 012") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth().testTag("smarttube_pair_code_input"),
    )
    RocheOutlinedTextField(
        value = customName,
        onValueChange = onNameChange,
        label = { Text("TV name (optional)") },
        placeholder = { Text("Living Room TV") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().testTag("smarttube_pair_name_input"),
    )
}
