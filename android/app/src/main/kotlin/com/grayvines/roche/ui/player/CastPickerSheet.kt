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
import com.grayvines.roche.playback.cast.CastDiscoveryStatus
import com.grayvines.roche.playback.cast.CastRouteInfo
import com.grayvines.roche.playback.cast.ChromecastUiState
import com.grayvines.roche.playback.smarttube.PairedSmartTubeDevice
import com.grayvines.roche.playback.smarttube.SmartTubeLoungeParser
import com.grayvines.roche.playback.smarttube.SmartTubeUiState
import com.grayvines.roche.ui.components.CastIcon
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.RocheActionPillVisual
import com.grayvines.roche.ui.components.RocheAlertDialog
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheFormModalBottomSheet
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheOutlinedTextField
import com.grayvines.roche.ui.components.RocheSectionHeader
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.TrackUnsavedChanges
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import kotlin.math.roundToInt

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
    val unselectedRoutes = castState.availableRoutes.filterNot { it.isSelected }
    if (castState.isConnected || castState.isConnecting) {
        ConnectedChromecastBlock(castState = castState, onAction = onAction)
        if (unselectedRoutes.isNotEmpty()) {
            HorizontalDivider(color = colors.border, thickness = 1.dp)
        }
    }
    if (
        castState.discoveryStatus == CastDiscoveryStatus.NEEDS_LOCAL_NETWORK_PERMISSION &&
            !castState.isConnected &&
            !castState.isConnecting
    ) {
        ChromecastPermissionBlock(
            shouldOpenSettings = shouldOpenPermissionSettings,
            onRequestPermission = onRequestLocalNetworkPermission,
        )
    } else if (unselectedRoutes.isEmpty() && !castState.isConnected && !castState.isConnecting) {
        if (castState.discoveryStatus == CastDiscoveryStatus.NO_DEVICES_FOUND) {
            ChromecastNoDevicesBlock()
        } else {
            ChromecastSearchingRow()
        }
    } else {
        unselectedRoutes.forEachIndexed { idx, route ->
            if (idx > 0) {
                HorizontalDivider(color = colors.border, thickness = 1.dp)
            }
            ChromecastRouteRow(
                route = route,
                onSelect = { onAction(MainAction.SelectCastRoute(route.id)) },
            )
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
    val colors = LocalRocheColors.current
    Column(
        modifier = Modifier.fillMaxWidth().padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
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
                    Text(
                        text =
                            if (castState.isConnecting) {
                                "Connecting…"
                            } else {
                                "Connected · Podcast audio only"
                            },
                        color = colors.accentBlue,
                        fontSize = 12.sp,
                    )
                }
            }
            HeaderActionButton(
                label = "Disconnect",
                style = RocheButtonStyle.SECONDARY,
                onClick = { onAction(MainAction.DisconnectCast) },
                modifier = Modifier.testTag("cast_disconnect_btn"),
            )
        }
        if (castState.isConnected) {
            ChromecastVolumeRow(volume = castState.volume, onAction = onAction)
        }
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
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(onClick = onSelect)
                .semantics { role = Role.Button }
                .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        CastIcon(tint = colors.textSecondary, isConnected = false, size = 18.dp)
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = route.name,
                color = colors.textPrimary,
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!route.description.isNullOrBlank()) {
                Text(
                    text = route.description,
                    color = colors.textMuted,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Text(text = "Connect", color = colors.accentBlue, fontSize = 12.5.sp)
    }
}

@Composable
private fun SmartTubeSection(
    smartTubeState: SmartTubeUiState,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    var pendingRemoveDevice by remember { mutableStateOf<PairedSmartTubeDevice?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        RocheSectionHeader(
            label = "Linked TVs (YouTube Videos)",
            badgeText = if (smartTubeState.isRefreshingAvailability) "Checking…" else null,
            actionLabel = "Refresh",
            onActionClick =
                if (
                    smartTubeState.devices.isNotEmpty() && !smartTubeState.isRefreshingAvailability
                ) {
                    { onAction(MainAction.RefreshSmartTubeAvailability) }
                } else {
                    null
                },
        )
        if (smartTubeState.devices.isNotEmpty()) {
            RocheSurfaceCard {
                smartTubeState.devices.forEachIndexed { idx, device ->
                    if (idx > 0) {
                        HorizontalDivider(color = colors.border, thickness = 1.dp)
                    }
                    SmartTubeDeviceRow(
                        device = device,
                        isConnected = device.id == smartTubeState.connectedDeviceId,
                        isOnline = smartTubeState.availabilityByDeviceId[device.id],
                        isBusy = smartTubeState.isConnecting,
                        onConnect = { onAction(MainAction.ConnectSmartTube(device.id)) },
                        onDisconnect = { onAction(MainAction.DisconnectSmartTube) },
                        onRemove = { pendingRemoveDevice = device },
                    )
                }
            }
        }
        SmartTubePairFormCard(
            smartTubeState = smartTubeState,
            onAction = onAction,
        )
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
    isBusy: Boolean,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onRemove: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val toggleLabel = if (isConnected) "Disconnect" else "Connect"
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
                        onClick = if (isConnected) onDisconnect else onConnect,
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
                modifier = Modifier.weight(1f),
            )
            RocheActionPillVisual(
                label = toggleLabel,
                style = if (isConnected) RocheButtonStyle.SECONDARY else RocheButtonStyle.PRIMARY,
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
                color =
                    if (isBusy) colors.textMuted else colors.accentIndianRed.copy(alpha = 0.85f),
                fontSize = 13.sp,
            )
        }
    }
}

@Composable
private fun SmartTubeDeviceStatusHeader(
    deviceName: String,
    isConnected: Boolean,
    isOnline: Boolean?,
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
        }
    }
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
