package com.grayvines.roche.ui.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.media.DEFAULT_EPUB_SEARCH_MAX_MATCHES
import com.grayvines.roche.ui.components.DismissIcon
import com.grayvines.roche.ui.components.RocheHairlineDivider
import com.grayvines.roche.ui.components.RocheModalBottomSheet
import com.grayvines.roche.ui.components.RocheOutlinedTextField
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import java.util.Locale
import uniffi.roche_core.EpubPackage
import uniffi.roche_core.EpubSearchMatch

internal data class EpubTocDisplayRow(
    val label: String,
    val depth: Int,
    val spineIndex: Int?,
    val fragment: String?,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReaderEpubTocSheet(
    epubPackage: EpubPackage,
    activeTocIndex: Int?,
    currentSpineIndex: Int,
    onSelectTarget: (spineIndex: Int, fragment: String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val rows = remember(epubPackage) { buildEpubTocDisplayRows(epubPackage) }
    val effectiveActiveIndex =
        if (epubPackage.toc.isNotEmpty()) {
            activeTocIndex
        } else {
            currentSpineIndex.takeIf { it in rows.indices }
        }
    val initialScrollIndex =
        (effectiveActiveIndex ?: 0).coerceIn(0, rows.lastIndex.coerceAtLeast(0))
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = initialScrollIndex)
    val bookTitle = epubPackage.metadata.title?.trim()?.takeIf { it.isNotEmpty() }

    RocheModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 8.dp)
                    .testTag("reader_epub_toc_sheet"),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            EpubSheetHeader(
                title = "Contents",
                subtitle = bookTitle ?: "${rows.size} sections",
            )
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                contentPadding = PaddingValues(bottom = 20.dp),
            ) {
                itemsIndexed(items = rows, key = { idx, _ -> "toc_$idx" }) { index, row ->
                    if (index > 0) {
                        RocheHairlineDivider()
                    }
                    EpubTocRowItem(
                        row = row,
                        index = index,
                        isActive = index == effectiveActiveIndex,
                        onSelect = { targetSpine, targetFragment ->
                            onSelectTarget(targetSpine, targetFragment)
                            onDismiss()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun EpubTocRowItem(
    row: EpubTocDisplayRow,
    index: Int,
    isActive: Boolean,
    onSelect: (Int, String?) -> Unit,
) {
    val colors = LocalRocheColors.current
    val indentDp = (row.depth.coerceIn(0, MAX_TOC_INDENT_DEPTH) * TOC_INDENT_STEP_DP).dp
    val targetSpine = row.spineIndex
    val bgColor = if (isActive) colors.accentBlue.copy(alpha = 0.12f) else Color.Transparent
    val textColor =
        when {
            isActive -> colors.accentBlue
            targetSpine != null -> colors.textPrimary
            else -> colors.textMuted
        }
    val clickMod =
        if (targetSpine != null) {
            Modifier.clickable { onSelect(targetSpine, row.fragment) }
                .semantics {
                    role = Role.Button
                    selected = isActive
                }
        } else {
            Modifier
        }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(RocheShapes.Small)
                .background(bgColor)
                .then(clickMod)
                .padding(start = 10.dp + indentDp, end = 12.dp, top = 10.dp, bottom = 10.dp)
                .testTag("reader_epub_toc_item_$index"),
    ) {
        if (isActive) {
            Box(
                modifier =
                    Modifier.width(3.dp)
                        .height(18.dp)
                        .clip(RocheShapes.Pill)
                        .background(colors.accentBlue)
            )
            Spacer(modifier = Modifier.width(8.dp))
        }
        Text(
            text = row.label,
            color = textColor,
            fontSize = if (row.depth == 0) 14.sp else 13.sp,
            fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReaderEpubSearchSheet(
    query: String,
    results: List<EpubSearchMatch>,
    isSearching: Boolean,
    hasSearchedQuery: Boolean,
    onQueryChange: (String) -> Unit,
    onClearQuery: () -> Unit,
    onSelectMatch: (EpubSearchMatch) -> Unit,
    onDismiss: () -> Unit,
    onSubmitSearch: () -> Unit = {},
) {
    RocheModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .imePadding()
                    .padding(horizontal = 20.dp, vertical = 8.dp)
                    .testTag("reader_epub_search_sheet"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            EpubSheetHeader(title = "Search in Book", subtitle = null)
            EpubSearchInputField(
                query = query,
                onQueryChange = onQueryChange,
                onSubmitSearch = onSubmitSearch,
                onClearQuery = onClearQuery,
            )
            EpubSearchResultsBody(
                query = query,
                results = results,
                isSearching = isSearching,
                hasSearchedQuery = hasSearchedQuery,
                onSelectMatch = { match ->
                    onSelectMatch(match)
                    onDismiss()
                },
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
            )
        }
    }
}

@Composable
private fun EpubSearchInputField(
    query: String,
    onQueryChange: (String) -> Unit,
    onSubmitSearch: () -> Unit,
    onClearQuery: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) { runCatchingIgnoring { focusRequester.requestFocus() } }
    RocheOutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        placeholder = { Text("Search text in this book…", fontSize = 13.sp) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        onKeyboardAction = {
            onSubmitSearch()
            keyboardController?.hide()
        },
        trailingIcon =
            if (query.isNotEmpty()) {
                {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier =
                            Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                .clip(RocheShapes.Control)
                                .clickable(onClick = onClearQuery)
                                .semantics {
                                    role = Role.Button
                                    contentDescription = "Clear search"
                                }
                                .testTag("reader_epub_search_clear_btn"),
                    ) {
                        DismissIcon(tint = colors.textSecondary, size = 16.dp)
                    }
                }
            } else {
                null
            },
        modifier =
            Modifier.fillMaxWidth()
                .focusRequester(focusRequester)
                .testTag("reader_epub_search_input"),
    )
}

@Composable
private fun EpubSearchResultsBody(
    query: String,
    results: List<EpubSearchMatch>,
    isSearching: Boolean,
    hasSearchedQuery: Boolean,
    onSelectMatch: (EpubSearchMatch) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val trimmedQuery = query.trim()
    when {
        isSearching ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier =
                    Modifier.fillMaxWidth()
                        .padding(vertical = 12.dp)
                        .testTag("reader_epub_search_loading"),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = colors.accentBlue,
                )
                Text(text = "Searching book…", color = colors.textMuted, fontSize = 13.sp)
            }
        trimmedQuery.isEmpty() ->
            Text(
                text = "Enter a word or phrase to search across all chapters.",
                color = colors.textMuted,
                fontSize = 13.sp,
                modifier = Modifier.padding(top = 4.dp, bottom = 20.dp),
            )
        hasSearchedQuery && results.isEmpty() ->
            Text(
                text = "No matches found for \"$trimmedQuery\".",
                color = colors.textMuted,
                fontSize = 13.sp,
                modifier =
                    Modifier.padding(top = 4.dp, bottom = 20.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite }
                        .testTag("reader_epub_search_empty"),
            )
        else ->
            EpubSearchResultsList(
                query = trimmedQuery,
                results = results,
                onSelectMatch = onSelectMatch,
                modifier = modifier,
            )
    }
}

@Composable
private fun EpubSearchResultsList(
    query: String,
    results: List<EpubSearchMatch>,
    onSelectMatch: (EpubSearchMatch) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val countLabel = formatSearchMatchCountLabel(results.size)
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = countLabel,
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        LazyColumn(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(bottom = 20.dp),
        ) {
            itemsIndexed(
                items = results,
                key = { idx, match -> "search_${match.spineIndex}_${match.charOffset}_$idx" },
            ) { index, match ->
                EpubSearchMatchCard(
                    match = match,
                    index = index,
                    query = query,
                    onClick = { onSelectMatch(match) },
                )
            }
        }
    }
}

@Composable
private fun EpubSearchMatchCard(
    match: EpubSearchMatch,
    index: Int,
    query: String,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val highlightBg = readerMarkHighlightColor(colors.isDark)
    val chapterLabel =
        match.chapterTitle?.trim()?.takeIf { it.isNotEmpty() }
            ?: "Chapter ${match.spineIndex.toInt() + 1}"
    val annotatedSnippet =
        remember(match.snippet, query, highlightBg, colors.textPrimary) {
            buildHighlightedSearchSnippet(
                snippet = match.snippet,
                query = query,
                highlightBackground = highlightBg,
                highlightTextColor = colors.textPrimary,
            )
        }
    RocheSurfaceCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier =
                Modifier.fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable(
                        role = Role.Button,
                        onClickLabel = "Jump to match in $chapterLabel",
                        onClick = onClick,
                    )
                    .padding(horizontal = 12.dp, vertical = 10.dp)
                    .testTag("reader_epub_search_result_$index"),
        ) {
            Text(
                text = chapterLabel,
                color = colors.accentBlue,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = annotatedSnippet,
                color = colors.textSecondary,
                fontSize = 13.sp,
                lineHeight = 18.5.sp,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun EpubSheetHeader(
    title: String,
    subtitle: String?,
) {
    val colors = LocalRocheColors.current
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = title,
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 18.sp,
            fontWeight = FontWeight.Normal,
            modifier = Modifier.semantics { heading() },
        )
        if (!subtitle.isNullOrBlank()) {
            Text(
                text = subtitle,
                color = colors.textMuted,
                fontSize = 12.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

internal fun buildEpubTocDisplayRows(epubPackage: EpubPackage): List<EpubTocDisplayRow> =
    if (epubPackage.toc.isNotEmpty()) {
        epubPackage.toc.map { item ->
            EpubTocDisplayRow(
                label = item.label.trim().ifEmpty { "Section ${item.index.toInt() + 1}" },
                depth = item.depth.toInt().coerceAtLeast(0),
                spineIndex = item.spineIndex?.toInt(),
                fragment = item.fragment,
            )
        }
    } else {
        epubPackage.spine.map { spineItem ->
            val idx = spineItem.index.toInt()
            EpubTocDisplayRow(
                label = "Chapter ${idx + 1}",
                depth = 0,
                spineIndex = idx,
                fragment = null,
            )
        }
    }

internal fun buildHighlightedSearchSnippet(
    snippet: String,
    query: String,
    highlightBackground: Color,
    highlightTextColor: Color,
): AnnotatedString {
    val cleanNeedle = query.trim().replace(SEARCH_WHITESPACE_REGEX, " ")
    val lowerSnippet = snippet.lowercase(Locale.ROOT)
    val lowerNeedle = cleanNeedle.lowercase(Locale.ROOT)
    val canHighlight =
        cleanNeedle.isNotEmpty() && snippet.isNotEmpty() && lowerSnippet.length == snippet.length
    if (!canHighlight) return AnnotatedString(snippet)
    return buildAnnotatedString {
        append(snippet)
        var cursor = 0
        var nextMatch = lowerSnippet.indexOf(lowerNeedle, startIndex = cursor)
        while (nextMatch >= 0) {
            val end = (nextMatch + lowerNeedle.length).coerceAtMost(snippet.length)
            addStyle(
                style =
                    SpanStyle(
                        background = highlightBackground,
                        color = highlightTextColor,
                        fontWeight = FontWeight.SemiBold,
                    ),
                start = nextMatch,
                end = end,
            )
            cursor = end
            nextMatch =
                if (cursor < lowerSnippet.length) {
                    lowerSnippet.indexOf(lowerNeedle, startIndex = cursor)
                } else {
                    -1
                }
        }
    }
}

internal fun formatSearchMatchCountLabel(count: Int): String =
    when {
        count >= DEFAULT_EPUB_SEARCH_MAX_MATCHES -> "$count+ matches"
        count == 1 -> "1 match"
        else -> "$count matches"
    }

private const val MAX_TOC_INDENT_DEPTH = 4
private const val TOC_INDENT_STEP_DP = 16
private val SEARCH_WHITESPACE_REGEX = Regex("""\s+""")
