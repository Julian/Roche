package com.grayvines.roche

import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import com.grayvines.roche.core.PDF_MAGIC_BYTES
import com.grayvines.roche.core.WANT_TO_READ_TITLE
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.hasPdfMagicHeader
import com.grayvines.roche.core.isLocalDocumentUrl
import com.grayvines.roche.core.isPlaceholderFeedTitle
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.CatalogShareSaveOutcome
import com.grayvines.roche.data.formatFeedSubscribeSuccessMessage
import com.grayvines.roche.data.saveCatalogShareRequest
import com.grayvines.roche.data.sync.PeerSyncScheduler
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.HeadlineFont
import com.grayvines.roche.model.ThemeMode
import com.grayvines.roche.ui.components.RocheAlertDialog
import com.grayvines.roche.ui.share.ShareCatalogQueueSheet
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheTheme
import java.io.InputStream
import java.io.PushbackInputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class ShareTarget {
    WANT_TO_READ,
    CATALOG_QUEUE,
    SUBSCRIBE_FEED,
    IMPORT_OPML,
    IMPORT_DOCUMENT,
}

internal fun resolveShareTarget(action: String?, componentClass: String): ShareTarget =
    when {
        componentClass.endsWith(
            ShareReceiveActivity.VIEW_IMPORT_DOCUMENT_ALIAS_SUFFIX,
            ignoreCase = true,
        ) -> ShareTarget.IMPORT_DOCUMENT
        componentClass.endsWith(
            ShareReceiveActivity.VIEW_IMPORT_OPML_ALIAS_SUFFIX,
            ignoreCase = true,
        ) -> ShareTarget.IMPORT_OPML
        action == Intent.ACTION_VIEW -> ShareTarget.SUBSCRIBE_FEED
        componentClass.endsWith(
            ShareReceiveActivity.CATALOG_QUEUE_ALIAS_SUFFIX,
            ignoreCase = true,
        ) -> ShareTarget.CATALOG_QUEUE
        componentClass.endsWith(
            ShareReceiveActivity.SUBSCRIBE_FEED_ALIAS_SUFFIX,
            ignoreCase = true,
        ) ||
            componentClass.endsWith(
                ShareReceiveActivity.VIEW_SUBSCRIBE_FEED_ALIAS_SUFFIX,
                ignoreCase = true,
            ) -> ShareTarget.SUBSCRIBE_FEED
        else -> ShareTarget.WANT_TO_READ
    }

internal fun resolveMissingSharePayloadMessage(
    action: String?,
    dataUri: String?,
    isSubscribeFeedTarget: Boolean,
): String =
    when {
        action == Intent.ACTION_VIEW || isSubscribeFeedTarget && !dataUri.isNullOrBlank() ->
            "Invalid or unsupported feed URL"
        isSubscribeFeedTarget -> "No valid public feed URL found"
        else -> "No shareable URL, EPUB, or PDF found"
    }

internal data class ShareCatalogSheetUiState(
    val isBusy: Boolean = false,
    val errorMessage: String? = null,
    val isFinished: Boolean = false,
)

internal class ShareCatalogActivityViewModel : ViewModel() {
    private val mutableUiState = MutableStateFlow(ShareCatalogSheetUiState())
    val uiState: StateFlow<ShareCatalogSheetUiState> = mutableUiState.asStateFlow()

    fun clearError() {
        mutableUiState.value = mutableUiState.value.copy(errorMessage = null)
    }

    fun submit(
        appContext: Context,
        graph: AppGraph,
        submission: ShareCatalogSubmission,
    ) {
        val current = mutableUiState.value
        if (current.isBusy || current.isFinished) return
        mutableUiState.value = current.copy(isBusy = true, errorMessage = null)
        graph.appScope.launch(Dispatchers.IO) {
            val result = executeCatalogQueueShareSave(appContext, graph, submission)
            withContext(Dispatchers.Main) {
                result
                    .onSuccess {
                        mutableUiState.value =
                            ShareCatalogSheetUiState(isBusy = false, isFinished = true)
                    }
                    .onFailure { err ->
                        mutableUiState.value =
                            ShareCatalogSheetUiState(
                                isBusy = false,
                                errorMessage = err.message ?: "Could not save shared entry",
                            )
                    }
            }
        }
    }
}

internal sealed interface ShareConfirmOutcome {
    data object Finished : ShareConfirmOutcome

    data class OpenFeed(
        val feedId: String,
        val statusMessage: String,
    ) : ShareConfirmOutcome

    data class OpenFeedsTab(val statusMessage: String) : ShareConfirmOutcome

    data class OpenReader(
        val entryId: String,
        val statusMessage: String,
    ) : ShareConfirmOutcome

    data class OpenRecovery(
        val payload: SharedContentPayload,
        val errorMessage: String,
        val preferSubscribeFeed: Boolean,
    ) : ShareConfirmOutcome
}

internal data class ShareConfirmUiState(
    val isBusy: Boolean = false,
    val outcome: ShareConfirmOutcome? = null,
)

internal class ShareConfirmActivityViewModel : ViewModel() {
    private val mutableUiState = MutableStateFlow(ShareConfirmUiState())
    val uiState: StateFlow<ShareConfirmUiState> = mutableUiState.asStateFlow()
    private val mutableLocalDocumentState = MutableStateFlow<LocalFeedDocumentLoadState?>(null)
    val localDocumentState: StateFlow<LocalFeedDocumentLoadState?> =
        mutableLocalDocumentState.asStateFlow()
    private var isCleared: Boolean = false
    @Volatile private var activeSubmitJob: Job? = null

    fun loadLocalFeedDocument(
        appContext: Context,
        uri: Uri,
        mimeType: String?,
    ) {
        loadLocalFeedDocument(
            scope = viewModelScope,
            workerDispatcher = Dispatchers.IO,
            load = { loadLocalFeedDocumentPayload(appContext, uri, mimeType) },
        )
    }

    internal fun loadLocalFeedDocument(
        scope: CoroutineScope = viewModelScope,
        workerDispatcher: CoroutineDispatcher,
        load: suspend () -> Result<SharedContentPayload>,
    ) {
        if (mutableLocalDocumentState.value != null) return
        mutableLocalDocumentState.value = LocalFeedDocumentLoadState.Loading
        scope.launch(workerDispatcher) {
            val nextState = runSuspendCatching {
                load().getOrThrow()
            }
                .fold(
                    onSuccess = { LocalFeedDocumentLoadState.Ready(it) },
                    onFailure = { err ->
                        LocalFeedDocumentLoadState.Failed(err.message ?: ERROR_NO_FEED_URL_IN_FILE)
                    },
                )
            withContext(Dispatchers.Main) {
                if (!isCleared) {
                    mutableLocalDocumentState.value = nextState
                }
            }
        }
    }

    fun consumeLocalDocumentFailure(): String? {
        while (true) {
            val current = mutableLocalDocumentState.value
            if (current !is LocalFeedDocumentLoadState.Failed) return null
            if (
                mutableLocalDocumentState.compareAndSet(
                    current,
                    LocalFeedDocumentLoadState.ConsumedFailure,
                )
            ) {
                return current.message
            }
        }
    }

    fun confirm(
        appContext: Context,
        graph: AppGraph,
        payload: SharedContentPayload,
        isSubscribeFeedTarget: Boolean,
    ) {
        submit(
            scope = graph.appScope,
            workerDispatcher = Dispatchers.IO,
            execute = {
                when {
                    isSubscribeFeedTarget ->
                        executeConfirmedFeedSubscribe(appContext, graph, payload)
                    payload.epubStreamUri != null || isLocalDocumentUrl(payload.url) ->
                        executeConfirmedLocalDocumentShare(appContext, graph, payload)
                    else -> executeConfirmedPdfSave(appContext, graph, payload)
                }
            },
            onClearedOutcome = { outcome -> emitClearedFallbackToast(appContext, outcome) },
        )
    }

    fun confirmOpmlImport(
        appContext: Context,
        graph: AppGraph,
        uri: Uri,
    ) {
        submit(
            scope = graph.appScope,
            workerDispatcher = Dispatchers.IO,
            execute = { executeConfirmedOpmlImport(appContext, graph, uri) },
            onClearedOutcome = { outcome -> emitClearedFallbackToast(appContext, outcome) },
        )
    }

    fun confirmDocumentImport(
        appContext: Context,
        graph: AppGraph,
        request: LocalDocumentImportRequest,
    ) {
        submit(
            scope = graph.appScope,
            workerDispatcher = Dispatchers.IO,
            execute = { executeViewDocumentImport(appContext, graph, request) },
            onClearedOutcome = { outcome -> emitClearedFallbackToast(appContext, outcome) },
        )
    }

    internal fun submit(
        scope: CoroutineScope,
        workerDispatcher: CoroutineDispatcher,
        execute: suspend () -> ShareConfirmOutcome,
        onClearedOutcome: (ShareConfirmOutcome) -> Unit,
    ) {
        val current = mutableUiState.value
        if (current.isBusy || current.outcome != null) return
        mutableUiState.value = ShareConfirmUiState(isBusy = true)
        activeSubmitJob =
            scope.launch(workerDispatcher) {
                val thisJob = coroutineContext[Job]
                val outcome = execute()
                coroutineContext.ensureActive()
                withContext(Dispatchers.Main) {
                    if (activeSubmitJob === thisJob) {
                        activeSubmitJob = null
                    }
                    if (isCleared) {
                        onClearedOutcome(outcome)
                    } else {
                        mutableUiState.value =
                            ShareConfirmUiState(isBusy = false, outcome = outcome)
                    }
                }
            }
    }

    fun cancelActiveSubmit() {
        val job = activeSubmitJob
        activeSubmitJob = null
        job?.cancel()
        if (mutableUiState.value.isBusy) {
            mutableUiState.value =
                ShareConfirmUiState(isBusy = false, outcome = ShareConfirmOutcome.Finished)
        }
    }

    override fun onCleared() {
        isCleared = true
    }
}

internal fun emitClearedFallbackToast(
    appContext: Context,
    outcome: ShareConfirmOutcome,
) {
    when (outcome) {
        is ShareConfirmOutcome.OpenFeed ->
            Toast.makeText(appContext, outcome.statusMessage, Toast.LENGTH_SHORT).show()
        is ShareConfirmOutcome.OpenFeedsTab ->
            Toast.makeText(appContext, outcome.statusMessage, Toast.LENGTH_SHORT).show()
        is ShareConfirmOutcome.OpenReader ->
            Toast.makeText(appContext, outcome.statusMessage, Toast.LENGTH_SHORT).show()
        is ShareConfirmOutcome.OpenRecovery ->
            Toast.makeText(appContext, outcome.errorMessage, Toast.LENGTH_LONG).show()
        ShareConfirmOutcome.Finished -> Unit
    }
}

class ShareReceiveActivity : ComponentActivity() {
    private val catalogShareViewModel: ShareCatalogActivityViewModel by viewModels()
    private val confirmShareViewModel: ShareConfirmActivityViewModel by viewModels()
    private var hasStartedOnce: Boolean = false

    override fun onStart() {
        super.onStart()
        hasStartedOnce = true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val appContext = applicationContext
        val graph = (application as RocheApp).graph
        val incomingIntent = intent
        val target =
            resolveShareTarget(
                action = incomingIntent?.action,
                componentClass = incomingIntent?.component?.className.orEmpty(),
            )
        when (target) {
            ShareTarget.CATALOG_QUEUE -> handleCatalogQueueShare(appContext, graph, incomingIntent)
            ShareTarget.IMPORT_OPML -> handleOpmlViewImport(appContext, graph, incomingIntent)
            ShareTarget.IMPORT_DOCUMENT ->
                handleDocumentViewImport(appContext, graph, incomingIntent)
            ShareTarget.SUBSCRIBE_FEED ->
                handleSubscribeFeedTarget(
                    appContext = appContext,
                    graph = graph,
                    incomingIntent = incomingIntent,
                    isRecreated = savedInstanceState != null,
                )
            ShareTarget.WANT_TO_READ ->
                handleStandardShare(
                    appContext = appContext,
                    graph = graph,
                    incomingIntent = incomingIntent,
                    isSubscribeFeedTarget = false,
                    isRecreated = savedInstanceState != null,
                )
        }
    }

    private fun handleSubscribeFeedTarget(
        appContext: Context,
        graph: AppGraph,
        incomingIntent: Intent?,
        isRecreated: Boolean,
    ) {
        val localFeedRequest = extractLocalFeedDocumentViewRequest(incomingIntent)
        if (localFeedRequest != null) {
            handleLocalFeedDocumentView(appContext, graph, localFeedRequest)
        } else {
            handleStandardShare(
                appContext = appContext,
                graph = graph,
                incomingIntent = incomingIntent,
                isSubscribeFeedTarget = true,
                isRecreated = isRecreated,
            )
        }
    }

    private fun handleStandardShare(
        appContext: Context,
        graph: AppGraph,
        incomingIntent: Intent?,
        isSubscribeFeedTarget: Boolean,
        isRecreated: Boolean,
    ) {
        val payload =
            extractSharedContentFromIntent(
                intent = incomingIntent,
                displayNameResolver = ::queryStreamDisplayName,
                requirePublicFeedUrl = isSubscribeFeedTarget,
            )
        if (payload == null) {
            val message =
                resolveMissingSharePayloadMessage(
                    action = incomingIntent?.action,
                    dataUri = incomingIntent?.dataString ?: incomingIntent?.data?.toString(),
                    isSubscribeFeedTarget = isSubscribeFeedTarget,
                )
            val duration = if (isSubscribeFeedTarget) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
            Toast.makeText(appContext, message, duration).show()
            finishQuietly()
            return
        }
        val requiresConfirmation = isSubscribeFeedTarget || payload.documentStreamUri != null
        if (!requiresConfirmation) {
            if (!isRecreated) {
                window?.addFlags(
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                )
                graph.appScope.launch(Dispatchers.IO) {
                    executeInstantWantToReadSave(appContext, graph, payload)
                }
            }
            finishQuietly()
        } else {
            renderConfirmationDialog(
                appContext = appContext,
                graph = graph,
                payload = payload,
                isSubscribeFeedTarget = isSubscribeFeedTarget,
            )
        }
    }

    private fun handleCatalogQueueShare(
        appContext: Context,
        graph: AppGraph,
        incomingIntent: Intent?,
    ) {
        val draft = extractCatalogShareDraftFromIntent(incomingIntent)
        if (draft == null) {
            Toast.makeText(appContext, "No shareable text or URL found", Toast.LENGTH_SHORT).show()
            finishQuietly()
            return
        }
        enableEdgeToEdge()
        setThemedContent(graph) {
            val uiState by catalogShareViewModel.uiState.collectAsStateWithLifecycle()
            LaunchedEffect(uiState.isFinished) {
                if (uiState.isFinished) {
                    finishQuietly()
                }
            }
            if (!uiState.isFinished) {
                ShareCatalogQueueSheet(
                    draft = draft,
                    isBusy = uiState.isBusy,
                    errorMessage = uiState.errorMessage,
                    onClearError = catalogShareViewModel::clearError,
                    onDismiss = {
                        if (!uiState.isBusy) {
                            finishQuietly()
                        }
                    },
                    onSubmit = { submission ->
                        catalogShareViewModel.submit(appContext, graph, submission)
                    },
                )
            }
        }
    }

    private fun observeConfirmOutcome(appContext: Context, graph: AppGraph) {
        lifecycleScope.launch {
            val outcome = confirmShareViewModel.uiState.mapNotNull { it.outcome }.first()
            if (!hasStartedOnce) {
                lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.STARTED) }
            }
            deliverShareConfirmOutcome(appContext, graph, outcome)
            finishQuietly()
        }
    }

    private fun observeLocalDocumentFailure(appContext: Context) {
        lifecycleScope.launch {
            confirmShareViewModel.localDocumentState.first {
                it is LocalFeedDocumentLoadState.Failed
            }
            val message = confirmShareViewModel.consumeLocalDocumentFailure()
            if (message != null) {
                Toast.makeText(appContext, message, Toast.LENGTH_LONG).show()
                finishQuietly()
            }
        }
    }

    private fun handleLocalFeedDocumentView(
        appContext: Context,
        graph: AppGraph,
        request: LocalFeedDocumentRequest,
    ) {
        confirmShareViewModel.loadLocalFeedDocument(
            appContext = appContext,
            uri = request.uri,
            mimeType = request.mimeType,
        )
        observeLocalDocumentFailure(appContext)
        observeConfirmOutcome(appContext, graph)
        setThemedContent(graph) {
            val docState by confirmShareViewModel.localDocumentState.collectAsStateWithLifecycle()
            val uiState by confirmShareViewModel.uiState.collectAsStateWithLifecycle()
            if (uiState.outcome == null) {
                LocalFeedDocumentDialogHost(
                    docState = docState,
                    isBusy = uiState.isBusy,
                    onDismiss = ::finishQuietly,
                    onConfirm = { payload ->
                        confirmShareViewModel.confirm(
                            appContext = appContext,
                            graph = graph,
                            payload = payload,
                            isSubscribeFeedTarget = true,
                        )
                    },
                )
            }
        }
    }

    private fun handleOpmlViewImport(
        appContext: Context,
        graph: AppGraph,
        incomingIntent: Intent?,
    ) {
        val request = extractOpmlImportRequest(incomingIntent, ::queryStreamDisplayName)
        if (request == null || !isAllowedOpmlImportUri(appContext, request.uri)) {
            Toast.makeText(appContext, "Could not open OPML file", Toast.LENGTH_LONG).show()
            finishQuietly()
            return
        }
        observeConfirmOutcome(appContext, graph)
        setThemedContent(graph) {
            val uiState by confirmShareViewModel.uiState.collectAsStateWithLifecycle()
            if (uiState.outcome == null) {
                OpmlImportConfirmationDialog(
                    displayName = request.displayName,
                    isBusy = uiState.isBusy,
                    onDismiss = {
                        if (!uiState.isBusy) {
                            finishQuietly()
                        }
                    },
                    onConfirm = {
                        confirmShareViewModel.confirmOpmlImport(
                            appContext = appContext,
                            graph = graph,
                            uri = request.uri,
                        )
                    },
                )
            }
        }
    }

    private fun handleDocumentViewImport(
        appContext: Context,
        graph: AppGraph,
        incomingIntent: Intent?,
    ) {
        val request =
            incomingIntent
                ?.takeIf { it.action == Intent.ACTION_VIEW }
                ?.let { extractLocalDocumentImportRequest(it, ::queryStreamDisplayName) }
        if (request == null || !isAllowedLocalDocumentUri(appContext, request.uri)) {
            Toast.makeText(appContext, "Could not open document", Toast.LENGTH_LONG).show()
            finishQuietly()
            return
        }
        val initialWillUpload =
            graph.settings.latestSettings?.let {
                it.serverUrl.isNotBlank() && it.bearerToken.isNotBlank()
            } ?: false
        val willUploadFlow =
            graph.settings.settings
                .map { it.serverUrl.isNotBlank() && it.bearerToken.isNotBlank() }
                .distinctUntilChanged()
        observeConfirmOutcome(appContext, graph)
        setThemedContent(graph) {
            val uiState by confirmShareViewModel.uiState.collectAsStateWithLifecycle()
            val willUpload by
                willUploadFlow.collectAsStateWithLifecycle(initialValue = initialWillUpload)
            if (uiState.outcome == null) {
                DocumentViewImportDialogHost(
                    displayName = request.displayName,
                    isBusy = uiState.isBusy,
                    willUploadToServer = willUpload,
                    onDismissConfirm = ::finishQuietly,
                    onConfirmImport = {
                        confirmShareViewModel.confirmDocumentImport(
                            appContext = appContext,
                            graph = graph,
                            request = request,
                        )
                    },
                    onCancelInFlight = {
                        confirmShareViewModel.cancelActiveSubmit()
                        finishQuietly()
                    },
                )
            }
        }
    }

    private fun renderConfirmationDialog(
        appContext: Context,
        graph: AppGraph,
        payload: SharedContentPayload,
        isSubscribeFeedTarget: Boolean,
    ) {
        observeConfirmOutcome(appContext, graph)
        setThemedContent(graph) {
            val uiState by confirmShareViewModel.uiState.collectAsStateWithLifecycle()
            if (uiState.outcome == null) {
                ShareConfirmationDialog(
                    payload = payload,
                    isSubscribeFeedTarget = isSubscribeFeedTarget,
                    isBusy = uiState.isBusy,
                    onDismiss = {
                        if (!uiState.isBusy) {
                            finishQuietly()
                        }
                    },
                    onConfirm = {
                        confirmShareViewModel.confirm(
                            appContext = appContext,
                            graph = graph,
                            payload = payload,
                            isSubscribeFeedTarget = isSubscribeFeedTarget,
                        )
                    },
                )
            }
        }
    }

    private fun deliverShareConfirmOutcome(
        appContext: Context,
        graph: AppGraph,
        outcome: ShareConfirmOutcome,
    ) {
        val isForegrounded = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        when (outcome) {
            ShareConfirmOutcome.Finished -> Unit
            is ShareConfirmOutcome.OpenFeed ->
                launchSubscribedFeedFromActivity(
                    activity = this,
                    appContext = appContext,
                    isForegrounded = isForegrounded,
                    feedId = outcome.feedId,
                    statusMessage = outcome.statusMessage,
                )
            is ShareConfirmOutcome.OpenFeedsTab ->
                launchFeedsTabFromActivity(
                    activity = this,
                    appContext = appContext,
                    isForegrounded = isForegrounded,
                    statusMessage = outcome.statusMessage,
                )
            is ShareConfirmOutcome.OpenReader ->
                launchReaderFromActivity(
                    activity = this,
                    appContext = appContext,
                    graph = graph,
                    isForegrounded = isForegrounded,
                    entryId = outcome.entryId,
                    statusMessage = outcome.statusMessage,
                )
            is ShareConfirmOutcome.OpenRecovery ->
                launchRecoveryFromActivity(
                    activity = this,
                    appContext = appContext,
                    isForegrounded = isForegrounded,
                    payload = outcome.payload,
                    errorMessage = outcome.errorMessage,
                    preferSubscribeFeed = outcome.preferSubscribeFeed,
                )
        }
    }

    private fun setThemedContent(graph: AppGraph, content: @Composable () -> Unit) {
        val initialThemeMode = graph.settings.latestSettings?.themeMode ?: ThemeMode.SYSTEM
        val initialHeadlineFont = graph.settings.latestSettings?.headlineFont ?: HeadlineFont.SERIF
        val themeConfigFlow =
            graph.settings.settings.map { it.themeMode to it.headlineFont }.distinctUntilChanged()
        setContent {
            val themeConfig by
                themeConfigFlow.collectAsStateWithLifecycle(
                    initialValue = initialThemeMode to initialHeadlineFont
                )
            val (themeMode, headlineFont) = themeConfig
            RocheTheme(themeMode = themeMode, headlineFont = headlineFont, content = content)
        }
    }

    private fun queryStreamDisplayName(uri: Uri): String? {
        if (!isAllowedSharedUri(applicationContext, uri)) return null
        return runCatching {
            contentResolver
                .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    val colIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (colIdx >= 0 && cursor.moveToFirst()) {
                        cursor.getString(colIdx)
                    } else {
                        null
                    }
                }
        }
            .getOrNull()
    }

    private fun finishQuietly() {
        if (!isFinishing) {
            finish()
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        }
    }

    companion object {
        internal const val SUBSCRIBE_FEED_ALIAS_SUFFIX = ".ShareSubscribeFeedAlias"
        internal const val VIEW_SUBSCRIBE_FEED_ALIAS_SUFFIX = ".ViewSubscribeFeedAlias"
        internal const val VIEW_IMPORT_OPML_ALIAS_SUFFIX = ".ViewImportOpmlAlias"
        internal const val VIEW_IMPORT_DOCUMENT_ALIAS_SUFFIX = ".ViewImportDocumentAlias"
        internal const val CATALOG_QUEUE_ALIAS_SUFFIX = ".ShareCatalogQueueAlias"
    }
}

internal suspend fun executeConfirmedPdfSave(
    appContext: Context,
    graph: AppGraph,
    payload: SharedContentPayload,
): ShareConfirmOutcome {
    val pdfStream = openPdfStreamIfPresent(appContext, payload.pdfStreamUri)
    val result = runSuspendCatching {
        graph.repository.feeds.addUrlToWantToRead(
            inputUrl = payload.url,
            titleOverride = payload.title,
            forcedContentType = payload.forcedContentType,
            pdfInputStream = pdfStream,
            awaitPdfCacheCopy = true,
        )
    }
        .onFailure { runCatchingIgnoring { pdfStream?.close() } }
    return result.fold(
        onSuccess = { saved ->
            showShareToast(
                appContext,
                formatWantToReadSuccessToast(saved.title, saved.queueTitle),
            )
            enqueueSyncIfConfigured(appContext, graph)
            ShareConfirmOutcome.Finished
        },
        onFailure = { err ->
            ShareConfirmOutcome.OpenRecovery(
                payload = payload,
                errorMessage = err.message ?: "Could not save shared PDF",
                preferSubscribeFeed = false,
            )
        },
    )
}

internal suspend fun executeConfirmedFeedSubscribe(
    appContext: Context,
    graph: AppGraph,
    payload: SharedContentPayload,
): ShareConfirmOutcome {
    val result =
        graph.repository.feeds.discoverAndSubscribeFeed(
            inputUrl = payload.url,
            titleOverride = null,
            hintedFeedType = payload.hintedFeedType,
        )
    return result.fold(
        onSuccess = { saved ->
            enqueueSyncIfConfigured(appContext, graph)
            val message = formatFeedSubscribeSuccessMessage(saved.title, saved.subscribeOutcome)
            val feedId = saved.feedId?.takeIf { it.isNotBlank() }
            if (feedId != null) {
                ShareConfirmOutcome.OpenFeed(feedId = feedId, statusMessage = message)
            } else {
                showShareToast(appContext, message)
                ShareConfirmOutcome.Finished
            }
        },
        onFailure = { err ->
            ShareConfirmOutcome.OpenRecovery(
                payload = payload.copy(title = null),
                errorMessage = err.message ?: "Could not subscribe to feed",
                preferSubscribeFeed = true,
            )
        },
    )
}

@Composable
internal fun ShareConfirmationDialog(
    payload: SharedContentPayload,
    isSubscribeFeedTarget: Boolean,
    isBusy: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val isEpubShare = payload.forcedContentType == ContentType.EPUB
    val title =
        when {
            isSubscribeFeedTarget -> "Subscribe to Feed?"
            isEpubShare -> "Save Shared EPUB?"
            else -> "Save Shared PDF?"
        }
    val confirmLabel = resolveShareConfirmButtonLabel(isBusy, isSubscribeFeedTarget, isEpubShare)
    val visiblePayloadTitle =
        remember(payload.title, payload.url, isSubscribeFeedTarget) {
            resolveVisibleSharePayloadTitle(payload, isSubscribeFeedTarget)
        }
    val detailTarget =
        remember(payload.url, visiblePayloadTitle, isEpubShare) {
            resolveShareDetailTarget(payload.url, visiblePayloadTitle, isEpubShare)
        }
    RocheAlertDialog(
        title = title,
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        text = {
            ShareConfirmationBody(
                visiblePayloadTitle = visiblePayloadTitle,
                detailTarget = detailTarget,
                isLocalDocument = isLocalDocumentUrl(payload.url),
                busyStatusLabel = confirmLabel.takeIf { isBusy },
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = !isBusy) {
                Text(confirmLabel, color = if (isBusy) colors.textMuted else colors.accentBlue)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !isBusy) {
                Text("Cancel", color = if (isBusy) colors.textMuted else colors.textSecondary)
            }
        },
    )
}

private fun resolveShareConfirmButtonLabel(
    isBusy: Boolean,
    isSubscribeFeedTarget: Boolean,
    isEpubShare: Boolean = false,
): String =
    when {
        isBusy && isSubscribeFeedTarget -> "Finding feed…"
        isBusy -> "Saving…"
        isSubscribeFeedTarget -> "Subscribe"
        isEpubShare -> "Save EPUB"
        else -> "Save PDF"
    }

private fun resolveVisibleSharePayloadTitle(
    payload: SharedContentPayload,
    isSubscribeFeedTarget: Boolean,
): String? =
    payload.title?.trim()?.takeIf { candidate ->
        candidate.isNotEmpty() &&
            (!isSubscribeFeedTarget || !isPlaceholderFeedTitle(candidate, payload.url))
    }

private fun resolveShareDetailTarget(
    url: String,
    visiblePayloadTitle: String?,
    isEpubShare: Boolean = false,
): String {
    if (!isLocalDocumentUrl(url)) return url
    val fallbackLabel = if (isEpubShare) "Shared EPUB document" else "Shared PDF document"
    return visiblePayloadTitle?.let(::stripInlineMathDelimiters)?.takeIf { it.isNotBlank() }
        ?: fallbackLabel
}

@Composable
private fun ShareConfirmationBody(
    visiblePayloadTitle: String?,
    detailTarget: String,
    isLocalDocument: Boolean,
    busyStatusLabel: String?,
) {
    val colors = LocalRocheColors.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (visiblePayloadTitle != null && !isLocalDocument) {
            Text(
                text =
                    remember(visiblePayloadTitle) {
                        formatInlineMathAnnotated(visiblePayloadTitle)
                    },
                color = colors.textPrimary,
                fontSize = 14.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = detailTarget,
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.5.sp,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        if (busyStatusLabel != null) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = colors.accentBlue,
                )
                Text(
                    text = busyStatusLabel,
                    color = colors.textSecondary,
                    fontSize = 12.5.sp,
                )
            }
        }
    }
}

internal suspend fun executeCatalogQueueShareSave(
    appContext: Context,
    graph: AppGraph,
    submission: ShareCatalogSubmission,
): Result<CatalogShareSaveOutcome> {
    val request =
        buildCatalogShareSaveRequest(submission).getOrElse {
            return Result.failure(it)
        }
    val result =
        withContext(Dispatchers.IO) {
            saveCatalogShareRequest(
                catalog = graph.repository.catalog,
                feeds = graph.repository.feeds,
                request = request,
            )
        }
    result.onSuccess { outcome ->
        showShareToast(
            appContext,
            formatCatalogShareSuccessToast(
                savedTitle = outcome.savedTitle,
                addToWant = submission.addToWant,
                status = submission.status,
                queueTitle = outcome.queueTitle,
            ),
        )
        val entryId = outcome.entryId
        if (outcome.shouldAutoEnrich && entryId != null) {
            graph.appScope.launch(Dispatchers.IO) {
                runSuspendCatching { graph.repository.feeds.enrichCatalogEntryOnline(entryId) }
                enqueueSyncIfConfigured(appContext, graph)
            }
        } else {
            enqueueSyncIfConfigured(appContext, graph)
        }
    }
    return result
}

internal suspend fun executeInstantWantToReadSave(
    appContext: Context,
    graph: AppGraph,
    payload: SharedContentPayload,
) {
    val saveResult = runSuspendCatching {
        graph.repository.feeds.addUrlToWantToRead(
            inputUrl = payload.url,
            titleOverride = payload.title,
            forcedContentType = payload.forcedContentType,
        )
    }
    saveResult
        .onSuccess { saved ->
            showShareToast(appContext, formatWantToReadSuccessToast(saved.title, saved.queueTitle))
            enqueueSyncIfConfigured(appContext, graph)
        }
        .onFailure { err ->
            val msg = err.message ?: "Could not save shared item"
            launchRecoveryInMainActivity(appContext, payload, msg)
        }
}

internal fun formatWantToReadSuccessToast(
    savedTitle: String,
    queueTitle: String? = null,
): String {
    val label =
        queueTitle?.let(::stripInlineMathDelimiters)?.trim()?.takeIf { it.isNotEmpty() }
            ?: WANT_TO_READ_TITLE
    val clipped = clipShareToastTitle(savedTitle)
    return if (clipped.isEmpty()) "Added to $label" else "Saved \"$clipped\" to $label"
}

private const val MAIN_ACTIVITY_LAUNCH_FLAGS =
    Intent.FLAG_ACTIVITY_NEW_TASK or
        Intent.FLAG_ACTIVITY_CLEAR_TOP or
        Intent.FLAG_ACTIVITY_SINGLE_TOP

internal fun buildOpenFeedMainIntent(
    context: Context,
    feedId: String,
    statusMessage: String,
): Intent =
    Intent(context, MainActivity::class.java).apply {
        addFlags(MAIN_ACTIVITY_LAUNCH_FLAGS)
        putExtra(MainActivity.EXTRA_OPEN_FEED_ID, feedId)
        putExtra(MainActivity.EXTRA_OPEN_FEED_STATUS_MESSAGE, statusMessage)
    }

internal fun buildRecoveryMainIntent(
    context: Context,
    payload: SharedContentPayload,
    errorMessage: String,
    preferSubscribeFeed: Boolean,
): Intent =
    Intent(context, MainActivity::class.java).apply {
        addFlags(MAIN_ACTIVITY_LAUNCH_FLAGS)
        putExtra(MainActivity.EXTRA_SHARE_PREFILL_URL, payload.url)
        putExtra(MainActivity.EXTRA_SHARE_PREFILL_TITLE, payload.title.orEmpty())
        putExtra(MainActivity.EXTRA_SHARE_ERROR_MESSAGE, errorMessage)
        putExtra(MainActivity.EXTRA_SHARE_PREFILL_IS_FEED, preferSubscribeFeed)
        payload.hintedFeedType?.wireValue?.let { hinted ->
            putExtra(MainActivity.EXTRA_SHARE_PREFILL_HINTED_FEED_TYPE, hinted)
        }
    }

internal fun launchSubscribedFeedFromActivity(
    activity: Activity,
    appContext: Context,
    isForegrounded: Boolean,
    feedId: String,
    statusMessage: String,
) {
    if (!isForegrounded) {
        Toast.makeText(appContext, statusMessage, Toast.LENGTH_SHORT).show()
        return
    }
    val launchIntent = buildOpenFeedMainIntent(activity, feedId, statusMessage)
    runCatching { activity.startActivity(launchIntent) }
        .onFailure { Toast.makeText(appContext, statusMessage, Toast.LENGTH_SHORT).show() }
}

internal fun launchRecoveryFromActivity(
    activity: Activity,
    appContext: Context,
    isForegrounded: Boolean,
    payload: SharedContentPayload,
    errorMessage: String,
    preferSubscribeFeed: Boolean,
) {
    if (!isForegrounded) {
        Toast.makeText(appContext, errorMessage, Toast.LENGTH_LONG).show()
        return
    }
    val launchIntent = buildRecoveryMainIntent(activity, payload, errorMessage, preferSubscribeFeed)
    runCatching { activity.startActivity(launchIntent) }
        .onFailure { Toast.makeText(appContext, errorMessage, Toast.LENGTH_LONG).show() }
}

internal suspend fun launchRecoveryInMainActivity(
    appContext: Context,
    payload: SharedContentPayload,
    errorMessage: String,
    preferSubscribeFeed: Boolean = false,
) {
    withContext(Dispatchers.Main) {
        val launchIntent =
            buildRecoveryMainIntent(appContext, payload, errorMessage, preferSubscribeFeed)
        runCatching { appContext.startActivity(launchIntent) }
            .onFailure { Toast.makeText(appContext, errorMessage, Toast.LENGTH_LONG).show() }
    }
}

internal suspend fun enqueueSyncIfConfigured(
    appContext: Context,
    graph: AppGraph,
) {
    val currentSettings =
        runSuspendCatching { graph.settings.settings.first() }.getOrNull() ?: return
    if (currentSettings.serverUrl.isNotBlank() && currentSettings.bearerToken.isNotBlank()) {
        PeerSyncScheduler.scheduleImmediateSync(appContext)
    }
}

internal suspend fun showShareToast(
    appContext: Context,
    message: String,
    duration: Int = Toast.LENGTH_SHORT,
) {
    withContext(Dispatchers.Main) { Toast.makeText(appContext, message, duration).show() }
}

internal fun openPdfStreamIfPresent(appContext: Context, rawUri: String?): InputStream? {
    if (rawUri.isNullOrBlank()) return null
    val uri = runCatching { rawUri.toUri() }.getOrNull() ?: return null
    if (!isAllowedSharedUri(appContext, uri)) return null
    return runCatching {
        val rawStream = appContext.contentResolver.openInputStream(uri) ?: return null
        openValidatedPdfStream(rawStream)
    }
        .getOrNull()
}

internal fun isAllowedSharedUri(appContext: Context, uri: Uri): Boolean =
    uri.userInfo == null &&
        uri.port == -1 &&
        uri.encodedAuthority?.let { '@' !in it && ':' !in it && '%' !in it } == true &&
        isAllowedSharedContentUri(
            scheme = uri.scheme,
            authority = uri.authority,
            ownPackageName = appContext.packageName,
            resolveProviderPackage = { auth ->
                runCatching {
                    appContext.packageManager.resolveContentProvider(auth, 0)?.packageName
                }
                    .getOrNull()
            },
        )

internal fun isAllowedSharedContentUri(
    scheme: String?,
    authority: String?,
    ownPackageName: String,
    resolveProviderPackage: (String) -> String? = { null },
): Boolean {
    if (!scheme.equals(ContentResolver.SCHEME_CONTENT, ignoreCase = true)) return false
    val cleanAuthority = authority?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    val hasUnsafeAuthorityChars =
        '@' in cleanAuthority ||
            ':' in cleanAuthority ||
            '%' in cleanAuthority ||
            cleanAuthority.any { it.isWhitespace() || it.isISOControl() }
    val isOwnAuthority =
        hasUnsafeAuthorityChars ||
            cleanAuthority.equals(ownPackageName, ignoreCase = true) ||
            cleanAuthority.startsWith("$ownPackageName.", ignoreCase = true)
    return !isOwnAuthority &&
        !ownPackageName.equals(resolveProviderPackage(cleanAuthority), ignoreCase = true)
}

internal fun openValidatedPdfStream(stream: InputStream): InputStream? {
    val pushback = PushbackInputStream(stream, PDF_MAGIC_BYTES.size)
    val header = ByteArray(PDF_MAGIC_BYTES.size)
    var totalRead = 0
    while (totalRead < PDF_MAGIC_BYTES.size) {
        val read = pushback.read(header, totalRead, PDF_MAGIC_BYTES.size - totalRead)
        if (read == -1) break
        totalRead += read
    }
    if (!hasPdfMagicHeader(header, totalRead)) {
        runCatchingIgnoring { pushback.close() }
        return null
    }
    pushback.unread(header, 0, totalRead)
    return pushback
}
