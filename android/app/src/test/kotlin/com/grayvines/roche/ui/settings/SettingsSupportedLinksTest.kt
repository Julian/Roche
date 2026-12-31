package com.grayvines.roche.ui.settings

import android.content.pm.verify.domain.DomainVerificationUserState
import android.provider.Settings
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SettingsSupportedLinksTest {

    @Test
    fun `summarizeSupportedLinksState counts VERIFIED and SELECTED domains and preserves master switch`() {
        val allNone =
            summarizeSupportedLinksState(
                isLinkHandlingAllowed = true,
                hostToStateMap =
                    mapOf(
                        "podcasts.apple.com" to DomainVerificationUserState.DOMAIN_STATE_NONE,
                        "overcast.fm" to DomainVerificationUserState.DOMAIN_STATE_NONE,
                        "*.blubrry.net" to DomainVerificationUserState.DOMAIN_STATE_NONE,
                    ),
            )
        assertEquals(
            SupportedLinksStatus(
                isLinkHandlingAllowed = true,
                enabledDomainCount = 0,
                totalDomainCount = 3,
            ),
            allNone,
        )

        val mixed =
            summarizeSupportedLinksState(
                isLinkHandlingAllowed = true,
                hostToStateMap =
                    mapOf(
                        "podcasts.apple.com" to DomainVerificationUserState.DOMAIN_STATE_SELECTED,
                        "podcasts.google.com" to DomainVerificationUserState.DOMAIN_STATE_VERIFIED,
                        "overcast.fm" to DomainVerificationUserState.DOMAIN_STATE_NONE,
                        "pca.st" to DomainVerificationUserState.DOMAIN_STATE_NONE,
                    ),
            )
        assertEquals(
            SupportedLinksStatus(
                isLinkHandlingAllowed = true,
                enabledDomainCount = 2,
                totalDomainCount = 4,
            ),
            mixed,
        )

        val disabled =
            summarizeSupportedLinksState(
                isLinkHandlingAllowed = false,
                hostToStateMap =
                    mapOf(
                        "podcasts.apple.com" to DomainVerificationUserState.DOMAIN_STATE_SELECTED
                    ),
            )
        assertEquals(
            SupportedLinksStatus(
                isLinkHandlingAllowed = false,
                enabledDomainCount = 1,
                totalDomainCount = 1,
            ),
            disabled,
        )
    }

    @Test
    fun `formatSupportedLinksSubtitle formats every status branch cleanly`() {
        assertEquals(
            "Choose which podcast & feed links open directly in Roche",
            formatSupportedLinksSubtitle(null),
        )
        assertEquals(
            "Disabled in Android Settings · Tap to allow Roche to open podcast & feed links from browsers",
            formatSupportedLinksSubtitle(
                SupportedLinksStatus(
                    isLinkHandlingAllowed = false,
                    enabledDomainCount = 3,
                    totalDomainCount = 10,
                )
            ),
        )
        assertEquals(
            "Choose which podcast & feed links open directly in Roche",
            formatSupportedLinksSubtitle(
                SupportedLinksStatus(
                    isLinkHandlingAllowed = true,
                    enabledDomainCount = 0,
                    totalDomainCount = 0,
                )
            ),
        )
        assertEquals(
            "0 of 18 podcast & feed domains enabled · Tap to enable under Add link",
            formatSupportedLinksSubtitle(
                SupportedLinksStatus(
                    isLinkHandlingAllowed = true,
                    enabledDomainCount = 0,
                    totalDomainCount = 18,
                )
            ),
        )
        assertEquals(
            "5 of 18 podcast & feed domains enabled · Tap to manage in Open by default",
            formatSupportedLinksSubtitle(
                SupportedLinksStatus(
                    isLinkHandlingAllowed = true,
                    enabledDomainCount = 5,
                    totalDomainCount = 18,
                )
            ),
        )
        assertEquals(
            "All 18 podcast & feed domains enabled",
            formatSupportedLinksSubtitle(
                SupportedLinksStatus(
                    isLinkHandlingAllowed = true,
                    enabledDomainCount = 18,
                    totalDomainCount = 18,
                )
            ),
        )
    }

    @Test
    fun `settings intent specs target Open by default and App Details with package URI`() {
        assertEquals(
            SupportedLinksSettingsIntentSpec(
                action = Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS,
                scheme = "package",
                ssp = "com.grayvines.roche",
            ),
            buildOpenByDefaultSettingsSpec("com.grayvines.roche"),
        )
        assertEquals(
            SupportedLinksSettingsIntentSpec(
                action = Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                scheme = "package",
                ssp = "com.grayvines.roche.debug",
            ),
            buildAppDetailsSettingsSpec("com.grayvines.roche.debug"),
        )
    }
}
