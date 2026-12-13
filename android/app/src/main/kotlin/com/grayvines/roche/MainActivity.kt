package com.grayvines.roche

import android.content.Intent
import android.net.Uri
import android.os.Bundle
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
import com.grayvines.roche.core.isLocalPdfUrl
import com.grayvines.roche.core.readBoundedText
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.sync.PeerSyncScheduler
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
import com.grayvines.roche.ui.catalog.MusicLaunchEffect
import com.grayvines.roche.ui.components.LocalThumbnailLoader
import com.grayvines.roche.ui.reader.LocalArticleBlockCache
import com.grayvines.roche.ui.reader.LocalOfflineCacheDir
import com.grayvines.roche.ui.reader.LocalPdfDocumentStore
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainScreen
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.ShellUiState
import com.grayvines.roche.ui.shell.VideoLaunchEffect
import com.grayvines.roche.ui.theme.RocheTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels {
        val graph = (application as RocheApp).graph
        MainViewModel.Factory(
            repository = graph.repository,
            settings = graph.settings,
            sharedPlayerController = graph.playerController,
            sharedPlaybackOrchestrator = graph.playbackOrchestrator,
            sharedCastSessionManager = graph.castSessionManager,
            sharedSmartTubeController = graph.smartTubeController,
        )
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) {
            handleIncomingShareIntent(intent)
            viewModel.triggerStartupSyncIfConfigured()
        }
        val appGraph = (application as RocheApp).graph
        val thumbnailLoader = appGraph.thumbnailLoader
        val offlineCacheDir = appGraph.offlineCacheDir
        val pdfDocumentStore = appGraph.pdfDocumentStore
        val articleBlockCache = appGraph.articleBlockCache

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
                onScheduleSync = { serverUrl ->
                    PeerSyncScheduler.schedulePeriodicSync(
                        context = this@MainActivity,
                        serverUrl = serverUrl,
                    )
                },
            )
            CompositionLocalProvider(
                LocalThumbnailLoader provides thumbnailLoader,
                LocalOfflineCacheDir provides offlineCacheDir,
                LocalPdfDocumentStore provides pdfDocumentStore,
                LocalArticleBlockCache provides articleBlockCache,
            ) {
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
                        onImportOpml = { importOpmlLauncher.launch(OPML_MIME_TYPES) },
                        onExportOpml = { exportOpmlLauncher.launch("roche-feeds.opml") },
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
            (application as RocheApp).graph.smartTubeController.setAppForeground(false)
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
        val prefillUrl = currentIntent.getStringExtra(EXTRA_SHARE_PREFILL_URL)?.trim().orEmpty()
        if (prefillUrl.isNotEmpty()) {
            val prefillTitle =
                currentIntent.getStringExtra(EXTRA_SHARE_PREFILL_TITLE)?.trim().orEmpty()
            val errorMsg = currentIntent.getStringExtra(EXTRA_SHARE_ERROR_MESSAGE)?.trim().orEmpty()
            val preferFeed = currentIntent.getBooleanExtra(EXTRA_SHARE_PREFILL_IS_FEED, false)
            currentIntent.removeExtra(EXTRA_SHARE_PREFILL_URL)
            currentIntent.removeExtra(EXTRA_SHARE_PREFILL_TITLE)
            currentIntent.removeExtra(EXTRA_SHARE_ERROR_MESSAGE)
            currentIntent.removeExtra(EXTRA_SHARE_PREFILL_IS_FEED)
            viewModel.dispatch(
                MainAction.OpenAddSheet(
                    prefilledUrl = prefillUrl,
                    prefilledTitle = prefillTitle,
                    preferSubscribeFeed = preferFeed,
                )
            )
            if (errorMsg.isNotEmpty()) {
                viewModel.showStatusMessage(errorMsg)
            }
        }
    }

    private fun shareTextLink(title: String, url: String) {
        if (isLocalPdfUrl(url)) {
            viewModel.showStatusMessage("Local PDF has no public web URL to share")
            return
        }
        runCatchingIgnoring {
            val sendIntent =
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, title)
                    putExtra(Intent.EXTRA_TEXT, url)
                }
            startActivity(Intent.createChooser(sendIntent, title))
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

    private fun importOpmlFromUri(uri: Uri) {
        lifecycleScope.launch {
            val xml =
                withContext(Dispatchers.IO) {
                    runCatching {
                        contentResolver.openInputStream(uri)?.let { stream ->
                            readBoundedText(stream)
                        }
                    }
                        .getOrNull()
                }
            if (xml.isNullOrBlank()) {
                viewModel.showStatusMessage("Could not read OPML file")
            } else {
                viewModel.dispatch(MainAction.ImportOpml(xml))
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

    companion object {
        internal const val EXTRA_SHARE_PREFILL_URL = "com.grayvines.roche.EXTRA_SHARE_PREFILL_URL"
        internal const val EXTRA_SHARE_PREFILL_TITLE =
            "com.grayvines.roche.EXTRA_SHARE_PREFILL_TITLE"
        internal const val EXTRA_SHARE_ERROR_MESSAGE =
            "com.grayvines.roche.EXTRA_SHARE_ERROR_MESSAGE"
        internal const val EXTRA_SHARE_PREFILL_IS_FEED =
            "com.grayvines.roche.EXTRA_SHARE_PREFILL_IS_FEED"
        private val ALLOWED_EXTERNAL_SCHEMES = setOf("http", "https", "mailto")
        private val OPML_MIME_TYPES = arrayOf("text/xml", "application/xml", "text/x-opml", "*/*")
    }
}

internal data class RootShellConfig(
    val isInitialLoading: Boolean,
    val serverUrl: String,
    val themeMode: ThemeMode,
    val headlineFont: HeadlineFont,
    val readerFontScale: Float,
)

internal fun ShellUiState.toRootShellConfig(): RootShellConfig =
    RootShellConfig(
        isInitialLoading = isInitialLoading,
        serverUrl = serverUrl,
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
    onScheduleSync: (String) -> Unit,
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
    LaunchedEffect(rootConfig.isInitialLoading, rootConfig.serverUrl) {
        if (!rootConfig.isInitialLoading) {
            onScheduleSync(rootConfig.serverUrl)
        }
    }
}

@Composable
internal fun MainScreenContentHost(
    viewModel: MainViewModel,
    onShareEntry: (InboxEntry) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onImportOpml: () -> Unit,
    onExportOpml: () -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    MainScreen(
        state = state,
        navBackStack = state.navBackStack,
        playerStateFlow = viewModel.playerState,
        castStateFlow = viewModel.castState,
        smartTubeStateFlow = viewModel.smartTubeState,
        onAction = viewModel::dispatch,
        onShareEntry = onShareEntry,
        onShareLink = onShareLink,
        onOpenExternalUrl = onOpenExternalUrl,
        onImportOpml = onImportOpml,
        onExportOpml = onExportOpml,
        onRevealSavedBearerToken = viewModel::readSavedBearerToken,
    )
}
