package com.grayvines.roche.ui.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

@Composable
internal fun RocheSwipeToDismissRow(
    resetKey: Any?,
    onSwipeDismiss: () -> Unit,
    dismissLabel: String = "Dismiss",
    isDismissed: Boolean = false,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    if (!enabled) {
        content()
        return
    }
    val dismissState = rememberSwipeToDismissBoxState()
    LaunchedEffect(dismissState.currentValue, resetKey) {
        if (dismissState.currentValue != SwipeToDismissBoxValue.Settled) {
            dismissState.snapTo(SwipeToDismissBoxValue.Settled)
        }
    }
    SwipeToDismissBox(
        state = dismissState,
        enableDismissFromStartToEnd = false,
        enableDismissFromEndToStart = true,
        onDismiss = { value ->
            if (value == SwipeToDismissBoxValue.EndToStart) {
                onSwipeDismiss()
            }
        },
        backgroundContent = {
            RocheSwipeDismissBackground(label = dismissLabel, isDismissed = isDismissed)
        },
        content = { content() },
    )
}

@Composable
private fun RocheSwipeDismissBackground(label: String, isDismissed: Boolean) {
    val colors = LocalRocheColors.current
    Row(
        modifier =
            Modifier.fillMaxSize()
                .background(colors.accentVerdigris.copy(alpha = 0.22f))
                .padding(horizontal = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = colors.accentVerdigris,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium,
        )
        DismissIcon(tint = colors.accentVerdigris, isDismissed = isDismissed)
    }
}

internal fun formatLoadMoreLabel(
    actionLabel: String,
    remaining: Int,
    isLoadingMore: Boolean,
): String =
    when {
        isLoadingMore -> "Loading…"
        remaining > 0 -> "$actionLabel ($remaining remaining)"
        else -> actionLabel
    }

@Composable
internal fun RocheLoadMoreFooter(
    remaining: Int,
    onLoadMore: () -> Unit,
    modifier: Modifier = Modifier,
    isLoadingMore: Boolean = false,
    actionLabel: String = "Load More",
    buttonTestTag: String? = null,
    showTopDivider: Boolean = false,
    topSpacerHeight: Dp = 12.dp,
    fontSize: TextUnit = 13.sp,
) {
    val colors = LocalRocheColors.current
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (showTopDivider) {
            HorizontalDivider(color = colors.border, thickness = 1.dp)
        } else if (topSpacerHeight > 0.dp) {
            Spacer(modifier = Modifier.height(topSpacerHeight))
        }
        val btnMod = if (buttonTestTag != null) Modifier.testTag(buttonTestTag) else Modifier
        TextButton(enabled = !isLoadingMore, onClick = onLoadMore, modifier = btnMod) {
            Text(
                text = formatLoadMoreLabel(actionLabel, remaining, isLoadingMore),
                color = colors.accentBlue,
                fontSize = fontSize,
            )
        }
    }
}

@Composable
internal fun RocheEmptyStateCard(
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    scrollable: Boolean = false,
    outerPadding: Dp = 14.dp,
    content: (@Composable () -> Unit)? = null,
) {
    val colors = LocalRocheColors.current
    val containerModifier =
        if (scrollable) {
            modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(outerPadding)
        } else {
            modifier.fillMaxWidth().padding(outerPadding)
        }
    Box(modifier = containerModifier, contentAlignment = Alignment.TopCenter) {
        RocheSurfaceCard {
            Column(
                modifier = Modifier.fillMaxWidth().padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = title,
                    color = colors.textPrimary,
                    fontFamily = currentHeadlineFontFamily(),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = body,
                    color = colors.textSecondary,
                    fontSize = 12.5.sp,
                    lineHeight = 18.sp,
                )
                content?.invoke()
            }
        }
    }
}

@Composable
internal fun RocheEmptyStateCard(
    title: String,
    body: String,
    ctaLabel: String,
    onCta: () -> Unit,
    modifier: Modifier = Modifier,
    scrollable: Boolean = false,
) {
    RocheEmptyStateCard(
        title = title,
        body = body,
        modifier = modifier,
        scrollable = scrollable,
    ) {
        Spacer(modifier = Modifier.height(2.dp))
        HeaderActionButton(label = ctaLabel, style = RocheButtonStyle.PRIMARY, onClick = onCta)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun RocheCatalogEntryRow(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    onLongClickLabel: String? = null,
    subtitle: String? = null,
    formatTitleMath: Boolean = false,
    titleMaxLines: Int = 1,
    titleLineHeight: TextUnit = TextUnit.Unspecified,
    contentPadding: PaddingValues = PaddingValues(horizontal = 12.dp, vertical = 9.dp),
    horizontalSpacing: Dp = 10.dp,
    metaSpacing: Dp = 2.dp,
    leadingContent: (@Composable RowScope.() -> Unit)? = null,
    subtitleContent: (@Composable ColumnScope.() -> Unit)? = null,
    trailingContent: (@Composable RowScope.() -> Unit)? = null,
) {
    val colors = LocalRocheColors.current
    val clickModifier =
        if (onLongClick != null) {
            Modifier.combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
                onLongClickLabel = onLongClickLabel,
            )
        } else {
            Modifier.clickable(onClick = onClick)
        }
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .then(clickModifier)
                .semantics { role = Role.Button }
                .padding(contentPadding),
        horizontalArrangement = Arrangement.spacedBy(horizontalSpacing),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leadingContent?.invoke(this)
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(metaSpacing),
        ) {
            RocheCatalogEntryTitleText(
                title = title,
                formatTitleMath = formatTitleMath,
                maxLines = titleMaxLines,
                lineHeight = titleLineHeight,
            )
            if (subtitleContent != null) {
                subtitleContent()
            } else if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    color = colors.textSecondary,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        trailingContent?.invoke(this)
    }
}

@Composable
private fun RocheCatalogEntryTitleText(
    title: String,
    formatTitleMath: Boolean,
    maxLines: Int,
    lineHeight: TextUnit,
) {
    val colors = LocalRocheColors.current
    val headlineFamily = currentHeadlineFontFamily()
    if (formatTitleMath) {
        Text(
            text = remember(title) { formatInlineMathAnnotated(title) },
            color = colors.textPrimary,
            fontFamily = headlineFamily,
            fontSize = 14.5.sp,
            lineHeight = lineHeight,
            fontWeight = FontWeight.Normal,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    } else {
        Text(
            text = title,
            color = colors.textPrimary,
            fontFamily = headlineFamily,
            fontSize = 14.5.sp,
            lineHeight = lineHeight,
            fontWeight = FontWeight.Normal,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
