package com.grayvines.roche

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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.grayvines.roche.core.PDF_MAGIC_BYTES
import com.grayvines.roche.core.WANT_TO_READ_TITLE
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.hasPdfMagicHeader
import com.grayvines.roche.core.isLocalPdfUrl
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.CatalogShareSaveOutcome
import com.grayvines.roche.data.saveCatalogShareRequest
import com.grayvines.roche.data.sync.PeerSyncScheduler
import com.grayvines.roche.model.HeadlineFont
import com.grayvines.roche.model.ThemeMode
import com.grayvines.roche.ui.components.RocheAlertDialog
import com.grayvines.roche.ui.share.ShareCatalogQueueSheet
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheTheme
import java.io.InputStream
import java.io.PushbackInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private enum class ShareTarget {
    WANT_TO_READ,
    CATALOG_QUEUE,
    SUBSCRIBE_FEED,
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

class ShareReceiveActivity : ComponentActivity() {
    private val catalogShareViewModel: ShareCatalogActivityViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val appContext = applicationContext
        val graph = (application as RocheApp).graph
        val incomingIntent = intent
        val target = resolveShareTarget(incomingIntent?.component?.className.orEmpty())
        if (target == ShareTarget.CATALOG_QUEUE) {
            handleCatalogQueueShare(appContext, graph, incomingIntent)
        } else {
            handleStandardShare(
                appContext = appContext,
                graph = graph,
                incomingIntent = incomingIntent,
                isSubscribeFeedTarget = target == ShareTarget.SUBSCRIBE_FEED,
                isRecreated = savedInstanceState != null,
            )
        }
    }

    private fun resolveShareTarget(componentClass: String): ShareTarget =
        when {
            componentClass.endsWith(CATALOG_QUEUE_ALIAS_SUFFIX, ignoreCase = true) ->
                ShareTarget.CATALOG_QUEUE
            componentClass.endsWith(SUBSCRIBE_FEED_ALIAS_SUFFIX, ignoreCase = true) ->
                ShareTarget.SUBSCRIBE_FEED
            else -> ShareTarget.WANT_TO_READ
        }

    private fun handleStandardShare(
        appContext: Context,
        graph: AppGraph,
        incomingIntent: Intent?,
        isSubscribeFeedTarget: Boolean,
        isRecreated: Boolean,
    ) {
        val payload = extractSharedContentFromIntent(incomingIntent, ::queryStreamDisplayName)
        if (payload == null) {
            Toast.makeText(appContext, "No shareable URL or PDF found", Toast.LENGTH_SHORT).show()
            finishQuietly()
            return
        }
        val requiresConfirmation = isSubscribeFeedTarget || payload.pdfStreamUri != null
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

    private fun renderConfirmationDialog(
        appContext: Context,
        graph: AppGraph,
        payload: SharedContentPayload,
        isSubscribeFeedTarget: Boolean,
    ) {
        setThemedContent(graph) {
            var isBusy by remember { mutableStateOf(false) }
            ShareConfirmationDialog(
                payload = payload,
                isSubscribeFeedTarget = isSubscribeFeedTarget,
                isBusy = isBusy,
                onDismiss = {
                    if (!isBusy) {
                        finishQuietly()
                    }
                },
                onConfirm = {
                    if (!isBusy) {
                        isBusy = true
                        lifecycleScope.launch {
                            if (isSubscribeFeedTarget) {
                                executeConfirmedFeedSubscribe(appContext, graph, payload)
                            } else {
                                executeConfirmedPdfSave(appContext, graph, payload)
                            }
                            finishQuietly()
                        }
                    }
                },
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

    private suspend fun executeConfirmedPdfSave(
        appContext: Context,
        graph: AppGraph,
        payload: SharedContentPayload,
    ) {
        val result =
            withContext(Dispatchers.IO) {
                val pdfStream = openPdfStreamIfPresent(appContext, payload.pdfStreamUri)
                if (
                    payload.pdfStreamUri != null && pdfStream == null && isLocalPdfUrl(payload.url)
                ) {
                    Result.failure(IllegalStateException("Could not open shared PDF"))
                } else {
                    runSuspendCatching {
                        graph.repository.feeds.addUrlToWantToRead(
                            inputUrl = payload.url,
                            titleOverride = payload.title,
                            forcedContentType = payload.forcedContentType,
                            pdfInputStream = pdfStream,
                            awaitPdfCacheCopy = true,
                        )
                    }
                        .onFailure { runCatchingIgnoring { pdfStream?.close() } }
                }
            }
        result
            .onSuccess { saved ->
                showShareToast(
                    appContext,
                    formatWantToReadSuccessToast(saved.title, saved.queueTitle),
                )
                enqueueSyncIfConfigured(appContext, graph)
            }
            .onFailure { err ->
                val msg = err.message ?: "Could not save shared PDF"
                if (isLocalPdfUrl(payload.url)) {
                    showShareToast(appContext, msg)
                } else {
                    launchRecoveryInMainActivity(appContext, payload, msg)
                }
            }
    }

    private suspend fun executeConfirmedFeedSubscribe(
        appContext: Context,
        graph: AppGraph,
        payload: SharedContentPayload,
    ) {
        val result =
            withContext(Dispatchers.IO) {
                withTimeoutOrNull(SHARE_DISCOVERY_TIMEOUT_MS) {
                    graph.repository.feeds.discoverAndSubscribeFeed(
                        inputUrl = payload.url,
                        titleOverride = payload.title,
                    )
                } ?: Result.failure(IllegalStateException("Timed out finding RSS feed"))
            }
        result
            .onSuccess { saved ->
                enqueueSyncIfConfigured(appContext, graph)
                showShareToast(
                    appContext,
                    "Subscribed to \"${clipShareToastTitle(saved.title)}\"",
                )
            }
            .onFailure { err ->
                val msg = err.message ?: "Could not subscribe to feed"
                launchRecoveryInMainActivity(
                    appContext = appContext,
                    payload = payload,
                    errorMessage = msg,
                    preferSubscribeFeed = true,
                )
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
        private const val SHARE_DISCOVERY_TIMEOUT_MS = 15_000L
        internal const val SUBSCRIBE_FEED_ALIAS_SUFFIX = ".ShareSubscribeFeedAlias"
        internal const val CATALOG_QUEUE_ALIAS_SUFFIX = ".ShareCatalogQueueAlias"
    }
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
    val title = if (isSubscribeFeedTarget) "Subscribe to Feed?" else "Save Shared PDF?"
    val confirmLabel =
        when {
            isBusy && isSubscribeFeedTarget -> "Finding feed…"
            isBusy -> "Saving…"
            isSubscribeFeedTarget -> "Subscribe"
            else -> "Save PDF"
        }
    val cleanPayloadTitle =
        remember(payload.title) {
            payload.title?.let(::stripInlineMathDelimiters)?.takeIf { it.isNotBlank() }
        }
    val detailTarget =
        if (isLocalPdfUrl(payload.url)) {
            cleanPayloadTitle ?: "Shared PDF document"
        } else {
            payload.url
        }
    RocheAlertDialog(
        title = title,
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (!payload.title.isNullOrBlank() && !isLocalPdfUrl(payload.url)) {
                    Text(
                        text = remember(payload.title) { formatInlineMathAnnotated(payload.title) },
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
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = !isBusy) {
                Text(confirmLabel, color = colors.accentBlue)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !isBusy) {
                Text("Cancel", color = colors.textSecondary)
            }
        },
    )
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
                kind = submission.kind,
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

internal suspend fun launchRecoveryInMainActivity(
    appContext: Context,
    payload: SharedContentPayload,
    errorMessage: String,
    preferSubscribeFeed: Boolean = false,
) {
    withContext(Dispatchers.Main) {
        val launchIntent =
            Intent(appContext, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(MainActivity.EXTRA_SHARE_PREFILL_URL, payload.url)
                putExtra(MainActivity.EXTRA_SHARE_PREFILL_TITLE, payload.title.orEmpty())
                putExtra(MainActivity.EXTRA_SHARE_ERROR_MESSAGE, errorMessage)
                putExtra(MainActivity.EXTRA_SHARE_PREFILL_IS_FEED, preferSubscribeFeed)
            }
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

internal suspend fun showShareToast(appContext: Context, message: String) {
    withContext(Dispatchers.Main) {
        Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
    }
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
