package com.grayvines.roche.ui.catalog

import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.catalog.MusicTrackLaunchRequest
import com.grayvines.roche.model.EntryKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

sealed interface MusicLaunchEffect {
    data class ProbeOrLaunchMusicAlbum(val draw: CollectionDrawSnapshot) : MusicLaunchEffect

    data class LaunchEnrichedMusicAlbum(val draw: CollectionDrawSnapshot) : MusicLaunchEffect

    data class LaunchMusicTrack(val track: MusicTrackLaunchRequest) : MusicLaunchEffect

    data class OpenExternalUrl(val url: String) : MusicLaunchEffect
}

internal fun CollectionDrawSnapshot.musicResolveKey(): String = entryId.ifBlank {
    "$creator|$title"
}

internal data class CatalogProjections(val catalog: CatalogSnapshot = CatalogSnapshot())

internal class CollectionDrawLauncherFeatureModel(
    private val scope: CoroutineScope,
    private val resolveStreaming: suspend (CollectionDrawSnapshot) -> CollectionDrawSnapshot,
) {
    private var musicResolveJob: Job? = null

    private val _resolvingMusicEntryId = MutableStateFlow<String?>(null)
    val resolvingMusicEntryId: StateFlow<String?> = _resolvingMusicEntryId.asStateFlow()

    private val _musicLaunchEffects =
        MutableSharedFlow<MusicLaunchEffect>(
            replay = 0,
            extraBufferCapacity = EFFECT_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    val musicLaunchEffects: Flow<MusicLaunchEffect> = _musicLaunchEffects.asSharedFlow()

    fun launchCollectionDraw(
        draw: CollectionDrawSnapshot,
        readableEntryIds: Set<String>,
        onOpenReader: (String) -> Unit,
        onOpenList: (String) -> Unit,
        subscribedFeedIds: Set<String> = emptySet(),
        onOpenFeed: ((String) -> Unit)? = null,
    ) {
        val activeResolveKey = _resolvingMusicEntryId.value
        if (draw.isMusicKind && activeResolveKey == draw.musicResolveKey()) return
        if (activeResolveKey != null) cancelPendingResolve()
        if (draw.isMusicKind) {
            _musicLaunchEffects.tryEmit(MusicLaunchEffect.ProbeOrLaunchMusicAlbum(draw))
            return
        }
        val extUrl = draw.primaryExternalUrl
        when {
            onOpenFeed != null &&
                draw.kind == EntryKind.PODCAST &&
                draw.entryId in subscribedFeedIds -> onOpenFeed(draw.entryId)
            draw.entryId in readableEntryIds -> onOpenReader(draw.entryId)
            !extUrl.isNullOrBlank() ->
                _musicLaunchEffects.tryEmit(MusicLaunchEffect.OpenExternalUrl(extUrl))
            draw.collectionId.isNotBlank() -> onOpenList(draw.collectionId)
        }
    }

    fun launchMusicTrack(track: MusicTrackLaunchRequest) {
        if (_resolvingMusicEntryId.value != null) {
            cancelPendingResolve()
        }
        _musicLaunchEffects.tryEmit(MusicLaunchEffect.LaunchMusicTrack(track))
    }

    fun enrichAndLaunchMusicDraw(draw: CollectionDrawSnapshot) {
        if (!draw.isMusicKind) return
        val entryKey = draw.musicResolveKey()
        if (_resolvingMusicEntryId.value == entryKey) return
        musicResolveJob?.cancel()
        _resolvingMusicEntryId.value = entryKey
        musicResolveJob = scope.launch {
            try {
                val resolved = runSuspendCatching {
                    withTimeoutOrNull(ALBUM_RESOLVE_TIMEOUT_MS) { resolveStreaming(draw) }
                }
                val enriched = resolved.getOrNull() ?: draw
                _musicLaunchEffects.tryEmit(MusicLaunchEffect.LaunchEnrichedMusicAlbum(enriched))
            } finally {
                if (_resolvingMusicEntryId.value == entryKey) {
                    _resolvingMusicEntryId.value = null
                }
            }
        }
    }

    fun cancelPendingResolve() {
        musicResolveJob?.cancel()
        musicResolveJob = null
        _resolvingMusicEntryId.value = null
    }

    companion object {
        private const val ALBUM_RESOLVE_TIMEOUT_MS = 5_000L
        private const val EFFECT_BUFFER_CAPACITY = 16
    }
}

internal fun buildCatalogProjections(catalog: CatalogSnapshot): CatalogProjections =
    CatalogProjections(catalog = catalog)
