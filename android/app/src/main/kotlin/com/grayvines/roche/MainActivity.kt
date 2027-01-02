package com.grayvines.roche

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.grayvines.roche.core.copyStreamBounded
import com.grayvines.roche.core.isLocalDocumentUrl
import com.grayvines.roche.core.isLocalEpubUrl
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.DocumentImportOutcome
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.feeds.MAX_ANTENNAPOD_DB_BYTES
import com.grayvines.roche.data.feeds.MIME_TYPE_EPUB
import com.grayvines.roche.data.feeds.MIME_TYPE_PDF
import com.grayvines.roche.data.sync.PeerSyncScheduler
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.HeadlineFont
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ThemeMode
import com.grayvines.roche.platform.InitialAlbumLaunchPlan
import com.grayvines.roche.platform.launchAlbumSearchOrFallback
import com.grayvines.roche.platform.launchMusicTrack
import com.grayvines.roche.platform.launchStreamingResolution
import com.grayvines.roche.platform.resolveEnrichedAlbumLaunch
import com.grayvines.roche.platform.resolveInitialAlbumLaunchPlan
import com.grayvines.roche.playback.PodcastPlaybackService
import com.grayvines.roche.ui.boards.LocalBoardPreviewRepository
import com.grayvines.roche.ui.catalog.MusicLaunchEffect
import com.grayvines.roche.ui.components.LocalDeArrowRepository
import com.grayvines.roche.ui.components.LocalRocheImageEngine
import com.grayvines.roche.ui.player.VideoLaunchEffect
import com.grayvines.roche.ui.reader.LocalArticleBlockCache
import com.grayvines.roche.ui.reader.LocalEpubDocumentStore
import com.grayvines.roche.ui.reader.LocalOfflineCacheDir
import com.grayvines.roche.ui.reader.LocalPdfDocumentStore
import com.grayvines.roche.ui.reader.LocalReaderLinkLookup
import com.grayvines.roche.ui.reader.ReaderLinkLookup
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainScreen
import com.grayvines.roche.ui.shell.MainScreenSlices
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.ShellUiState
import com.grayvines.roche.ui.theme.RocheTheme
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels {
        val graph = (application as RocheApp).graph
        MainViewModel.factory(
            repository = graph.repository,
            settings = graph.settings,
            sharedPlayerController = graph.playerController,
            sharedPlaybackOrchestrator = graph.playbackOrchestrator,
            sharedCastSessionManager = graph.castSessionManager,
            sharedSmartTubeController = graph.smartTubeController,
        )
    }

    private val importDocumentLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) {
                importDocumentFromUri(uri)
            }
        }

    private val importOpmlLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) {
                importOpmlFromUri(uri)
            }
        }

    private val exportOpmlLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/x-opml")) { uri: Uri?
            ->
            if (uri != null) {
                exportOpmlToUri(uri)
            }
        }

    private val importAntennaPodLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) {
                stageAntennaPodBackupFromUri(uri)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) {
            handleIncomingShareIntent(intent)
            viewModel.triggerStartupSyncIfConfigured()
        }
        val appGraph = (application as RocheApp).graph

        setContent {
            val initialRootConfig =
                remember(viewModel) { viewModel.shellState.value.toRootShellConfig() }
            val rootConfigFlow =
                remember(viewModel) {
                    viewModel.shellState.map { it.toRootShellConfig() }.distinctUntilChanged()
                }
            val rootConfig by
                rootConfigFlow.collectAsStateWithLifecycle(initialValue = initialRootConfig)
            MainActivityLaunchEffects(
                viewModel = viewModel,
                rootConfig = rootConfig,
                onHandleMusicLaunch = ::handleMusicLaunchEffect,
                onOpenExternalUrl = ::openUrlInBrowser,
                onScheduleSync = { PeerSyncScheduler.schedulePeriodicSync(this@MainActivity) },
                documentImportOutcomes = appGraph.documentImportOutcomes,
                onDocumentImportOutcome = ::handleDocumentImportOutcome,
            )
            ProvideAppGraphLocals(appGraph = appGraph) {
                RocheTheme(
                    themeMode = rootConfig.themeMode,
                    headlineFont = rootConfig.headlineFont,
                    readerFontScale = rootConfig.readerFontScale,
                ) {
                    MainScreenContentHost(
                        viewModel = viewModel,
                        onShareEntry = { entry -> shareTextLink(entry.title, entry.url) },
                        onShareLink = ::shareTextLink,
                        onOpenExternalUrl = ::openUrlInBrowser,
                        onImportDocument = {
                            importDocumentLauncher.launch(DOCUMENT_IMPORT_MIME_TYPES)
                        },
                        onImportOpml = { importOpmlLauncher.launch(OPML_MIME_TYPES) },
                        onExportOpml = { exportOpmlLauncher.launch("roche-feeds.opml") },
                        onImportAntennaPod = {
                            importAntennaPodLauncher.launch(ANTENNAPOD_DB_MIME_TYPES)
                        },
                    )
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        (application as RocheApp).graph.smartTubeController.setAppForeground(true)
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            val graph = (application as RocheApp).graph
            graph.smartTubeController.setAppForeground(false)
            graph.persistPlaybackSessionIfInitialized()
            viewModel.cancelPendingMusicLaunch()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingShareIntent(intent)
    }

    internal suspend fun handleMusicLaunchEffect(effect: MusicLaunchEffect) {
        when (effect) {
            is MusicLaunchEffect.ProbeOrLaunchMusicAlbum -> probeOrLaunchMusicAlbum(effect.draw)
            is MusicLaunchEffect.LaunchEnrichedMusicAlbum -> launchResolvedAlbumDraw(effect.draw)
            is MusicLaunchEffect.LaunchMusicTrack ->
                launchMusicTrack(this@MainActivity, effect.track, ::openUrlInBrowser)
            is MusicLaunchEffect.OpenExternalUrl -> openUrlInBrowser(effect.url)
        }
    }

    private suspend fun probeOrLaunchMusicAlbum(draw: CollectionDrawSnapshot) {
        when (val plan = resolveInitialAlbumLaunchPlan(this@MainActivity, draw)) {
            is InitialAlbumLaunchPlan.LaunchDirect ->
                launchStreamingResolution(this@MainActivity, draw, plan.resolution)
            InitialAlbumLaunchPlan.FallbackSearchOrBrowser ->
                launchAlbumSearchOrFallback(this@MainActivity, draw, ::openUrlInBrowser)
            InitialAlbumLaunchPlan.NeedsEnrichment ->
                viewModel.dispatch(MainAction.EnrichAndLaunchMusicDraw(draw))
        }
    }

    private suspend fun launchResolvedAlbumDraw(draw: CollectionDrawSnapshot) {
        val resolution = resolveEnrichedAlbumLaunch(this@MainActivity, draw)
        if (!launchStreamingResolution(this@MainActivity, draw, resolution)) {
            launchAlbumSearchOrFallback(this@MainActivity, draw, ::openUrlInBrowser)
        }
    }

    private fun handleIncomingShareIntent(intent: Intent?) {
        val currentIntent = intent ?: return
        if (
            currentIntent.action == PodcastPlaybackService.ACTION_OPEN_PLAYER ||
                currentIntent.getBooleanExtra(
                    PodcastPlaybackService.EXTRA_OPEN_FULLSCREEN_PLAYER,
                    false,
                )
        ) {
            currentIntent.removeExtra(PodcastPlaybackService.EXTRA_OPEN_FULLSCREEN_PLAYER)
            currentIntent.action = Intent.ACTION_MAIN
            viewModel.dispatch(MainAction.OpenFullscreenPlayer)
        }
        val openReaderNonce = consumeOpenReaderNonceExtra(currentIntent)
        val pendingReaderOpen =
            (application as RocheApp).graph.consumePendingReaderOpen(openReaderNonce)
        val openFeedCommand = consumeOpenFeedIntentExtra(currentIntent)
        val openFeedsTabMsg = consumeOpenFeedsTabStatusExtra(currentIntent)
        when {
            pendingReaderOpen != null -> {
                viewModel.dispatch(MainAction.OpenReader(pendingReaderOpen.entryId))
                pendingReaderOpen.statusMessage?.let(viewModel::showStatusMessage)
            }
            openFeedCommand != null -> {
                viewModel.dispatch(MainAction.FilterByFeed(openFeedCommand.feedId))
                openFeedCommand.statusMessage?.let(viewModel::showStatusMessage)
            }
            openFeedsTabMsg != null -> {
                viewModel.dispatch(MainAction.SelectTab(AppTab.FEEDS))
                viewModel.showStatusMessage(openFeedsTabMsg)
            }
            else -> {
                consumeSharePrefillAction(currentIntent)?.let(viewModel::dispatch)
            }
        }
    }

    private fun consumeSharePrefillAction(currentIntent: Intent): MainAction.OpenAddSheet? {
        val prefillUrl = currentIntent.getStringExtra(EXTRA_SHARE_PREFILL_URL)?.trim().orEmpty()
        if (prefillUrl.isEmpty()) return null
        val prefillTitle = currentIntent.getStringExtra(EXTRA_SHARE_PREFILL_TITLE)?.trim().orEmpty()
        val errorMsg = currentIntent.getStringExtra(EXTRA_SHARE_ERROR_MESSAGE)?.trim().orEmpty()
        val preferFeed = currentIntent.getBooleanExtra(EXTRA_SHARE_PREFILL_IS_FEED, false)
        val hintedFeedType =
            currentIntent
                .getStringExtra(EXTRA_SHARE_PREFILL_HINTED_FEED_TYPE)
                ?.trim()
                ?.takeIf { it.equals(FeedType.PODCAST.wireValue, ignoreCase = true) }
                ?.let { FeedType.PODCAST }
        currentIntent.removeExtra(EXTRA_SHARE_PREFILL_URL)
        currentIntent.removeExtra(EXTRA_SHARE_PREFILL_TITLE)
        currentIntent.removeExtra(EXTRA_SHARE_ERROR_MESSAGE)
        currentIntent.removeExtra(EXTRA_SHARE_PREFILL_IS_FEED)
        currentIntent.removeExtra(EXTRA_SHARE_PREFILL_HINTED_FEED_TYPE)
        return MainAction.OpenAddSheet(
            prefilledUrl = prefillUrl,
            prefilledTitle = prefillTitle,
            preferSubscribeFeed = preferFeed,
            hintedFeedType = hintedFeedType,
            initialErrorMessage = errorMsg.ifEmpty { null },
        )
    }

    private fun shareTextLink(title: String, url: String) {
        val cleanUrl = url.trim()
        when {
            cleanUrl.isEmpty() -> {
                viewModel.showStatusMessage("No public web URL to share")
            }
            isLocalDocumentUrl(cleanUrl) -> {
                val label = if (isLocalEpubUrl(cleanUrl)) "Local EPUB" else "Local PDF"
                viewModel.showStatusMessage("$label has no public web URL to share")
            }
            else -> {
                runCatchingIgnoring {
                    val cleanTitle = stripInlineMathDelimiters(title)
                    val sendIntent =
                        Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, cleanTitle)
                            putExtra(Intent.EXTRA_TEXT, cleanUrl)
                        }
                    startActivity(Intent.createChooser(sendIntent, cleanTitle))
                }
            }
        }
    }

    private fun openUrlInBrowser(url: String) {
        runCatchingIgnoring {
            val uri = url.trim().toUri()
            if (uri.scheme?.lowercase() in ALLOWED_EXTERNAL_SCHEMES) {
                startActivity(Intent(Intent.ACTION_VIEW, uri))
            }
        }
    }

    private fun importDocumentFromUri(uri: Uri) {
        if (!isAllowedLocalDocumentUri(applicationContext, uri)) {
            viewModel.showStatusMessage("Could not open selected document")
            return
        }
        viewModel.showStatusMessage("Importing document…")
        (application as RocheApp).graph.launchDocumentImport(uri)
    }

    private fun handleDocumentImportOutcome(outcome: DocumentImportOutcome) {
        when (outcome) {
            is DocumentImportOutcome.Imported -> {
                viewModel.dispatch(MainAction.OpenReader(outcome.entryId))
                viewModel.showStatusMessage(formatDocumentImportStatusMessage(outcome))
            }
            is DocumentImportOutcome.Failed -> {
                viewModel.showStatusMessage(outcome.message)
            }
        }
    }

    private fun importOpmlFromUri(uri: Uri) {
        lifecycleScope.launch {
            val xmlResult =
                withContext(Dispatchers.IO) {
                    runCatching {
                        contentResolver.openInputStream(uri)?.let { stream ->
                            readBoundedOpmlText(stream).getOrThrow()
                        } ?: throw IllegalStateException("Could not read OPML file")
                    }
                }
            xmlResult
                .onSuccess { xml -> viewModel.dispatch(MainAction.ImportOpml(xml)) }
                .onFailure { err ->
                    viewModel.showStatusMessage(
                        err.message?.takeIf { it.isNotBlank() } ?: "Could not read OPML file"
                    )
                }
        }
    }

    private fun exportOpmlToUri(uri: Uri) {
        lifecycleScope.launch {
            viewModel
                .exportOpmlXml()
                .onSuccess { xml ->
                    val written =
                        withContext(Dispatchers.IO) {
                            runCatching {
                                    contentResolver.openOutputStream(uri)?.use { stream ->
                                        stream.write(xml.toByteArray(Charsets.UTF_8))
                                    } != null
                                }
                                .getOrDefault(false)
                        }
                    val msg =
                        if (written) "Exported OPML subscriptions" else "Failed to write OPML file"
                    viewModel.showStatusMessage(msg)
                }
                .onFailure { err ->
                    viewModel.showStatusMessage("Export failed (${err.message ?: "error"})")
                }
        }
    }

    private fun stageAntennaPodBackupFromUri(uri: Uri) {
        lifecycleScope.launch {
            val staged =
                withContext(Dispatchers.IO) {
                    val name = queryDocumentDisplayName(uri) ?: "AntennaPod backup"
                    val result = copyUriToBoundedTempDb(uri)?.map { file -> file to name }
                    if (!isActive && result?.isSuccess == true) {
                        runCatchingIgnoring { result.getOrNull()?.first?.delete() }
                    }
                    result
                }
            when {
                staged == null -> {
                    viewModel.showStatusMessage("Could not read AntennaPod backup")
                }
                staged.isFailure -> {
                    viewModel.showStatusMessage(
                        staged.exceptionOrNull()?.message ?: "Could not read AntennaPod backup"
                    )
                }
                else -> {
                    val (file, name) = staged.getOrThrow()
                    viewModel.dispatch(MainAction.PreviewAntennaPodImport(file, name))
                }
            }
        }
    }

    private fun queryDocumentDisplayName(uri: Uri): String? {
        val queried = runCatching {
            contentResolver
                .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        cursor.getString(0)?.takeIf { it.isNotBlank() }
                    } else {
                        null
                    }
                }
        }
            .getOrNull()
        val fallback = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
        return queried ?: fallback
    }

    private fun copyUriToBoundedTempDb(uri: Uri): Result<File>? {
        val stream = runCatching { contentResolver.openInputStream(uri) }.getOrNull() ?: return null
        return stream.use { input ->
            val dir = File(cacheDir, ANTENNAPOD_STAGING_DIR).apply { mkdirs() }
            sweepStaleAntennaPodTempFiles(dir)
            val dest = File.createTempFile("antennapod-", ".db", dir)
            copyBoundedStreamToFile(input, dest, MAX_ANTENNAPOD_DB_BYTES)
        }
    }

    companion object {
        internal const val EXTRA_OPEN_FEED_ID = "com.grayvines.roche.EXTRA_OPEN_FEED_ID"
        internal const val EXTRA_OPEN_FEED_STATUS_MESSAGE =
            "com.grayvines.roche.EXTRA_OPEN_FEED_STATUS_MESSAGE"
        internal const val EXTRA_OPEN_FEEDS_STATUS_MESSAGE =
            "com.grayvines.roche.EXTRA_OPEN_FEEDS_STATUS_MESSAGE"
        internal const val EXTRA_SHARE_PREFILL_URL = "com.grayvines.roche.EXTRA_SHARE_PREFILL_URL"
        internal const val EXTRA_SHARE_PREFILL_TITLE =
            "com.grayvines.roche.EXTRA_SHARE_PREFILL_TITLE"
        internal const val EXTRA_SHARE_ERROR_MESSAGE =
            "com.grayvines.roche.EXTRA_SHARE_ERROR_MESSAGE"
        internal const val EXTRA_SHARE_PREFILL_IS_FEED =
            "com.grayvines.roche.EXTRA_SHARE_PREFILL_IS_FEED"
        internal const val EXTRA_SHARE_PREFILL_HINTED_FEED_TYPE =
            "com.grayvines.roche.EXTRA_SHARE_PREFILL_HINTED_FEED_TYPE"
        private const val ANTENNAPOD_STAGING_DIR = "antennapod-import"
        private const val MIME_TYPE_OCTET_STREAM = "application/octet-stream"
        private val ALLOWED_EXTERNAL_SCHEMES = setOf("http", "https", "mailto")
        private val DOCUMENT_IMPORT_MIME_TYPES =
            arrayOf(MIME_TYPE_EPUB, MIME_TYPE_PDF, MIME_TYPE_OCTET_STREAM)
        private val OPML_MIME_TYPES = arrayOf("text/xml", "application/xml", "text/x-opml", "*/*")
        private val ANTENNAPOD_DB_MIME_TYPES =
            arrayOf(
                MIME_TYPE_OCTET_STREAM,
                "application/x-sqlite3",
                "application/vnd.sqlite3",
                "*/*",
            )
    }
}

private const val BYTES_PER_MIB = 1024L * 1024L
private const val STALE_TEMP_MAX_AGE_MS = 60L * 60L * 1_000L

internal data class OpenFeedIntentCommand(
    val feedId: String,
    val statusMessage: String?,
)

internal fun consumeOpenReaderNonceExtras(
    readExtra: (String) -> String?,
    removeExtra: (String) -> Unit,
): String? {
    val rawNonce = readExtra(EXTRA_OPEN_READER_NONCE) ?: return null
    removeExtra(EXTRA_OPEN_READER_NONCE)
    return rawNonce.trim().takeIf { it.isNotEmpty() }
}

internal fun consumeOpenReaderNonceExtra(intent: Intent?): String? {
    val current = intent ?: return null
    return consumeOpenReaderNonceExtras(
        readExtra = current::getStringExtra,
        removeExtra = current::removeExtra,
    )
}

internal fun consumeOpenFeedIntentExtras(
    readExtra: (String) -> String?,
    removeExtra: (String) -> Unit,
): OpenFeedIntentCommand? {
    val feedId = readExtra(MainActivity.EXTRA_OPEN_FEED_ID)?.trim().orEmpty()
    if (feedId.isEmpty()) return null
    val statusMessage =
        readExtra(MainActivity.EXTRA_OPEN_FEED_STATUS_MESSAGE)?.trim()?.takeIf { it.isNotEmpty() }
    removeExtra(MainActivity.EXTRA_OPEN_FEED_ID)
    removeExtra(MainActivity.EXTRA_OPEN_FEED_STATUS_MESSAGE)
    return OpenFeedIntentCommand(feedId = feedId, statusMessage = statusMessage)
}

internal fun consumeOpenFeedIntentExtra(intent: Intent?): OpenFeedIntentCommand? {
    val current = intent ?: return null
    return consumeOpenFeedIntentExtras(
        readExtra = current::getStringExtra,
        removeExtra = current::removeExtra,
    )
}

internal fun consumeOpenFeedsTabStatusExtras(
    readExtra: (String) -> String?,
    removeExtra: (String) -> Unit,
): String? {
    val msg =
        readExtra(MainActivity.EXTRA_OPEN_FEEDS_STATUS_MESSAGE)?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
    removeExtra(MainActivity.EXTRA_OPEN_FEEDS_STATUS_MESSAGE)
    return msg
}

internal fun consumeOpenFeedsTabStatusExtra(intent: Intent?): String? {
    val current = intent ?: return null
    return consumeOpenFeedsTabStatusExtras(
        readExtra = current::getStringExtra,
        removeExtra = current::removeExtra,
    )
}

internal fun sweepStaleAntennaPodTempFiles(dir: File) {
    val cutoff = System.currentTimeMillis() - STALE_TEMP_MAX_AGE_MS
    dir.listFiles()?.forEach { file ->
        if (file.isFile && file.name.startsWith("antennapod-") && file.lastModified() < cutoff) {
            runCatchingIgnoring { file.delete() }
        }
    }
}

internal fun copyBoundedStreamToFile(
    input: InputStream,
    dest: File,
    maxBytes: Long,
): Result<File> = runCatching {
    val total =
        dest.outputStream().use { output ->
            copyStreamBounded(input, output, maxBytes)
                ?: run {
                    val maxMib = maxBytes / BYTES_PER_MIB
                    throw IllegalArgumentException("Backup file exceeds the $maxMib MiB size limit")
                }
        }
    require(total > 0L) { "Backup file is empty" }
    dest
}
    .onFailure { runCatchingIgnoring { dest.delete() } }

internal data class RootShellConfig(
    val isInitialLoading: Boolean,
    val themeMode: ThemeMode,
    val headlineFont: HeadlineFont,
    val readerFontScale: Float,
)

internal fun ShellUiState.toRootShellConfig(): RootShellConfig =
    RootShellConfig(
        isInitialLoading = isInitialLoading,
        themeMode = themeMode,
        headlineFont = headlineFont,
        readerFontScale = readerFontScale,
    )

@Composable
internal fun MainActivityLaunchEffects(
    viewModel: MainViewModel,
    rootConfig: RootShellConfig,
    onHandleMusicLaunch: suspend (MusicLaunchEffect) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onScheduleSync: () -> Unit,
    documentImportOutcomes: Flow<DocumentImportOutcome>? = null,
    onDocumentImportOutcome: (DocumentImportOutcome) -> Unit = {},
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(viewModel, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            viewModel.musicLaunchEffects.collectLatest(onHandleMusicLaunch)
        }
    }
    LaunchedEffect(viewModel, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            viewModel.videoLaunchEffects.collectLatest { effect ->
                when (effect) {
                    is VideoLaunchEffect.OpenExternalUrl -> onOpenExternalUrl(effect.url)
                }
            }
        }
    }
    LaunchedEffect(documentImportOutcomes, lifecycleOwner) {
        if (documentImportOutcomes != null) {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                documentImportOutcomes.collect(onDocumentImportOutcome)
            }
        }
    }
    LaunchedEffect(rootConfig.isInitialLoading) {
        if (!rootConfig.isInitialLoading) {
            onScheduleSync()
        }
    }
}

@Composable
internal fun ProvideAppGraphLocals(
    appGraph: AppGraph,
    content: @Composable () -> Unit,
) {
    val readerLinkLookup =
        remember(appGraph) {
            ReaderLinkLookup { url -> appGraph.repository.feeds.lookupUrlInLibrary(url) }
        }
    CompositionLocalProvider(
        LocalRocheImageEngine provides appGraph.imageEngine,
        LocalOfflineCacheDir provides appGraph.offlineCacheDir,
        LocalPdfDocumentStore provides appGraph.pdfDocumentStore,
        LocalEpubDocumentStore provides appGraph.epubDocumentStore,
        LocalArticleBlockCache provides appGraph.articleBlockCache,
        LocalDeArrowRepository provides appGraph.deArrowRepository,
        LocalBoardPreviewRepository provides appGraph.boardPreviewRepository,
        LocalReaderLinkLookup provides readerLinkLookup,
        content = content,
    )
}

@Composable
internal fun MainScreenContentHost(
    viewModel: MainViewModel,
    onShareEntry: (InboxEntry) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onImportDocument: () -> Unit = {},
    onImportOpml: () -> Unit,
    onExportOpml: () -> Unit,
    onImportAntennaPod: () -> Unit = {},
) {
    val slices = remember(viewModel) { MainScreenSlices.fromViewModel(viewModel) }
    MainScreen(
        slices = slices,
        onRankAction = viewModel::dispatchRank,
        playerStateFlow = viewModel.playerState,
        castStateFlow = viewModel.castState,
        smartTubeStateFlow = viewModel.smartTubeState,
        onAction = viewModel::dispatch,
        onShareEntry = onShareEntry,
        onShareLink = onShareLink,
        onOpenExternalUrl = onOpenExternalUrl,
        onImportDocument = onImportDocument,
        onImportOpml = onImportOpml,
        onExportOpml = onExportOpml,
        onImportAntennaPod = onImportAntennaPod,
        onRevealSavedBearerToken = viewModel::readSavedBearerToken,
    )
}
