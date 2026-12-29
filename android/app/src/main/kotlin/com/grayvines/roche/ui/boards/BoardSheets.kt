@file:Suppress("MagicNumber")

package com.grayvines.roche.ui.boards

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.boards.DEFAULT_BOARD_POLL_INTERVAL_MINUTES
import com.grayvines.roche.data.boards.HackerNewsSection
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.BoardOrderMode
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.playback.smarttube.shouldCastVideoToSmartTube
import com.grayvines.roche.ui.components.FilterChipPill
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.LocalSmartTubeConnected
import com.grayvines.roche.ui.components.RocheActionPillVisual
import com.grayvines.roche.ui.components.RocheAlertDialog
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheFormModalBottomSheet
import com.grayvines.roche.ui.components.RocheModalBottomSheet
import com.grayvines.roche.ui.components.RocheOutlinedTextField
import com.grayvines.roche.ui.components.RocheSheetActionCardGroup
import com.grayvines.roche.ui.components.RocheSheetActionRow
import com.grayvines.roche.ui.components.RocheSheetActionSpec
import com.grayvines.roche.ui.components.RocheStarActionButton
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.SheetActionFooter
import com.grayvines.roche.ui.components.SiteFaviconBadge
import com.grayvines.roche.ui.components.addSmartTubeSheetActions
import com.grayvines.roche.ui.components.rememberDeArrowUi
import com.grayvines.roche.ui.components.rememberEntryThumbnailState
import com.grayvines.roche.ui.components.resolveVideoOpenCallback
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

internal fun hasAddBoardUnsavedChanges(
    selectedSection: HackerNewsSection,
    customUrl: String,
    customTitle: String,
    pollInterval: Int,
): Boolean =
    customUrl.trim().isNotEmpty() ||
        customTitle.trim().isNotEmpty() ||
        selectedSection != HackerNewsSection.TOP ||
        pollInterval != DEFAULT_BOARD_POLL_INTERVAL_MINUTES

internal fun hasEditBoardUnsavedChanges(
    board: BoardSummary,
    titleDraft: String,
    orderModeDraft: BoardOrderMode,
    pollIntervalDraft: Int,
): Boolean =
    titleDraft.trim() != board.title.trim() ||
        pollIntervalDraft != board.pollInterval ||
        orderModeDraft != board.orderMode

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddBoardBottomSheet(
    existingBoards: List<BoardSummary>,
    onDismiss: () -> Unit,
    onCreateBoard:
        (
            adapterType: BoardAdapterType,
            sectionOrUrl: String,
            title: String?,
            pollInterval: Int,
        ) -> Unit,
) {
    var selectedSection by rememberSaveable { mutableStateOf(HackerNewsSection.TOP) }
    var customUrl by rememberSaveable { mutableStateOf("") }
    var customTitle by rememberSaveable { mutableStateOf("") }
    var pollInterval by rememberSaveable { mutableIntStateOf(DEFAULT_BOARD_POLL_INTERVAL_MINUTES) }

    val trimmedUrl = customUrl.trim()
    val parsedUrlSection =
        remember(trimmedUrl) {
            if (trimmedUrl.isEmpty()) null else HackerNewsSection.fromSectionOrUrl(trimmedUrl)
        }
    val hasInvalidUrl = trimmedUrl.isNotEmpty() && parsedUrlSection == null
    val effectiveSection = parsedUrlSection ?: selectedSection
    val alreadyExists =
        remember(existingBoards, effectiveSection) {
            existingBoards.any {
                it.adapterType == BoardAdapterType.HACKER_NEWS &&
                    it.sourceKey.equals(effectiveSection.sourceKey, ignoreCase = true)
            }
        }

    val hasUnsavedChanges =
        hasAddBoardUnsavedChanges(
            selectedSection = selectedSection,
            customUrl = customUrl,
            customTitle = customTitle,
            pollInterval = pollInterval,
        )

    RocheFormModalBottomSheet(hasUnsavedChanges = hasUnsavedChanges, onDismiss = onDismiss) { guard
        ->
        AddBoardSheetForm(
            selectedSection = effectiveSection,
            customUrl = customUrl,
            customTitle = customTitle,
            pollInterval = pollInterval,
            hasInvalidUrl = hasInvalidUrl,
            alreadyExists = alreadyExists,
            onSelectSection = { section ->
                selectedSection = section
                customUrl = ""
            },
            onCustomUrlChange = { next ->
                customUrl = next.replace("\n", "").replace("\r", "")
                HackerNewsSection.fromSectionOrUrl(next)?.let { parsed ->
                    selectedSection = parsed
                }
            },
            onCustomTitleChange = { customTitle = it },
            onSelectPollInterval = { pollInterval = it },
            onDismiss = guard.requestDismiss,
            onSubmit = {
                val sectionOrUrl = trimmedUrl.ifEmpty { effectiveSection.sourceKey }
                onCreateBoard(
                    BoardAdapterType.HACKER_NEWS,
                    sectionOrUrl,
                    customTitle.trim().takeIf { it.isNotEmpty() },
                    pollInterval,
                )
            },
        )
    }
}

@Composable
private fun AddBoardSheetForm(
    selectedSection: HackerNewsSection,
    customUrl: String,
    customTitle: String,
    pollInterval: Int,
    hasInvalidUrl: Boolean,
    alreadyExists: Boolean,
    onSelectSection: (HackerNewsSection) -> Unit,
    onCustomUrlChange: (String) -> Unit,
    onCustomTitleChange: (String) -> Unit,
    onSelectPollInterval: (Int) -> Unit,
    onDismiss: () -> Unit,
    onSubmit: () -> Unit,
) {
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 10.dp)
                .testTag("add_board_sheet"),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        AddBoardSheetHeading()
        BoardHackerNewsSectionPicker(
            selectedSection = selectedSection,
            onSelectSection = onSelectSection,
            tagPrefix = "add_board_section",
        )
        AddBoardUrlInputField(
            customUrl = customUrl,
            hasInvalidUrl = hasInvalidUrl,
            alreadyExists = alreadyExists,
            onCustomUrlChange = onCustomUrlChange,
        )
        RocheOutlinedTextField(
            value = customTitle,
            onValueChange = onCustomTitleChange,
            label = { Text("Custom Title (optional)", fontSize = 12.5.sp) },
            placeholder = { Text(selectedSection.defaultTitle, fontSize = 12.5.sp) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("add_board_title_input"),
        )
        BoardPollIntervalPicker(
            selectedMinutes = pollInterval,
            onSelectMinutes = onSelectPollInterval,
            tagPrefix = "add_board_interval",
        )
        SheetActionFooter(
            confirmLabel = if (alreadyExists) "Update & Refresh" else "Add Board",
            confirmEnabled = !hasInvalidUrl,
            confirmTestTag = "add_board_submit_btn",
            onCancel = onDismiss,
            onConfirm = onSubmit,
        )
        Spacer(modifier = Modifier.height(14.dp))
    }
}

@Composable
private fun AddBoardSheetHeading() {
    val colors = LocalRocheColors.current
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = "Add Board",
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 19.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            text = "Snapshot front pages that stay separate from your Feed Inbox.",
            color = colors.textSecondary,
            fontSize = 13.sp,
        )
    }
    BoardSectionHeaderLabel("SOURCE")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChipPill(
            label = BoardAdapterType.HACKER_NEWS.displayLabel,
            selected = true,
            role = Role.RadioButton,
            onClick = {},
            modifier = Modifier.testTag("add_board_adapter_hn"),
        )
    }
}

@Composable
private fun AddBoardUrlInputField(
    customUrl: String,
    hasInvalidUrl: Boolean,
    alreadyExists: Boolean,
    onCustomUrlChange: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    val helperPair =
        when {
            hasInvalidUrl ->
                "Use a news.ycombinator.com URL (/, /best, /ask, /show, /newest)" to
                    colors.accentIndianRed
            alreadyExists ->
                "Already added — saving will reactivate and refresh this board." to colors.textMuted
            else -> null
        }
    RocheOutlinedTextField(
        value = customUrl,
        onValueChange = onCustomUrlChange,
        label = { Text("Or paste Hacker News URL", fontSize = 12.5.sp) },
        placeholder = { Text("https://news.ycombinator.com/best", fontSize = 12.5.sp) },
        textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.5.sp),
        keyboardOptions =
            KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
        isError = hasInvalidUrl,
        supportingText =
            helperPair?.let { (msg, tint) ->
                { Text(text = msg, color = tint, fontSize = 11.5.sp) }
            },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().testTag("add_board_url_input"),
    )
}

private class EditBoardDraftState(
    val title: androidx.compose.runtime.MutableState<String>,
    val orderMode: androidx.compose.runtime.MutableState<BoardOrderMode>,
    val pollInterval: androidx.compose.runtime.MutableIntState,
)

@Composable
private fun rememberEditBoardDrafts(board: BoardSummary): EditBoardDraftState {
    var syncedTitle by rememberSaveable(board.id) { mutableStateOf(board.title) }
    val title = rememberSaveable(board.id) { mutableStateOf(board.title) }
    var syncedOrderMode by rememberSaveable(board.id) { mutableStateOf(board.orderMode) }
    val orderMode = rememberSaveable(board.id) { mutableStateOf(board.orderMode) }
    var syncedPollInterval by rememberSaveable(board.id) { mutableIntStateOf(board.pollInterval) }
    val pollInterval = rememberSaveable(board.id) { mutableIntStateOf(board.pollInterval) }
    if (board.title != syncedTitle) {
        if (title.value.trim() == syncedTitle.trim()) title.value = board.title
        syncedTitle = board.title
    }
    if (board.orderMode != syncedOrderMode) {
        if (orderMode.value == syncedOrderMode) orderMode.value = board.orderMode
        syncedOrderMode = board.orderMode
    }
    if (board.pollInterval != syncedPollInterval) {
        if (pollInterval.intValue == syncedPollInterval) pollInterval.intValue = board.pollInterval
        syncedPollInterval = board.pollInterval
    }
    return EditBoardDraftState(title = title, orderMode = orderMode, pollInterval = pollInterval)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditBoardBottomSheet(
    board: BoardSummary,
    isRefreshing: Boolean,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    var confirmDelete by rememberSaveable(board.id) { mutableStateOf(false) }
    val drafts = rememberEditBoardDrafts(board)
    val hasUnsavedChanges =
        hasEditBoardUnsavedChanges(
            board = board,
            titleDraft = drafts.title.value,
            orderModeDraft = drafts.orderMode.value,
            pollIntervalDraft = drafts.pollInterval.intValue,
        )

    RocheFormModalBottomSheet(
        hasUnsavedChanges = hasUnsavedChanges,
        guardKey = board.id,
        onDismiss = { onAction(MainAction.CloseEditBoardSheet) },
    ) { guard ->
        EditBoardSheetBody(
            board = board,
            titleDraft = drafts.title.value,
            orderModeDraft = drafts.orderMode.value,
            pollIntervalDraft = drafts.pollInterval.intValue,
            hasUnsavedChanges = hasUnsavedChanges,
            isRefreshing = isRefreshing,
            onTitleChange = { drafts.title.value = it },
            onOrderModeChange = { drafts.orderMode.value = it },
            onPollIntervalChange = { drafts.pollInterval.intValue = it },
            onConfirmDiscardBefore = { action -> guard.confirmDiscardBefore(action = action) },
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
            onRequestDelete = { confirmDelete = true },
        )
    }

    if (confirmDelete) {
        BoardDeleteConfirmDialog(
            boardTitle = board.title,
            onDismiss = { confirmDelete = false },
            onConfirm = {
                confirmDelete = false
                onAction(MainAction.DeleteBoard(board.id))
            },
        )
    }
}

@Composable
private fun EditBoardSheetBody(
    board: BoardSummary,
    titleDraft: String,
    orderModeDraft: BoardOrderMode,
    pollIntervalDraft: Int,
    hasUnsavedChanges: Boolean,
    isRefreshing: Boolean,
    onTitleChange: (String) -> Unit,
    onOrderModeChange: (BoardOrderMode) -> Unit,
    onPollIntervalChange: (Int) -> Unit,
    onConfirmDiscardBefore: (() -> Unit) -> Unit,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onRequestDelete: () -> Unit,
) {
    val cleanTitle = titleDraft.trim()
    val canSaveChanges = cleanTitle.isNotEmpty() && hasUnsavedChanges
    val refreshBoard: () -> Unit = {
        onConfirmDiscardBefore {
            onAction(MainAction.CloseEditBoardSheet)
            onAction(MainAction.RefreshBoard(board.id))
        }
    }
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 10.dp)
                .testTag("edit_board_sheet"),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        EditBoardHeaderBlock(board = board)
        BoardHealthCard(board = board, onRetryRefresh = refreshBoard)
        EditBoardConfigFields(
            titleDraft = titleDraft,
            orderModeDraft = orderModeDraft,
            pollIntervalDraft = pollIntervalDraft,
            hasChanges = canSaveChanges,
            onTitleChange = onTitleChange,
            onOrderModeChange = onOrderModeChange,
            onPollIntervalChange = onPollIntervalChange,
            onSaveChanges = {
                onAction(
                    MainAction.UpdateBoard(
                        boardId = board.id,
                        title = cleanTitle.takeIf { it != board.title.trim() },
                        pollInterval = pollIntervalDraft.takeIf { it != board.pollInterval },
                        orderMode = orderModeDraft.takeIf { it != board.orderMode },
                    )
                )
            },
        )
        EditBoardActionsCard(
            board = board,
            isRefreshing = isRefreshing,
            onRefresh = refreshBoard,
            onOpenBrowser = {
                onConfirmDiscardBefore {
                    onAction(MainAction.CloseEditBoardSheet)
                    onOpenExternalUrl(board.sourceUrl)
                }
            },
            onTogglePause = {
                onConfirmDiscardBefore {
                    onAction(MainAction.UpdateBoard(boardId = board.id, isActive = board.isPaused))
                }
            },
            onRequestDelete = onRequestDelete,
        )
        Spacer(modifier = Modifier.height(16.dp))
    }
}

@Composable
private fun EditBoardHeaderBlock(board: BoardSummary) {
    val colors = LocalRocheColors.current
    val sectionLabel = board.hnSection?.let(::hnSectionLabel)
    val sourceMeta =
        if (sectionLabel != null) {
            "${board.adapterType.displayLabel} · $sectionLabel"
        } else {
            board.adapterType.displayLabel
        }
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(
            text = remember(board.title) { stripInlineMathDelimiters(board.title) },
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 18.5.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            text = sourceMeta,
            color = colors.textSecondary,
            fontSize = 12.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = board.sourceUrl,
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun BoardHealthCard(
    board: BoardSummary,
    onRetryRefresh: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val freshness =
        remember(board.isPaused, board.snapshotFetchedAt, board.lastPolledAt) {
            formatBoardFreshnessLabel(board)
        }
    val errorText = board.lastError?.trim()?.takeIf { it.isNotEmpty() }
    val clickMod =
        if (errorText != null) {
            Modifier.heightIn(min = 48.dp)
                .clickable(
                    role = Role.Button,
                    onClickLabel = "Retry refresh",
                    onClick = onRetryRefresh,
                )
        } else {
            Modifier
        }
    RocheSurfaceCard {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .then(clickMod)
                    .padding(horizontal = 14.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = freshness,
                    color = colors.textSecondary,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text =
                        "${board.bufferedItemCount} cached · ${board.dismissedItemCount} dismissed",
                    color = colors.textMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                )
            }
            if (errorText != null) {
                BoardHealthErrorBlock(errorText = errorText)
            }
        }
    }
}

@Composable
private fun BoardHealthErrorBlock(errorText: String) {
    val colors = LocalRocheColors.current
    Text(
        text = errorText,
        color = colors.accentIndianRed,
        fontSize = 12.sp,
        maxLines = 3,
        overflow = TextOverflow.Ellipsis,
    )
    RocheActionPillVisual(
        label = "↻ Retry Refresh",
        style = RocheButtonStyle.SECONDARY,
        clearSemantics = true,
    )
}

@Composable
private fun EditBoardConfigFields(
    titleDraft: String,
    orderModeDraft: BoardOrderMode,
    pollIntervalDraft: Int,
    hasChanges: Boolean,
    onTitleChange: (String) -> Unit,
    onOrderModeChange: (BoardOrderMode) -> Unit,
    onPollIntervalChange: (Int) -> Unit,
    onSaveChanges: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        RocheOutlinedTextField(
            value = titleDraft,
            onValueChange = onTitleChange,
            label = { Text("Board Title", fontSize = 12.5.sp) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("edit_board_title_input"),
        )
        BoardOrderModePicker(
            selectedOrderMode = orderModeDraft,
            onSelectOrderMode = onOrderModeChange,
            tagPrefix = "edit_board_order",
        )
        BoardPollIntervalPicker(
            selectedMinutes = pollIntervalDraft,
            onSelectMinutes = onPollIntervalChange,
            tagPrefix = "edit_board_interval",
        )
        HeaderActionButton(
            label = "Save Changes",
            style = if (hasChanges) RocheButtonStyle.PRIMARY else RocheButtonStyle.SECONDARY,
            enabled = hasChanges,
            fillWidth = true,
            onClick = onSaveChanges,
            modifier = Modifier.fillMaxWidth().testTag("edit_board_save_btn"),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BoardStoryContextBottomSheet(
    item: BoardItemView,
    userLists: List<CatalogListSummary>,
    onAction: (MainAction) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    isSmartTubeConnected: Boolean = LocalSmartTubeConnected.current,
    isViewingInBoardReader: Boolean = false,
) {
    RocheModalBottomSheet(onDismissRequest = { onAction(MainAction.CloseBoardStoryContextSheet) }) {
        BoardStoryContextSheetBody(
            item = item,
            userLists = userLists,
            isSmartTubeConnected = isSmartTubeConnected,
            isViewingInBoardReader = isViewingInBoardReader,
            onAction = onAction,
            onShareLink = onShareLink,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }
}

@Composable
private fun BoardStoryContextSheetBody(
    item: BoardItemView,
    userLists: List<CatalogListSummary>,
    isSmartTubeConnected: Boolean,
    isViewingInBoardReader: Boolean,
    onAction: (MainAction) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 10.dp)
                .testTag("board_story_context_sheet"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        BoardStoryContextHeader(
            item = item,
            onToggleStar = {
                onAction(MainAction.ToggleBoardItemStar(item.boardId, item.externalId, item))
            },
        )
        BoardStoryContextLinksCard(
            item = item,
            isSmartTubeConnected = isSmartTubeConnected,
            isViewingInBoardReader = isViewingInBoardReader,
            onAction = onAction,
            onShareLink = onShareLink,
            onOpenExternalUrl = onOpenExternalUrl,
        )
        BoardStoryContextLibraryCard(item = item, onAction = onAction)
        if (userLists.isNotEmpty()) {
            BoardStoryContextListsBlock(item = item, userLists = userLists, onAction = onAction)
        }
        BoardStoryContextDismissCard(item = item, onAction = onAction)
        Spacer(modifier = Modifier.height(14.dp))
    }
}

@Composable
private fun BoardStoryContextHeader(
    item: BoardItemView,
    onToggleStar: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val previewThumb = rememberBoardPreviewThumbnail(item.url, item.thumbnailUrl)
    val deArrow = rememberDeArrowUi(item.url, item.title, previewThumb)
    val thumbPainter =
        rememberEntryThumbnailState(
                thumbnailUrl = deArrow.primaryThumbnailUrl,
                fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
                preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
            )
            .painter
    val metaLine = remember(item) { formatBoardStoryMetadata(item) }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        thumbPainter?.let { BoardStoryContextThumb(painter = it) }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text =
                    remember(deArrow.displayTitle) {
                        formatInlineMathAnnotated(deArrow.displayTitle)
                    },
                color = colors.textPrimary,
                fontFamily = currentHeadlineFontFamily(),
                fontSize = 17.5.sp,
                lineHeight = 22.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
            if (metaLine.isNotEmpty()) {
                BoardStoryContextMetaRow(item = item, metaLine = metaLine)
            }
        }
        RocheStarActionButton(
            isStarred = item.isStarred,
            noun = "story",
            onClick = onToggleStar,
            modifier = Modifier.testTag("board_ctx_star"),
        )
    }
}

@Composable
private fun BoardStoryContextThumb(painter: androidx.compose.ui.graphics.painter.Painter) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Small
    Image(
        painter = painter,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier =
            Modifier.padding(top = 2.dp)
                .size(width = 64.dp, height = 44.dp)
                .clip(shape)
                .background(colors.surfaceElevated)
                .border(1.dp, colors.border, shape)
                .testTag("board_ctx_thumb"),
    )
}

@Composable
private fun BoardStoryContextMetaRow(item: BoardItemView, metaLine: String) {
    val colors = LocalRocheColors.current
    val showFavicon =
        !item.isSelfPost &&
            (item.displayDomain.isNotBlank() || item.linkedFeedFaviconCandidates.isNotEmpty())
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (showFavicon) {
            SiteFaviconBadge(
                faviconCandidates = item.linkedFeedFaviconCandidates,
                domain = item.displayDomain,
                title = item.linkedFeedTitle ?: item.displayDomain,
                feedType = item.linkedFeedType,
                size = 14.dp,
            )
        }
        Text(
            text = "#${item.rank} · $metaLine",
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
    }
}

@Composable
private fun BoardStoryContextLinksCard(
    item: BoardItemView,
    isSmartTubeConnected: Boolean,
    isViewingInBoardReader: Boolean,
    onAction: (MainAction) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    val onOpenVideo = resolveVideoOpenCallback(onOpenExternalUrl)
    val actions =
        buildBoardStoryContextLinkActions(
            item = item,
            isSmartTubeConnected = isSmartTubeConnected,
            isViewingInBoardReader = isViewingInBoardReader,
            accentBlue = colors.accentBlue,
            onAction = onAction,
            onOpenVideo = onOpenVideo,
            onShareLink = onShareLink,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    RocheSheetActionCardGroup(actions)
}

internal fun buildBoardStoryContextLinkActions(
    item: BoardItemView,
    isSmartTubeConnected: Boolean,
    isViewingInBoardReader: Boolean = false,
    accentBlue: androidx.compose.ui.graphics.Color,
    onAction: (MainAction) -> Unit,
    onOpenVideo: (SmartTubeVideoRequest) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
): List<RocheSheetActionSpec> = buildList {
    if (shouldCastVideoToSmartTube(isSmartTubeConnected, item.url)) {
        addBoardStoryCastActions(item, isViewingInBoardReader, accentBlue, onAction, onOpenVideo)
    }
    val showOriginal = !item.isSelfPost && item.url.isNotBlank()
    if (showOriginal) {
        add(
            RocheSheetActionSpec(
                label = "Open Original ↗",
                onClick = {
                    onAction(MainAction.CloseBoardStoryContextSheet)
                    onOpenExternalUrl(item.url)
                },
                modifier = Modifier.testTag("board_ctx_open_original"),
            )
        )
    }
    val discussionUrl = item.discussionUrl?.takeIf { it.isNotBlank() }
    if (discussionUrl != null) {
        add(
            RocheSheetActionSpec(
                label = boardDiscussionSheetLabel(item.commentCount),
                onClick = {
                    onAction(MainAction.CloseBoardStoryContextSheet)
                    onOpenExternalUrl(discussionUrl)
                },
                modifier = Modifier.testTag("board_ctx_open_discussion"),
            )
        )
    }
    val shareUrl = item.url.ifBlank { discussionUrl.orEmpty() }
    if (shareUrl.isNotBlank()) {
        add(
            RocheSheetActionSpec(
                label = "Share link…",
                onClick = {
                    onAction(MainAction.CloseBoardStoryContextSheet)
                    onShareLink(stripInlineMathDelimiters(item.title), shareUrl)
                },
                modifier = Modifier.testTag("board_ctx_share"),
            )
        )
    }
}

private fun MutableList<RocheSheetActionSpec>.addBoardStoryCastActions(
    item: BoardItemView,
    isViewingInBoardReader: Boolean,
    accentBlue: androidx.compose.ui.graphics.Color,
    onAction: (MainAction) -> Unit,
    onOpenVideo: (SmartTubeVideoRequest) -> Unit,
) {
    addSmartTubeSheetActions(
        request = item.toSmartTubeVideoRequest(),
        accentBlue = accentBlue,
        castTestTag = "board_ctx_cast_tv",
        queueTestTag = "board_ctx_queue_tv",
        onBeforeAction = { onAction(MainAction.CloseBoardStoryContextSheet) },
        onOpenVideo = { req ->
            if (!item.isSeen) {
                onAction(MainAction.MarkBoardItemSeen(item.boardId, item.externalId))
            }
            onOpenVideo(req)
        },
        onAction = onAction,
    )
    if (!isViewingInBoardReader) {
        add(
            RocheSheetActionSpec(
                label = "Details & Discussion",
                onClick = {
                    onAction(MainAction.CloseBoardStoryContextSheet)
                    openBoardStoryItem(boardId = item.boardId, item = item, onAction = onAction)
                },
                modifier = Modifier.testTag("board_ctx_open_reader"),
            )
        )
    }
}

private fun boardDiscussionSheetLabel(commentCount: Int?): String =
    commentCount?.takeIf { it > 0 }?.let { "Open Discussion ($it comments) ↗" }
        ?: "Open Discussion ↗"

@Composable
private fun BoardStoryContextLibraryCard(
    item: BoardItemView,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    RocheSurfaceCard {
        RocheSheetActionRow(
            label = if (item.isFinished) "Undo Finished" else "✓ Mark Finished",
            textColor = if (item.isFinished) colors.textSecondary else colors.accentVerdigris,
            onClick = { dispatchBoardContextFinish(item, onAction) },
            modifier = Modifier.testTag("board_ctx_finish"),
        )
        HorizontalDivider(color = colors.border, thickness = 1.dp)
        RocheSheetActionRow(
            label = if (item.isInQueue) "Remove from Queue" else "Add to Queue",
            textColor = if (item.isInQueue) colors.textSecondary else colors.accentBlue,
            onClick = {
                onAction(MainAction.ToggleBoardItemQueue(item.boardId, item.externalId, item))
            },
            modifier = Modifier.testTag("board_ctx_queue"),
        )
    }
}

private fun dispatchBoardContextFinish(item: BoardItemView, onAction: (MainAction) -> Unit) {
    val linkedId = item.linkedEntryId
    val action =
        if (item.isFinished && linkedId != null) {
            MainAction.UnfinishBoardItem(item.boardId, item.externalId, linkedId)
        } else {
            MainAction.FinishBoardItem(item.boardId, item.externalId, item = item, silent = false)
        }
    onAction(action)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BoardStoryContextListsBlock(
    item: BoardItemView,
    userLists: List<CatalogListSummary>,
    onAction: (MainAction) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        BoardSectionHeaderLabel("ADD TO LIST")
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            userLists.forEach { list ->
                FilterChipPill(
                    label = "+ ${list.title}",
                    selected = false,
                    role = Role.Button,
                    onClick = {
                        onAction(
                            MainAction.PromoteBoardItemToList(
                                boardId = item.boardId,
                                externalId = item.externalId,
                                listId = list.collectionId,
                                listTitle = list.title,
                                item = item,
                            )
                        )
                    },
                    modifier = Modifier.testTag("board_ctx_list_${list.collectionId}"),
                )
            }
        }
    }
}

@Composable
private fun BoardStoryContextDismissCard(
    item: BoardItemView,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    RocheSurfaceCard {
        if (item.isDismissed) {
            RocheSheetActionRow(
                label = "Restore Story",
                textColor = colors.accentBlue,
                onClick = {
                    onAction(
                        MainAction.UndismissBoardItem(
                            item.boardId,
                            item.externalId,
                            itemUrl = item.url,
                        )
                    )
                },
                modifier = Modifier.testTag("board_ctx_restore"),
            )
        } else {
            RocheSheetActionRow(
                label = "Dismiss Story",
                textColor = colors.accentIndianRed,
                onClick = {
                    onAction(
                        MainAction.DismissBoardItem(
                            boardId = item.boardId,
                            externalId = item.externalId,
                            title = item.title,
                            itemUrl = item.url,
                            closeReaderIfOpen = true,
                        )
                    )
                },
                modifier = Modifier.testTag("board_ctx_dismiss"),
            )
        }
    }
}

@Composable
private fun EditBoardActionsCard(
    board: BoardSummary,
    isRefreshing: Boolean,
    onRefresh: () -> Unit,
    onOpenBrowser: () -> Unit,
    onTogglePause: () -> Unit,
    onRequestDelete: () -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        RocheSurfaceCard {
            RocheSheetActionRow(
                label = if (isRefreshing) "Refreshing…" else "Refresh Board Now",
                textColor = colors.accentBlue,
                isLoading = isRefreshing,
                onClick = onRefresh,
                modifier = Modifier.testTag("edit_board_refresh_btn"),
            )
            HorizontalDivider(color = colors.border, thickness = 1.dp)
            RocheSheetActionRow(
                label = "Open Board in Browser ↗",
                onClick = onOpenBrowser,
                modifier = Modifier.testTag("edit_board_open_browser_btn"),
            )
            HorizontalDivider(color = colors.border, thickness = 1.dp)
            RocheSheetActionRow(
                label = if (board.isPaused) "Resume Board Polling" else "Pause Board Polling",
                onClick = onTogglePause,
                modifier = Modifier.testTag("edit_board_toggle_pause_btn"),
            )
        }
        RocheSurfaceCard {
            RocheSheetActionRow(
                label = "Delete Board",
                textColor = colors.accentIndianRed,
                onClick = onRequestDelete,
                modifier = Modifier.testTag("edit_board_delete_btn"),
            )
        }
    }
}

@Composable
private fun BoardDeleteConfirmDialog(
    boardTitle: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val colors = LocalRocheColors.current
    RocheAlertDialog(
        title = "Delete board?",
        onDismissRequest = onDismiss,
        text = {
            Text(
                text =
                    "Remove \"$boardTitle\" and its cached snapshot? Stories you already starred, queued, or finished stay safely in your library.",
                color = colors.textSecondary,
            )
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                modifier = Modifier.testTag("confirm_delete_board_btn"),
            ) {
                Text("Delete", color = colors.accentIndianRed)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = colors.textSecondary) }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BoardHackerNewsSectionPicker(
    selectedSection: HackerNewsSection,
    onSelectSection: (HackerNewsSection) -> Unit,
    tagPrefix: String,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        BoardSectionHeaderLabel("SECTION")
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            HN_SECTION_OPTIONS.forEach { (section, label) ->
                FilterChipPill(
                    label = label,
                    selected = selectedSection == section,
                    role = Role.RadioButton,
                    onClick = { onSelectSection(section) },
                    modifier = Modifier.testTag("${tagPrefix}_${section.sourceKey}"),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BoardOrderModePicker(
    selectedOrderMode: BoardOrderMode,
    onSelectOrderMode: (BoardOrderMode) -> Unit,
    tagPrefix: String,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        BoardSectionHeaderLabel("ORDER")
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            BOARD_ORDER_MODE_OPTIONS.forEach { (mode, label) ->
                FilterChipPill(
                    label = label,
                    selected = selectedOrderMode == mode,
                    role = Role.RadioButton,
                    onClick = { onSelectOrderMode(mode) },
                    modifier = Modifier.testTag("${tagPrefix}_${mode.wireValue}"),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BoardPollIntervalPicker(
    selectedMinutes: Int,
    onSelectMinutes: (Int) -> Unit,
    tagPrefix: String,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        BoardSectionHeaderLabel("REFRESH INTERVAL")
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            BOARD_POLL_INTERVAL_OPTIONS.forEach { (minutes, label) ->
                FilterChipPill(
                    label = label,
                    selected = selectedMinutes == minutes,
                    role = Role.RadioButton,
                    onClick = { onSelectMinutes(minutes) },
                    modifier = Modifier.testTag("${tagPrefix}_$minutes"),
                )
            }
        }
    }
}

@Composable
private fun BoardSectionHeaderLabel(text: String) {
    val colors = LocalRocheColors.current
    Text(
        text = text,
        color = colors.textMuted,
        fontFamily = FontFamily.Monospace,
        fontSize = 10.sp,
        letterSpacing = 0.6.sp,
    )
}

private fun hnSectionLabel(section: HackerNewsSection): String =
    HN_SECTION_OPTIONS.firstOrNull { it.first == section }?.second ?: section.defaultTitle

private val HN_SECTION_OPTIONS: List<Pair<HackerNewsSection, String>> =
    listOf(
        HackerNewsSection.TOP to "Front Page",
        HackerNewsSection.BEST to "Best",
        HackerNewsSection.ASK to "Ask HN",
        HackerNewsSection.SHOW to "Show HN",
        HackerNewsSection.NEW to "New",
    )

private val BOARD_ORDER_MODE_OPTIONS: List<Pair<BoardOrderMode, String>> =
    listOf(
        BoardOrderMode.RANKED to "Ranked",
        BoardOrderMode.CHRONOLOGICAL to "Chronological",
    )

private val BOARD_POLL_INTERVAL_OPTIONS: List<Pair<Int, String>> =
    listOf(
        15 to "15 min",
        30 to "30 min",
        60 to "60 min",
        120 to "2 hrs",
    )
