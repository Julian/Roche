package com.grayvines.roche.ui

import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.catalog.UpsertCatalogEntryInput
import com.grayvines.roche.data.catalog.extractAlbumTracks
import com.grayvines.roche.data.catalog.extractArtistDiscography
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.components.resolveCatalogEntryOpenAction
import com.grayvines.roche.ui.settings.DockSlotBounds
import com.grayvines.roche.ui.settings.resolveHoveredDockSlot
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.RocheNavController
import com.grayvines.roche.ui.shell.TransientUiState
import com.grayvines.roche.ui.shell.editingCatalogEntryId
import com.grayvines.roche.ui.shell.quickLog
import com.grayvines.roche.ui.shell.reduceUiAction
import com.grayvines.roche.ui.shell.selectedCatalogDetailEntryId
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class CatalogDetailAndSheetsTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `extractAlbumTracks and extractArtistDiscography parse enriched metadata json`() {
        val albumMeta =
            """{"tracks":[{"disc":1,"number":1,"title":"Rolling in the Deep","duration_ms":228000,"artists":["Adele"],"spotify_uri":"spotify:track:4OSBTYWVwsQhGLF9NHvIbR"},{"disc":1,"number":2,"title":"Rumour Has It","duration_ms":223000}]}"""
        val tracks = extractAlbumTracks(albumMeta)
        assertEquals(2, tracks.size)
        assertEquals("Rolling in the Deep", tracks[0].title)
        assertEquals(228_000L, tracks[0].durationMs)
        assertEquals("spotify:track:4OSBTYWVwsQhGLF9NHvIbR", tracks[0].spotifyUri)
        assertEquals(2, tracks[1].number)

        val artistMeta =
            """{"discography":[{"title":"In Rainbows","release_year":2007,"thumbnail_url":"https://cdn.example.com/ir.jpg","apple_music_id":"1109714933"},{"title":"Into the Flame","release_year":2011,"release_type":"ep"}]}"""
        val discog = extractArtistDiscography(artistMeta)
        assertEquals(2, discog.size)
        assertEquals("In Rainbows", discog[0].title)
        assertEquals(2007, discog[0].releaseYear)
        assertEquals("album", discog[0].releaseType)
        assertEquals("https://cdn.example.com/ir.jpg", discog[0].thumbnailUrl)
        assertEquals("Into the Flame", discog[1].title)
        assertEquals("ep", discog[1].releaseType)
    }

    @Test
    fun `catalog detail navigation and modal sheets compose cleanly across media vs reader entries`() {
        val nav = RocheNavController()
        nav.openCatalogDetail("alb-1")
        assertEquals("alb-1", nav.current().selectedCatalogDetailEntryId)

        val opened = reduceUiAction(TransientUiState(), MainAction.OpenCatalogDetail("alb-1"))
        assertNull(opened.activeModal)

        val prefilled =
            reduceUiAction(
                opened,
                MainAction.OpenQuickLogSheet(
                    prefillKind = EntryKind.ALBUM,
                    prefillTitle = "21",
                    prefillCreators = "Adele",
                    prefillReleaseYear = 2011,
                ),
            )
        // QuickLog modal leaves the underlying full-screen CatalogDetail stack intact.
        assertEquals("alb-1", nav.current().selectedCatalogDetailEntryId)
        val quickLog = prefilled.activeModal.quickLog
        assertNotNull(quickLog)
        assertEquals(EntryKind.ALBUM, quickLog?.prefillKind)
        assertEquals("21", quickLog?.prefillTitle)
        assertEquals("Adele", quickLog?.prefillCreators)
        assertEquals(2011, quickLog?.prefillReleaseYear)

        val closedQuick = reduceUiAction(prefilled, MainAction.CloseQuickLogSheet)
        assertNull(closedQuick.activeModal.quickLog)

        val openedEdit = reduceUiAction(closedQuick, MainAction.OpenEditEntrySheet("paper-1"))
        assertEquals("paper-1", openedEdit.activeModal.editingCatalogEntryId)
        val closedEdit = reduceUiAction(openedEdit, MainAction.CloseEditEntrySheet)
        assertNull(closedEdit.activeModal.editingCatalogEntryId)

        var target = ""
        resolveCatalogEntryOpenAction(
                entryId = "alb-1",
                externalUrl = "https://open.spotify.com/album/xyz",
                readableIds = setOf("art-1"),
                onOpenReader = { target = "reader:$it" },
                onOpenExternalUrl = { target = "url:$it" },
                entryKind = EntryKind.ALBUM,
                onOpenCatalogDetail = { target = "detail:$it" },
            )
            ?.invoke()
        assertEquals("detail:alb-1", target)

        resolveCatalogEntryOpenAction(
                entryId = "art-1",
                externalUrl = "https://example.com/post",
                readableIds = setOf("art-1"),
                onOpenReader = { target = "reader:$it" },
                onOpenExternalUrl = { target = "url:$it" },
                entryKind = EntryKind.ARTICLE,
                onOpenCatalogDetail = { target = "detail:$it" },
            )
            ?.invoke()
        assertEquals("reader:art-1", target)
    }

    @Test
    fun `searchCatalogEntries matches catalog media and resolveHoveredDockSlot hits non-source slots`() =
        runTest {
            val env = TestRocheEnv(tempDir, "catalog_detail_search_test.preferences_pb")
            try {
                val albumId =
                    env.repository.catalog.upsertEntry(
                        UpsertCatalogEntryInput(
                            id = "alb-ir",
                            kind = EntryKind.ALBUM,
                            title = "In Rainbows",
                            creators = listOf("Radiohead"),
                            releaseYear = 2007,
                        )
                    )
                val catalog = env.repository.catalog
                assertTrue(catalog.searchCatalogEntries("").matches.isEmpty())
                // Upserting an album synthesizes its artist entry ("Radiohead"), so 2 catalog rows
                // exist.
                assertEquals(
                    2,
                    catalog.searchCatalogEntries("", includeWhenBlank = true).matches.size,
                )
                assertTrue(
                    catalog.searchCatalogEntries("radiohead").matches.any { it.entry.id == albumId }
                )
                assertEquals(
                    albumId,
                    catalog.searchCatalogEntries("rainbows").matches.single().entry.id,
                )
                assertEquals(
                    albumId,
                    catalog.searchCatalogEntries("2007").matches.single().entry.id,
                )
            } finally {
                env.close()
            }

            val bounds =
                mapOf(
                    0 to DockSlotBounds(0f, 100f, 100f, 180f),
                    1 to DockSlotBounds(110f, 100f, 210f, 180f),
                    2 to DockSlotBounds(220f, 100f, 320f, 180f),
                )
            assertEquals(
                2,
                resolveHoveredDockSlot(250f, 140f, sourceSlotIndex = 0, slotBounds = bounds),
            )
            assertNull(resolveHoveredDockSlot(50f, 140f, sourceSlotIndex = 0, slotBounds = bounds))
            assertEquals(
                1,
                resolveHoveredDockSlot(150f, 140f, sourceSlotIndex = null, slotBounds = bounds),
            )
            assertNull(
                resolveHoveredDockSlot(150f, 300f, sourceSlotIndex = null, slotBounds = bounds)
            )
        }
}
