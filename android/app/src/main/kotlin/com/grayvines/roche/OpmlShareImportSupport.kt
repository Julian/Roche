package com.grayvines.roche

import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import com.grayvines.roche.core.copyStreamBounded
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.feeds.MAX_OPML_INPUT_CHARS
import com.grayvines.roche.ui.components.RocheAlertDialog
import com.grayvines.roche.ui.shell.formatErrorDetail
import com.grayvines.roche.ui.theme.LocalRocheColors
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import uniffi.roche_core_ffi.httpDecodeTextBytes

internal const val MAX_OPML_IMPORT_BYTES = MAX_OPML_INPUT_CHARS
private const val OPML_CONTENT_TYPE_HINT = "application/xml"
private const val DEFAULT_OPML_DISPLAY_NAME = "subscriptions.opml"
private const val SCHEME_FILE = "file"
private const val OPML_MAIN_ACTIVITY_LAUNCH_FLAGS =
    Intent.FLAG_ACTIVITY_NEW_TASK or
        Intent.FLAG_ACTIVITY_CLEAR_TOP or
        Intent.FLAG_ACTIVITY_SINGLE_TOP

internal data class OpmlImportRequest(
    val uri: Uri,
    val displayName: String,
)

internal fun readBoundedOpmlText(
    input: InputStream,
    maxBytes: Int = MAX_OPML_IMPORT_BYTES,
): Result<String> = runCatching {
    val out = ByteArrayOutputStream()
    val copied =
        input.use { stream -> copyStreamBounded(stream, out, maxBytes.toLong()) }
            ?: throw IllegalArgumentException("OPML file is too large")
    require(copied > 0L) { "OPML file is empty" }
    val decoded = httpDecodeTextBytes(out.toByteArray(), OPML_CONTENT_TYPE_HINT)
    require(decoded.isNotBlank()) { "OPML file is empty" }
    decoded
}

internal fun extractOpmlImportRequest(
    intent: Intent?,
    displayNameResolver: (Uri) -> String? = { null },
): OpmlImportRequest? {
    val current = intent ?: return null
    val uri =
        current.data
            ?: current.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
            ?: return null
    val queriedName = displayNameResolver(uri)?.trim()?.takeIf { it.isNotEmpty() }
    val fallbackName =
        uri.lastPathSegment?.substringAfterLast('/')?.trim()?.takeIf { it.isNotEmpty() }
    return OpmlImportRequest(
        uri = uri,
        displayName = queriedName ?: fallbackName ?: DEFAULT_OPML_DISPLAY_NAME,
    )
}

internal fun isAllowedOpmlImportUri(appContext: Context, uri: Uri): Boolean =
    when {
        uri.scheme.equals(ContentResolver.SCHEME_CONTENT, ignoreCase = true) ->
            isAllowedSharedUri(appContext, uri)
        uri.scheme.equals(SCHEME_FILE, ignoreCase = true) -> isAllowedOpmlFileUri(appContext, uri)
        else -> false
    }

private fun isAllowedOpmlFileUri(appContext: Context, uri: Uri): Boolean {
    if (!uri.authority.isNullOrEmpty() || uri.userInfo != null || uri.port != -1) return false
    val rawPath = uri.path?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    val canonicalPath = runCatching { File(rawPath).canonicalPath }.getOrNull() ?: return false
    val blockedDirs =
        listOfNotNull(
                appContext.applicationInfo?.dataDir?.let(::File),
                appContext.filesDir,
                appContext.cacheDir,
                appContext.noBackupFilesDir,
                appContext.codeCacheDir,
                appContext.getDatabasePath("roche.db").parentFile,
            )
            .mapNotNull { dir -> runCatching { dir.canonicalPath }.getOrNull() }
    return isAllowedOpmlFilePath(canonicalPath, blockedDirs)
}

private val BLOCKED_SYSTEM_OPML_DIRS = listOf("/proc", "/sys")

internal fun isAllowedOpmlFilePath(
    canonicalPath: String,
    blockedPrivateDirs: List<String>,
): Boolean {
    if (canonicalPath.isBlank()) return false
    val allBlocked = blockedPrivateDirs + BLOCKED_SYSTEM_OPML_DIRS
    return allBlocked.none { dir -> isPathInsideBlockedDir(canonicalPath, dir) }
}

private fun isPathInsideBlockedDir(canonicalPath: String, dir: String): Boolean {
    val normalizedDir = dir.trimEnd(File.separatorChar)
    if (normalizedDir.isEmpty()) return false
    return canonicalPath == normalizedDir ||
        canonicalPath.startsWith("$normalizedDir${File.separatorChar}")
}

internal suspend fun executeConfirmedOpmlImport(
    appContext: Context,
    graph: AppGraph,
    uri: Uri,
): ShareConfirmOutcome {
    if (!isAllowedOpmlImportUri(appContext, uri)) {
        showShareToast(appContext, "Could not open OPML file", Toast.LENGTH_LONG)
        return ShareConfirmOutcome.Finished
    }
    val xmlResult = runSuspendCatching {
        val stream =
            openOpmlInputStream(appContext, uri)
                ?: throw IllegalStateException("Could not open OPML file")
        readBoundedOpmlText(stream).getOrThrow()
    }
    val opmlXml = xmlResult.getOrElse { err ->
        showShareToast(
            appContext,
            "OPML import failed (${formatErrorDetail(err, "could not read file")})",
            Toast.LENGTH_LONG,
        )
        return ShareConfirmOutcome.Finished
    }
    return graph.repository.feeds
        .importOpml(opmlXml)
        .fold(
            onSuccess = { importedCount ->
                enqueueSyncIfConfigured(appContext, graph)
                val message = formatOpmlViewImportMessage(importedCount)
                ShareConfirmOutcome.OpenFeedsTab(statusMessage = message)
            },
            onFailure = { err ->
                showShareToast(
                    appContext,
                    "OPML import failed (${formatErrorDetail(err, "error")})",
                    Toast.LENGTH_LONG,
                )
                ShareConfirmOutcome.Finished
            },
        )
}

internal fun formatOpmlViewImportMessage(importedCount: Int): String =
    when (importedCount) {
        0 -> "No new feeds imported from OPML"
        1 -> "Imported 1 feed from OPML"
        else -> "Imported $importedCount feeds from OPML"
    }

private fun openOpmlInputStream(appContext: Context, uri: Uri): InputStream? =
    when {
        uri.scheme.equals(ContentResolver.SCHEME_CONTENT, ignoreCase = true) ->
            runCatching { appContext.contentResolver.openInputStream(uri) }.getOrNull()
        uri.scheme.equals(SCHEME_FILE, ignoreCase = true) ->
            uri.path
                ?.takeIf { it.isNotBlank() }
                ?.let { path ->
                    runCatching { File(path).inputStream() }.getOrNull()
                }
        else -> null
    }

internal fun buildOpenFeedsTabMainIntent(
    context: Context,
    statusMessage: String,
): Intent =
    Intent(context, MainActivity::class.java).apply {
        addFlags(OPML_MAIN_ACTIVITY_LAUNCH_FLAGS)
        putExtra(MainActivity.EXTRA_OPEN_FEEDS_STATUS_MESSAGE, statusMessage)
    }

internal fun launchFeedsTabFromActivity(
    activity: Activity,
    appContext: Context,
    isForegrounded: Boolean,
    statusMessage: String,
) {
    if (!isForegrounded) {
        Toast.makeText(appContext, statusMessage, Toast.LENGTH_SHORT).show()
        return
    }
    val launchIntent = buildOpenFeedsTabMainIntent(activity, statusMessage)
    runCatching { activity.startActivity(launchIntent) }
        .onFailure { Toast.makeText(appContext, statusMessage, Toast.LENGTH_SHORT).show() }
}

@Composable
internal fun OpmlImportConfirmationDialog(
    displayName: String,
    isBusy: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val confirmLabel = if (isBusy) "Importing…" else "Import"
    RocheAlertDialog(
        title = "Import OPML Subscriptions?",
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Import feed subscriptions from this OPML file?",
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
                if (isBusy) {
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
                            text = "Importing subscriptions…",
                            color = colors.textSecondary,
                            fontSize = 12.5.sp,
                        )
                    }
                }
            }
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
