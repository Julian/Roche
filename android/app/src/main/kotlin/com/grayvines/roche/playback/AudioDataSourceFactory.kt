package com.grayvines.roche.playback

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.grayvines.roche.core.EXTERNAL_BROWSER_USER_AGENT
import com.grayvines.roche.data.remote.AUDIO_MAX_REDIRECTS
import com.grayvines.roche.data.remote.PublicHttpClientConfig
import com.grayvines.roche.data.remote.PublicPinnedDns
import com.grayvines.roche.data.remote.createPublicOkHttpClient
import com.grayvines.roche.data.remote.isCleartextAllowed
import okhttp3.OkHttpClient

@OptIn(UnstableApi::class)
internal fun createAudioDataSourceFactory(
    context: Context,
    baseClient: OkHttpClient? = null,
): DataSource.Factory {
    val audioClient = createAudioOkHttpClient(baseClient = baseClient)
    val okHttpFactory = OkHttpDataSource.Factory(audioClient).setUserAgent(ROCHE_AUDIO_USER_AGENT)
    return DefaultDataSource.Factory(context, okHttpFactory)
}

internal fun createAudioOkHttpClient(
    baseClient: OkHttpClient? = null,
    dns: PublicPinnedDns? = null,
    isCleartextPermitted: (String) -> Boolean = ::isCleartextAllowed,
    maxRedirects: Int = AUDIO_MAX_REDIRECTS,
): OkHttpClient =
    createPublicOkHttpClient(
        baseClient = baseClient,
        config =
            PublicHttpClientConfig(
                dns = dns,
                isCleartextPermitted = isCleartextPermitted,
                connectTimeoutMs = AUDIO_HTTP_CONNECT_TIMEOUT_MS,
                readTimeoutMs = AUDIO_HTTP_READ_TIMEOUT_MS,
                maxRedirects = maxRedirects,
            ),
    )

internal const val ROCHE_AUDIO_USER_AGENT = EXTERNAL_BROWSER_USER_AGENT
internal const val AUDIO_HTTP_CONNECT_TIMEOUT_MS = 15_000
internal const val AUDIO_HTTP_READ_TIMEOUT_MS = 30_000
