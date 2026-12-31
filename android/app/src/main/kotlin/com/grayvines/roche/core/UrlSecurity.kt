package com.grayvines.roche.core

import com.grayvines.roche.BuildConfig
import java.net.Inet6Address
import java.net.InetAddress
import uniffi.roche_core_ffi.syncProtocolLimits
import uniffi.roche_core_ffi.urlIsAllowedPublicPort
import uniffi.roche_core_ffi.urlIsDisallowedServerIpBytes
import uniffi.roche_core_ffi.urlIsLoopbackHost
import uniffi.roche_core_ffi.urlIsPublicHost
import uniffi.roche_core_ffi.urlIsPublicIpBytes
import uniffi.roche_core_ffi.urlIsPublicResolvedIpBytes
import uniffi.roche_core_ffi.urlIsSyncableItem
import uniffi.roche_core_ffi.urlIsSyncablePublic
import uniffi.roche_core_ffi.urlIsSyncableTombstone
import uniffi.roche_core_ffi.urlIsTailnetOnlyHost
import uniffi.roche_core_ffi.urlIsTailscaleCgnatIpv4
import uniffi.roche_core_ffi.urlIsTailscaleHostOrIp
import uniffi.roche_core_ffi.urlIsTailscaleIpBytes
import uniffi.roche_core_ffi.urlIsTailscaleUlaBytes
import uniffi.roche_core_ffi.urlSanitizePublicHttp

internal val SYNC_MAX_URL_LEN: Int by lazy { syncProtocolLimits().maxUrlLen.toInt() }

internal fun isAllowedPublicPort(port: Int): Boolean =
    port == -1 || port in 0..UShort.MAX_VALUE.toInt() && urlIsAllowedPublicPort(port.toUShort())

internal fun isSyncablePublicUrl(rawUrl: String): Boolean = urlIsSyncablePublic(rawUrl)

internal fun sanitizePublicHttpUrl(rawUrl: String?): String? = rawUrl?.let(::urlSanitizePublicHttp)

internal fun isSyncableItemUrl(rawUrl: String): Boolean = urlIsSyncableItem(rawUrl)

internal fun isSyncableTombstone(entityType: String, naturalKey: String): Boolean =
    urlIsSyncableTombstone(entityType, naturalKey)

internal fun isPublicHost(rawHost: String): Boolean = urlIsPublicHost(rawHost)

internal fun isScopedIpv6Address(addr: InetAddress): Boolean =
    addr is Inet6Address && (addr.scopeId != 0 || addr.scopedInterface != null)

internal fun isPublicInetAddress(addr: InetAddress): Boolean =
    !isScopedIpv6Address(addr) && urlIsPublicIpBytes(addr.address)

internal fun isPublicResolvedInetAddress(addr: InetAddress): Boolean =
    !isScopedIpv6Address(addr) && urlIsPublicResolvedIpBytes(addr.address)

internal fun isDisallowedServerInetAddress(addr: InetAddress): Boolean =
    isScopedIpv6Address(addr) || urlIsDisallowedServerIpBytes(addr.address)

internal fun isLoopbackHost(
    rawHost: String,
    allowEmulatorLoopback: Boolean = BuildConfig.DEBUG,
): Boolean = urlIsLoopbackHost(rawHost, allowEmulatorLoopback)

internal fun isTailscaleCgnatIpv4(rawHost: String): Boolean = urlIsTailscaleCgnatIpv4(rawHost)

internal fun isTailnetOnlyHost(rawHost: String): Boolean = urlIsTailnetOnlyHost(rawHost)

internal fun isTailscaleHostOrIp(rawHost: String): Boolean = urlIsTailscaleHostOrIp(rawHost)

internal fun isTailscaleInetAddress(addr: InetAddress): Boolean =
    !isScopedIpv6Address(addr) && urlIsTailscaleIpBytes(addr.address)

internal fun isTailscaleUlaAddress(addr: InetAddress): Boolean =
    !isScopedIpv6Address(addr) && urlIsTailscaleUlaBytes(addr.address)
