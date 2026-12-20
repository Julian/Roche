package com.grayvines.roche

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.tryPerformAccessibilityChecks
import androidx.compose.ui.unit.Density
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.catalog.CollectionGeneratorState
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.model.TagItem
import com.grayvines.roche.model.ThemeMode
import com.grayvines.roche.ui.reader.ReaderUiState
import com.grayvines.roche.ui.search.SearchUiState
import com.grayvines.roche.ui.settings.SettingsUiState
import com.grayvines.roche.ui.shell.DiaryScreenUiState
import com.grayvines.roche.ui.shell.FeedsUiState
import com.grayvines.roche.ui.shell.HomeUiState
import com.grayvines.roche.ui.shell.InboxUiState
import com.grayvines.roche.ui.shell.ListsUiState
import com.grayvines.roche.ui.shell.MainScreen
import com.grayvines.roche.ui.shell.MainScreenSlices
import com.grayvines.roche.ui.shell.OfflineUiState
import com.grayvines.roche.ui.shell.QueueUiState
import com.grayvines.roche.ui.shell.RocheNavKey
import com.grayvines.roche.ui.shell.StarredUiState
import com.grayvines.roche.ui.shell.computeOfflineEntries
import com.grayvines.roche.ui.shell.computeStarredEntries
import com.grayvines.roche.ui.shell.tabBaseBackStack
import com.grayvines.roche.ui.theme.RocheTheme
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Runs Google's Accessibility Test Framework (ATF) checks—including rendered text/icon contrast,
 * minimum 48dp touch targets, and content descriptions—against populated [MainScreen] tabs and
 * overlays across dark mode, light mode, and large font scaling (1.5x and 2.0x).
 *
 * Note: [enableAccessibilityChecks] throws on ATF ERROR findings. Every test asserts expected
 * visible content before auditing so an unintended empty fallback state cannot silently pass.
 */
class AccessibilityTest {
    @get:Rule val composeRule = createComposeRule()

    @Before
    fun setupAccessibilityChecks() {
        composeRule.enableAccessibilityChecks()
    }

    @Test
    fun inboxPassesAccessibilityChecksInDarkAndLightThemes() {
        renderAndAudit(
            slices = populatedSlices(activeTab = AppTab.INBOX, themeMode = ThemeMode.DARK),
            expectedVisibleText = SAMPLE_ARTICLE_TITLE,
            themeMode = ThemeMode.DARK,
        )
    }

    @Test
    fun inboxPassesAccessibilityChecksInLightTheme() {
        renderAndAudit(
            slices = populatedSlices(activeTab = AppTab.INBOX, themeMode = ThemeMode.LIGHT),
            expectedVisibleText = SAMPLE_ARTICLE_TITLE,
            themeMode = ThemeMode.LIGHT,
        )
    }

    @Test
    fun inboxPassesAccessibilityChecksAtLargeFontScales() {
        renderAndAudit(
            slices = populatedSlices(activeTab = AppTab.INBOX, themeMode = ThemeMode.DARK),
            expectedVisibleText = SAMPLE_ARTICLE_TITLE,
            themeMode = ThemeMode.DARK,
            fontScale = 1.5f,
        )
    }

    @Test
    fun inboxPassesAccessibilityChecksAtMaxFontScaleInLightTheme() {
        renderAndAudit(
            slices = populatedSlices(activeTab = AppTab.INBOX, themeMode = ThemeMode.LIGHT),
            expectedVisibleText = SAMPLE_ARTICLE_TITLE,
            themeMode = ThemeMode.LIGHT,
            fontScale = 2.0f,
        )
    }

    @Test
    fun homePassesAccessibilityChecksInDarkTheme() {
        renderAndAudit(
            slices =
                populatedSlices(
                    activeTab = AppTab.HOME,
                    themeMode = ThemeMode.DARK,
                    includeCollectionDraw = true,
                ),
            expectedVisibleText = SAMPLE_ARTICLE_TITLE,
            themeMode = ThemeMode.DARK,
            scrollToTagAndAudit = "home_bottom_spacer",
            assertVisibleTagAfterScroll = "home_widget_collection_draw",
        )
    }

    @Test
    fun homePassesAccessibilityChecksInLightTheme() {
        renderAndAudit(
            slices =
                populatedSlices(
                    activeTab = AppTab.HOME,
                    themeMode = ThemeMode.LIGHT,
                    includeCollectionDraw = true,
                ),
            expectedVisibleText = SAMPLE_ARTICLE_TITLE,
            themeMode = ThemeMode.LIGHT,
            scrollToTagAndAudit = "home_bottom_spacer",
            assertVisibleTagAfterScroll = "home_widget_collection_draw",
        )
    }

    @Test
    fun homePassesAccessibilityChecksAtLargeFontScale() {
        renderAndAudit(
            slices =
                populatedSlices(
                    activeTab = AppTab.HOME,
                    themeMode = ThemeMode.DARK,
                    includeCollectionDraw = true,
                ),
            expectedVisibleText = SAMPLE_ARTICLE_TITLE,
            themeMode = ThemeMode.DARK,
            fontScale = 1.5f,
            scrollToTagAndAudit = "home_bottom_spacer",
            assertVisibleTagAfterScroll = "home_widget_collection_draw",
        )
    }

    @Test
    fun homePassesAccessibilityChecksAtMaxFontScaleInLightTheme() {
        renderAndAudit(
            slices =
                populatedSlices(
                    activeTab = AppTab.HOME,
                    themeMode = ThemeMode.LIGHT,
                    includeCollectionDraw = true,
                ),
            expectedVisibleText = SAMPLE_ARTICLE_TITLE,
            themeMode = ThemeMode.LIGHT,
            fontScale = 2.0f,
            scrollToTagAndAudit = "home_bottom_spacer",
            assertVisibleTagAfterScroll = "home_widget_collection_draw",
        )
    }

    @Test
    fun feedsPassesAccessibilityChecksInDarkTheme() {
        renderAndAudit(
            slices = populatedSlices(activeTab = AppTab.FEEDS, themeMode = ThemeMode.DARK),
            expectedVisibleText = SAMPLE_FEED_TITLE,
            themeMode = ThemeMode.DARK,
        )
    }

    @Test
    fun feedsPassesAccessibilityChecksInLightTheme() {
        renderAndAudit(
            slices = populatedSlices(activeTab = AppTab.FEEDS, themeMode = ThemeMode.LIGHT),
            expectedVisibleText = SAMPLE_FEED_TITLE,
            themeMode = ThemeMode.LIGHT,
        )
    }

    @Test
    fun starredPassesAccessibilityChecksInLightTheme() {
        renderAndAudit(
            slices = populatedSlices(activeTab = AppTab.STARRED, themeMode = ThemeMode.LIGHT),
            expectedVisibleText = SAMPLE_ARTICLE_TITLE,
            themeMode = ThemeMode.LIGHT,
        )
    }

    @Test
    fun offlinePassesAccessibilityChecksInDarkTheme() {
        renderAndAudit(
            slices = populatedSlices(activeTab = AppTab.OFFLINE, themeMode = ThemeMode.DARK),
            expectedVisibleText = SAMPLE_ARTICLE_TITLE,
            themeMode = ThemeMode.DARK,
        )
    }

    @Test
    fun queuePassesAccessibilityChecksInDarkTheme() {
        renderAndAudit(
            slices = populatedSlices(activeTab = AppTab.QUEUE, themeMode = ThemeMode.DARK),
            expectedVisibleText = SAMPLE_PODCAST_TITLE,
            themeMode = ThemeMode.DARK,
        )
    }

    @Test
    fun listsPassesAccessibilityChecksInLightTheme() {
        renderAndAudit(
            slices = populatedSlices(activeTab = AppTab.LISTS, themeMode = ThemeMode.LIGHT),
            expectedVisibleText = "Lists",
            themeMode = ThemeMode.LIGHT,
        )
    }

    @Test
    fun diaryPassesAccessibilityChecksInDarkTheme() {
        renderAndAudit(
            slices = populatedSlices(activeTab = AppTab.DIARY, themeMode = ThemeMode.DARK),
            expectedVisibleText = "Diary",
            themeMode = ThemeMode.DARK,
        )
    }

    @Test
    fun settingsPassesAccessibilityChecksInDarkTheme() {
        renderAndAudit(
            slices = populatedSlices(activeTab = AppTab.SETTINGS, themeMode = ThemeMode.DARK),
            expectedVisibleText = "Settings",
            themeMode = ThemeMode.DARK,
        )
    }

    @Test
    fun settingsPassesAccessibilityChecksInLightTheme() {
        renderAndAudit(
            slices = populatedSlices(activeTab = AppTab.SETTINGS, themeMode = ThemeMode.LIGHT),
            expectedVisibleText = "Settings",
            themeMode = ThemeMode.LIGHT,
        )
    }

    @Test
    fun readerPassesAccessibilityChecksInLightTheme() {
        renderAndAudit(
            slices =
                populatedSlices(
                    activeTab = AppTab.INBOX,
                    themeMode = ThemeMode.LIGHT,
                    navBackStack =
                        tabBaseBackStack(AppTab.INBOX) + RocheNavKey.Reader(SAMPLE_ARTICLE_ID),
                    selectedReaderEntryId = SAMPLE_ARTICLE_ID,
                ),
            expectedVisibleText = SAMPLE_ARTICLE_TITLE,
            themeMode = ThemeMode.LIGHT,
        )
    }

    @Test
    fun searchOverlayPassesAccessibilityChecksInDarkTheme() {
        renderAndAudit(
            slices =
                populatedSlices(
                    activeTab = AppTab.INBOX,
                    themeMode = ThemeMode.DARK,
                    navBackStack = tabBaseBackStack(AppTab.INBOX) + RocheNavKey.Search,
                    isSearchOpen = true,
                    searchQuery = "Accessible",
                    limitSearchResultsToFirst = true,
                ),
            expectedVisibleText = SAMPLE_ARTICLE_TITLE,
            themeMode = ThemeMode.DARK,
        )
    }

    private fun renderAndAudit(
        slices: MainScreenSlices,
        expectedVisibleText: String,
        themeMode: ThemeMode,
        fontScale: Float = 1.0f,
        scrollToTagAndAudit: String? = null,
        assertVisibleTagAfterScroll: String? = null,
    ) {
        composeRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = fontScale)
            ) {
                RocheTheme(themeMode = themeMode) {
                    MainScreen(
                        slices = slices,
                        onAction = {},
                        onShareEntry = {},
                        onOpenExternalUrl = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule
            .onAllNodesWithText(expectedVisibleText, substring = true, ignoreCase = true)
            .onFirst()
            .assertIsDisplayed()
        composeRule.onRoot().tryPerformAccessibilityChecks()
        if (scrollToTagAndAudit != null) {
            composeRule.onNodeWithTag(scrollToTagAndAudit).performScrollTo()
            composeRule
                .onNodeWithTag(assertVisibleTagAfterScroll ?: scrollToTagAndAudit)
                .assertIsDisplayed()
            composeRule.onRoot().tryPerformAccessibilityChecks()
        }
    }

    private fun populatedSlices(
        activeTab: AppTab,
        themeMode: ThemeMode,
        includeCollectionDraw: Boolean = false,
        navBackStack: List<RocheNavKey> = tabBaseBackStack(activeTab),
        selectedReaderEntryId: String? = null,
        isSearchOpen: Boolean = false,
        searchQuery: String = "",
        limitSearchResultsToFirst: Boolean = false,
    ): MainScreenSlices {
        val fx = buildAccessibilityFixture(themeMode, includeCollectionDraw)
        return MainScreenSlices.fromStatic(
            navBackStack = navBackStack,
            homeState =
                HomeUiState(
                    isInitialLoading = false,
                    allEntries = fx.entries,
                    catalog = fx.catalog,
                    settings = fx.settings,
                ),
            inboxState = fx.toInboxUiState(),
            listsState =
                ListsUiState(
                    isInitialLoading = false,
                    catalog = fx.catalog,
                    readableEntryIds = fx.entryById.keys,
                    settings = fx.settings,
                ),
            diaryState =
                DiaryScreenUiState(
                    isInitialLoading = false,
                    catalog = fx.catalog,
                    readableEntryIds = fx.entryById.keys,
                    settings = fx.settings,
                ),
            queueState =
                QueueUiState(
                    isInitialLoading = false,
                    entryById = fx.entryById,
                    audioQueueEntryIds = fx.audioQueueIds,
                    catalog = fx.catalog,
                    settings = fx.settings,
                ),
            starredState = fx.toStarredUiState(),
            feedsState =
                FeedsUiState(
                    isInitialLoading = false,
                    feeds = fx.feeds,
                    tags = fx.tags,
                    settings = fx.settings,
                ),
            offlineState =
                OfflineUiState(
                    isInitialLoading = false,
                    offlineEntries = computeOfflineEntries(fx.entries),
                    entryById = fx.entryById,
                    settings = fx.settings,
                ),
            readerState = fx.toReaderUiState(selectedReaderEntryId, activeTab, isSearchOpen),
            searchState = fx.toSearchUiState(isSearchOpen, searchQuery, limitSearchResultsToFirst),
            settingsState = SettingsUiState(settings = fx.settings, feeds = fx.feeds),
        )
    }

    private fun buildAccessibilityFixture(
        themeMode: ThemeMode,
        includeCollectionDraw: Boolean,
    ): AccessibilityFixture {
        val entries = sampleAccessibilityEntries(includeCollectionDraw)
        return AccessibilityFixture(
            entries = entries,
            entryById = entries.associateBy { it.id },
            feeds = listOf(sampleActiveFeed(), sampleArchivedFeed()),
            tags = listOf(TagItem(id = "tag-1", name = "accessibility", unreadCount = 2)),
            catalog = sampleAccessibilityCatalog(includeCollectionDraw),
            settings = Settings(themeMode = themeMode),
            audioQueueIds = listOf(entries.last().id),
        )
    }

    private class AccessibilityFixture(
        val entries: List<InboxEntry>,
        val entryById: Map<String, InboxEntry>,
        val feeds: List<FeedItem>,
        val tags: List<TagItem>,
        val catalog: CatalogSnapshot,
        val settings: Settings,
        val audioQueueIds: List<String>,
    ) {
        fun toInboxUiState(): InboxUiState =
            InboxUiState(
                isInitialLoading = false,
                allEntries = entries,
                visibleEntries = entries,
                feeds = feeds,
                tags = tags,
                audioQueueEntryIds = audioQueueIds,
                settings = settings,
            )

        fun toStarredUiState(): StarredUiState =
            StarredUiState(
                isInitialLoading = false,
                starredEntries = computeStarredEntries(entries),
                entryById = entryById,
                audioQueueEntryIds = audioQueueIds,
                catalog = catalog,
                settings = settings,
            )

        fun toReaderUiState(
            selectedReaderEntryId: String?,
            activeTab: AppTab,
            isSearchOpen: Boolean,
        ): ReaderUiState =
            ReaderUiState(
                selectedReaderEntryId = selectedReaderEntryId,
                entryById = entryById,
                feeds = feeds,
                audioQueueEntryIds = audioQueueIds,
                activeTab = activeTab,
                isSearchOpen = isSearchOpen,
                settings = settings,
            )

        fun toSearchUiState(
            isSearchOpen: Boolean,
            searchQuery: String,
            limitSearchResultsToFirst: Boolean,
        ): SearchUiState =
            SearchUiState(
                isSearchOpen = isSearchOpen,
                searchQuery = searchQuery,
                searchResults = if (limitSearchResultsToFirst) entries.take(1) else entries,
                catalog = catalog,
                allEntries = entries,
                tags = tags,
                audioQueueEntryIds = audioQueueIds,
                settings = settings,
            )
    }

    private fun sampleAccessibilityEntries(includeCollectionDraw: Boolean): List<InboxEntry> {
        val article = sampleArticleEntry()
        val freshUnread =
            article.copy(
                id = "entry-a11y-fresh",
                title = "Fresh Inbox Essay on Layout Systems",
                readProgress = 0.0,
            )
        val archived = sampleArchivedEntry()
        val podcast = samplePodcastEntry()
        return if (includeCollectionDraw) {
            listOf(article, freshUnread, archived, podcast)
        } else {
            listOf(article, archived, podcast)
        }
    }

    private fun sampleAccessibilityCatalog(includeCollectionDraw: Boolean): CatalogSnapshot =
        if (includeCollectionDraw) {
            CatalogSnapshot(
                wantQueues = sampleHomeWantQueues(),
                wantToReadPreview = listOf(sampleHomeWantPreview()),
                wantToReadEntryIds = setOf("want-a11y-1"),
                wantEntryIds = setOf("want-a11y-1"),
                generators = listOf(sampleCollectionGenerator()),
            )
        } else {
            CatalogSnapshot()
        }

    private fun sampleCollectionGenerator(): CollectionGeneratorState =
        CollectionGeneratorState(
            collectionId = "col-1001-albums",
            collectionSlug = "1001_albums",
            collectionTitle = "1001 Albums",
            enabled = true,
            currentDraw =
                CollectionDrawSnapshot(
                    collectionId = "col-1001-albums",
                    collectionSlug = "1001_albums",
                    collectionTitle = "1001 Albums",
                    entryId = "album-a11y-1",
                    title = "Kind of Blue",
                    creator = "Miles Davis",
                    releaseDate = "1959",
                    tags = listOf("jazz", "modal jazz"),
                    drawNumber = 14,
                    totalCount = 1001,
                    remainingCount = 988,
                    wikipediaUrl = "https://en.wikipedia.org/wiki/Kind_of_Blue",
                ),
            consumedCount = 13,
            abandonedCount = 0,
            totalCount = 1001,
        )

    private fun sampleHomeWantQueues(): List<CatalogListSummary> =
        listOf(
            CatalogListSummary(
                collectionId = WANT_TO_READ_COLLECTION_ID,
                slug = "want:read",
                title = "Want to Read",
                isDynamic = false,
                role = CollectionRole.WANT,
                entryCount = 1,
                isPriorityScoped = true,
            ),
            CatalogListSummary(
                collectionId = "col-want-watch",
                slug = "want:watch",
                title = "Want to Watch",
                isDynamic = false,
                role = CollectionRole.WANT,
                entryCount = 2,
                isPriorityScoped = true,
            ),
        )

    private fun sampleHomeWantPreview(): RankedCatalogEntry =
        RankedCatalogEntry(
            entry =
                CatalogEntryItem(
                    id = "want-a11y-1",
                    kind = EntryKind.ARTICLE,
                    title = "Queued Systems Reading Note",
                    creators = emptyList(),
                    url = "https://example.com/queued-note",
                    publishedAt = null,
                    releaseYear = null,
                    summary = null,
                    thumbnailUrl = null,
                    identifiers = emptyList(),
                ),
            rank = 1,
            mean = 0.0,
            variance = 1.0,
            scoreOutOfTen = 5.0,
            tier = null,
        )

    private fun sampleArticleEntry(): InboxEntry =
        InboxEntry(
            id = SAMPLE_ARTICLE_ID,
            feedId = SAMPLE_FEED_ID,
            feedTitle = SAMPLE_FEED_TITLE,
            title = SAMPLE_ARTICLE_TITLE,
            url = "https://example.com/accessible-reading",
            author = "Ada Lovelace",
            summary = "Practical guidelines for color contrast, typography, and touch targets.",
            contentText = null,
            contentHtml =
                "<h2>Contrast Ratios</h2><p>Ensure readable foreground and background pairs.</p>",
            contentType = ContentType.ARTICLE,
            status = ItemStatus.UNREAD,
            isFavorite = true,
            isCachedOffline = true,
            publishedAt = "18m",
            createdAt = "2026-03-29T10:00:00Z",
            readProgress = 0.25,
            thumbnailMediaId = null,
            duration = null,
            tags = listOf("accessibility"),
        )

    private fun sampleArchivedEntry(): InboxEntry =
        InboxEntry(
            id = "entry-a11y-archived",
            feedId = SAMPLE_FEED_ID,
            feedTitle = SAMPLE_FEED_TITLE,
            title = "Archived Typography Notes",
            url = "https://example.com/archived-typography",
            author = "Robert Bringhurst",
            summary = "Archived items must still preserve readable WCAG AA contrast.",
            contentText = null,
            contentHtml = "<p>Archived items preserve contrast without low-alpha opacity.</p>",
            contentType = ContentType.ARTICLE,
            status = ItemStatus.ARCHIVED,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2d",
            createdAt = "2026-03-27T10:00:00Z",
            readProgress = 1.0,
            thumbnailMediaId = null,
            duration = null,
            tags = listOf("accessibility"),
        )

    private fun samplePodcastEntry(): InboxEntry =
        InboxEntry(
            id = "entry-a11y-podcast",
            feedId = "feed-a11y-podcast",
            feedTitle = "Design Systems Podcast",
            title = SAMPLE_PODCAST_TITLE,
            url = "https://example.com/podcast/inclusive-mobile",
            author = "Design Team",
            summary = "Discussing TalkBack navigation and minimum touch target ergonomics.",
            contentText = null,
            contentHtml = "<p>Episode show notes.</p>",
            contentType = ContentType.AUDIO,
            status = ItemStatus.UNREAD,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "1h",
            createdAt = "2026-03-29T09:00:00Z",
            readProgress = 0.15,
            thumbnailMediaId = null,
            duration = "30:00",
            tags = emptyList(),
        )

    private fun sampleActiveFeed(): FeedItem =
        FeedItem(
            id = SAMPLE_FEED_ID,
            title = SAMPLE_FEED_TITLE,
            url = "https://example.com/rss.xml",
            siteUrl = "https://example.com",
            feedType = FeedType.RSS,
            unreadCount = 4,
            isActive = true,
        )

    private fun sampleArchivedFeed(): FeedItem =
        FeedItem(
            id = "feed-a11y-archived",
            title = "Paused Design Digest",
            url = "https://paused.example.com/rss.xml",
            siteUrl = "https://paused.example.com",
            feedType = FeedType.RSS,
            unreadCount = 0,
            isActive = false,
        )

    companion object {
        private const val SAMPLE_FEED_ID = "feed-a11y-1"
        private const val SAMPLE_FEED_TITLE = "Editorial Weekly"
        private const val SAMPLE_ARTICLE_ID = "entry-a11y-1"
        private const val SAMPLE_ARTICLE_TITLE = "Designing Accessible Reading Interfaces"
        private const val SAMPLE_PODCAST_TITLE = "Inclusive Mobile Ergonomics"
    }
}
