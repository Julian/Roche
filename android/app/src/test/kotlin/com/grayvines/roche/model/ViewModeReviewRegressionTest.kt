package com.grayvines.roche.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ViewModeReviewRegressionTest {

    @Test
    fun `legacy decoded overrides prune redundant fields back to null across all transitions`() {
        val defaultAlbum = ViewModeConfig(DisplayViewMode.GRID, showLabels = true)
        val defaultPodcast = ViewModeConfig(DisplayViewMode.GRID, showLabels = false)
        val defaultDiary = ViewModeConfig(DisplayViewMode.LIST, showLabels = true)

        // Legacy "grid" decoded as mode=GRID, showLabels=true on an album list:
        // toggling labels off then back on must prune both mode and showLabels back to null.
        val legacyGrid = decodeViewModeOverrideValue("grid")
        assertEquals(ViewModeOverride(mode = DisplayViewMode.GRID, showLabels = true), legacyGrid)
        val albumNoLabels = legacyGrid.withUpdatedShowLabels(false, defaultAlbum)
        assertEquals(ViewModeOverride(showLabels = false), albumNoLabels)
        assertNull(albumNoLabels.withUpdatedShowLabels(true, defaultAlbum))

        // Legacy "grid" on an album list switched to LIST then back to GRID clears to null.
        val albumList = legacyGrid.withUpdatedMode(DisplayViewMode.LIST, defaultAlbum)
        assertEquals(ViewModeOverride(mode = DisplayViewMode.LIST), albumList)
        assertNull(albumList.withUpdatedMode(DisplayViewMode.GRID, defaultAlbum))

        // Legacy "grid" on diary (default LIST, showLabels=true) switched to LIST clears to null.
        assertNull(legacyGrid.withUpdatedMode(DisplayViewMode.LIST, defaultDiary))

        // Legacy "grid" on podcast feeds (default GRID, showLabels=false) toggling labels off
        // clears back to null instead of keeping a zombie mode=GRID override.
        assertNull(legacyGrid.withUpdatedShowLabels(false, defaultPodcast))

        // Legacy "gallery" decoded as mode=GRID, showLabels=false on podcast feeds clears on step.
        val legacyGallery = decodeViewModeOverrideValue("gallery")
        assertNull(
            legacyGallery.withUpdatedColumns(
                columns = 4,
                defaultConfig = defaultPodcast,
                defaultColumns = 4,
            )
        )
    }

    @Test
    fun `decodeViewModeOverrideValue is token-order independent for legacy gallery and labels`() {
        assertEquals(
            ViewModeOverride(mode = DisplayViewMode.GRID, showLabels = true),
            decodeViewModeOverrideValue("l:1,m:gallery"),
        )
        assertEquals(
            ViewModeOverride(mode = DisplayViewMode.GRID, showLabels = true),
            decodeViewModeOverrideValue("m:gallery,l:1"),
        )
        assertEquals(
            ViewModeOverride(mode = DisplayViewMode.GRID, showLabels = false, columns = 5),
            decodeViewModeOverrideValue("c:5,m:gallery"),
        )
        assertEquals(
            ViewModeOverride(mode = DisplayViewMode.LIST),
            decodeViewModeOverrideValue("m:gallery,m:list"),
        )
    }

    @Test
    fun `applyViewModeChange supports rapid sequential column steps and label toggles atomically`() {
        val defaultAlbum = ViewModeConfig(DisplayViewMode.GRID, showLabels = true)
        var current: ViewModeOverride? = null
        repeat(3) {
            current =
                applyViewModeChange(
                    current,
                    ViewModeChange.StepColumns(
                        delta = 1,
                        defaultConfig = defaultAlbum,
                        defaultColumns = 3,
                    ),
                )
        }
        current =
            applyViewModeChange(
                current,
                ViewModeChange.SetShowLabels(showLabels = false, defaultConfig = defaultAlbum),
            )
        assertEquals(ViewModeOverride(showLabels = false, columns = 6), current)

        // Stepping past MAX_GRID_COLUMNS clamps at 8; stepping below MIN_GRID_COLUMNS clamps at 1.
        repeat(10) {
            current =
                applyViewModeChange(
                    current,
                    ViewModeChange.StepColumns(
                        delta = 1,
                        defaultConfig = defaultAlbum,
                        defaultColumns = 3,
                    ),
                )
        }
        assertEquals(MAX_GRID_COLUMNS, current?.columns)
        repeat(10) {
            current =
                applyViewModeChange(
                    current,
                    ViewModeChange.StepColumns(
                        delta = -1,
                        defaultConfig = defaultAlbum,
                        defaultColumns = 3,
                    ),
                )
        }
        assertEquals(MIN_GRID_COLUMNS, current?.columns)
    }

    @Test
    fun `isCoverWall is false in LIST mode even when showLabels is false`() {
        assertFalse(ViewModeConfig(DisplayViewMode.LIST, showLabels = false).isCoverWall)
        assertFalse(ViewModeConfig(DisplayViewMode.GRID, showLabels = true).isCoverWall)
    }
}
