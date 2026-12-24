package com.grayvines.roche.ui.components

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.grayvines.roche.R
import com.grayvines.roche.model.EntryKind

/** Crisp stroked back arrow replacing tiny Unicode `←` glyphs in headers. */
@Composable
fun BackArrowIcon(
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 19.dp,
) {
    Icon(
        painter = painterResource(R.drawable.ic_back_arrow),
        contentDescription = null,
        tint = tint,
        modifier = modifier.size(size),
    )
}

/** Subtle monochrome glyph representing a catalog [EntryKind] on placeholder covers. */
@Composable
fun EntryKindGlyphIcon(
    kind: EntryKind,
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 16.dp,
) {
    val drawableRes =
        when (kind) {
            EntryKind.BOOK -> R.drawable.ic_media_book
            EntryKind.ALBUM,
            EntryKind.SONG,
            EntryKind.ARTIST -> R.drawable.ic_media_music
            EntryKind.MOVIE,
            EntryKind.TV -> R.drawable.ic_media_film
            EntryKind.VIDEO,
            EntryKind.CHANNEL -> R.drawable.ic_play
            EntryKind.GAME -> R.drawable.ic_media_game
            EntryKind.PODCAST,
            EntryKind.PODCAST_EPISODE -> R.drawable.ic_tab_feeds
            EntryKind.ARTICLE,
            EntryKind.PAPER,
            EntryKind.PUBLICATION,
            EntryKind.COLLECTION -> R.drawable.ic_document_opml
        }
    Icon(
        painter = painterResource(drawableRes),
        contentDescription = null,
        tint = tint,
        modifier = modifier.size(size),
    )
}
