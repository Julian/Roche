package com.grayvines.roche

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import com.grayvines.roche.core.isLocalDocumentUrl
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.DocumentImportCoordinator
import com.grayvines.roche.data.DocumentImportOutcome
import com.grayvines.roche.data.feeds.MIME_TYPE_EPUB
import com.grayvines.roche.data.feeds.MIME_TYPE_PDF
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.ui.components.RocheAlertDialog
import com.grayvines.roche.ui.theme.LocalRocheColors

internal const val EXTRA_OPEN_READER_NONCE = "com.grayvines.roche.EXTRA_OPEN_READER_NONCE"
private const val DEFAULT_DOCUMENT_DISPLAY_NAME = "document"
private const val ERROR_CANNOT_OPEN_DOCUMENT = "Could not open document"
private const val ERROR_CANNOT_OPEN_SELECTED_DOCUMENT = "Could not open selected document"
private const val ERROR_IMPORT_DOCUMENT_FAILED = "Could not import document"
private const val DOCUMENT_MAIN_ACTIVITY_LAUNCH_FLAGS =
    Intent.FLAG_ACTIVITY_NEW_TASK or
        Intent.FLAG_ACTIVITY_CLEAR_TOP or
        Intent.FLAG_ACTIVITY_SINGLE_TOP

internal data class LocalDocumentImportRequest(
    val uri: Uri,
    val displayName: String,
    val mimeType: String?,
)

internal fun extractLocalDocumentImportRequest(
    intent: Intent?,
    displayNameResolver: (Uri) -> String? = { null },
): LocalDocumentImportRequest? {
    val current = intent?.takeIf { it.action == Intent.ACTION_VIEW }
    val uri = current?.let(::extractLocalDocumentUri) ?: return null
    val queriedName = displayNameResolver(uri)?.trim()?.takeIf { it.isNotEmpty() }
    val fallbackName =
        uri.lastPathSegment?.substringAfterLast('/')?.trim()?.takeIf { it.isNotEmpty() }
    return LocalDocumentImportRequest(
        uri = uri,
        displayName = queriedName ?: fallbackName ?: DEFAULT_DOCUMENT_DISPLAY_NAME,
        mimeType = current.type,
    )
}

internal suspend fun executeViewDocumentImport(
    appContext: Context,
    graph: AppGraph,
    request: LocalDocumentImportRequest,
): ShareConfirmOutcome {
    val stream =
        if (isAllowedLocalDocumentUri(appContext, request.uri)) {
            openLocalDocumentInputStream(appContext, request.uri)
        } else {
            null
        }
    if (stream == null) {
        showShareToast(appContext, ERROR_CANNOT_OPEN_DOCUMENT, Toast.LENGTH_LONG)
        return ShareConfirmOutcome.Finished
    }
    val outcome = stream.use { input ->
        graph.documentImportCoordinator.importDocument(
            stream = input,
            displayName = request.displayName,
            hintedMimeType = request.mimeType,
            wantToRead = true,
        )
    }
    return when (outcome) {
        is DocumentImportOutcome.Imported -> {
            ShareConfirmOutcome.OpenReader(
                entryId = outcome.entryId,
                statusMessage = formatDocumentImportStatusMessage(outcome),
            )
        }
        is DocumentImportOutcome.Failed -> {
            showShareToast(appContext, outcome.message, Toast.LENGTH_LONG)
            ShareConfirmOutcome.Finished
        }
    }
}

internal suspend fun executeConfirmedLocalDocumentShare(
    appContext: Context,
    graph: AppGraph,
    payload: SharedContentPayload,
): ShareConfirmOutcome {
    val uri = payload.documentStreamUri?.let { runCatching { it.toUri() }.getOrNull() }
    val stream =
        if (uri != null && isAllowedLocalDocumentUri(appContext, uri)) {
            openLocalDocumentInputStream(appContext, uri)
        } else {
            null
        }
    if (stream == null) {
        showShareToast(appContext, ERROR_CANNOT_OPEN_DOCUMENT, Toast.LENGTH_LONG)
        return ShareConfirmOutcome.Finished
    }
    val hintedMime =
        when (payload.forcedContentType) {
            ContentType.EPUB -> MIME_TYPE_EPUB
            ContentType.PDF -> MIME_TYPE_PDF
            else -> null
        }
    val sourceUrl = payload.url.takeUnless(::isLocalDocumentUrl)
    val outcome = stream.use { input ->
        graph.documentImportCoordinator.importDocument(
            stream = input,
            displayName = payload.title,
            hintedMimeType = hintedMime,
            wantToRead = true,
            sourceUrl = sourceUrl,
        )
    }
    when (outcome) {
        is DocumentImportOutcome.Imported -> {
            val toastMessage =
                if (outcome.deduplicated) {
                    formatDocumentImportStatusMessage(outcome)
                } else {
                    formatWantToReadSuccessToast(outcome.title)
                }
            showShareToast(appContext, toastMessage)
        }
        is DocumentImportOutcome.Failed -> {
            showShareToast(appContext, outcome.message, Toast.LENGTH_LONG)
        }
    }
    return ShareConfirmOutcome.Finished
}

internal suspend fun runSafeDocumentImportFromUri(
    appContext: Context,
    uri: Uri,
    coordinator: DocumentImportCoordinator,
): DocumentImportOutcome {
    if (!isAllowedLocalDocumentUri(appContext, uri)) {
        return DocumentImportOutcome.Failed(ERROR_CANNOT_OPEN_SELECTED_DOCUMENT)
    }
    val displayName = queryLocalDocumentDisplayName(appContext, uri)
    val mimeType = runCatching { appContext.contentResolver.getType(uri) }.getOrNull()
    val stream = openLocalDocumentInputStream(appContext, uri)
    return if (stream == null) {
        DocumentImportOutcome.Failed(ERROR_CANNOT_OPEN_SELECTED_DOCUMENT)
    } else {
        runSuspendCatching {
            stream.use { input ->
                coordinator.importDocument(
                    stream = input,
                    displayName = displayName,
                    hintedMimeType = mimeType,
                    wantToRead = true,
                )
            }
        }
            .getOrElse { err ->
                DocumentImportOutcome.Failed(
                    err.message?.takeIf { it.isNotBlank() } ?: ERROR_IMPORT_DOCUMENT_FAILED
                )
            }
    }
}

internal fun queryLocalDocumentDisplayName(appContext: Context, uri: Uri): String? {
    val queried = runCatching {
        appContext.contentResolver
            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                val colIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (colIdx >= 0 && cursor.moveToFirst()) {
                    cursor.getString(colIdx)?.takeIf { it.isNotBlank() }
                } else {
                    null
                }
            }
    }
        .getOrNull()
    val fallback = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
    return queried ?: fallback
}

internal fun formatDocumentImportStatusMessage(outcome: DocumentImportOutcome.Imported): String {
    val clipped = clipShareToastTitle(outcome.title)
    return when {
        outcome.deduplicated ->
            if (clipped.isEmpty()) "Already in library" else "Already in library: \"$clipped\""
        outcome.uploadedToServer ->
            if (clipped.isEmpty()) "Imported document" else "Imported \"$clipped\""
        else -> if (clipped.isEmpty()) "Saved locally" else "Saved \"$clipped\" locally"
    }
}

internal fun buildOpenReaderMainIntent(
    context: Context,
    nonce: String,
): Intent =
    Intent(context, MainActivity::class.java).apply {
        addFlags(DOCUMENT_MAIN_ACTIVITY_LAUNCH_FLAGS)
        putExtra(EXTRA_OPEN_READER_NONCE, nonce)
    }

internal fun launchReaderFromActivity(
    activity: Activity,
    appContext: Context,
    graph: AppGraph,
    isForegrounded: Boolean,
    entryId: String,
    statusMessage: String,
) {
    if (!isForegrounded) {
        Toast.makeText(appContext, statusMessage, Toast.LENGTH_SHORT).show()
        return
    }
    val nonce = graph.enqueuePendingReaderOpen(entryId = entryId, statusMessage = statusMessage)
    val launchIntent = buildOpenReaderMainIntent(activity, nonce)
    runCatching { activity.startActivity(launchIntent) }
        .onFailure {
            graph.consumePendingReaderOpen(nonce)
            Toast.makeText(appContext, statusMessage, Toast.LENGTH_SHORT).show()
        }
}

@Composable
internal fun DocumentViewImportDialogHost(
    displayName: String,
    isBusy: Boolean,
    willUploadToServer: Boolean,
    onDismissConfirm: () -> Unit,
    onConfirmImport: () -> Unit,
    onCancelInFlight: () -> Unit,
) {
    if (isBusy) {
        DocumentImportProgressDialog(
            displayName = displayName,
            willUploadToServer = willUploadToServer,
            onDismiss = onCancelInFlight,
        )
    } else {
        DocumentImportConfirmationDialog(
            displayName = displayName,
            willUploadToServer = willUploadToServer,
            onDismiss = onDismissConfirm,
            onConfirm = onConfirmImport,
        )
    }
}

@Composable
internal fun DocumentImportConfirmationDialog(
    displayName: String,
    willUploadToServer: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val destinationCopy =
        if (willUploadToServer) {
            "Upload this document to your paired Roche server and add it to your Queue?"
        } else {
            "Save this document locally on this device and add it to your Queue?"
        }
    RocheAlertDialog(
        title = "Import Document?",
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = destinationCopy,
                    color = colors.textPrimary,
                    fontSize = 14.sp,
                )
                Text(
                    text = displayName,
                    color = colors.textMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.5.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp),
            ) {
                Text("Import", color = colors.accentBlue)
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp),
            ) {
                Text("Cancel", color = colors.textSecondary)
            }
        },
    )
}

@Composable
internal fun DocumentImportProgressDialog(
    displayName: String,
    onDismiss: () -> Unit,
    willUploadToServer: Boolean = false,
) {
    val colors = LocalRocheColors.current
    val statusText =
        if (willUploadToServer) {
            "Uploading document to your Roche server…"
        } else {
            "Preparing document for reading…"
        }
    RocheAlertDialog(
        title = "Importing document…",
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = displayName,
                    color = colors.textMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.5.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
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
                        text = statusText,
                        color = colors.textSecondary,
                        fontSize = 12.5.sp,
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp),
            ) {
                Text("Cancel", color = colors.textSecondary)
            }
        },
    )
}
