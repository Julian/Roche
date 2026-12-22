package com.grayvines.roche.ui.components

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.model.DisplayViewMode
import com.grayvines.roche.model.resolveViewModeSelection
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes

@Composable
internal fun ViewModeIcon(
    mode: DisplayViewMode,
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 16.dp,
) {
    when (mode) {
        DisplayViewMode.LIST -> ListViewIcon(tint = tint, modifier = modifier, size = size)
        DisplayViewMode.GRID -> GridViewIcon(tint = tint, modifier = modifier, size = size)
        DisplayViewMode.GALLERY -> GalleryViewIcon(tint = tint, modifier = modifier, size = size)
    }
}

/**
 * Compact filter-strip row pinning an optional trailing action (e.g., [ViewModeMenuButton]) at the
 * right edge while horizontally scrolling tabs in `weight(1f)` on the left.
 */
@Composable
internal fun RocheFilterStripRow(
    modifier: Modifier = Modifier,
    topPadding: Dp = 2.dp,
    bottomPadding: Dp = 2.dp,
    startPadding: Dp = 12.dp,
    endPadding: Dp? = null,
    scrollState: ScrollState = rememberScrollState(),
    trailingAction: (@Composable () -> Unit)? = null,
    content: @Composable RowScope.() -> Unit,
) {
    val resolvedEndPadding = endPadding ?: if (trailingAction != null) 4.dp else 12.dp
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(
                    start = startPadding,
                    end = resolvedEndPadding,
                    top = topPadding,
                    bottom = bottomPadding,
                ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f).horizontalScroll(scrollState),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = content,
        )
        trailingAction?.invoke()
    }
}

/**
 * Compact icon button (`48.dp` touch target) displaying the active [DisplayViewMode] icon and
 * opening a crisp [RocheDropdownMenu] with `List`, `Grid`, and `Gallery` radio choices. Selecting
 * [defaultMode] passes `null` to [onSelectMode] so the saved override is cleared rather than
 * pinning the default permanently.
 */
@Composable
internal fun ViewModeMenuButton(
    currentMode: DisplayViewMode,
    defaultMode: DisplayViewMode,
    hasOverride: Boolean,
    onSelectMode: (DisplayViewMode?) -> Unit,
    modifier: Modifier = Modifier,
    testTagPrefix: String = "view_mode",
) {
    val colors = LocalRocheColors.current
    var expanded by rememberSaveable(testTagPrefix) { mutableStateOf(false) }
    val shape = RocheShapes.Control
    val bg = if (expanded) colors.accentBlue.copy(alpha = 0.16f) else Color.Transparent
    val iconTint = if (expanded) colors.accentBlue else colors.textSecondary

    Box(modifier = modifier) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                    .clip(shape)
                    .clickable { expanded = true }
                    .semantics {
                        role = Role.Button
                        contentDescription = "View mode (${currentMode.label})"
                    }
                    .testTag("${testTagPrefix}_btn"),
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.size(32.dp).clip(shape).background(bg).clearAndSetSemantics {},
            ) {
                ViewModeIcon(mode = currentMode, tint = iconTint, size = 16.dp)
            }
        }
        RocheDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            DisplayViewMode.entries.forEach { option ->
                ViewModeDropdownOption(
                    option = option,
                    isSelected = option == currentMode,
                    onClick = {
                        expanded = false
                        val outcome =
                            resolveViewModeSelection(
                                selectedOption = option,
                                currentMode = currentMode,
                                defaultMode = defaultMode,
                                hasOverride = hasOverride,
                            )
                        if (outcome.shouldDispatch) {
                            onSelectMode(outcome.overrideToPersist)
                        }
                    },
                    modifier = Modifier.testTag("${testTagPrefix}_option_${option.wireValue}"),
                )
            }
        }
    }
}

@Composable
private fun ViewModeDropdownOption(
    option: DisplayViewMode,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val primaryColor = if (isSelected) colors.accentBlue else colors.textPrimary
    DropdownMenuItem(
        leadingIcon = {
            ViewModeIcon(
                mode = option,
                tint = if (isSelected) colors.accentBlue else colors.textSecondary,
                size = 16.dp,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = option.label,
                    color = primaryColor,
                    fontSize = 13.5.sp,
                    fontWeight = if (isSelected) FontWeight.Medium else FontWeight.Normal,
                )
                Text(
                    text = option.menuSubtitle,
                    color = colors.textMuted,
                    fontSize = 11.sp,
                )
            }
        },
        trailingIcon =
            if (isSelected) {
                { ViewModeDropdownCheckmark() }
            } else {
                null
            },
        onClick = onClick,
        modifier =
            modifier.semantics {
                role = Role.RadioButton
                selected = isSelected
            },
    )
}

@Composable
private fun ViewModeDropdownCheckmark() {
    val colors = LocalRocheColors.current
    Row(
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(start = 8.dp),
    ) {
        Text(
            text = "✓",
            color = colors.accentBlue,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}
