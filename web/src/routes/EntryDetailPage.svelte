<script lang="ts">
  import { onMount, tick, untrack } from 'svelte';
  import { ApiError } from '../lib/api/client';
  import { endpoints } from '../lib/api/endpoints';
  import type {
    CatalogEntry,
    ConsumptionStatus,
    DiscographyAlbum,
    EntryDetailRichPayload,
    EntryQueueToggleOutcome,
    UpdateEntryRequest,
  } from '../lib/api/types';
  import { returnToEntryBackLabel, safeLocalReturnTo } from '../lib/returnTo';
  import { router } from '../lib/router.svelte';
  import { getCastableYouTubeVideoId, smartTube } from '../lib/cast/smarttube.svelte';
  import {
    dearrow,
    deriveDeArrowToggleState,
  } from '../lib/stores/dearrow.svelte';
  import { modals } from '../lib/stores/modals.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import {
    createDiscardGuard,
    registerUnsavedSurface,
    shouldIgnoreEscapeKey,
  } from '../lib/utils/unsavedChanges';
  import {
    buildEntryActionExternalLinks,
    buildEntryReturnHref,
    buildUnifiedDiscography,
    formatDiscogSummaryCount,
  } from '../lib/utils/entryDetail';
  import {
    entryKindDefaultListSlug,
    entryKindListTitle,
    formatClockDuration,
  } from '../lib/utils/format';
  import { hasOpenAutoPopover, hasOpenModalDialog } from '../lib/utils/popover';
  import { createRouteFetch, watchDataRevision } from '../lib/utils/routeFetch.svelte';
  import { resolveYoutubeThumbnailFallback } from '../lib/utils/thumbnails';
  import { safeHttpHref } from '../lib/utils/urlSecurity';
  import { isUnmodifiedPrimaryClick } from '../lib/utils/video';
  import EntryEditDrawer from '../components/entry/EntryEditDrawer.svelte';
  import EntryHero from '../components/entry/EntryHero.svelte';
  import EntryMusicSections from '../components/entry/EntryMusicSections.svelte';
  import EntrySideRail from '../components/entry/EntrySideRail.svelte';
  import ReaderVideoHero from '../components/reader/ReaderVideoHero.svelte';

  interface Props {
    id: string;
  }

  let { id }: Props = $props();

  const entryFetch = createRouteFetch({
    initialLoading: true,
    fallbackError: 'Unable to load entry.',
  });

  let data = $state<EntryDetailRichPayload | null>(null);
  let loading = $derived(entryFetch.loading);
  let errorMsg = $derived(entryFetch.error);
  let enrichingEntryId = $state<string | null>(null);
  let enrichingGeneration = 0;
  let refreshing = $state(false);
  let editOpen = $state(false);
  let editDirty = $state(false);
  let pendingEnrichReload = $state(false);
  let busy = $state(false);
  let addingKeys = $state<Record<string, boolean>>({});

  let heroRef = $state<EntryHero | null>(null);
  let videoHeroRef = $state<ReturnType<typeof ReaderVideoHero> | null>(null);
  let videoEmbedActive = $state(false);
  let videoResetKey = $state(0);
  let musicSectionsRef = $state<EntryMusicSections | null>(null);

  let enriching = $derived(enrichingEntryId === id);
  let mergePreviewParam = $derived(router.route.query.get('merge_preview') ?? '');
  let editQueryParam = $derived(
    router.route.query.get('edit') === '1' || router.route.query.get('edit') === 'true',
  );

  let defaultListSlug = $derived(data ? entryKindDefaultListSlug(data.detail.entry.kind) : null);
  let rawReturnTo = $derived(router.route.query.get('return_to'));
  let safeReturnTo = $derived(rawReturnTo ? safeLocalReturnTo(rawReturnTo, '') : '');
  let backHref = $derived(
    safeReturnTo || (defaultListSlug ? `/lists/${encodeURIComponent(defaultListSlug)}` : '/lists'),
  );
  let backLabel = $derived.by(() => {
    if (safeReturnTo) {
      return returnToEntryBackLabel(safeReturnTo, (refId) => {
        if (!data) return undefined;
        return (
          data.child_title_plain[refId] ??
          data.detail.parents.find((p) => p.id === refId)?.title ??
          data.detail.children.find((c) => c.id === refId)?.title
        );
      });
    }
    if (defaultListSlug && data) return entryKindListTitle(data.detail.entry.kind);
    return 'All Lists';
  });

  let isArtist = $derived(data?.detail.entry.kind === 'artist');
  let isAlbum = $derived(data?.detail.entry.kind === 'album');
  let showKindEyebrow = $derived.by(() => {
    if (!data) return false;
    const kind = data.detail.entry.kind;
    if (kind === 'artist') return false;
    return backLabel.toLowerCase() !== entryKindListTitle(kind).toLowerCase();
  });

  let isStarred = $derived(Boolean(data?.parent_lists.some((p) => p.slug === 'starred')));
  let entryHref = $derived(safeHttpHref(data?.detail.entry.url));
  let failedHeroThumbSrc = $state<string | null>(null);
  let youtubeVideoId = $derived(
    getCastableYouTubeVideoId(data?.detail.entry.url, data?.detail.entry.kind),
  );
  let readerItemId = $derived(data?.has_reader_item ? data.detail.entry.id : null);
  let dearrowState = $derived.by(() => {
    if (!data) return null;
    const ytFallback = resolveYoutubeThumbnailFallback(data.detail.entry.url, youtubeVideoId);
    return dearrow.resolve({
      videoId: youtubeVideoId,
      url: data.detail.entry.url,
      originalTitle: data.title_plain,
      originalThumbnailUrl: data.detail.entry.thumbnail_url ?? ytFallback,
      titleHtml: data.title_html,
    });
  });
  let canCastYouTube = $derived(Boolean(smartTube.activeDevice && youtubeVideoId));
  let activeTvDeviceName = $derived(smartTube.activeDevice?.name ?? null);
  let entryDurationSeconds = $derived.by(() => {
    const meta = data?.detail.entry.metadata;
    if (!meta) return null;
    if (typeof meta.duration === 'number') return meta.duration;
    if (typeof meta.duration_seconds === 'number') return meta.duration_seconds;
    return null;
  });
  let entryVideoDurationDisplay = $derived(
    youtubeVideoId ? formatClockDuration(entryDurationSeconds) : null,
  );
  let entryVideoFallbackThumb = $derived.by(() => {
    if (!data || !youtubeVideoId) return null;
    const ytFallback = resolveYoutubeThumbnailFallback(data.detail.entry.url, youtubeVideoId);
    const primary = dearrowState?.thumbnailUrl ?? data.detail.entry.thumbnail_url;
    return dearrowState?.fallbackThumbnailUrl ?? (ytFallback && ytFallback !== primary ? ytFallback : null);
  });
  let dearrowToggle = $derived(
    deriveDeArrowToggleState(dearrowState, {
      showTitle: true,
      showThumbnail: !videoEmbedActive,
      failedThumbnailSrc: failedHeroThumbSrc,
    }),
  );
  $effect(() => {
    if (data && dearrowState?.title) {
      router.setTitle(dearrowState.title);
    }
  });
  let albumTracks = $derived(isAlbum ? (data?.tracks ?? []) : []);
  let totalAlbumMs = $derived(
    albumTracks.reduce((sum, t) => sum + (t.duration_ms ?? 0), 0),
  );
  let actionExternalLinks = $derived(
    buildEntryActionExternalLinks(data?.external_links ?? [], {
      isSubscribedFeed: Boolean(data?.is_subscribed_feed),
      entryHref,
    }),
  );

  let artistMusicChildren = $derived.by(() => {
    if (!data || !isArtist) return [] as CatalogEntry[];
    return data.detail.children.filter((c) => c.kind === 'album');
  });

  let artistOtherWorks = $derived.by(() => {
    if (!data || !isArtist) return [] as CatalogEntry[];
    return data.detail.children.filter((c) => c.kind !== 'album' && c.kind !== 'song');
  });

  let unifiedDiscography = $derived.by(() => {
    if (!data || !isArtist) return [];
    return buildUnifiedDiscography(data, artistMusicChildren);
  });

  let discogSummaryCount = $derived(
    formatDiscogSummaryCount(
      artistMusicChildren.length,
      unifiedDiscography.length,
      Boolean(data && data.external_discography.length > 0),
    ),
  );

  function closeEditDrawer(restoreFocus = true): void {
    editOpen = false;
    editDirty = false;
    if (editQueryParam) {
      const nextParams = new URLSearchParams(router.route.query);
      nextParams.delete('edit');
      const qs = nextParams.toString();
      router.navigate(qs ? `${router.pathname}?${qs}` : router.pathname, { replace: true });
    }
    if (pendingEnrichReload) {
      pendingEnrichReload = false;
      void loadEntry(false);
    }
    if (restoreFocus) {
      void tick().then(() => heroRef?.focusEditButton());
    }
  }

  const editDiscardGuard = createDiscardGuard({
    isOpen: () => editOpen,
    isDirty: () => editDirty,
    isBusy: () => busy,
    onConfirmDiscard: () => closeEditDrawer(true),
  });

  async function requestCloseEditDrawer(): Promise<void> {
    await editDiscardGuard.requestClose();
  }

  async function loadEntry(allowAutoEnrich = true): Promise<void> {
    await entryFetch.run(
      (signal) =>
        endpoints.catalog.entryDetail(
          id,
          { merge_preview: mergePreviewParam || undefined },
          signal,
        ),
      {
        onSuccess: (payload) => {
          data = payload;
          router.setTitle(payload.title_plain);
          if (
            allowAutoEnrich &&
            payload.needs_enrich &&
            enrichingEntryId !== payload.detail.entry.id
          ) {
            void runBackgroundEnrich(payload.detail.entry.id);
          }
        },
      },
    );
  }

  async function runBackgroundEnrich(entryId: string): Promise<void> {
    const gen = ++enrichingGeneration;
    enrichingEntryId = entryId;
    try {
      await endpoints.catalog.enrichEntry(entryId);
      if (entryFetch.destroyed || id !== entryId || enrichingGeneration !== gen) return;
      if (editOpen) {
        pendingEnrichReload = true;
      } else {
        await loadEntry(false);
      }
    } catch {
      // Silent best-effort enrichment
    } finally {
      if (enrichingGeneration === gen && enrichingEntryId === entryId) {
        enrichingEntryId = null;
      }
    }
  }

  function handleCastEntryVideo(startSeconds?: number): void {
    if (!data || !youtubeVideoId) return;
    const handoffSec = startSeconds ?? videoHeroRef?.teardownForCast();
    void smartTube.playVideo({
      videoId: youtubeVideoId,
      itemId: readerItemId,
      title: data.title_plain,
      channel: data.detail.entry.creators[0] ?? null,
      startSeconds: handoffSec,
      duration: entryDurationSeconds,
    });
  }

  $effect(() => {
    void id;
    enrichingGeneration += 1;
    enrichingEntryId = null;
    refreshing = false;
    pendingEnrichReload = false;
    editOpen = false;
    editDirty = false;
    failedHeroThumbSrc = null;
    videoEmbedActive = false;
    untrack(() => {
      videoResetKey += 1;
    });
  });

  $effect(() => {
    void id;
    void mergePreviewParam;
    untrack(() => {
      void loadEntry(true);
    });
    return () => entryFetch.abort();
  });

  $effect(() => {
    if (!editOpen || !editDirty) return;
    return registerUnsavedSurface(
      () => editOpen && editDirty,
      () => closeEditDrawer(false),
    );
  });

  $effect(() => {
    if (editQueryParam) {
      editOpen = true;
    }
  });

  watchDataRevision(() => {
    if (editOpen) {
      pendingEnrichReload = true;
    } else {
      void loadEntry(false);
    }
  });

  onMount(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if (
        !shouldIgnoreEscapeKey(e) &&
        editOpen &&
        !modals.anyOpen &&
        !hasOpenModalDialog() &&
        !hasOpenAutoPopover()
      ) {
        e.preventDefault();
        void requestCloseEditDrawer();
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => {
      window.removeEventListener('keydown', onKeyDown);
    };
  });

  async function handleSaveEdit(body: UpdateEntryRequest): Promise<void> {
    if (!data || busy) return;
    busy = true;
    try {
      await endpoints.catalog.updateEntry(data.detail.entry.id, body);
      closeEditDrawer(true);
      toast.show('Saved metadata');
      await loadEntry(false);
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to save entry.', { isError: true });
    } finally {
      busy = false;
    }
  }

  async function handleStarToggle(): Promise<void> {
    if (!data || busy) return;
    const entryId = data.detail.entry.id;
    const entryTitle = dearrowState?.title || data.title_plain;
    const wasStarred = isStarred;
    busy = true;
    let toggled = false;
    try {
      if (wasStarred) {
        await endpoints.catalog.removeListEntry('starred', entryId);
      } else {
        await endpoints.catalog.addListEntry('starred', { entry_id: entryId });
      }
      toggled = true;
      await loadEntry(false);
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to update star.', {
        isError: true,
      });
    } finally {
      busy = false;
    }
    if (toggled) {
      if (wasStarred) {
        toast.show(`Removed '${entryTitle}' from Starred`, {
          onUndo: async () => {
            if (busy) return;
            await endpoints.catalog.addListEntry('starred', { entry_id: entryId });
            if (!entryFetch.destroyed && id === entryId) {
              await loadEntry(false);
            }
          },
        });
      } else {
        toast.show(`Added '${entryTitle}' to Starred`);
      }
    }
  }

  async function handleQueueToggle(): Promise<void> {
    if (!data || busy) return;
    const entryId = data.detail.entry.id;
    busy = true;
    let res: EntryQueueToggleOutcome | null = null;
    try {
      res = await endpoints.catalog.toggleEntryQueue(entryId, {});
      await loadEntry(false);
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to update queue.', { isError: true });
    } finally {
      busy = false;
    }
    if (res) {
      const cleanQueueTitle = res.queue_title;
      if (res.in_queue) {
        toast.show(`Added to ${cleanQueueTitle}`);
      } else {
        toast.show(`Removed from ${cleanQueueTitle}`, {
          onUndo: async () => {
            if (busy) return;
            await endpoints.catalog.toggleEntryQueue(entryId, {});
            if (!entryFetch.destroyed && id === entryId) {
              await loadEntry(false);
            }
          },
        });
      }
    }
  }

  async function handleRefreshMetadata(): Promise<void> {
    if (!data || refreshing || enriching) return;
    const gen = ++enrichingGeneration;
    enrichingEntryId = null;
    refreshing = true;
    try {
      await endpoints.catalog.refreshEntryMetadata(data.detail.entry.id);
      if (entryFetch.destroyed || enrichingGeneration !== gen) return;
      await loadEntry(false);
      if (entryFetch.destroyed || enrichingGeneration !== gen) return;
      heroRef?.resetFailedImage();
      toast.show('Metadata refreshed');
    } catch (err) {
      if (!entryFetch.destroyed && enrichingGeneration === gen) {
        toast.show(err instanceof ApiError ? err.message : 'Unable to refresh metadata.', {
          isError: true,
        });
      }
    } finally {
      if (enrichingGeneration === gen) {
        refreshing = false;
      }
    }
  }

  async function handleLogSubmit(payload: {
    status: ConsumptionStatus;
    notes: string | null;
    rankAfter: boolean;
  }): Promise<boolean> {
    if (!data || busy) return false;
    busy = true;
    try {
      const res = await endpoints.catalog.logEntry(data.detail.entry.id, {
        status: payload.status,
        notes: payload.notes,
        rank_after: payload.rankAfter,
      });
      toast.show('Logged to Diary');
      if (payload.status === 'consumed' && payload.rankAfter && res.rank_slug) {
        const focusId = res.logged.entry.id || data.detail.entry.id;
        router.navigate(
          `/rank/${encodeURIComponent(res.rank_slug)}?focus=${encodeURIComponent(focusId)}`,
        );
      } else {
        await loadEntry(false);
      }
      return true;
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to log activity.', { isError: true });
      return false;
    } finally {
      busy = false;
    }
  }

  async function handleDeleteLog(logId: string): Promise<boolean> {
    if (busy) return false;
    busy = true;
    try {
      await endpoints.catalog.deleteDiaryLog(logId);
      toast.show('Deleted diary entry');
      await loadEntry(false);
      return true;
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to delete log.', { isError: true });
      return false;
    } finally {
      busy = false;
    }
  }

  async function handleAddToList(listSlug: string): Promise<void> {
    if (!data || !listSlug || busy) return;
    busy = true;
    try {
      await endpoints.catalog.addListEntry(listSlug, {
        entry_id: data.detail.entry.id,
      });
      toast.show('Added to list');
      await loadEntry(false);
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to add to list.', { isError: true });
    } finally {
      busy = false;
    }
  }

  async function handleRemoveFromList(listSlug: string, listTitle: string): Promise<void> {
    if (!data || busy) return;
    const entryId = data.detail.entry.id;
    busy = true;
    let removed = false;
    try {
      await endpoints.catalog.removeListEntry(listSlug, entryId);
      removed = true;
      await loadEntry(false);
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to remove from list.', {
        isError: true,
      });
    } finally {
      busy = false;
    }
    if (removed) {
      toast.show(`Removed from ${listTitle}`, {
        onUndo: async () => {
          if (busy) return;
          await endpoints.catalog.addListEntry(listSlug, {
            entry_id: entryId,
          });
          if (!entryFetch.destroyed && id === entryId) {
            await loadEntry(false);
          }
        },
      });
    }
  }

  async function handleAddExternalAlbum(album: DiscographyAlbum, cardKey: string): Promise<void> {
    if (!data || addingKeys[cardKey]) return;
    const artistId = data.detail.entry.id;
    const artistTitle = data.detail.entry.title;
    addingKeys = { ...addingKeys, [cardKey]: true };
    try {
      const identifiers = album.apple_music_id
        ? [{ scheme: 'apple_music', value: album.apple_music_id }]
        : [];
      const created = await endpoints.catalog.upsertEntry({
        kind: 'album',
        title: album.title,
        creators: [artistTitle],
        release_year: album.release_year,
        thumbnail_url: album.thumbnail_url,
        metadata: {
          release_type: album.release_type || 'album',
        },
        identifiers,
      });
      if (entryFetch.destroyed || id !== artistId) return;
      await loadEntry(false);
      if (entryFetch.destroyed || id !== artistId) return;
      toast.show(`Added '${created.title_plain || created.title}' to library`, {
        undoLabel: 'Open →',
        onUndo: () => {
          router.navigate(buildEntryReturnHref(created.id, router.pathname));
        },
      });
      await tick();
      musicSectionsRef?.focusAddedRelease(created.id);
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to add release.', {
        isError: true,
      });
    } finally {
      const next = { ...addingKeys };
      delete next[cardKey];
      addingKeys = next;
    }
  }

  function handleMergePreviewSubmit(query: string): void {
    router.navigate(
      query
        ? `/entries/${encodeURIComponent(id)}?merge_preview=${encodeURIComponent(query)}`
        : `/entries/${encodeURIComponent(id)}`,
    );
  }

  async function handleConfirmMerge(canonicalId: string, canonicalTitle: string): Promise<boolean> {
    if (!data || busy) return false;
    busy = true;
    try {
      await endpoints.catalog.mergeEntry(data.detail.entry.id, canonicalId);
      toast.show(`Merged into '${canonicalTitle}'`);
      router.navigate(`/entries/${encodeURIComponent(canonicalId)}`, { replace: true });
      return true;
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Merge failed.', { isError: true });
      return false;
    } finally {
      busy = false;
    }
  }
</script>

{#if errorMsg}
  <div class="notice notice-error" role="alert">{errorMsg}</div>
{:else if loading && !data}
  <p class="empty">Loading entry…</p>
{:else if data}
  <div class="layout-rail">
    <section
      class="entry-main"
      class:is-reloading={loading}
      aria-busy={loading}
      aria-label="Entry details"
    >
      <EntryHero
        bind:this={heroRef}
        {data}
        displayTitlePlain={dearrowState?.title}
        displayTitleHtml={dearrowState?.titleHtml}
        primaryThumbnailUrl={dearrowState?.thumbnailUrl}
        fallbackThumbnailUrl={dearrowState?.fallbackThumbnailUrl ?? null}
        dearrowCanToggleOriginal={!youtubeVideoId && dearrowToggle.canToggle}
        dearrowShowingOriginal={Boolean(dearrowState?.isShowingOriginal)}
        dearrowOverrideScope={dearrowToggle.scope}
        dearrowOverrideSummary={dearrowToggle.summary}
        onPrimaryThumbnailFailed={(failedSrc) => {
          failedHeroThumbSrc = failedSrc;
        }}
        onToggleDeArrowOriginal={() => {
          if (dearrowState?.videoId) {
            dearrow.toggleShowOriginal(dearrowState.videoId);
          }
        }}
        {backHref}
        {backLabel}
        {isArtist}
        hideHeroArt={Boolean(youtubeVideoId)}
        {isStarred}
        {showKindEyebrow}
        {entryHref}
        {canCastYouTube}
        {activeTvDeviceName}
        onTitleLinkClick={youtubeVideoId
          ? (e) => {
              if (!data) return;
              if (canCastYouTube && isUnmodifiedPrimaryClick(e)) {
                e.preventDefault();
                handleCastEntryVideo(videoHeroRef?.teardownForCast());
                return;
              }
              smartTube.handleYouTubeLinkClick(e, {
                url: data.detail.entry.url,
                kind: data.detail.entry.kind,
                itemId: readerItemId,
                title: data.title_plain,
                channel: data.detail.entry.creators[0] ?? null,
                duration: entryDurationSeconds,
                preferServerResume: Boolean(readerItemId),
              });
              if (e.defaultPrevented) {
                videoHeroRef?.teardownForCast();
              }
            }
          : undefined}
        albumTrackCount={albumTracks.length}
        {totalAlbumMs}
        {discogSummaryCount}
        {actionExternalLinks}
        returnPathname={router.pathname}
        {enriching}
        {refreshing}
        {editOpen}
        {busy}
        onRefreshMetadata={() => void handleRefreshMetadata()}
        onToggleEdit={() => {
          if (editOpen) {
            void requestCloseEditDrawer();
          } else {
            editOpen = true;
          }
        }}
        onStarToggle={() => void handleStarToggle()}
        onQueueToggle={() => void handleQueueToggle()}
      />

      {#if youtubeVideoId}
        <ReaderVideoHero
          bind:this={videoHeroRef}
          bind:embedActive={videoEmbedActive}
          thumbnailUrl={dearrowState?.thumbnailUrl ?? data.detail.entry.thumbnail_url}
          fallbackThumbnailUrl={entryVideoFallbackThumb}
          itemHref={entryHref}
          channelName={null}
          durationDisplay={entryVideoDurationDisplay}
          isYouTubeVideo={true}
          {youtubeVideoId}
          titlePlain={dearrowState?.title ?? data.title_plain}
          itemId={readerItemId}
          durationSeconds={entryDurationSeconds}
          resetKey={videoResetKey}
          {canCastYouTube}
          {activeTvDeviceName}
          dearrowCanToggleOriginal={dearrowToggle.canToggle}
          dearrowShowingOriginal={Boolean(dearrowState?.isShowingOriginal)}
          dearrowOverrideScope={dearrowToggle.scope}
          dearrowOverrideSummary={dearrowToggle.summary}
          onPrimaryThumbnailFailed={(failedSrc) => {
            failedHeroThumbSrc = failedSrc;
          }}
          onToggleDeArrowOriginal={() => {
            if (dearrowState?.videoId) {
              dearrow.toggleShowOriginal(dearrowState.videoId);
            }
          }}
          onCastVideo={(startSeconds) => handleCastEntryVideo(startSeconds)}
          onQueueVideoOnTv={() => {
            if (!data || !youtubeVideoId) return;
            void smartTube.queueVideo({
              videoId: youtubeVideoId,
              itemId: readerItemId,
              title: data.title_plain,
              channel: data.detail.entry.creators[0] ?? null,
            });
          }}
        />
      {/if}

      {#if editOpen}
        <EntryEditDrawer
          entry={data.detail.entry}
          {busy}
          onDirtyChange={(next) => {
            editDirty = next;
          }}
          onSave={handleSaveEdit}
          onCancel={() => void requestCloseEditDrawer()}
        />
      {/if}

      <EntryMusicSections
        bind:this={musicSectionsRef}
        {data}
        {isArtist}
        {albumTracks}
        {unifiedDiscography}
        {artistOtherWorks}
        {discogSummaryCount}
        returnPathname={router.pathname}
        {addingKeys}
        onAddExternalAlbum={(album, key) => void handleAddExternalAlbum(album, key)}
      />
    </section>

    <EntrySideRail
      {data}
      {isArtist}
      {busy}
      {mergePreviewParam}
      onLogSubmit={handleLogSubmit}
      onDeleteLog={handleDeleteLog}
      onReloadEntry={() => loadEntry(false)}
      onAddToList={handleAddToList}
      onRemoveFromList={handleRemoveFromList}
      onMergePreviewSubmit={handleMergePreviewSubmit}
      onConfirmMerge={handleConfirmMerge}
    />
  </div>
{/if}

<style>
  .entry-main.is-reloading {
    opacity: 0.72;
    transition: opacity 0.15s ease;
  }
</style>
