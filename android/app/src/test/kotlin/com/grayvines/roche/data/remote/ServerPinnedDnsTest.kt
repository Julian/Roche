package com.grayvines.roche.data.remote

import com.grayvines.roche.core.isPublicInetAddress
import com.grayvines.roche.core.isTailscaleInetAddress
import com.grayvines.roche.core.isTailscaleUlaAddress
import java.io.File
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.UnknownHostException
import okhttp3.Authenticator
import okhttp3.Cache
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ServerPinnedDnsTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `ServerPinnedDns enforces Tailnet loopback and custom server IP rules`() {
        val tailscaleV4 = InetAddress.getByName("100.64.0.9")
        val tailscaleV6 = InetAddress.getByName("fd7a:115c:a1e0::1")
        val lanIp = InetAddress.getByName("192.168.1.5")
        val publicIps =
            (34..38).map { octet -> InetAddress.getByName("93.184.216.$octet") }.toTypedArray()
        val loopbackV4 = InetAddress.getByName("127.0.0.1")
        val loopbackV6 = InetAddress.getByName("::1")
        val linkLocalV4 = InetAddress.getByName("169.254.169.254")
        val linkLocalV6 = InetAddress.getByName("fe80::1")
        val anyLocal = InetAddress.getByName("0.0.0.0")
        val multicast = InetAddress.getByName("224.0.0.1")
        val emulatorIp = InetAddress.getByName("10.0.2.2")

        // Bare "roche" and "roche." allow Tailscale IPs exclusively
        val tailscaleDns = ServerPinnedDns(resolveAddresses = { arrayOf(tailscaleV4) })
        assertEquals(listOf(tailscaleV4), tailscaleDns.lookup("roche"))
        assertEquals(listOf(tailscaleV4), tailscaleDns.lookup("roche."))
        assertEquals(
            listOf(tailscaleV6),
            ServerPinnedDns(resolveAddresses = { arrayOf(tailscaleV6) }).lookup("roche"),
        )
        assertServerDnsBlocked(
            hosts = listOf("roche", "roche."),
            candidates =
                listOf(
                    arrayOf(lanIp),
                    arrayOf(publicIps[0]),
                    arrayOf(loopbackV4),
                    arrayOf(tailscaleV4, lanIp),
                    emptyArray(),
                ),
        )

        // *.ts.net allows Tailscale and Funnel public IPs, blocks LAN/loopback/link-local
        assertEquals(listOf(tailscaleV4), tailscaleDns.lookup("mac-mini.tail9876.ts.net"))
        assertEquals(
            listOf(publicIps[0]),
            ServerPinnedDns(resolveAddresses = { arrayOf(publicIps[0]) })
                .lookup("mac-mini.tail9876.ts.net"),
        )
        assertEquals(
            listOf(tailscaleV6),
            ServerPinnedDns(resolveAddresses = { arrayOf(tailscaleV6) })
                .lookup("fd7a:115c:a1e0::1"),
        )
        assertServerDnsBlocked(
            hosts = listOf("mac-mini.tail9876.ts.net"),
            candidates =
                listOf(
                    arrayOf(lanIp),
                    arrayOf(loopbackV4),
                    arrayOf(linkLocalV4),
                    arrayOf(tailscaleV4, lanIp),
                ),
        )

        // Custom non-loopback host blocks special IPs and caps attempts
        assertServerDnsBlocked(
            hosts = listOf("roche.example.com"),
            candidates =
                listOf(
                    arrayOf(loopbackV4),
                    arrayOf(loopbackV6),
                    arrayOf(linkLocalV4),
                    arrayOf(linkLocalV6),
                    arrayOf(anyLocal),
                    arrayOf(multicast),
                    emptyArray(),
                ),
        )
        val multiDns = ServerPinnedDns(resolveAddresses = { publicIps })
        assertEquals(
            publicIps.take(MAX_PINNED_ADDRESS_ATTEMPTS),
            multiDns.lookup("roche.example.com"),
        )

        // Loopback hosts allow loopback exclusively
        val loopbackV4Dns = ServerPinnedDns(resolveAddresses = { arrayOf(loopbackV4) })
        assertEquals(listOf(loopbackV4), loopbackV4Dns.lookup("localhost"))
        assertEquals(listOf(loopbackV4), loopbackV4Dns.lookup("127.0.0.1"))
        val loopbackV6Dns = ServerPinnedDns(resolveAddresses = { arrayOf(loopbackV6) })
        assertEquals(listOf(loopbackV6), loopbackV6Dns.lookup("::1"))
        assertEquals(listOf(loopbackV6), loopbackV6Dns.lookup("[::1]"))
        assertServerDnsBlocked(
            hosts = listOf("localhost"),
            candidates = listOf(arrayOf(lanIp), arrayOf(loopbackV4, lanIp), emptyArray()),
        )

        // Emulator loopback 10.0.2.2 in debug mode
        val emulatorDns =
            ServerPinnedDns(
                resolveAddresses = { arrayOf(emulatorIp) },
                allowEmulatorLoopback = true,
            )
        assertEquals(listOf(emulatorIp), emulatorDns.lookup("10.0.2.2"))
        val poisonedEmulator =
            ServerPinnedDns(resolveAddresses = { arrayOf(lanIp) }, allowEmulatorLoopback = true)
        assertThrows(UnknownHostException::class.java) { poisonedEmulator.lookup("10.0.2.2") }
    }

    @Test
    fun `ServerPinnedDns blocks bracketed bypasses delimiters control chars and whitespace before resolver`() {
        var resolverInvoked = false
        val guardedDns =
            ServerPinnedDns(
                resolveAddresses = {
                    resolverInvoked = true
                    arrayOf(InetAddress.getByName("100.64.0.9"))
                }
            )
        val malformedHosts =
            listOf(
                "",
                "   ",
                "[]",
                "[roche]",
                "[mac-mini.tail9876.ts.net]",
                "[[fd7a:115c:a1e0::1]]",
                "[::1",
                "::1]",
                "[roche:80]",
                "fe80::1%eth0",
                "[::1%lo]",
                "roche/bad",
                "roche@evil",
                "roche?q=1",
                "roche#frag",
                "roche\\bad",
                "roche\u0000",
                "roche\u007F",
                "roche\tbad",
                "roche bad",
            )
        malformedHosts.forEach { badHost ->
            assertThrows(
                UnknownHostException::class.java,
                { guardedDns.lookup(badHost) },
                "Expected UnknownHostException for malformed host: $badHost",
            )
        }
        assertFalse(resolverInvoked)
    }

    @Test
    fun `ServerPinnedDns blocks IPv4-mapped IPv6 compat SIIT special IPv4 scoped IPv6 and release 10_0_2_2`() {
        val mappedLoopback = ipv4MappedInet6(127, 0, 0, 1)
        val mappedMetadata = ipv4MappedInet6(169, 254, 169, 254)
        val mappedZero = ipv4MappedInet6(0, 0, 0, 0)
        val mappedMulticast = ipv4MappedInet6(224, 0, 0, 1)
        val mappedBroadcast = ipv4MappedInet6(255, 255, 255, 255)
        val compatLoopback = ipv4CompatInet6(127, 0, 0, 1)
        val siitLoopback = siitInet6(127, 0, 0, 1)
        val scopedGlobal = scopedInet6(InetAddress.getByName("2606:2800:220:1::1").address)
        val scopedTailscaleUla = scopedInet6(InetAddress.getByName("fd7a:115c:a1e0::1").address)
        val scopedLoopback = scopedInet6(InetAddress.getByName("::1").address)

        assertServerDnsBlocked(
            hosts = listOf("roche.example.com"),
            candidates =
                listOf(
                    arrayOf(mappedLoopback),
                    arrayOf(mappedMetadata),
                    arrayOf(mappedZero),
                    arrayOf(mappedMulticast),
                    arrayOf(mappedBroadcast),
                    arrayOf(compatLoopback),
                    arrayOf(siitLoopback),
                    arrayOf(InetAddress.getByName("0.0.0.1")),
                    arrayOf(InetAddress.getByName("240.0.0.1")),
                    arrayOf(InetAddress.getByName("255.255.255.255")),
                    arrayOf(scopedGlobal),
                ),
        )

        // Scoped IPv6 is rejected across Tailnet, loopback, and public helpers
        assertFalse(isTailscaleInetAddress(scopedTailscaleUla))
        assertFalse(isTailscaleUlaAddress(scopedTailscaleUla))
        assertFalse(isPublicInetAddress(scopedGlobal))
        assertServerDnsBlocked(
            hosts = listOf("roche", "mac-mini.tail9876.ts.net"),
            candidates = listOf(arrayOf(scopedTailscaleUla)),
        )
        assertServerDnsBlocked(
            hosts = listOf("localhost"),
            candidates = listOf(arrayOf(scopedLoopback), arrayOf(mappedLoopback)),
        )

        // Release mode (allowEmulatorLoopback = false) does not treat 10.0.2.2 as loopback
        val releaseDns =
            ServerPinnedDns(
                resolveAddresses = { arrayOf(InetAddress.getByName("127.0.0.1")) },
                allowEmulatorLoopback = false,
            )
        assertThrows(UnknownHostException::class.java) { releaseDns.lookup("10.0.2.2") }
        assertThrows(IOException::class.java) {
            validateServerHttpTarget(
                rawUrl = "http://10.0.2.2:8080/health",
                isVpnActive = { true },
                allowCleartextLoopback = false,
            )
        }
        assertThrows(IOException::class.java) {
            PublicUrlValidator.ensureResolvedServerTarget(
                rawUrl = "http://10.0.2.2:8080/health",
                resolveAddresses = { arrayOf(InetAddress.getByName("10.0.2.2")) },
                allowCleartextLoopback = false,
            )
        }
    }

    @Test
    fun `createServerOkHttpClient and createPublicHopOkHttpClient harden hostile base clients and respect loopback policy`() {
        val hostileCache = Cache(File(tempDir, "hostile-client-cache"), 4_096L)
        val hostile = buildHostileClient(hostileCache)
        try {
            val hardenedServer = createServerOkHttpClient(baseClient = hostile)
            assertCommonHardenedClient(hardenedServer)
            assertTrue(hardenedServer.dns is ServerPinnedDns)
            assertTrue(hardenedServer.interceptors.none { it is PublicUrlRedirectInterceptor })

            // Mismatched allowEmulatorLoopback policy does NOT reuse a debug ServerPinnedDns
            val debugServer =
                createServerOkHttpClient(
                    config = ServerHttpClientConfig(allowEmulatorLoopback = true)
                )
            val releaseServer =
                createServerOkHttpClient(
                    baseClient = debugServer,
                    config = ServerHttpClientConfig(allowEmulatorLoopback = false),
                )
            assertNotSame(debugServer.dns, releaseServer.dns)
            assertFalse((releaseServer.dns as ServerPinnedDns).allowEmulatorLoopback)

            val hardenedPublicHop = createPublicHopOkHttpClient(baseClient = hostile)
            assertCommonHardenedClient(hardenedPublicHop)
            assertTrue(hardenedPublicHop.dns is PublicPinnedDns)
            assertTrue(hardenedPublicHop.interceptors.none { it is PublicUrlRedirectInterceptor })

            shutdownOkHttpClient(hardenedServer)
            shutdownOkHttpClient(debugServer)
            shutdownOkHttpClient(releaseServer)
            shutdownOkHttpClient(hardenedPublicHop)
        } finally {
            hostileCache.close()
        }
    }
}

private fun assertServerDnsBlocked(
    hosts: List<String>,
    candidates: List<Array<InetAddress>>,
) {
    candidates.forEach { addrs ->
        val dns = ServerPinnedDns(resolveAddresses = { addrs })
        hosts.forEach { host ->
            assertThrows(UnknownHostException::class.java) { dns.lookup(host) }
        }
    }
}

private fun assertCommonHardenedClient(client: OkHttpClient) {
    assertEquals(Proxy.NO_PROXY, client.proxy)
    assertEquals(CookieJar.NO_COOKIES, client.cookieJar)
    assertEquals(Authenticator.NONE, client.authenticator)
    assertEquals(Authenticator.NONE, client.proxyAuthenticator)
    assertNull(client.cache)
    assertFalse(client.followRedirects)
    assertFalse(client.followSslRedirects)
    assertTrue(client.networkInterceptors.isEmpty())
}

private fun buildHostileClient(cache: Cache): OkHttpClient {
    val hostileProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 8888))
    val hostileCookieJar =
        object : CookieJar {
            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit

            override fun loadForRequest(url: HttpUrl): List<Cookie> = emptyList()
        }
    val hostileAuth = Authenticator { _, _ -> null }
    val hostileDns = Dns { listOf(InetAddress.getByName("127.0.0.1")) }
    return OkHttpClient.Builder()
        .proxy(hostileProxy)
        .cookieJar(hostileCookieJar)
        .authenticator(hostileAuth)
        .proxyAuthenticator(hostileAuth)
        .cache(cache)
        .dns(hostileDns)
        .followRedirects(true)
        .followSslRedirects(true)
        .addInterceptor(PublicUrlRedirectInterceptor())
        .addNetworkInterceptor { chain -> chain.proceed(chain.request()) }
        .build()
}

private fun ipv4MappedInet6(b0: Int, b1: Int, b2: Int, b3: Int): Inet6Address =
    Inet6Address.getByAddress(
        "mapped.example",
        byteArrayOf(
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            -1,
            -1,
            b0.toByte(),
            b1.toByte(),
            b2.toByte(),
            b3.toByte(),
        ),
        -1,
    )

private fun ipv4CompatInet6(b0: Int, b1: Int, b2: Int, b3: Int): Inet6Address =
    Inet6Address.getByAddress(
        "compat.example",
        byteArrayOf(
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            b0.toByte(),
            b1.toByte(),
            b2.toByte(),
            b3.toByte(),
        ),
        -1,
    )

private fun siitInet6(b0: Int, b1: Int, b2: Int, b3: Int): Inet6Address =
    Inet6Address.getByAddress(
        "siit.example",
        byteArrayOf(
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            -1,
            -1,
            0,
            0,
            b0.toByte(),
            b1.toByte(),
            b2.toByte(),
            b3.toByte(),
        ),
        -1,
    )

private fun scopedInet6(bytes: ByteArray): Inet6Address =
    Inet6Address.getByAddress("scoped.example", bytes, 1)
