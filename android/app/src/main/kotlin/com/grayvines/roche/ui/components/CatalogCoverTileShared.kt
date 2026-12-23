package com.grayvines.roche.ui.components

import androidx.compose.ui.Alignment
import androidx.compose.ui.layout.ContentScale
import com.grayvines.roche.model.CoverAspectBucket
import com.grayvines.roche.model.DisplayViewMode
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.ViewModeConfig
import com.grayvines.roche.model.ViewModeOverride
import com.grayvines.roche.model.aspectBucketForKind

internal data class CoverViewPresentation(
    val scopeKey: String,
    val dominantKind: EntryKind?,
    val aspectBucket: CoverAspectBucket,
    val defaultConfig: ViewModeConfig,
    val config: ViewModeConfig,
    val savedOverride: ViewModeOverride?,
) {
    val viewMode: DisplayViewMode
        get() = config.mode

    val showLabels: Boolean
        get() = config.showLabels

    val hasOverride: Boolean
        get() = savedOverride != null
}

internal data class CatalogBookplateArtworkStyle(
    val isCircularArtist: Boolean,
    val contentScale: ContentScale,
    val alignment: Alignment,
)

internal fun usesPortraitFocalAlignment(kind: EntryKind): Boolean =
    kind == EntryKind.ARTIST || kind == EntryKind.CHANNEL

internal fun resolveCatalogBookplateArtworkStyle(
    kind: EntryKind,
    dominantKind: EntryKind?,
    aspectBucket: CoverAspectBucket,
): CatalogBookplateArtworkStyle {
    val isCircularArtist = dominantKind == EntryKind.ARTIST && kind == EntryKind.ARTIST
    val needsMatteFit = !isCircularArtist && aspectBucketForKind(kind) != aspectBucket
    return CatalogBookplateArtworkStyle(
        isCircularArtist = isCircularArtist,
        contentScale = if (needsMatteFit) ContentScale.Fit else ContentScale.Crop,
        alignment =
            if (!needsMatteFit && usesPortraitFocalAlignment(kind)) {
                PORTRAIT_FOCAL_ALIGNMENT
            } else {
                Alignment.Center
            },
    )
}

internal fun buildCatalogSleeveKicker(kind: EntryKind, releaseYear: Int?): String {
    val year = releaseYear?.takeIf { it > 0 }?.toString()
    return if (year != null) "${kind.displayLabel} · $year" else kind.displayLabel
}
