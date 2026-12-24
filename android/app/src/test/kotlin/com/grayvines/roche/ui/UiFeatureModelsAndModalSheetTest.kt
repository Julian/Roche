package com.grayvines.roche.ui

import androidx.lifecycle.viewModelScope
import com.grayvines.roche.data.SearchScopeFilter
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.WorkspaceSearchResult
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.catalog.ArtistLibraryAlbum
import com.grayvines.roche.data.catalog.CatalogEntryDetailResult
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogSearchPageResult
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.data.catalog.UpsertCatalogEntryInput
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryIdentifierDto
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.playback.PlayerDrawerTab
import com.grayvines.roche.ui.boards.BoardStoryContextTarget
import com.grayvines.roche.ui.catalog.CatalogCollectionUiState
import com.grayvines.roche.ui.catalog.CatalogEntryContextTarget
import com.grayvines.roche.ui.catalog.buildCatalogDetailModel
import com.grayvines.roche.ui.catalog.matches
import com.grayvines.roche.ui.catalog.parseCatalogDetailMetadata
import com.grayvines.roche.ui.queue.buildOrderedStarredRows
import com.grayvines.roche.ui.queue.buildStarredFilterChips
import com.grayvines.roche.ui.queue.matchesStarredChip
import com.grayvines.roche.ui.queue.resolveStarredTotalCount
import com.grayvines.roche.ui.ranking.RankSessionFeatureModel
import com.grayvines.roche.ui.search.buildSearchOverlayComputed
import com.grayvines.roche.ui.shell.ActiveModalSheet
import com.grayvines.roche.ui.shell.DrawNoteDialogMode
import com.grayvines.roche.ui.shell.DrawNoteDialogState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.ModalUiState
import com.grayvines.roche.ui.shell.TransientUiState
import com.grayvines.roche.ui.shell.addUrlOrFeed
import com.grayvines.roche.ui.shell.boardContextTarget
import com.grayvines.roche.ui.shell.catalogDetailEntryId
import com.grayvines.roche.ui.shell.catalogDetailStack
import com.grayvines.roche.ui.shell.catalogEntryContextTarget
import com.grayvines.roche.ui.shell.clearCreateCustomList
import com.grayvines.roche.ui.shell.clearFeedContextIfMatching
import com.grayvines.roche.ui.shell.clearForDeletedBoard
import com.grayvines.roche.ui.shell.clearForRemovedEntries
import com.grayvines.roche.ui.shell.clearIfPlayerSheet
import com.grayvines.roche.ui.shell.closeEditEntry
import com.grayvines.roche.ui.shell.drawNoteDialog
import com.grayvines.roche.ui.shell.editBoardId
import com.grayvines.roche.ui.shell.editingCatalogEntryId
import com.grayvines.roche.ui.shell.entryContextId
import com.grayvines.roche.ui.shell.feedContextId
import com.grayvines.roche.ui.shell.isAddBoardOpen
import com.grayvines.roche.ui.shell.isCastPickerOpen
import com.grayvines.roche.ui.shell.isCreateCustomListOpen
import com.grayvines.roche.ui.shell.isPlayerFullscreenOpen
import com.grayvines.roche.ui.shell.isPlayerSpeedOpen
import com.grayvines.roche.ui.shell.isSmartTubeRemoteOpen
import com.grayvines.roche.ui.shell.keepOnlyPlayerSheet
import com.grayvines.roche.ui.shell.openCatalogDetail
import com.grayvines.roche.ui.shell.openEditEntry
import com.grayvines.roche.ui.shell.playerDrawerTab
import com.grayvines.roche.ui.shell.popCatalogDetail
import com.grayvines.roche.ui.shell.quickLog
import com.grayvines.roche.ui.shell.reduceUiAction
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class UiFeatureModelsAndModalSheetTest {

    @Test
    fun `ActiveModalSheet preserves nested CatalogDetail stack across EditEntry open and close`() {
        var modal: ActiveModalSheet? = null
        modal = modal.openCatalogDetail("alb-1")
        modal = modal.openCatalogDetail("artist-1")
        assertEquals(listOf("alb-1", "artist-1"), modal.catalogDetailStack)
        assertEquals("artist-1", modal.catalogDetailEntryId)
        assertNull(modal.editingCatalogEntryId)

        modal = modal.openEditEntry("artist-1")
        assertEquals(listOf("alb-1", "artist-1"), modal.catalogDetailStack)
        assertEquals("artist-1", modal.editingCatalogEntryId)

        modal = modal.closeEditEntry()
        assertEquals(listOf("alb-1", "artist-1"), modal.catalogDetailStack)
        assertNull(modal.editingCatalogEntryId)

        modal = modal.popCatalogDetail()
        assertEquals(listOf("alb-1"), modal.catalogDetailStack)

        val pruned = modal.openEditEntry("alb-1").clearForRemovedEntries(setOf("alb-1"), false)
        assertEquals(listOf("alb-1"), pruned.catalogDetailStack)
        assertNull(pruned.editingCatalogEntryId)
    }

    @Test
    fun `ActiveModalSheet targeted clear helpers only clear matching modal types`() {
        val boardEdit: ActiveModalSheet = ActiveModalSheet.EditBoard("b-1")
        assertEquals(boardEdit, boardEdit.clearForDeletedBoard("b-2"))
        assertNull(boardEdit.clearForDeletedBoard("b-1"))

        val feedCtx: ActiveModalSheet = ActiveModalSheet.FeedContext("f-1")
        assertEquals(feedCtx, feedCtx.clearFeedContextIfMatching("f-2"))
        assertNull(feedCtx.clearFeedContextIfMatching("f-1"))

        val openedCreate = reduceUiAction(TransientUiState(), MainAction.OpenCreateListSheet)
        assertTrue(openedCreate.activeModal.isCreateCustomListOpen)
        assertNull(openedCreate.activeModal.clearCreateCustomList())
        val closedCreate = reduceUiAction(openedCreate, MainAction.CloseCreateListSheet)
        assertFalse(closedCreate.activeModal.isCreateCustomListOpen)
        assertEquals(feedCtx, feedCtx.clearCreateCustomList())

        val drawer: ActiveModalSheet = ActiveModalSheet.PlayerDrawer(PlayerDrawerTab.CHAPTERS)
        assertEquals(drawer, drawer.keepOnlyPlayerSheet())
        assertNull(drawer.clearIfPlayerSheet())
        assertNull(drawer.clearForRemovedEntries(emptySet(), clearingActivePlayer = true))
        assertNull(ActiveModalSheet.EntryContext("e-1").keepOnlyPlayerSheet())
    }

    @Test
    fun `RankSessionFeatureModel owns session StateFlow and notifies onSessionOpened`(
        @TempDir tempDir: File
    ) = runTest {
        val env = TestRocheEnv(tempDir)
        try {
            val catalog = env.repository.catalog
            val id1 =
                catalog.logEntry(
                    input = UpsertCatalogEntryInput(kind = EntryKind.ALBUM, title = "Kid A"),
                    status = ConsumptionStatus.CONSUMED,
                    notes = null,
                )
            val id2 =
                catalog.logEntry(
                    input = UpsertCatalogEntryInput(kind = EntryKind.ALBUM, title = "In Rainbows"),
                    status = ConsumptionStatus.CONSUMED,
                    notes = null,
                )

            var openedNotifications = 0
            val feature =
                RankSessionFeatureModel(
                    scope = backgroundScope,
                    catalog = catalog,
                    settingsRepository = env.settings,
                    onShowStatusMessage = {},
                    onSessionOpened = { openedNotifications += 1 },
                )
            assertNull(feature.session.value)

            val opened = feature.openSession("albums", id1)
            assertTrue(opened)
            assertEquals(1, openedNotifications)
            assertNotNull(feature.session.value)
            assertEquals(id1, feature.session.value?.focusEntryId)

            feature.closeSession()
            assertNull(feature.session.value)
        } finally {
            env.close()
        }
    }

    @Test
    fun `parseCatalogDetailMetadata and buildCatalogDetailModel reuse precomputed metadata`() {
        val album =
            CatalogEntryItem(
                id = "alb-1",
                kind = EntryKind.ALBUM,
                title = "OK Computer",
                creators = listOf("Radiohead"),
                url = null,
                publishedAt = null,
                releaseYear = 1997,
                summary = null,
                thumbnailUrl = null,
                identifiers = listOf(EntryIdentifierDto("wikipedia", "OK_Computer")),
                metadataJson =
                    """{"genres":["Alternative rock"],"tracks":[{"number":1,"title":"Airbag","duration_ms":284000}]}""",
            )
        val parsed = parseCatalogDetailMetadata(album, emptyList())
        assertEquals(listOf("Alternative rock"), parsed.genres)
        assertEquals(1, parsed.tracks.size)
        assertEquals("Airbag", parsed.tracks.first().title)
        assertEquals("https://en.wikipedia.org/wiki/OK_Computer", parsed.wikiUrl)

        val state =
            ModalUiState(
                catalogDetail = CatalogEntryDetailResult(entry = album),
                catalogDetailParsedMetadata = parsed,
            )
        val model = buildCatalogDetailModel("alb-1", state)
        assertNotNull(model)
        assertEquals(parsed.genres, model?.genres)
        assertEquals(parsed.tracks, model?.tracks)
        assertEquals(parsed.wikiUrl, model?.wikiUrl)

        assertFalse(parsed.matches(album.copy(kind = EntryKind.BOOK), emptyList()))
        assertFalse(parsed.matches(album.copy(identifiers = emptyList()), emptyList()))
        val artist = album.copy(id = "art-1", kind = EntryKind.ARTIST)
        val artistParsed = parseCatalogDetailMetadata(artist, emptyList())
        val libAlbum = ArtistLibraryAlbum(entry = album, tier = 'S')
        assertFalse(artistParsed.matches(artist, listOf(libAlbum)))
    }

    @Test
    fun `ModalUiState and ActiveModalSheet accessors project all modal variants accurately`() {
        assertPrimaryModalAccessors()
        assertCatalogAndPlayerModalAccessors()
    }

    private fun assertPrimaryModalAccessors() {
        val boardTarget = sampleBoardStoryTarget()
        val catalogTarget = sampleCatalogContextTarget()
        assertEquals(
            "e-1",
            ModalUiState(activeModal = ActiveModalSheet.EntryContext("e-1"))
                .activeModal
                .entryContextId,
        )
        assertEquals(
            "f-1",
            ModalUiState(activeModal = ActiveModalSheet.FeedContext("f-1"))
                .activeModal
                .feedContextId,
        )
        val addModal =
            ModalUiState(activeModal = ActiveModalSheet.AddUrlOrFeed("https://a.com", "A", true))
                .activeModal
                .addUrlOrFeed
        assertNotNull(addModal)
        assertTrue(addModal!!.preferSubscribeFeed)
        assertEquals("https://a.com", addModal.prefilledUrl)
        assertEquals("A", addModal.prefilledTitle)
        assertTrue(ModalUiState(activeModal = ActiveModalSheet.AddBoard).activeModal.isAddBoardOpen)
        assertEquals(
            "b-1",
            ModalUiState(activeModal = ActiveModalSheet.EditBoard("b-1")).activeModal.editBoardId,
        )
        assertEquals(
            boardTarget,
            ModalUiState(activeModal = ActiveModalSheet.BoardStoryContext(boardTarget))
                .activeModal
                .boardContextTarget,
        )
        assertEquals(
            catalogTarget,
            ModalUiState(activeModal = ActiveModalSheet.CatalogEntryContext(catalogTarget))
                .activeModal
                .catalogEntryContextTarget,
        )
    }

    private fun assertCatalogAndPlayerModalAccessors() {
        val note = DrawNoteDialogState("col-1", DrawNoteDialogMode.ABANDON)
        assertEquals(
            note,
            ModalUiState(activeModal = ActiveModalSheet.DrawNote(note)).activeModal.drawNoteDialog,
        )
        val detail =
            ModalUiState(activeModal = ActiveModalSheet.CatalogDetail(listOf("a", "b"), "b"))
        assertEquals(listOf("a", "b"), detail.catalogDetailStack)
        assertEquals("b", detail.editingCatalogEntryId)
        assertEquals(
            "c",
            ModalUiState(activeModal = ActiveModalSheet.EditCatalogEntry("c"))
                .editingCatalogEntryId,
        )
        val ql =
            ModalUiState(
                    activeModal =
                        ActiveModalSheet.QuickLog(defaultWant = true, prefillTitle = "Dune")
                )
                .activeModal
                .quickLog
        assertNotNull(ql)
        assertTrue(ql!!.defaultWant)
        assertEquals("Dune", ql.prefillTitle)
        assertTrue(
            ModalUiState(activeModal = ActiveModalSheet.PlayerSpeed).activeModal.isPlayerSpeedOpen
        )
        assertEquals(
            PlayerDrawerTab.SHOW_NOTES,
            ModalUiState(activeModal = ActiveModalSheet.PlayerDrawer(PlayerDrawerTab.SHOW_NOTES))
                .activeModal
                .playerDrawerTab,
        )
        assertTrue(
            ModalUiState(activeModal = ActiveModalSheet.CastPicker).activeModal.isCastPickerOpen
        )
        assertTrue(
            ModalUiState(activeModal = ActiveModalSheet.SmartTubeRemote)
                .activeModal
                .isSmartTubeRemoteOpen
        )
    }

    private fun sampleCatalogContextTarget(): CatalogEntryContextTarget =
        CatalogEntryContextTarget(
            entry =
                CatalogEntryItem(
                    id = "book-1",
                    kind = EntryKind.BOOK,
                    title = "Dune",
                    creators = listOf("Frank Herbert"),
                    url = null,
                    publishedAt = null,
                    releaseYear = 1965,
                    summary = null,
                    thumbnailUrl = null,
                    identifiers = emptyList(),
                ),
            sourceCollectionId = "col-1",
            sourceCollectionTitle = "Sci-Fi",
            canModifySourceList = true,
            canRankInSourceList = true,
        )

    private fun sampleBoardStoryTarget(): BoardStoryContextTarget =
        BoardStoryContextTarget(
            boardId = "b-1",
            externalId = "101",
            item =
                BoardItemView(
                    boardId = "b-1",
                    externalId = "101",
                    rank = 1,
                    title = "Story",
                    url = "https://example.com/s",
                    discussionUrl = null,
                    author = null,
                    domain = "example.com",
                    publishedAt = null,
                    score = null,
                    commentCount = null,
                    summary = null,
                    selfTextHtml = null,
                ),
        )

    @Test
    fun `clearing active player closes fullscreen and player sheets without disturbing other modals`(
        @TempDir tempDir: File
    ) = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val env = TestRocheEnv(tempDir)
        env.seedDefaultData()
        val vm = MainViewModel(env.repository, env.settings)
        try {
            vm.navController.openFullscreenPlayer("ep-1")
            vm.transientState.value =
                vm.transientState.value.copy(activeModal = ActiveModalSheet.PlayerSpeed)
            vm.readerFeature.refreshActiveEpisodeNotes(null)
            assertFalse(vm.navBackStack.value.isPlayerFullscreenOpen)
            assertNull(vm.transientState.value.activeModal)

            val addModal = ActiveModalSheet.AddUrlOrFeed("https://example.com")
            vm.transientState.value = vm.transientState.value.copy(activeModal = addModal)
            vm.readerFeature.refreshActiveEpisodeNotes(null)
            assertEquals(addModal, vm.transientState.value.activeModal)
            vm.shellState.first { !it.isInitialLoading }
            val modal = vm.modalState.first { it.activeModal.addUrlOrFeed != null }
            assertEquals("https://example.com", modal.activeModal.addUrlOrFeed?.prefilledUrl)
        } finally {
            vm.playerController.releaseController()
            vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            env.close()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `lifted StarredProjection and SearchOverlayComputed match expected filtering`() {
        val readerArticle = sampleInboxEntry("a-1", "Distributed Systems", ContentType.ARTICLE)
        val catalogAlbum =
            RankedCatalogEntry(
                entry =
                    CatalogEntryItem(
                        id = "alb-1",
                        kind = EntryKind.ALBUM,
                        title = "Blue Train",
                        creators = listOf("John Coltrane"),
                        url = null,
                        publishedAt = null,
                        releaseYear = 1958,
                        summary = null,
                        thumbnailUrl = null,
                        identifiers = emptyList(),
                    ),
                rank = 1,
                tier = 'S',
                mean = 1.0,
                variance = 0.04,
                scoreOutOfTen = 9.5,
            )
        val starredCol =
            CatalogCollectionUiState(
                collectionId = "starred",
                entries = listOf(catalogAlbum),
                totalCount = 2,
                filteredTotalCount = 2,
                kindCounts = listOf(EntryKind.ALBUM to 1, EntryKind.ARTICLE to 1),
                isLoaded = true,
            )
        val rows = buildOrderedStarredRows(listOf(readerArticle), starredCol, setOf("a-1", "alb-1"))
        assertEquals(2, rows.size)
        val chips = buildStarredFilterChips(2, starredCol.kindCounts)
        val albumChip = chips.first { it.catalogKind == EntryKind.ALBUM }
        assertTrue(matchesStarredChip(rows[0], albumChip))
        assertFalse(matchesStarredChip(rows[1], albumChip))
        assertEquals(2, resolveStarredTotalCount(starredCol, setOf("a-1", "alb-1"), rows.size))

        val computed =
            buildSearchOverlayComputed(
                searchQuery = "distributed",
                searchResults = listOf(readerArticle),
                workspaceSearch = WorkspaceSearchResult(),
                catalogBrowseSearch = CatalogSearchPageResult(),
                catalog = CatalogSnapshot(),
                scopeFilter = SearchScopeFilter.ALL,
            )
        assertEquals(1, computed.visibleResults.size)
        assertEquals(1, computed.scopeCounts[SearchScopeFilter.ALL])
    }

    private fun sampleInboxEntry(id: String, title: String, contentType: ContentType): InboxEntry =
        InboxEntry(
            id = id,
            feedId = "feed-1",
            title = title,
            url = "https://example.com/$id",
            author = null,
            summary = null,
            contentHtml = null,
            contentText = null,
            contentType = contentType,
            status = ItemStatus.UNREAD,
            isFavorite = true,
            isCachedOffline = false,
            publishedAt = null,
            createdAt = "2026-01-01T00:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = null,
            feedTitle = "Blog",
            tags = emptyList(),
        )
}
