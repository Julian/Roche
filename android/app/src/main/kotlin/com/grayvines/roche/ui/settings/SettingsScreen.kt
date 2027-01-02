@file:Suppress("MagicNumber")

package com.grayvines.roche.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.grayvines.roche.core.extractCleanDomain
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.canDecreaseReaderFontScale
import com.grayvines.roche.data.settings.canIncreaseReaderFontScale
import com.grayvines.roche.data.settings.stepReaderFontScale
import com.grayvines.roche.data.sync.SyncProgressState
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.HeadlineFont
import com.grayvines.roche.model.ThemeMode
import com.grayvines.roche.playback.cast.ChromecastUiState
import com.grayvines.roche.playback.formatPlaybackSpeedLabel
import com.grayvines.roche.playback.smarttube.SmartTubeUiState
import com.grayvines.roche.ui.components.BottomTabIcon
import com.grayvines.roche.ui.components.CastIcon
import com.grayvines.roche.ui.components.DocumentOpmlIcon
import com.grayvines.roche.ui.components.DownloadTrayIcon
import com.grayvines.roche.ui.components.EntryKindGlyphIcon
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.LocalCastHeaderController
import com.grayvines.roche.ui.components.PodcastSpeedStrip
import com.grayvines.roche.ui.components.RocheSectionHeader
import com.grayvines.roche.ui.components.RocheSegmentedOption
import com.grayvines.roche.ui.components.RocheSegmentedTrack
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.RocheTabTopHeader
import com.grayvines.roche.ui.components.ServerRackIcon
import com.grayvines.roche.ui.components.SettingToggleRow
import com.grayvines.roche.ui.components.UnsavedChangesBackGuard
import com.grayvines.roche.ui.components.VolumeBoostStrip
import com.grayvines.roche.ui.player.CastDevicesPanel
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.SettingsNavKey
import com.grayvines.roche.ui.shell.isUnpinnedDestination
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import kotlin.math.roundToInt

@Composable
fun SettingsTabContent(
    state: SettingsUiState,
    onAction: (MainAction) -> Unit,
) {
    SettingsHubPage(
        state = state,
        onAction = onAction,
        onOpenSubpage = { page -> onAction(MainAction.OpenSettingsSubpage(page)) },
    )
}

@Composable
internal fun SettingsSubpageContent(
    page: SettingsNavKey,
    state: SettingsUiState,
    onAction: (MainAction) -> Unit,
    onBack: () -> Unit,
    onImportDocument: () -> Unit = {},
    onImportOpml: () -> Unit = {},
    onExportOpml: () -> Unit = {},
    onImportAntennaPod: () -> Unit = {},
    onRevealSavedBearerToken: suspend () -> String = { "" },
    castState: ChromecastUiState = ChromecastUiState(),
    smartTubeState: SmartTubeUiState = SmartTubeUiState(),
) {
    when (page) {
        SettingsNavKey.Server ->
            SettingsServerPage(
                state = state,
                onAction = onAction,
                onBack = onBack,
                onRevealSavedBearerToken = onRevealSavedBearerToken,
            )
        SettingsNavKey.Appearance ->
            SettingsAppearancePage(state = state, onAction = onAction, onBack = onBack)
        SettingsNavKey.Navigation ->
            SettingsNavigationBarPage(state = state, onAction = onAction, onBack = onBack)
        SettingsNavKey.Cast ->
            SettingsCastPage(
                castState = castState,
                smartTubeState = smartTubeState,
                onAction = onAction,
                onBack = onBack,
            )
        SettingsNavKey.Data ->
            SettingsDataPage(
                feedCount = state.feeds.size,
                onImportOpml = onImportOpml,
                onExportOpml = onExportOpml,
                onImportAntennaPod = onImportAntennaPod,
                onImportDocument = onImportDocument,
                onBack = onBack,
            )
    }
}

@Composable
internal fun SettingsHubPage(
    state: SettingsUiState,
    onAction: (MainAction) -> Unit,
    onOpenSubpage: (SettingsNavKey) -> Unit,
) {
    val colors = LocalRocheColors.current
    val showBackToHome = state.settings.isUnpinnedDestination(AppTab.SETTINGS)
    Column(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxWidth().zIndex(1f)) {
            RocheTabTopHeader(
                title = "Settings",
                onBackToHome =
                    if (showBackToHome) {
                        { onAction(MainAction.SelectTab(AppTab.HOME)) }
                    } else {
                        null
                    },
            )
            HorizontalDivider(color = colors.border, thickness = 1.dp)
        }

        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            SettingsPreferencesIndexCard(
                state = state,
                onAction = onAction,
                onOpenSubpage = onOpenSubpage,
            )
            SettingsMoreViewsCard(state = state, onAction = onAction)
            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

@Composable
private fun SettingsPreferencesIndexCard(
    state: SettingsUiState,
    onAction: (MainAction) -> Unit,
    onOpenSubpage: (SettingsNavKey) -> Unit,
) {
    val colors = LocalRocheColors.current
    val navSummary =
        remember(state.settings.bottomNavTabs) {
            AppTab.normalizeBottomTabs(state.settings.bottomNavTabs).joinToString(" · ") {
                it.label
            }
        }
    val appearanceSummary = buildAppearanceSummary(state)
    val dataSummary = "${state.feeds.size} feeds · EPUB/PDF, OPML & AntennaPod"

    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        RocheSectionHeader(label = "Preferences")
        RocheSurfaceCard {
            SettingsServerHubRow(
                state = state,
                onSync = { onAction(MainAction.SyncNow) },
                onCancelSync = { onAction(MainAction.CancelSync) },
                onClick = { onOpenSubpage(SettingsNavKey.Server) },
            )
            HorizontalDivider(color = colors.border, thickness = 1.dp)
            SettingsDrilldownRow(
                title = "Appearance & Reading",
                subtitle = appearanceSummary,
                onClick = { onOpenSubpage(SettingsNavKey.Appearance) },
                modifier = Modifier.testTag("settings_appearance_row"),
            ) {
                Text(
                    text = "Aa",
                    color = colors.accentBlue,
                    fontFamily = FontFamily.Serif,
                    fontSize = 15.sp,
                )
            }
            HorizontalDivider(color = colors.border, thickness = 1.dp)
            SettingsDrilldownRow(
                title = "Navigation Bar",
                subtitle = navSummary,
                onClick = { onOpenSubpage(SettingsNavKey.Navigation) },
                modifier = Modifier.testTag("settings_nav_row"),
            ) {
                BottomTabIcon(tab = AppTab.HOME, tint = colors.accentBlue, size = 17.dp)
            }
            HorizontalDivider(color = colors.border, thickness = 1.dp)
            SettingsCastHubRow(onClick = { onOpenSubpage(SettingsNavKey.Cast) })
            HorizontalDivider(color = colors.border, thickness = 1.dp)
            SettingsDrilldownRow(
                title = "Subscriptions & Data",
                subtitle = dataSummary,
                onClick = { onOpenSubpage(SettingsNavKey.Data) },
                modifier = Modifier.testTag("settings_data_row"),
            ) {
                DocumentOpmlIcon(tint = colors.textSecondary, size = 17.dp)
            }
        }
    }
}

@Composable
private fun SettingsCastHubRow(onClick: () -> Unit) {
    val colors = LocalRocheColors.current
    val castHeader = LocalCastHeaderController.current
    val connectedSummary =
        castHeader?.connectedSummary?.takeIf { castHeader.isConnected && it.isNotBlank() }
    val castSummary =
        if (connectedSummary != null) {
            "Connected · $connectedSummary"
        } else {
            "Chromecast speakers & linked TVs"
        }
    val isConnected = castHeader?.isConnected == true
    SettingsDrilldownRow(
        title = "Casting & TVs",
        subtitle = castSummary,
        onClick = onClick,
        modifier = Modifier.testTag("settings_cast_row"),
    ) {
        CastIcon(
            tint = if (isConnected) colors.accentBlue else colors.textSecondary,
            isConnected = isConnected,
            size = 17.dp,
        )
    }
}

@Composable
private fun SettingsServerHubRow(
    state: SettingsUiState,
    onSync: () -> Unit,
    onCancelSync: () -> Unit,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val isConfigured = state.settings.serverUrl.isNotBlank() && state.hasBearerToken
    val hostLabel =
        extractCleanDomain(state.settings.serverUrl).ifBlank { "Configure Self-Hosted Server" }
    val health = resolveSyncHealthPresentation(state, isConfigured, colors)
    val dotColor = health.dotColor
    val subtitle = health.hubSubtitle
    val syncProgress = state.syncProgress

    Row(
        modifier =
            Modifier.fillMaxWidth()
                .clickable(onClick = onClick)
                .semantics { role = Role.Button }
                .padding(horizontal = 14.dp, vertical = 13.dp)
                .testTag("settings_server_row"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SettingsIconContainer {
            ServerRackIcon(tint = colors.accentVerdigris, size = 17.dp)
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(dotColor))
                Text(
                    text = hostLabel,
                    color = colors.textPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = subtitle,
                color = if (syncProgress.isActive) colors.textSecondary else colors.textMuted,
                fontSize = 12.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        SettingsServerHubActionButton(
            isSyncing = state.isSyncing,
            syncProgress = syncProgress,
            onSync = onSync,
            onCancelSync = onCancelSync,
        )
        Text(text = "›", color = colors.textMuted, fontSize = 18.sp)
    }
}

@Composable
private fun SettingsServerHubActionButton(
    isSyncing: Boolean,
    syncProgress: SyncProgressState,
    onSync: () -> Unit,
    onCancelSync: () -> Unit,
) {
    val buttonState =
        resolveSettingsSyncButtonState(
            isSyncing = isSyncing,
            syncProgress = syncProgress,
            idleLabel = "Sync",
            cancelLabel = "Stop",
        )
    val tag =
        if (buttonState.isCancelAction) {
            "settings_hub_cancel_sync_btn"
        } else {
            "settings_hub_sync_btn"
        }
    HeaderActionButton(
        label = buttonState.label,
        enabled = buttonState.enabled,
        onClick = if (buttonState.isCancelAction) onCancelSync else onSync,
        modifier = Modifier.testTag(tag),
    )
}

@Composable
private fun SettingsMoreViewsCard(
    state: SettingsUiState,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val currentTabs = AppTab.normalizeBottomTabs(state.settings.bottomNavTabs)
    val unpinnedTabs =
        AppTab.bottomTabCandidates.filter { it !in currentTabs && it != AppTab.SETTINGS }
    if (unpinnedTabs.isEmpty()) return

    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        RocheSectionHeader(label = "More Views")
        RocheSurfaceCard {
            unpinnedTabs.forEachIndexed { idx, tab ->
                if (idx > 0) {
                    HorizontalDivider(color = colors.border, thickness = 1.dp)
                }
                SettingsDrilldownRow(
                    title = "Open ${tab.label}",
                    subtitle = resolveUnpinnedTabSubtitle(tab, state),
                    onClick = { onAction(MainAction.SelectTab(tab)) },
                    modifier = Modifier.testTag("settings_unpinned_tab_${tab.name.lowercase()}"),
                ) {
                    BottomTabIcon(tab = tab, tint = colors.accentEcru, size = 17.dp)
                }
            }
        }
    }
}

@Composable
internal fun SettingsCastPage(
    castState: ChromecastUiState,
    smartTubeState: SmartTubeUiState,
    onAction: (MainAction) -> Unit,
    onBack: () -> Unit,
) {
    UnsavedChangesBackGuard(
        hasUnsavedChanges = false,
        onNavigateBack = onBack,
    ) { requestBack ->
        Column(modifier = Modifier.fillMaxSize().testTag("settings_cast_page")) {
            SettingsSubPageHeader(title = "Casting & TVs", onBack = requestBack)
            Column(
                modifier =
                    Modifier.fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                CastDevicesPanel(
                    castState = castState,
                    smartTubeState = smartTubeState,
                    onAction = onAction,
                )
                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }
}

@Composable
internal fun SettingsAppearancePage(
    state: SettingsUiState,
    onAction: (MainAction) -> Unit,
    onBack: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        SettingsSubPageHeader(title = "Appearance & Reading", onBack = onBack)
        Column(
            modifier =
                Modifier.fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                RocheSectionHeader(label = "Theme & Typography")
                RocheSurfaceCard {
                    ThemeAndFontPickers(state = state, onAction = onAction)
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                RocheSectionHeader(label = "Inbox & Home")
                RocheSurfaceCard {
                    InboxAndHomeSettingsContent(state = state, onAction = onAction)
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                RocheSectionHeader(label = "YouTube")
                RocheSurfaceCard {
                    SettingToggleRow(
                        title = "DeArrow for YouTube",
                        subtitle =
                            "Replace clickbait YouTube titles and thumbnails with crowdsourced alternatives and clean video frames",
                        checked = state.settings.deArrowEnabled,
                        onCheckedChange = { onAction(MainAction.SetDeArrowEnabled(it)) },
                        contentPadding = SETTINGS_TOGGLE_PADDING,
                        clipShape = null,
                        modifier = Modifier.testTag("dearrow_youtube_toggle"),
                    )
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                RocheSectionHeader(label = "Podcast Playback")
                RocheSurfaceCard {
                    PodcastPlaybackSettingsContent(state = state, onAction = onAction)
                }
            }
            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

@Composable
private fun InboxAndHomeSettingsContent(
    state: SettingsUiState,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    SegmentedSettingBlock(
        title = "Inbox Row Density",
        currentLabel = if (state.settings.ultraDenseRows) "1-line compact" else "2-line + snippet",
    ) {
        SegmentedOptionButton(
            label = "Comfortable",
            selected = !state.settings.ultraDenseRows,
            onClick = { onAction(MainAction.SetUltraDenseRows(false)) },
            modifier = Modifier.testTag("density_comfortable_btn"),
        )
        SegmentedOptionButton(
            label = "Compact 1-Line",
            selected = state.settings.ultraDenseRows,
            onClick = { onAction(MainAction.SetUltraDenseRows(true)) },
            modifier = Modifier.testTag("density_compact_btn"),
        )
    }
    HorizontalDivider(color = colors.border, thickness = 1.dp)
    SettingToggleRow(
        title = "Swipe-Left to Dismiss",
        subtitle =
            "Swipe rows left to dismiss in Inbox, Boards, and Search (replaces inline dismiss button on compact screens)",
        checked = state.settings.swipeToArchive,
        onCheckedChange = { onAction(MainAction.SetSwipeToArchive(it)) },
        contentPadding = SETTINGS_TOGGLE_PADDING,
        clipShape = null,
    )
    HorizontalDivider(color = colors.border, thickness = 1.dp)
    Column(modifier = Modifier.fillMaxWidth()) {
        SettingToggleRow(
            title = "Active List Draws on Home",
            subtitle = "Show active collection draws from generator-enabled lists on Home.",
            checked = state.settings.showCollectionDrawsOnHome,
            onCheckedChange = { onAction(MainAction.SetShowCollectionDrawsOnHome(it)) },
            contentPadding = SETTINGS_TOGGLE_PADDING,
            clipShape = null,
            modifier = Modifier.testTag("collection_draws_home_toggle"),
        )
        HomeDrawsStatusLines(state = state)
    }
}

@Composable
internal fun SettingsDataPage(
    feedCount: Int,
    onImportOpml: () -> Unit,
    onExportOpml: () -> Unit,
    onImportAntennaPod: () -> Unit = {},
    onImportDocument: () -> Unit = {},
    onBack: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        SettingsSubPageHeader(title = "Subscriptions & Data", onBack = onBack)
        Column(
            modifier =
                Modifier.fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            SettingsOpmlDataSection(
                feedCount = feedCount,
                onImportOpml = onImportOpml,
                onExportOpml = onExportOpml,
            )
            Spacer(modifier = Modifier.height(6.dp))
            SettingsDocumentsImportSection(onImportDocument = onImportDocument)
            Spacer(modifier = Modifier.height(6.dp))
            SettingsPodcastMigrationSection(onImportAntennaPod = onImportAntennaPod)
            Spacer(modifier = Modifier.height(6.dp))
            SettingsSupportedLinksSection()
            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

@Composable
private fun SettingsOpmlDataSection(
    feedCount: Int,
    onImportOpml: () -> Unit,
    onExportOpml: () -> Unit,
) {
    val colors = LocalRocheColors.current
    RocheSectionHeader(label = "OPML Feeds")
    RocheSurfaceCard {
        SettingsDrilldownRow(
            title = "Import OPML Subscriptions…",
            subtitle = "Import RSS, Podcasts, YouTube & arXiv feeds from an .opml file",
            subtitleMaxLines = 3,
            onClick = onImportOpml,
            modifier = Modifier.testTag("import_opml_btn"),
        ) {
            DocumentOpmlIcon(tint = colors.textSecondary, size = 17.dp)
        }
        HorizontalDivider(color = colors.border, thickness = 1.dp)
        SettingsDrilldownRow(
            title = "Export OPML Backup…",
            subtitle = "Save all $feedCount subscribed feeds as XML",
            subtitleMaxLines = 3,
            onClick = onExportOpml,
            modifier = Modifier.testTag("export_opml_btn"),
        ) {
            DocumentOpmlIcon(tint = colors.textSecondary, size = 17.dp)
        }
    }
}

@Composable
private fun SettingsDocumentsImportSection(onImportDocument: () -> Unit) {
    val colors = LocalRocheColors.current
    RocheSectionHeader(label = "Documents")
    RocheSurfaceCard {
        SettingsDrilldownRow(
            title = "Import EPUB / PDF…",
            subtitle = "Add local EPUB books or PDFs to your library",
            subtitleMaxLines = 3,
            onClick = onImportDocument,
            modifier = Modifier.testTag("import_document_btn"),
        ) {
            EntryKindGlyphIcon(kind = EntryKind.BOOK, tint = colors.textSecondary, size = 17.dp)
        }
    }
}

@Composable
private fun SettingsPodcastMigrationSection(onImportAntennaPod: () -> Unit) {
    val colors = LocalRocheColors.current
    RocheSectionHeader(label = "Podcast Migration")
    RocheSurfaceCard {
        SettingsDrilldownRow(
            title = "Import AntennaPod Backup…",
            subtitle =
                "Import podcasts, listening history, chapters, favorites & queue. " +
                    "Export in AntennaPod via Settings → Import/Export → Database Export.",
            subtitleMaxLines = 3,
            onClick = onImportAntennaPod,
            modifier = Modifier.testTag("import_antennapod_btn"),
        ) {
            DownloadTrayIcon(tint = colors.textSecondary, size = 17.dp)
        }
    }
}

@Composable
internal fun SettingsSubPageHeader(
    title: String,
    onBack: () -> Unit,
    content: (@Composable () -> Unit)? = null,
) {
    val colors = LocalRocheColors.current
    Column(modifier = Modifier.fillMaxWidth().zIndex(1f)) {
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier =
                    Modifier.minimumInteractiveComponentSize()
                        .clip(RocheShapes.Control)
                        .clickable(onClick = onBack)
                        .semantics { role = Role.Button }
                        .padding(horizontal = 4.dp, vertical = 4.dp)
                        .testTag("settings_subpage_back_btn"),
            ) {
                Text(text = "← Settings", color = colors.accentBlue, fontSize = 13.sp)
            }
            Text(
                text = title,
                color = colors.textPrimary,
                fontFamily = currentHeadlineFontFamily(),
                fontSize = 17.5.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (content != null) {
                content()
            }
        }
        HorizontalDivider(color = colors.border, thickness = 1.dp)
    }
}

@Composable
internal fun ThemeAndFontPickers(
    state: SettingsUiState,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val themeMode = state.settings.themeMode
    val isSerif = state.settings.headlineFont == HeadlineFont.SERIF
    val currentThemeLabel =
        when (themeMode) {
            ThemeMode.SYSTEM -> "Match System"
            ThemeMode.DARK -> "Dark Ink"
            ThemeMode.LIGHT -> "Paper Light"
        }

    SegmentedSettingBlock(
        title = "Color Theme",
        currentLabel = currentThemeLabel,
    ) {
        SegmentedOptionButton(
            label = "Auto",
            selected = themeMode == ThemeMode.SYSTEM,
            onClick = { onAction(MainAction.SetThemeMode(ThemeMode.SYSTEM)) },
            modifier = Modifier.testTag("theme_system_btn"),
        )
        SegmentedOptionButton(
            label = "Dark",
            selected = themeMode == ThemeMode.DARK,
            swatchColor = Color(DARK_INK_SWATCH),
            onClick = { onAction(MainAction.SetThemeMode(ThemeMode.DARK)) },
            modifier = Modifier.testTag("theme_dark_btn"),
        )
        SegmentedOptionButton(
            label = "Light",
            selected = themeMode == ThemeMode.LIGHT,
            swatchColor = Color(PAPER_LIGHT_SWATCH),
            onClick = { onAction(MainAction.SetThemeMode(ThemeMode.LIGHT)) },
            modifier = Modifier.testTag("theme_paper_btn"),
        )
    }
    HorizontalDivider(color = colors.border, thickness = 1.dp)
    SegmentedSettingBlock(
        title = "Headline Font",
        currentLabel = if (isSerif) "Editorial Serif" else "Clean Sans",
    ) {
        SegmentedOptionButton(
            label = "Aa Editorial Serif",
            selected = isSerif,
            fontFamily = FontFamily.Serif,
            onClick = { onAction(MainAction.SetHeadlineFont(HeadlineFont.SERIF)) },
            modifier = Modifier.testTag("font_serif_btn"),
        )
        SegmentedOptionButton(
            label = "Aa Sans-Serif",
            selected = !isSerif,
            fontFamily = FontFamily.SansSerif,
            onClick = { onAction(MainAction.SetHeadlineFont(HeadlineFont.SANS)) },
            modifier = Modifier.testTag("font_sans_btn"),
        )
    }
    HorizontalDivider(color = colors.border, thickness = 1.dp)
    ReaderFontScaleSettingRow(scale = state.settings.readerFontScale, onAction = onAction)
}

@Composable
private fun ReaderFontScaleSettingRow(
    scale: Float,
    onAction: (MainAction) -> Unit,
) {
    val pct = (scale * 100f).roundToInt()
    val defaultPct = (Settings.DEFAULT_READER_FONT_SCALE * 100f).roundToInt()
    val canDecrease = canDecreaseReaderFontScale(scale)
    val canIncrease = canIncreaseReaderFontScale(scale)
    SegmentedSettingBlock(title = "Default Reader Text Size", currentLabel = "$pct%") {
        SegmentedOptionButton(
            label = "A−",
            selected = false,
            enabled = canDecrease,
            semanticRole = Role.Button,
            onClick = {
                onAction(
                    MainAction.SetReaderFontScale(stepReaderFontScale(scale, increase = false))
                )
            },
            modifier = Modifier.testTag("settings_reader_scale_dec"),
        )
        SegmentedOptionButton(
            label = "$defaultPct%",
            selected = pct == defaultPct,
            onClick = {
                onAction(MainAction.SetReaderFontScale(Settings.DEFAULT_READER_FONT_SCALE))
            },
            modifier = Modifier.testTag("settings_reader_scale_reset"),
        )
        SegmentedOptionButton(
            label = "A+",
            selected = false,
            enabled = canIncrease,
            semanticRole = Role.Button,
            onClick = {
                onAction(MainAction.SetReaderFontScale(stepReaderFontScale(scale, increase = true)))
            },
            modifier = Modifier.testTag("settings_reader_scale_inc"),
        )
    }
}

@Composable
private fun PodcastPlaybackSettingsContent(
    state: SettingsUiState,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val currentSpeed = state.settings.defaultPlaybackSpeed
    val speedLabel = formatPlaybackSpeedLabel(currentSpeed)
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 13.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = "Default Playback Speed", color = colors.textPrimary, fontSize = 14.sp)
            Text(text = speedLabel, color = colors.textMuted, fontSize = 11.5.sp)
        }
        PodcastSpeedStrip(
            selectedSpeed = currentSpeed,
            onSelectSpeed = { preset ->
                onAction(MainAction.SetPlaybackSpeed(preset, applyToCurrentPodcast = false))
            },
            chipTestTagPrefix = "settings_speed_preset_",
        )
    }
    HorizontalDivider(color = colors.border, thickness = 1.dp)
    SettingToggleRow(
        title = "Smart Rewind",
        subtitle = "Rewind a few seconds automatically after pausing",
        checked = state.settings.smartRewindEnabled,
        onCheckedChange = { onAction(MainAction.SetSmartRewind(it)) },
        contentPadding = SETTINGS_TOGGLE_PADDING,
        clipShape = null,
        modifier = Modifier.testTag("settings_smart_rewind_toggle"),
    )
    HorizontalDivider(color = colors.border, thickness = 1.dp)
    SettingToggleRow(
        title = "Skip Silence",
        subtitle = "Shorten long silent pauses during podcast playback",
        checked = state.settings.skipSilenceEnabled,
        onCheckedChange = { onAction(MainAction.SetSkipSilence(it)) },
        contentPadding = SETTINGS_TOGGLE_PADDING,
        clipShape = null,
        modifier = Modifier.testTag("settings_skip_silence_toggle"),
    )
    HorizontalDivider(color = colors.border, thickness = 1.dp)
    DefaultVolumeBoostSettingsBlock(state = state, onAction = onAction)
}

@Composable
private fun DefaultVolumeBoostSettingsBlock(
    state: SettingsUiState,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val currentBoost = state.settings.defaultVolumeBoost
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 13.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = "Default Volume Boost", color = colors.textPrimary, fontSize = 14.sp)
            Text(
                text = currentBoost.label,
                color = colors.textMuted,
                fontSize = 11.5.sp,
                modifier = Modifier.testTag("settings_volume_boost_value"),
            )
        }
        Text(
            text =
                "Boost voice clarity and level quiet podcast audio " +
                    "(can be overridden per podcast)",
            color = colors.textMuted,
            fontSize = 12.sp,
        )
        VolumeBoostStrip(
            selectedBoost = currentBoost,
            onSelectBoost = { preset -> onAction(MainAction.SetDefaultVolumeBoost(preset)) },
            chipTestTagPrefix = "settings_volume_boost_",
        )
    }
}

@Composable
internal fun HomeDrawsStatusLines(state: SettingsUiState) {
    val enabled = state.enabledGenerators
    if (!state.settings.showCollectionDrawsOnHome || enabled.isEmpty()) return
    val colors = LocalRocheColors.current
    Column(
        modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        enabled.forEach { gen ->
            val draw = gen.currentDraw
            val cleanColTitle = stripInlineMathDelimiters(gen.collectionTitle)
            val summary =
                if (draw != null) {
                    val cleanTitle = stripInlineMathDelimiters(draw.title)
                    val cleanCreator = stripInlineMathDelimiters(draw.creator)
                    val byPart = cleanCreator.takeIf { it.isNotBlank() }?.let { " — $it" }.orEmpty()
                    "$cleanColTitle (${gen.completedCount}/${gen.totalCount}): $cleanTitle$byPart"
                } else {
                    "$cleanColTitle: pool complete (${gen.completedCount}/${gen.totalCount})"
                }
            Text(
                text = summary,
                color = colors.textSecondary,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private val SETTINGS_TOGGLE_PADDING = PaddingValues(horizontal = 14.dp, vertical = 10.dp)

@Composable
internal fun SegmentedSettingBlock(
    title: String,
    currentLabel: String,
    content: @Composable RowScope.() -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 13.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = title, color = colors.textPrimary, fontSize = 14.sp)
            Text(text = currentLabel, color = colors.textMuted, fontSize = 11.5.sp)
        }
        RocheSegmentedTrack(modifier = Modifier.fillMaxWidth(), content = content)
    }
}

@Composable
internal fun RowScope.SegmentedOptionButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    semanticRole: Role = Role.RadioButton,
    swatchColor: Color? = null,
    fontFamily: FontFamily = FontFamily.SansSerif,
) {
    RocheSegmentedOption(
        label = label,
        selected = selected,
        onClick = onClick,
        modifier = modifier.weight(1f),
        enabled = enabled,
        semanticRole = semanticRole,
        swatchColor = swatchColor,
        fontFamily = fontFamily,
    )
}

@Composable
internal fun SettingsDrilldownRow(
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitleMaxLines: Int = 1,
    content: @Composable () -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .semantics { role = Role.Button }
                .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SettingsIconContainer(content = content)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                color = colors.textPrimary,
                fontSize = 14.sp,
                fontWeight = FontWeight.Normal,
            )
            Text(
                text = subtitle,
                color = colors.textMuted,
                fontSize = 12.sp,
                maxLines = subtitleMaxLines,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(text = "›", color = colors.textMuted, fontSize = 18.sp)
    }
}

@Composable
internal fun SettingsIconContainer(content: @Composable () -> Unit) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Small
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.size(34.dp)
                .clip(shape)
                .background(colors.surfaceElevated)
                .border(0.75.dp, colors.border.copy(alpha = 0.7f), shape),
    ) {
        content()
    }
}

private fun buildAppearanceSummary(state: SettingsUiState): String {
    val theme =
        when (state.settings.themeMode) {
            ThemeMode.SYSTEM -> "System"
            ThemeMode.DARK -> "Dark Ink"
            ThemeMode.LIGHT -> "Paper Light"
        }
    val font = if (state.settings.headlineFont == HeadlineFont.SERIF) "Serif" else "Sans"
    val density = if (state.settings.ultraDenseRows) "Compact" else "Comfortable"
    return "$theme · $font · $density"
}

private fun resolveUnpinnedTabSubtitle(
    tab: AppTab,
    state: SettingsUiState,
): String =
    when (tab) {
        AppTab.HOME -> "Quick access to Home widgets"
        AppTab.INBOX -> "Chronological stream from subscribed feeds"
        AppTab.BOARDS -> formatBoardsUnpinnedSubtitle(state)
        AppTab.DIARY -> "Chronological consumption log (${state.consumedCount} logged)"
        AppTab.QUEUE -> "${state.inProgressCount} in progress · ${state.wantItemCount} want"
        AppTab.OFFLINE -> "${state.offlineEntryCount} cached articles & episodes"
        AppTab.STARRED -> "${state.totalStarredCount} starred entries"
        AppTab.LISTS -> "Ranked collections & custom lists"
        else -> "Open ${tab.label}"
    }

internal fun formatBoardsUnpinnedSubtitle(state: SettingsUiState): String {
    val totalCount = state.boards.size
    val activeCount = state.boards.count { it.isActive }
    return when {
        totalCount == 0 -> "Live front pages & Hacker News"
        activeCount == 0 && totalCount == 1 -> "1 paused board"
        activeCount == 0 -> "$totalCount paused boards"
        activeCount == 1 -> "1 active board"
        else -> "$activeCount active boards"
    }
}

private const val DARK_INK_SWATCH = 0xFF111110
private const val PAPER_LIGHT_SWATCH = 0xFFFAF8F4
