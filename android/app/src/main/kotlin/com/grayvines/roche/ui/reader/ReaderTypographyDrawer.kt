package com.grayvines.roche.ui.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.canDecreaseReaderFontScale
import com.grayvines.roche.data.settings.canIncreaseReaderFontScale
import com.grayvines.roche.data.settings.stepReaderFontScale
import com.grayvines.roche.model.HeadlineFont
import com.grayvines.roche.model.ThemeMode
import com.grayvines.roche.ui.components.PredictiveBackDrawerContainer
import com.grayvines.roche.ui.components.RocheCompactSegmentedOption
import com.grayvines.roche.ui.components.RocheSegmentedTrack
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

@Composable
internal fun ReaderTypographySection(
    visible: Boolean,
    isPdf: Boolean = false,
    onDismiss: () -> Unit,
    parsedState: ParsedArticleBlocksState,
    sectionBlockOffset: Int = 1,
    settings: Settings,
    listState: LazyListState,
    onAction: (MainAction) -> Unit,
) {
    val coroutineScope = rememberCoroutineScope()
    PredictiveBackDrawerContainer(visible = visible, onDismiss = onDismiss) {
        ReaderTypographyDrawer(
            headings = parsedState.outlineHeadings,
            settings = settings,
            isPdf = isPdf,
            onAction = onAction,
            modifier = Modifier,
            onJumpToSection = { headingIndex ->
                onDismiss()
                parsedState.orderedHeadingBlockIndices.getOrNull(headingIndex)?.let { blockIdx ->
                    coroutineScope.launch {
                        listState.animateScrollToItem(sectionBlockOffset + blockIdx)
                    }
                }
            },
        )
    }
}

@Composable
private fun ReaderTypographyDrawer(
    headings: List<String>,
    settings: Settings,
    onAction: (MainAction) -> Unit,
    onJumpToSection: (headingIndex: Int) -> Unit,
    modifier: Modifier = Modifier,
    isPdf: Boolean = false,
) {
    val colors = LocalRocheColors.current
    val scale = settings.readerFontScale

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .background(colors.surface)
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .testTag("reader_typography_drawer"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!isPdf) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                ReaderFontSizeStepper(currentScale = scale, onAction = onAction)
                ReaderFontFamilySwitch(currentFont = settings.headlineFont, onAction = onAction)
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "THEME",
                color = colors.textMuted,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.8.sp,
            )
            ReaderThemeSwitch(currentTheme = settings.themeMode, onAction = onAction)
        }
        if (headings.isNotEmpty()) {
            ReaderSectionsOutlineList(
                headings = headings,
                onSelectHeading = onJumpToSection,
            )
        }
    }
    HorizontalDivider(color = colors.border, thickness = 1.dp)
}

@Composable
private fun ReaderThemeSwitch(
    currentTheme: ThemeMode,
    onAction: (MainAction) -> Unit,
) {
    RocheSegmentedTrack(innerPadding = 2.dp, spacing = 0.dp) {
        RocheCompactSegmentedOption(
            label = "Auto",
            selected = currentTheme == ThemeMode.SYSTEM,
            onClick = { onAction(MainAction.SetThemeMode(ThemeMode.SYSTEM)) },
            modifier = Modifier.testTag("reader_theme_system_btn"),
        )
        RocheCompactSegmentedOption(
            label = "Dark",
            selected = currentTheme == ThemeMode.DARK,
            onClick = { onAction(MainAction.SetThemeMode(ThemeMode.DARK)) },
            modifier = Modifier.testTag("reader_theme_dark_btn"),
        )
        RocheCompactSegmentedOption(
            label = "Light",
            selected = currentTheme == ThemeMode.LIGHT,
            onClick = { onAction(MainAction.SetThemeMode(ThemeMode.LIGHT)) },
            modifier = Modifier.testTag("reader_theme_light_btn"),
        )
    }
}

@Composable
private fun ReaderFontSizeStepper(
    currentScale: Float,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val pct = (currentScale * PERCENT_MULTIPLIER).roundToInt()
    val canDecrease = canDecreaseReaderFontScale(currentScale)
    val canIncrease = canIncreaseReaderFontScale(currentScale)
    val shape = RocheShapes.Control
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier =
            Modifier.clip(shape)
                .background(colors.background)
                .border(1.dp, colors.border, shape)
                .padding(horizontal = 2.dp),
    ) {
        ReaderStepperButton(
            label = "A−",
            contentDescription = "Decrease font size",
            testTag = "reader_font_smaller_btn",
            enabled = canDecrease,
            onClick = {
                onAction(
                    MainAction.SetReaderFontScale(
                        stepReaderFontScale(currentScale, increase = false)
                    )
                )
            },
        )
        Text(
            text = "$pct%",
            color = colors.textSecondary,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Normal,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(min = 42.dp),
        )
        ReaderStepperButton(
            label = "A+",
            contentDescription = "Increase font size",
            testTag = "reader_font_larger_btn",
            enabled = canIncrease,
            onClick = {
                onAction(
                    MainAction.SetReaderFontScale(
                        stepReaderFontScale(currentScale, increase = true)
                    )
                )
            },
        )
    }
}

@Composable
private fun ReaderStepperButton(
    label: String,
    contentDescription: String,
    testTag: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val labelColor = if (enabled) colors.textPrimary else colors.textMuted.copy(alpha = 0.45f)
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                .clip(RocheShapes.Small)
                .clickable(enabled = enabled, onClick = onClick)
                .semantics {
                    role = Role.Button
                    this.contentDescription = contentDescription
                    if (!enabled) {
                        disabled()
                    }
                }
                .testTag(testTag),
    ) {
        Text(
            text = label,
            color = labelColor,
            fontSize = 13.sp,
            fontWeight = FontWeight.Normal,
        )
    }
}

@Composable
private fun ReaderFontFamilySwitch(
    currentFont: HeadlineFont,
    onAction: (MainAction) -> Unit,
) {
    RocheSegmentedTrack(innerPadding = 2.dp, spacing = 0.dp) {
        RocheCompactSegmentedOption(
            label = "Serif",
            selected = currentFont == HeadlineFont.SERIF,
            onClick = { onAction(MainAction.SetHeadlineFont(HeadlineFont.SERIF)) },
        )
        RocheCompactSegmentedOption(
            label = "Sans",
            selected = currentFont == HeadlineFont.SANS,
            onClick = { onAction(MainAction.SetHeadlineFont(HeadlineFont.SANS)) },
        )
    }
}

@Composable
private fun ReaderSectionsOutlineList(
    headings: List<String>,
    onSelectHeading: (headingIndex: Int) -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = "SECTIONS (${headings.size})",
            color = colors.textMuted,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.8.sp,
        )
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .heightIn(max = 192.dp)
                    .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            headings.forEachIndexed { index, heading ->
                Row(
                    modifier =
                        Modifier.fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clip(RocheShapes.Small)
                            .clickable { onSelectHeading(index) }
                            .padding(horizontal = 6.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "${index + 1}.",
                        color = colors.textMuted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                    )
                    Text(
                        text = heading,
                        color = colors.textSecondary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

private const val PERCENT_MULTIPLIER = 100
