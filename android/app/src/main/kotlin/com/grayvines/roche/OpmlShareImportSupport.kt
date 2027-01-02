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
import java.nio.file.Files
import java.nio.file.LinkOption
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

internal fun readBoundedDocumentText(
    input: InputStream,
    maxBytes: Int,
    contentTypeHint: String = OPML_CONTENT_TYPE_HINT,
    tooLargeMessage: String = "File is too large",
    emptyMessage: String = "File is empty",
): Result<String> = runCatching {
    val out = ByteArrayOutputStream()
    val copied =
        input.use { stream -> copyStreamBounded(stream, out, maxBytes.toLong()) }
            ?: throw IllegalArgumentException(tooLargeMessage)
    require(copied > 0L) { emptyMessage }
    val decoded = httpDecodeTextBytes(out.toByteArray(), contentTypeHint)
    require(decoded.isNotBlank()) { emptyMessage }
    decoded
}

internal fun readBoundedOpmlText(
    input: InputStream,
    maxBytes: Int = MAX_OPML_IMPORT_BYTES,
): Result<String> =
    readBoundedDocumentText(
        input = input,
        maxBytes = maxBytes,
        contentTypeHint = OPML_CONTENT_TYPE_HINT,
        tooLargeMessage = "OPML file is too large",
        emptyMessage = "OPML file is empty",
    )

internal fun extractLocalDocumentUri(intent: Intent?): Uri? {
    val current = intent ?: return null
    return current.data ?: current.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
}

internal fun isLocalDocumentScheme(scheme: String?): Boolean =
    scheme.equals(ContentResolver.SCHEME_CONTENT, ignoreCase = true) ||
        scheme.equals(SCHEME_FILE, ignoreCase = true)

internal fun extractOpmlImportRequest(
    intent: Intent?,
    displayNameResolver: (Uri) -> String? = { null },
): OpmlImportRequest? {
    val uri = extractLocalDocumentUri(intent) ?: return null
    val queriedName = displayNameResolver(uri)?.trim()?.takeIf { it.isNotEmpty() }
    val fallbackName =
        uri.lastPathSegment?.substringAfterLast('/')?.trim()?.takeIf { it.isNotEmpty() }
    return OpmlImportRequest(
        uri = uri,
        displayName = queriedName ?: fallbackName ?: DEFAULT_OPML_DISPLAY_NAME,
    )
}

internal fun isAllowedLocalDocumentUri(appContext: Context, uri: Uri): Boolean =
    when {
        uri.scheme.equals(ContentResolver.SCHEME_CONTENT, ignoreCase = true) ->
            isAllowedSharedUri(appContext, uri)
        uri.scheme.equals(SCHEME_FILE, ignoreCase = true) ->
            resolveAllowedLocalFile(appContext, uri) != null
        else -> false
    }

internal fun isAllowedOpmlImportUri(appContext: Context, uri: Uri): Boolean =
    isAllowedLocalDocumentUri(appContext, uri)

private fun collectBlockedPrivateDirs(appContext: Context): List<String> {
    val pluralExternalDirs =
        listOfNotNull(
                runCatching { appContext.externalCacheDirs }.getOrNull(),
                runCatching { appContext.getExternalFilesDirs(null) }.getOrNull(),
            )
            .flatMap { dirs -> dirs.filterNotNull() }
    val dirs =
        listOfNotNull(
            appContext.applicationInfo?.dataDir?.let(::File),
            runCatching { appContext.createDeviceProtectedStorageContext().dataDir }.getOrNull(),
            appContext.filesDir,
            appContext.cacheDir,
            appContext.noBackupFilesDir,
            appContext.codeCacheDir,
            appContext.externalCacheDir,
            appContext.getExternalFilesDir(null),
            appContext.getDatabasePath("roche.db").parentFile,
        ) + pluralExternalDirs
    return dirs.mapNotNull { dir -> runCatching { dir.canonicalPath }.getOrNull() }.distinct()
}

private fun resolveAllowedLocalFile(appContext: Context, uri: Uri): File? {
    if (!uri.authority.isNullOrEmpty() || uri.userInfo != null || uri.port != -1) return null
    val rawPath = uri.path?.takeIf { it.isNotEmpty() } ?: return null
    val canonicalFile = runCatching { File(rawPath).canonicalFile }.getOrNull() ?: return null
    val blockedDirs = collectBlockedPrivateDirs(appContext)
    return canonicalFile.takeIf {
        isAllowedLocalFile(canonicalFile = it, blockedPrivateDirs = blockedDirs)
    }
}

private val BLOCKED_SYSTEM_LOCAL_DIRS = listOf("/proc", "/sys", "/dev")

internal fun isAllowedLocalFile(
    canonicalFile: File,
    blockedPrivateDirs: List<String>,
): Boolean =
    isAllowedOpmlFilePath(canonicalFile.path, blockedPrivateDirs) &&
        runCatching { Files.isRegularFile(canonicalFile.toPath(), LinkOption.NOFOLLOW_LINKS) }
            .getOrDefault(false)

internal fun isAllowedOpmlFilePath(
    canonicalPath: String,
    blockedPrivateDirs: List<String>,
): Boolean {
    if (canonicalPath.isBlank()) return false
    val allBlocked = blockedPrivateDirs + BLOCKED_SYSTEM_LOCAL_DIRS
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
            openLocalDocumentInputStream(appContext, uri)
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

internal fun openLocalDocumentInputStream(appContext: Context, uri: Uri): InputStream? =
    when {
        uri.scheme.equals(ContentResolver.SCHEME_CONTENT, ignoreCase = true) ->
            if (isAllowedSharedUri(appContext, uri)) {
                runCatching { appContext.contentResolver.openInputStream(uri) }.getOrNull()
            } else {
                null
            }
        uri.scheme.equals(SCHEME_FILE, ignoreCase = true) ->
            resolveAllowedLocalFile(appContext, uri)?.let { canonicalFile ->
                runCatching {
                    Files.newInputStream(canonicalFile.toPath(), LinkOption.NOFOLLOW_LINKS)
                }
                    .getOrNull()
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
