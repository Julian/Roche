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
  import { router } from '../lib/router.svelte';
  import { modals } from '../lib/stores/modals.svelte';
  import { refresh } from '../lib/stores/refresh.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import {
    buildEntryReturnHref,
    buildUnifiedDiscography,
    formatDiscogSummaryCount,
  } from '../lib/utils/entryDetail';
  import {
    entryKindDefaultListSlug,
    entryKindListTitle,
    stripMathDelimiters,
  } from '../lib/utils/format';
  import { hasOpenAutoPopover } from '../lib/utils/popover';
  import {
    returnToEntryBackLabel,
    safeHttpHref,
    safeLocalReturnTo,
  } from '../lib/utils/urlSecurity';
  import EntryEditDrawer from '../components/entry/EntryEditDrawer.svelte';
  import EntryHero from '../components/entry/EntryHero.svelte';
  import EntryMusicSections from '../components/entry/EntryMusicSections.svelte';
  import EntrySideRail from '../components/entry/EntrySideRail.svelte';

  interface Props {
    id: string;
  }

  let { id }: Props = $props();

  let data = $state<EntryDetailRichPayload | null>(null);
  let loading = $state(true);
  let errorMsg = $state<string | null>(null);
  let enrichingEntryId = $state<string | null>(null);
  let refreshing = $state(false);
  let editOpen = $state(false);
  let pendingEnrichReload = $state(false);
  let busy = $state(false);
  let addingKeys = $state<Record<string, boolean>>({});
  let failedImages = $state<Record<string, boolean>>({});
  let loadController: AbortController | null = null;
  let destroyed = false;

  let heroRef = $state<EntryHero | null>(null);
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
        const raw =
          data.detail.parents.find((p) => p.id === refId)?.title ??
          data.detail.children.find((c) => c.id === refId)?.title;
        return raw ? stripMathDelimiters(raw) : undefined;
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
  let albumTracks = $derived(isAlbum ? (data?.tracks ?? []) : []);
  let totalAlbumMs = $derived(
    albumTracks.reduce((sum, t) => sum + (t.duration_ms ?? 0), 0),
  );
  let actionExternalLinks = $derived(
    (data?.external_links ?? []).filter((l) => !['Web', 'DOI', 'arXiv'].includes(l.label)),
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

  function markImageFailed(url: string | null | undefined): void {
    if (!url || failedImages[url]) return;
    failedImages = { ...failedImages, [url]: true };
  }

  function closeEditDrawer(restoreFocus = true): void {
    editOpen = false;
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

  async function loadEntry(allowAutoEnrich = true, signal?: AbortSignal): Promise<void> {
    if (destroyed) return;
    let localController: AbortController | null = null;
    if (!signal) {
      loadController?.abort();
      localController = new AbortController();
      loadController = localController;
    }
    const activeSignal = signal ?? localController!.signal;

    loading = true;
    errorMsg = null;
    try {
      const payload = await endpoints.catalog.entryDetail(
        id,
        { merge_preview: mergePreviewParam || undefined },
        activeSignal,
      );
      if (destroyed || activeSignal.aborted) return;
      data = payload;
      router.setTitle(stripMathDelimiters(payload.detail.entry.title));

      if (allowAutoEnrich && payload.needs_enrich && enrichingEntryId !== payload.detail.entry.id) {
        void runBackgroundEnrich(payload.detail.entry.id);
      }
    } catch (err) {
      if (destroyed || (err instanceof DOMException && err.name === 'AbortError')) return;
      errorMsg = err instanceof ApiError ? err.message : 'Unable to load entry.';
    } finally {
      if (!destroyed && !activeSignal.aborted) {
        loading = false;
      }
    }
  }

  async function runBackgroundEnrich(entryId: string): Promise<void> {
    enrichingEntryId = entryId;
    try {
      await endpoints.catalog.enrichEntry(entryId);
      if (!destroyed && id === entryId) {
        if (editOpen) {
          pendingEnrichReload = true;
        } else {
          await loadEntry(false);
        }
      }
    } catch {
      // Silent best-effort enrichment
    } finally {
      if (enrichingEntryId === entryId) {
        enrichingEntryId = null;
      }
    }
  }

  $effect(() => {
    void id;
    void mergePreviewParam;
    editOpen = false;
    failedImages = {};
    loadController?.abort();
    const controller = new AbortController();
    loadController = controller;
    void loadEntry(true, controller.signal);
    return () => controller.abort();
  });

  $effect(() => {
    if (editQueryParam) {
      editOpen = true;
    }
  });

  let lastDataRevision = untrack(() => refresh.dataRevision);
  $effect(() => {
    const rev = refresh.dataRevision;
    if (rev !== lastDataRevision) {
      lastDataRevision = rev;
      untrack(() => {
        if (editOpen) {
          pendingEnrichReload = true;
        } else {
          void loadEntry(false);
        }
      });
    }
  });

  onMount(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape' && editOpen && !modals.anyOpen && !hasOpenAutoPopover()) {
        e.preventDefault();
        closeEditDrawer(true);
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => {
      destroyed = true;
      loadController?.abort();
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
    const entryTitle = stripMathDelimiters(data.detail.entry.title);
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
            if (!destroyed && id === entryId) {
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
      const cleanQueueTitle = stripMathDelimiters(res.queue_title);
      if (res.in_queue) {
        toast.show(`Added to ${cleanQueueTitle}`);
      } else {
        toast.show(`Removed from ${cleanQueueTitle}`, {
          onUndo: async () => {
            if (busy) return;
            await endpoints.catalog.toggleEntryQueue(entryId, {});
            if (!destroyed && id === entryId) {
              await loadEntry(false);
            }
          },
        });
      }
    }
  }

  async function handleRefreshMetadata(): Promise<void> {
    if (!data || refreshing) return;
    refreshing = true;
    failedImages = {};
    try {
      await endpoints.catalog.refreshEntryMetadata(data.detail.entry.id);
      await loadEntry(false);
      toast.show('Metadata refreshed');
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to refresh metadata.', {
        isError: true,
      });
    } finally {
      refreshing = false;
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
      await endpoints.catalog.logConsumption({
        entry_id: data.detail.entry.id,
        status: payload.status,
        notes: payload.notes,
      });
      toast.show('Logged to Diary');
      const slug = defaultListSlug;
      if (payload.status === 'consumed' && payload.rankAfter && slug) {
        router.navigate(
          `/rank/${encodeURIComponent(slug)}?focus=${encodeURIComponent(data.detail.entry.id)}`,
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
      toast.show(`Removed from ${stripMathDelimiters(listTitle)}`, {
        onUndo: async () => {
          if (busy) return;
          await endpoints.catalog.addListEntry(listSlug, {
            entry_id: entryId,
          });
          if (!destroyed && id === entryId) {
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
      if (destroyed || id !== artistId) return;
      await loadEntry(false);
      if (destroyed || id !== artistId) return;
      toast.show(`Added '${stripMathDelimiters(created.title)}' to library`, {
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
      toast.show(`Merged into '${stripMathDelimiters(canonicalTitle)}'`);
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
        {backHref}
        {backLabel}
        {isArtist}
        {isStarred}
        {showKindEyebrow}
        {entryHref}
        albumTrackCount={albumTracks.length}
        {totalAlbumMs}
        {discogSummaryCount}
        {actionExternalLinks}
        returnPathname={router.pathname}
        {enriching}
        {refreshing}
        {editOpen}
        {busy}
        {failedImages}
        onImageFailed={markImageFailed}
        onRefreshMetadata={() => void handleRefreshMetadata()}
        onToggleEdit={() => {
          if (editOpen) {
            closeEditDrawer(false);
          } else {
            editOpen = true;
          }
        }}
        onStarToggle={() => void handleStarToggle()}
        onQueueToggle={() => void handleQueueToggle()}
      />

      {#if editOpen}
        <EntryEditDrawer
          entry={data.detail.entry}
          {busy}
          onSave={handleSaveEdit}
          onCancel={() => closeEditDrawer(true)}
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
        {failedImages}
        onImageFailed={markImageFailed}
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
