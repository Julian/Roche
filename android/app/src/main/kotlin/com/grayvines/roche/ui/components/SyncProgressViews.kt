package com.grayvines.roche.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.data.sync.SyncEntityProgress
import com.grayvines.roche.data.sync.SyncEntityStatus
import com.grayvines.roche.data.sync.SyncPhase
import com.grayvines.roche.data.sync.SyncProgressState
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt

private const val PERCENT_SCALE = 100f
private const val MIN_PERCENT = 0
private const val MAX_PERCENT = 100
private const val PROGRESS_ANIM_MS = 220
private const val CHEVRON_ANIM_MS = 180
private const val CHEVRON_COLLAPSED_DEG = 0f
private const val CHEVRON_EXPANDED_DEG = 180f
private const val SEPARATOR_DOT = " · "
private const val LABEL_SHOW_DETAILS = "Show sync details"
private const val LABEL_HIDE_DETAILS = "Hide sync details"
private const val LABEL_CANCEL_SYNC = "Cancel sync"
private const val LABEL_DONE = "Done"
private const val LABEL_WAITING = "Waiting"
private const val LABEL_EXPANDED = "Expanded"
private const val LABEL_COLLAPSED = "Collapsed"
private const val LABEL_CANCELLING_FALLBACK = "Keeping already synced items"
private const val LABEL_STOPPING_SYNC = "Stopping sync…"

internal fun syncProgressAccentColor(phase: SyncPhase, colors: RocheColors): Color =
    if (phase == SyncPhase.CANCELLING) colors.accentEcru else colors.accentBlue

internal fun formatSyncPercentage(fraction: Float?): String? {
    if (fraction == null || !fraction.isFinite()) return null
    val clamped = fraction.coerceIn(0f, 1f)
    val percent = (clamped * PERCENT_SCALE).roundToInt().coerceIn(MIN_PERCENT, MAX_PERCENT)
    return "$percent%"
}

internal fun formatSyncEntityCount(entity: SyncEntityProgress): String {
    val done = entity.completed.coerceAtLeast(0)
    val knownTotal = entity.total?.coerceAtLeast(0)
    return when {
        knownTotal != null -> formatKnownTotalEntityCount(done, knownTotal, entity.status)
        done > 0 -> "${formatIntegerCount(done)} synced"
        entity.status == SyncEntityStatus.COMPLETED -> LABEL_DONE
        else -> LABEL_WAITING
    }
}

private fun formatKnownTotalEntityCount(
    done: Int,
    total: Int,
    status: SyncEntityStatus,
): String =
    if (total == 0 && done == 0) {
        if (status == SyncEntityStatus.COMPLETED) LABEL_DONE else LABEL_WAITING
    } else {
        val displayTotal = maxOf(done, total)
        "${formatIntegerCount(done)} / ${formatIntegerCount(displayTotal)}"
    }

internal fun formatSyncHeadline(progress: SyncProgressState): String =
    progress.headline.trim().ifEmpty { defaultSyncHeadlineForPhase(progress.phase) }

internal fun formatSyncLiveSubtitle(progress: SyncProgressState): String {
    val active = progress.activeEntity
    val hasMultiActiveUpload =
        progress.phase == SyncPhase.UPLOADING &&
            progress.detail.isNotBlank() &&
            progress.entities.count { it.status == SyncEntityStatus.ACTIVE } > 1
    return when {
        progress.phase == SyncPhase.CANCELLING ->
            progress.detail.trim().ifEmpty { LABEL_CANCELLING_FALLBACK }
        hasMultiActiveUpload -> progress.detail.trim()
        active != null -> formatActiveEntitySubtitle(active, progress.currentPage)
        progress.detail.isNotBlank() -> progress.detail.trim()
        progress.entities.isNotEmpty() -> formatCompletedEntitiesSubtitle(progress)
        progress.currentPage > 0 -> "Page ${formatIntegerCount(progress.currentPage)}"
        else -> defaultSyncSubtitleForPhase(progress.phase)
    }
}

internal fun formatSyncPageBadge(progress: SyncProgressState): String? {
    if (progress.currentPage <= 0) return null
    val pageLabel = "Page ${formatIntegerCount(progress.currentPage)}"
    val target = progress.targetSeq
    val displayTarget =
        if (target != null && target > 0L && progress.currentSeq > 0L) {
            maxOf(progress.currentSeq, target)
        } else {
            null
        }
    return when {
        displayTarget == null -> {
            pageLabel
        }
        progress.pullStartSeq > 0L && displayTarget > progress.pullStartSeq -> {
            val currentDelta = (progress.currentSeq - progress.pullStartSeq).coerceAtLeast(0L)
            val totalDelta = displayTarget - progress.pullStartSeq
            val current = formatLongCount(currentDelta)
            val total = formatLongCount(totalDelta)
            "$pageLabel$SEPARATOR_DOT$current/$total"
        }
        progress.pullStartSeq > 0L -> {
            pageLabel
        }
        else -> {
            val current = formatLongCount(progress.currentSeq)
            val total = formatLongCount(displayTarget)
            "$pageLabel$SEPARATOR_DOT$current/$total"
        }
    }
}

internal fun formatSyncHealthHubSubtitle(progress: SyncProgressState): String {
    val headline = formatSyncHeadline(progress)
    val pct = formatSyncPercentage(progress.overallFraction)
    val subtitle = formatSyncLiveSubtitle(progress)
    val lead = if (pct != null) "$headline ($pct)" else headline
    return if (subtitle.isNotBlank() && subtitle != headline) {
        "$lead$SEPARATOR_DOT$subtitle"
    } else {
        lead
    }
}

private fun formatActiveEntitySubtitle(active: SyncEntityProgress, currentPage: Int): String {
    val total = active.total ?: 0
    val hasCount = active.completed > 0 || total > 0
    val countPart = if (hasCount) formatSyncEntityCount(active) else null
    val pagePart = if (currentPage > 0) "Page ${formatIntegerCount(currentPage)}" else null
    return listOfNotNull(active.kind.label, countPart, pagePart).joinToString(SEPARATOR_DOT)
}

private fun formatCompletedEntitiesSubtitle(progress: SyncProgressState): String {
    val totalDone = progress.entities.sumOf { it.completed.coerceAtLeast(0) }
    val page = progress.currentPage
    return when {
        totalDone > 0 && page > 0 ->
            "${formatIntegerCount(totalDone)} synced${SEPARATOR_DOT}Page ${formatIntegerCount(page)}"
        totalDone > 0 -> "${formatIntegerCount(totalDone)} synced"
        page > 0 -> "Page ${formatIntegerCount(page)}"
        else -> "Finishing up…"
    }
}

private fun defaultSyncHeadlineForPhase(phase: SyncPhase): String =
    when (phase) {
        SyncPhase.CONNECTING -> "Connecting to server…"
        SyncPhase.UPLOADING -> "Uploading changes…"
        SyncPhase.PULLING -> "Syncing library"
        SyncPhase.RECONCILING -> "Verifying list links…"
        SyncPhase.POLLING_LOCAL -> "Refreshing sources…"
        SyncPhase.CANCELLING -> LABEL_STOPPING_SYNC
        SyncPhase.IDLE -> "Syncing…"
    }

private fun defaultSyncSubtitleForPhase(phase: SyncPhase): String =
    when (phase) {
        SyncPhase.CONNECTING -> "Establishing peer sync session"
        SyncPhase.UPLOADING -> "Preparing local changes"
        SyncPhase.PULLING -> "Checking for updates"
        SyncPhase.RECONCILING -> "Checking list memberships"
        SyncPhase.POLLING_LOCAL -> "Checking due sources"
        SyncPhase.CANCELLING -> LABEL_CANCELLING_FALLBACK
        SyncPhase.IDLE -> ""
    }

private fun formatLongCount(value: Long): String =
    NumberFormat.getIntegerInstance(Locale.US).format(value)

@Composable
internal fun SyncProgressBanner(
    progress: SyncProgressState,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    announcePhaseChanges: Boolean = true,
) {
    val colors = LocalRocheColors.current
    var expanded by rememberSaveable { mutableStateOf(false) }
    val canExpand = progress.entities.isNotEmpty()
    val isExpanded = expanded && canExpand
    val shape = RocheShapes.Card

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp)
                .clip(shape)
                .background(colors.surface)
                .border(width = 1.dp, color = colors.border, shape = shape)
                .testTag("sync_progress_banner")
    ) {
        SyncProgressBannerHeader(
            progress = progress,
            canExpand = canExpand,
            isExpanded = isExpanded,
            announcePhaseChanges = announcePhaseChanges,
            onToggleExpand = { expanded = !expanded },
            onCancel = onCancel,
        )
        AnimatedVisibility(
            visible = isExpanded,
            enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
            exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(),
        ) {
            Column(modifier = Modifier.fillMaxWidth().testTag("sync_progress_details")) {
                HorizontalDivider(color = colors.border, thickness = 1.dp)
                Column(
                    modifier =
                        Modifier.fillMaxWidth()
                            .heightIn(max = 260.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    SyncEntityProgressList(entities = progress.entities)
                }
            }
        }
    }
}

@Composable
private fun SyncProgressBannerHeader(
    progress: SyncProgressState,
    canExpand: Boolean,
    isExpanded: Boolean,
    announcePhaseChanges: Boolean,
    onToggleExpand: () -> Unit,
    onCancel: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val pctLabel = formatSyncPercentage(progress.overallFraction)
    val accentColor = syncProgressAccentColor(progress.phase, colors)
    val trailingPadding = if (progress.canCancel) 6.dp else 12.dp

    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(
            modifier =
                Modifier.weight(1f)
                    .heightIn(min = 48.dp)
                    .syncBannerExpandable(
                        canExpand = canExpand,
                        isExpanded = isExpanded,
                        onToggleExpand = onToggleExpand,
                    )
                    .padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = trailingPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            RefreshIcon(tint = accentColor, size = 16.dp, isSpinning = true)
            SyncProgressSummaryText(
                headline = formatSyncHeadline(progress),
                subtitle = formatSyncLiveSubtitle(progress),
                announcePhaseChanges = announcePhaseChanges,
                modifier = Modifier.weight(1f),
            )
            if (pctLabel != null) {
                RocheMetaPill(text = pctLabel, textColor = accentColor)
            }
            if (canExpand) {
                SyncBannerChevron(isExpanded = isExpanded)
            }
        }
        if (progress.canCancel) {
            RocheIconActionButton(
                contentDescription = LABEL_CANCEL_SYNC,
                onClick = onCancel,
                outlined = false,
                modifier = Modifier.testTag("sync_progress_cancel_button"),
            ) {
                DismissIcon(tint = colors.textSecondary, size = 16.dp)
            }
        }
    }
}

private fun Modifier.syncBannerExpandable(
    canExpand: Boolean,
    isExpanded: Boolean,
    onToggleExpand: () -> Unit,
): Modifier {
    if (!canExpand) return this
    val toggleLabel = if (isExpanded) LABEL_HIDE_DETAILS else LABEL_SHOW_DETAILS
    return clickable(onClickLabel = toggleLabel, onClick = onToggleExpand)
        .semantics {
            role = Role.Button
            stateDescription = if (isExpanded) LABEL_EXPANDED else LABEL_COLLAPSED
        }
        .testTag("sync_progress_expand_button")
}

@Composable
private fun SyncBannerChevron(isExpanded: Boolean) {
    val colors = LocalRocheColors.current
    val chevronRotation by
        animateFloatAsState(
            targetValue = if (isExpanded) CHEVRON_EXPANDED_DEG else CHEVRON_COLLAPSED_DEG,
            animationSpec = tween(durationMillis = CHEVRON_ANIM_MS),
            label = "sync_banner_chevron",
        )
    ChevronDownIcon(
        tint = colors.textSecondary,
        size = 16.dp,
        modifier = Modifier.graphicsLayer { rotationZ = chevronRotation }.clearAndSetSemantics {},
    )
}

@Composable
private fun SyncProgressSummaryText(
    headline: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    announcePhaseChanges: Boolean = false,
) {
    val colors = LocalRocheColors.current
    val headlineModifier =
        if (announcePhaseChanges) {
            // Own merging boundary so an ancestor clickable row never merges rapidly changing
            // subtitle/percent text into this polite live region.
            Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
        } else {
            Modifier
        }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Text(
            text = headline,
            color = colors.textPrimary,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = headlineModifier,
        )
        if (subtitle.isNotBlank()) {
            Text(
                text = subtitle,
                color = colors.textSecondary,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun SettingsSyncProgressCard(
    progress: SyncProgressState,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Control
    val pctLabel = formatSyncPercentage(progress.overallFraction)
    val pageBadge = formatSyncPageBadge(progress)
    val liveSubtitle = formatSyncLiveSubtitle(progress)
    val accentColor = syncProgressAccentColor(progress.phase, colors)

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(shape)
                .background(colors.background)
                .border(width = 1.dp, color = colors.border, shape = shape)
                .padding(12.dp)
                .testTag("settings_sync_progress_card"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SettingsSyncProgressHeader(
            liveSubtitle = liveSubtitle,
            pctLabel = pctLabel,
            accentColor = accentColor,
        )
        if (pageBadge != null) {
            RocheMetaPill(
                text = pageBadge,
                textColor = colors.textSecondary,
                backgroundColor = colors.surface,
                borderColor = colors.border,
            )
        }
        SyncLinearProgressBar(
            fraction = progress.overallFraction,
            isActive = progress.isActive,
            isCompleted = false,
            activeColor = accentColor,
            heightDp = 4,
        )
        if (progress.entities.isNotEmpty()) {
            SyncEntityProgressList(entities = progress.entities)
        }
    }
}

@Composable
private fun SettingsSyncProgressHeader(
    liveSubtitle: String,
    pctLabel: String?,
    accentColor: Color,
) {
    val colors = LocalRocheColors.current
    if (liveSubtitle.isBlank() && pctLabel == null) return
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (liveSubtitle.isNotBlank()) {
            Text(
                text = liveSubtitle,
                color = colors.textSecondary,
                fontSize = 12.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        } else {
            Box(modifier = Modifier.weight(1f))
        }
        if (pctLabel != null) {
            RocheMetaPill(text = pctLabel, textColor = accentColor)
        }
    }
}

@Composable
internal fun SyncEntityProgressList(
    entities: List<SyncEntityProgress>,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        entities.forEach { entity -> key(entity.kind) { SyncEntityProgressRow(entity = entity) } }
    }
}

@Composable
private fun SyncEntityProgressRow(entity: SyncEntityProgress) {
    val colors = LocalRocheColors.current
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .semantics(mergeDescendants = true) {}
                .testTag("sync_entity_row_${entity.kind.name.lowercase(Locale.US)}"),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        SyncEntityProgressHeaderRow(entity = entity)
        SyncLinearProgressBar(
            fraction = entity.fraction,
            isActive = entity.status == SyncEntityStatus.ACTIVE,
            isCompleted = entity.status == SyncEntityStatus.COMPLETED,
            activeColor = colors.accentBlue,
            heightDp = 3,
        )
    }
}

@Composable
private fun SyncEntityProgressHeaderRow(entity: SyncEntityProgress) {
    val colors = LocalRocheColors.current
    val isActive = entity.status == SyncEntityStatus.ACTIVE
    val labelColor =
        when (entity.status) {
            SyncEntityStatus.ACTIVE -> colors.textPrimary
            SyncEntityStatus.COMPLETED -> colors.textSecondary
            SyncEntityStatus.PENDING -> colors.textMuted
        }
    val countColor =
        when (entity.status) {
            SyncEntityStatus.ACTIVE -> colors.accentBlue
            SyncEntityStatus.COMPLETED -> colors.accentVerdigris
            SyncEntityStatus.PENDING -> colors.textMuted
        }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SyncEntityStatusGlyph(status = entity.status)
        Text(
            text = entity.kind.label,
            color = labelColor,
            fontSize = 12.5.sp,
            fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = formatSyncEntityCount(entity),
            color = countColor,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            fontWeight = if (isActive) FontWeight.Medium else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SyncEntityStatusGlyph(status: SyncEntityStatus) {
    val colors = LocalRocheColors.current
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.size(14.dp).clearAndSetSemantics {},
    ) {
        when (status) {
            SyncEntityStatus.COMPLETED -> SyncCheckmarkGlyph(tint = colors.accentVerdigris)
            SyncEntityStatus.ACTIVE -> SyncActiveDotGlyph(tint = colors.accentBlue)
            SyncEntityStatus.PENDING -> SyncPendingDotGlyph(tint = colors.controlOutline)
        }
    }
}

@Composable
private fun SyncActiveDotGlyph(tint: Color) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.size(14.dp).clip(CircleShape).background(tint.copy(alpha = 0.20f)),
    ) {
        Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(tint))
    }
}

@Composable
private fun SyncPendingDotGlyph(tint: Color) {
    Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(tint))
}

@Composable
private fun SyncCheckmarkGlyph(tint: Color) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.size(14.dp).clip(CircleShape).background(tint.copy(alpha = 0.16f)),
    ) {
        Canvas(modifier = Modifier.size(9.dp)) {
            val strokeWidth = size.minDimension * 0.22f
            val start = Offset(size.width * 0.14f, size.height * 0.54f)
            val mid = Offset(size.width * 0.40f, size.height * 0.80f)
            val end = Offset(size.width * 0.88f, size.height * 0.22f)
            drawLine(
                color = tint,
                start = start,
                end = mid,
                strokeWidth = strokeWidth,
                cap = StrokeCap.Round,
            )
            drawLine(
                color = tint,
                start = mid,
                end = end,
                strokeWidth = strokeWidth,
                cap = StrokeCap.Round,
            )
        }
    }
}

@Composable
private fun SyncLinearProgressBar(
    fraction: Float?,
    isActive: Boolean,
    isCompleted: Boolean,
    activeColor: Color,
    heightDp: Int,
) {
    val colors = LocalRocheColors.current
    val barModifier =
        Modifier.fillMaxWidth().height(heightDp.dp).clip(RocheShapes.Pill).clearAndSetSemantics {}
    val resolvedFraction =
        when {
            isCompleted -> 1f
            !isActive -> null
            fraction != null && fraction.isFinite() -> fraction.coerceIn(0f, 1f)
            else -> null
        }
    when {
        resolvedFraction != null -> {
            val animated by
                animateFloatAsState(
                    targetValue = resolvedFraction,
                    animationSpec = tween(durationMillis = PROGRESS_ANIM_MS),
                    label = "sync_linear_progress",
                )
            val barColor = if (isCompleted) colors.accentVerdigris else activeColor
            LinearProgressIndicator(
                progress = { animated },
                color = barColor,
                trackColor = colors.border,
                drawStopIndicator = {},
                gapSize = 0.dp,
                modifier = barModifier,
            )
        }
        isActive -> {
            LinearProgressIndicator(
                color = activeColor,
                trackColor = colors.border,
                gapSize = 0.dp,
                modifier = barModifier,
            )
        }
        else -> {
            Box(modifier = barModifier.background(colors.border))
        }
    }
}
