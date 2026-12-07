@file:Suppress("MagicNumber")

package com.grayvines.roche.playback.cast

import android.os.Build
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CastDiscoveryStateTest {
    @Test
    fun `local network permission is required starting on Android 17`() {
        assertFalse(needsLocalNetworkPermission(Build.VERSION_CODES.BAKLAVA))
        assertTrue(needsLocalNetworkPermission(Build.VERSION_CODES.CINNAMON_BUN))
        assertTrue(needsLocalNetworkPermission(Build.VERSION_CODES.CINNAMON_BUN + 1))
    }

    @Test
    fun `resolveNextDiscoveryStatus returns IDLE when unavailable or not scanning`() {
        assertEquals(
            CastDiscoveryStatus.IDLE,
            resolveNextDiscoveryStatus(
                isAvailable = false,
                isScanningRequested = true,
                hasLocalNetworkPermission = false,
                hasRoutes = false,
                isConnectedOrConnecting = false,
                hasTimedOut = false,
            ),
        )
        assertEquals(
            CastDiscoveryStatus.IDLE,
            resolveNextDiscoveryStatus(
                isAvailable = true,
                isScanningRequested = false,
                hasLocalNetworkPermission = false,
                hasRoutes = false,
                isConnectedOrConnecting = false,
                hasTimedOut = false,
            ),
        )
    }

    @Test
    fun `resolveNextDiscoveryStatus gates scanning on local network permission`() {
        assertEquals(
            CastDiscoveryStatus.NEEDS_LOCAL_NETWORK_PERMISSION,
            resolveNextDiscoveryStatus(
                isAvailable = true,
                isScanningRequested = true,
                hasLocalNetworkPermission = false,
                hasRoutes = false,
                isConnectedOrConnecting = false,
                hasTimedOut = false,
            ),
        )
        assertEquals(
            CastDiscoveryStatus.NEEDS_LOCAL_NETWORK_PERMISSION,
            resolveNextDiscoveryStatus(
                isAvailable = true,
                isScanningRequested = true,
                hasLocalNetworkPermission = false,
                hasRoutes = false,
                isConnectedOrConnecting = false,
                hasTimedOut = true,
            ),
        )
    }

    @Test
    fun `resolveNextDiscoveryStatus transitions from SCANNING to NO_DEVICES_FOUND and clears when routes or session arrive`() {
        assertEquals(
            CastDiscoveryStatus.SCANNING,
            resolveNextDiscoveryStatus(
                isAvailable = true,
                isScanningRequested = true,
                hasLocalNetworkPermission = true,
                hasRoutes = false,
                isConnectedOrConnecting = false,
                hasTimedOut = false,
            ),
        )
        assertEquals(
            CastDiscoveryStatus.NO_DEVICES_FOUND,
            resolveNextDiscoveryStatus(
                isAvailable = true,
                isScanningRequested = true,
                hasLocalNetworkPermission = true,
                hasRoutes = false,
                isConnectedOrConnecting = false,
                hasTimedOut = true,
            ),
        )
        assertEquals(
            CastDiscoveryStatus.IDLE,
            resolveNextDiscoveryStatus(
                isAvailable = true,
                isScanningRequested = true,
                hasLocalNetworkPermission = true,
                hasRoutes = true,
                isConnectedOrConnecting = false,
                hasTimedOut = true,
            ),
        )
        assertEquals(
            CastDiscoveryStatus.IDLE,
            resolveNextDiscoveryStatus(
                isAvailable = true,
                isScanningRequested = true,
                hasLocalNetworkPermission = true,
                hasRoutes = false,
                isConnectedOrConnecting = true,
                hasTimedOut = true,
            ),
        )
    }
}
