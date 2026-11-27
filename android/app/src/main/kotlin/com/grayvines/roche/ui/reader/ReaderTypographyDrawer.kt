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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.model.HeadlineFont
import com.grayvines.roche.model.ThemeMode
import com.grayvines.roche.ui.MainAction
import com.grayvines.roche.ui.components.PredictiveBackDrawerContainer
import com.grayvines.roche.ui.theme.LocalRocheColors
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
    PredictiveBackDrawerContainer(visible = visible, onDismiss = onDismiss) { drawerModifier ->
        ReaderTypographyDrawer(
            headings = parsedState.outlineHeadings,
            settings = settings,
            isPdf = isPdf,
            onAction = onAction,
            modifier = drawerModifier,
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
    val colors = LocalRocheColors.current
    val shape = RoundedCornerShape(8.dp)
    Row(
        modifier =
            Modifier.clip(shape)
                .background(colors.background)
                .border(1.dp, colors.border, shape)
                .padding(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ReaderFontOptionTab(
            label = "Dark",
            selected = currentTheme == ThemeMode.DARK,
            onClick = { onAction(MainAction.SetThemeMode(ThemeMode.DARK)) },
            role = Role.RadioButton,
            testTag = "reader_theme_dark_btn",
        )
        ReaderFontOptionTab(
            label = "Light",
            selected = currentTheme == ThemeMode.LIGHT,
            onClick = { onAction(MainAction.SetThemeMode(ThemeMode.LIGHT)) },
            role = Role.RadioButton,
            testTag = "reader_theme_light_btn",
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
    val canDecrease = currentScale > Settings.MIN_READER_FONT_SCALE + READER_SCALE_EPSILON
    val canIncrease = currentScale < Settings.MAX_READER_FONT_SCALE - READER_SCALE_EPSILON
    val shape = RoundedCornerShape(8.dp)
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
                        (currentScale - READER_SCALE_STEP).coerceAtLeast(
                            Settings.MIN_READER_FONT_SCALE
                        )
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
            modifier = Modifier.widthIn(min = 38.dp),
        )
        ReaderStepperButton(
            label = "A+",
            contentDescription = "Increase font size",
            testTag = "reader_font_larger_btn",
            enabled = canIncrease,
            onClick = {
                onAction(
                    MainAction.SetReaderFontScale(
                        (currentScale + READER_SCALE_STEP).coerceAtMost(
                            Settings.MAX_READER_FONT_SCALE
                        )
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
                .clip(RoundedCornerShape(6.dp))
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
    val colors = LocalRocheColors.current
    val shape = RoundedCornerShape(8.dp)
    Row(
        modifier =
            Modifier.clip(shape)
                .background(colors.background)
                .border(1.dp, colors.border, shape)
                .padding(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ReaderFontOptionTab(
            label = "Serif",
            selected = currentFont == HeadlineFont.SERIF,
            onClick = { onAction(MainAction.SetHeadlineFont(HeadlineFont.SERIF)) },
            role = Role.RadioButton,
        )
        ReaderFontOptionTab(
            label = "Sans",
            selected = currentFont == HeadlineFont.SANS,
            onClick = { onAction(MainAction.SetHeadlineFont(HeadlineFont.SANS)) },
            role = Role.RadioButton,
        )
    }
}

@Composable
private fun ReaderFontOptionTab(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    role: Role = Role.Tab,
    testTag: String? = null,
) {
    val colors = LocalRocheColors.current
    val shape = RoundedCornerShape(6.dp)
    val bg = if (selected) colors.accentBlue.copy(alpha = 0.16f) else Color.Transparent
    val fg = if (selected) colors.accentBlue else colors.textSecondary
    val baseModifier =
        Modifier.minimumInteractiveComponentSize()
            .clip(shape)
            .clickable(onClick = onClick)
            .semantics {
                this.role = role
                this.selected = selected
            }
            .let { mod -> if (testTag != null) mod.testTag(testTag) else mod }
    Box(contentAlignment = Alignment.Center, modifier = baseModifier) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.heightIn(min = 32.dp)
                    .clip(shape)
                    .background(bg)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
        ) {
            Text(
                text = label,
                color = fg,
                fontSize = 12.sp,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            )
        }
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
                            .clip(RoundedCornerShape(6.dp))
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
private const val READER_SCALE_STEP = 0.10f
private const val READER_SCALE_EPSILON = 0.005f
