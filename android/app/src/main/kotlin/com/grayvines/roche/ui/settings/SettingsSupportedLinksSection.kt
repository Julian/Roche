package com.grayvines.roche.ui.settings

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.verify.domain.DomainVerificationManager
import android.content.pm.verify.domain.DomainVerificationUserState
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.ui.components.BottomTabIcon
import com.grayvines.roche.ui.components.RocheSectionHeader
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.theme.LocalRocheColors

private const val PACKAGE_URI_SCHEME = "package"
private const val DEFAULT_SUPPORTED_LINKS_SUBTITLE =
    "Choose which podcast & feed links open directly in Roche"
private const val FALLBACK_OPEN_BY_DEFAULT_TOAST =
    "Open Android Settings → Apps → Roche → Open by default"

internal data class SupportedLinksStatus(
    val isLinkHandlingAllowed: Boolean,
    val enabledDomainCount: Int,
    val totalDomainCount: Int,
)

internal data class SupportedLinksSettingsIntentSpec(
    val action: String,
    val scheme: String,
    val ssp: String,
) {
    fun toIntent(): Intent = Intent(action, Uri.fromParts(scheme, ssp, null))
}

internal fun summarizeSupportedLinksState(
    isLinkHandlingAllowed: Boolean,
    hostToStateMap: Map<String, Int>,
): SupportedLinksStatus {
    val enabledCount =
        hostToStateMap.values.count { state ->
            state == DomainVerificationUserState.DOMAIN_STATE_VERIFIED ||
                state == DomainVerificationUserState.DOMAIN_STATE_SELECTED
        }
    return SupportedLinksStatus(
        isLinkHandlingAllowed = isLinkHandlingAllowed,
        enabledDomainCount = enabledCount,
        totalDomainCount = hostToStateMap.size,
    )
}

internal fun formatSupportedLinksSubtitle(status: SupportedLinksStatus?): String =
    when {
        status == null -> DEFAULT_SUPPORTED_LINKS_SUBTITLE
        !status.isLinkHandlingAllowed ->
            "Disabled in Android Settings · Tap to allow Roche to open podcast & feed links from browsers"
        status.totalDomainCount == 0 -> DEFAULT_SUPPORTED_LINKS_SUBTITLE
        status.enabledDomainCount == 0 ->
            "0 of ${status.totalDomainCount} podcast & feed domains enabled · Tap to enable under Add link"
        status.enabledDomainCount < status.totalDomainCount ->
            "${status.enabledDomainCount} of ${status.totalDomainCount} podcast & feed domains enabled · Tap to manage in Open by default"
        else -> "All ${status.totalDomainCount} podcast & feed domains enabled"
    }

internal fun readSupportedLinksStatus(context: Context): SupportedLinksStatus? = runCatching {
    val manager = context.getSystemService(DomainVerificationManager::class.java)
    val userState = manager?.getDomainVerificationUserState(context.packageName)
    userState?.let {
        summarizeSupportedLinksState(
            isLinkHandlingAllowed = it.isLinkHandlingAllowed,
            hostToStateMap = it.hostToStateMap,
        )
    }
}
    .getOrNull()

internal fun buildOpenByDefaultSettingsSpec(packageName: String): SupportedLinksSettingsIntentSpec =
    SupportedLinksSettingsIntentSpec(
        action = Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS,
        scheme = PACKAGE_URI_SCHEME,
        ssp = packageName,
    )

internal fun buildAppDetailsSettingsSpec(packageName: String): SupportedLinksSettingsIntentSpec =
    SupportedLinksSettingsIntentSpec(
        action = Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        scheme = PACKAGE_URI_SCHEME,
        ssp = packageName,
    )

internal fun buildOpenByDefaultSettingsIntent(packageName: String): Intent =
    buildOpenByDefaultSettingsSpec(packageName).toIntent()

internal fun buildAppDetailsSettingsIntent(packageName: String): Intent =
    buildAppDetailsSettingsSpec(packageName).toIntent()

private tailrec fun Context.findActivity(): Activity? =
    when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext?.findActivity()
        else -> null
    }

internal fun openSupportedLinksSettings(context: Context) {
    val hostContext: Context = context.findActivity() ?: context
    val needsNewTaskFlag = hostContext !is Activity
    val openByDefault =
        buildOpenByDefaultSettingsIntent(context.packageName).apply {
            if (needsNewTaskFlag) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    val openedPrimary = runCatching { hostContext.startActivity(openByDefault) }.isSuccess
    if (openedPrimary) return
    val appDetails =
        buildAppDetailsSettingsIntent(context.packageName).apply {
            if (needsNewTaskFlag) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    val openedFallback = runCatching { hostContext.startActivity(appDetails) }.isSuccess
    if (!openedFallback) {
        Toast.makeText(context, FALLBACK_OPEN_BY_DEFAULT_TOAST, Toast.LENGTH_LONG).show()
    }
}

@Composable
internal fun SettingsSupportedLinksSection() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val colors = LocalRocheColors.current
    var status by remember(context) { mutableStateOf(readSupportedLinksStatus(context)) }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                status = readSupportedLinksStatus(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        RocheSectionHeader(label = "Browser & Podcast Links")
        RocheSurfaceCard {
            SettingsDrilldownRow(
                title = "Open Podcast & Feed Links",
                subtitle = formatSupportedLinksSubtitle(status),
                subtitleMaxLines = 3,
                onClick = { openSupportedLinksSettings(context) },
                modifier = Modifier.testTag("open_supported_links_btn"),
            ) {
                BottomTabIcon(tab = AppTab.FEEDS, tint = colors.accentBlue, size = 17.dp)
            }
        }
    }
}
