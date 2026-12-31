package com.grayvines.roche

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.ui.components.RocheAlertDialog
import com.grayvines.roche.ui.theme.LocalRocheColors
import java.io.InputStream
import uniffi.roche_core.FeedDocumentSubscriptionTarget
import uniffi.roche_core.FeedType as CoreFeedType
import uniffi.roche_core_ffi.feedExtractDocumentSubscriptionTarget

internal const val MAX_LOCAL_FEED_DOCUMENT_BYTES = 5 * 1024 * 1024
private const val DEFAULT_FEED_DOCUMENT_CONTENT_TYPE = "application/xml"
internal const val ERROR_CANNOT_OPEN_FEED_FILE = "Could not open feed file"
internal const val ERROR_FEED_FILE_TOO_LARGE = "Feed file is too large"
internal const val ERROR_NO_FEED_URL_IN_FILE = "Could not find a feed URL in this file"

internal data class LocalFeedDocumentRequest(
    val uri: Uri,
    val mimeType: String?,
)

internal sealed interface LocalFeedDocumentLoadState {
    data object Loading : LocalFeedDocumentLoadState

    data class Ready(val payload: SharedContentPayload) : LocalFeedDocumentLoadState

    data class Failed(val message: String) : LocalFeedDocumentLoadState

    data object ConsumedFailure : LocalFeedDocumentLoadState
}

internal fun isLocalFeedDocumentViewIntent(action: String?, uriScheme: String?): Boolean =
    action == Intent.ACTION_VIEW && isLocalDocumentScheme(uriScheme)

internal fun extractLocalFeedDocumentViewRequest(intent: Intent?): LocalFeedDocumentRequest? {
    val current = intent ?: return null
    val uri = extractLocalDocumentUri(current) ?: return null
    if (!isLocalFeedDocumentViewIntent(current.action, uri.scheme)) return null
    return LocalFeedDocumentRequest(uri = uri, mimeType = current.type)
}

internal fun mapFeedDocumentTargetToSharePayload(
    target: FeedDocumentSubscriptionTarget
): SharedContentPayload =
    SharedContentPayload(
        url = target.url,
        title = target.title,
        hintedFeedType =
            FeedType.PODCAST.takeIf {
                target.isDirectFeedUrl && target.feedType == CoreFeedType.PODCAST
            },
    )

internal fun resolveLocalFeedDocumentTarget(
    input: InputStream,
    mimeType: String?,
    maxBytes: Int = MAX_LOCAL_FEED_DOCUMENT_BYTES,
): Result<SharedContentPayload> {
    val contentTypeHint =
        mimeType?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_FEED_DOCUMENT_CONTENT_TYPE
    val decoded =
        readBoundedDocumentText(
                input = input,
                maxBytes = maxBytes,
                contentTypeHint = contentTypeHint,
                tooLargeMessage = ERROR_FEED_FILE_TOO_LARGE,
                emptyMessage = ERROR_NO_FEED_URL_IN_FILE,
            )
            .getOrElse { err ->
                return Result.failure(err)
            }
    val target =
        feedExtractDocumentSubscriptionTarget(decoded)?.takeIf { isSyncablePublicUrl(it.url) }
            ?: return Result.failure(IllegalArgumentException(ERROR_NO_FEED_URL_IN_FILE))
    return Result.success(mapFeedDocumentTargetToSharePayload(target))
}

internal fun loadLocalFeedDocumentPayload(
    appContext: Context,
    uri: Uri,
    mimeType: String?,
): Result<SharedContentPayload> {
    val stream =
        openLocalDocumentInputStream(appContext, uri)
            ?: return Result.failure(IllegalArgumentException(ERROR_CANNOT_OPEN_FEED_FILE))
    return resolveLocalFeedDocumentTarget(input = stream, mimeType = mimeType)
}

@Composable
internal fun LocalFeedDocumentDialogHost(
    docState: LocalFeedDocumentLoadState?,
    isBusy: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (SharedContentPayload) -> Unit,
) {
    when (docState) {
        null,
        LocalFeedDocumentLoadState.Loading -> LocalFeedDocumentLoadingDialog(onDismiss = onDismiss)
        is LocalFeedDocumentLoadState.Ready ->
            ShareConfirmationDialog(
                payload = docState.payload,
                isSubscribeFeedTarget = true,
                isBusy = isBusy,
                onDismiss = { if (!isBusy) onDismiss() },
                onConfirm = { onConfirm(docState.payload) },
            )
        is LocalFeedDocumentLoadState.Failed,
        LocalFeedDocumentLoadState.ConsumedFailure -> Unit
    }
}

@Composable
internal fun LocalFeedDocumentLoadingDialog(onDismiss: () -> Unit) {
    val colors = LocalRocheColors.current
    RocheAlertDialog(
        title = "Reading feed file…",
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        text = {
            Row(
                modifier = Modifier.testTag("local_feed_loading_status"),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = colors.accentBlue,
                )
                Text(
                    text = "Inspecting downloaded feed…",
                    color = colors.textSecondary,
                    fontSize = 12.5.sp,
                )
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("local_feed_loading_cancel_btn"),
            ) {
                Text("Cancel", color = colors.textSecondary)
            }
        },
    )
}
