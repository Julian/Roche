<script lang="ts">
  import { onMount, tick } from 'svelte';
  import { api, ApiError } from '../lib/api/client';
  import type {
    CatalogEntry,
    ConsumptionStatus,
    DiscographyAlbum,
    EntryDetailRichPayload,
    EntryKind,
  } from '../lib/api/types';
  import { router } from '../lib/router.svelte';
  import { modals } from '../lib/stores/modals.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import {
    ALL_SEARCHABLE_KINDS,
    consumptionStatusLabel,
    entryKindDefaultListSlug,
    entryKindLabel,
    entryKindListTitle,
    faviconInitial,
    formatAlbumTotalDuration,
    formatIsoDateInput,
    formatShortDate,
    formatTrackDuration,
    listSlugLabel,
    normalizeUrlInput,
    parseCsvList,
    releaseTypeLabel,
    releaseTypePluralLabel,
    releaseTypeSortRank,
    safeHttpHref,
    safeLocalReturnTo,
    statusBadgeClass,
    stripMathDelimiters,
  } from '../lib/utils/format';
  import { hasOpenAutoPopover } from '../lib/utils/popover';
  import CreatorLinks from '../components/CreatorLinks.svelte';
  import ExternalLinks from '../components/ExternalLinks.svelte';
  import Icons from '../components/Icons.svelte';
  import MathTitle from '../components/MathTitle.svelte';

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
  let pendingEditFocus = $state(false);
  let pendingEnrichReload = $state(false);
  let bioExpanded = $state(false);
  let discogTypeFilter = $state<string>('all');
  let busy = $state(false);
  let addingKeys = $state<Record<string, boolean>>({});
  let failedImages = $state<Record<string, boolean>>({});
  let confirmDeleteLogId = $state<string | null>(null);
  let confirmMergeId = $state<string | null>(null);
  let loadController: AbortController | null = null;
  let destroyed = false;

  let editTriggerBtn = $state<HTMLButtonElement | null>(null);
  let editTitleInput = $state<HTMLInputElement | null>(null);
  let bioEl = $state<HTMLDivElement | null>(null);
  let bioOverflows = $state(false);
  let discogHeadingEl = $state<HTMLHeadingElement | null>(null);

  let enriching = $derived(enrichingEntryId === id);

  // Edit form fields
  let editKind = $state<EntryKind>('book');
  let editTitle = $state('');
  let editCreators = $state('');
  let editPublishedDate = $state('');
  let editReleaseYear = $state('');
  let editSummary = $state('');
  let editUrl = $state('');
  let editDoi = $state('');
  let editArxiv = $state('');
  let editIsbn = $state('');

  // Quick log form in rail
  let logStatus = $state<ConsumptionStatus>('consumed');
  let logNotes = $state('');
  let logRankAfter = $state(true);

  // Add to list form
  let addListSlug = $state('');

  // Merge duplicate preview
  let mergeQuery = $state('');

  // Per-log edit drafts
  let logDrafts = $state<Record<string, { status: ConsumptionStatus; date: string; notes: string }>>({});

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
  function safeDecodeSegment(raw: string): string {
    try {
      return decodeURIComponent(raw);
    } catch {
      return raw;
    }
  }

  let backLabel = $derived.by(() => {
    if (safeReturnTo) {
      const pathOnly = safeReturnTo.split(/[?#]/, 1)[0] ?? '';
      if (pathOnly === '/') return 'Home';
      if (pathOnly === '/queue' || pathOnly.startsWith('/queue/')) return 'Queue';
      if (pathOnly === '/diary' || pathOnly.startsWith('/diary/')) return 'Diary';
      if (pathOnly === '/search' || pathOnly.startsWith('/search/')) return 'Search';
      if (pathOnly === '/lists/starred' || pathOnly === '/starred') return 'Starred';
      if (pathOnly === '/lists') return 'All Lists';
      if (pathOnly.startsWith('/lists/')) {
        const slug = safeDecodeSegment(pathOnly.slice('/lists/'.length).split('/', 1)[0] ?? '');
        return listSlugLabel(slug);
      }
      if (pathOnly === '/boards' || pathOnly.startsWith('/boards/')) return 'Boards';
      if (pathOnly.startsWith('/entries/') && data) {
        const refId = safeDecodeSegment(pathOnly.slice('/entries/'.length).split('/', 1)[0] ?? '');
        const related =
          data.detail.parents.find((p) => p.id === refId) ??
          data.detail.children.find((c) => c.id === refId);
        if (related) return related.title;
      }
      return 'Back';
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
  let hasMultiDisc = $derived(new Set(albumTracks.map((t) => t.disc)).size > 1);
  let actionExternalLinks = $derived(
    (data?.external_links ?? []).filter((l) => !['Web', 'DOI', 'arXiv'].includes(l.label)),
  );

  interface UnifiedDiscogItem {
    key: string;
    source: 'library' | 'external';
    title: string;
    release_year: number | null;
    release_type: string;
    thumbnail_url: string | null;
    child?: CatalogEntry;
    tier?: 'S' | 'A' | 'B' | 'C' | 'D';
    external?: DiscographyAlbum;
  }

  let artistMusicChildren = $derived.by(() => {
    if (!data || !isArtist) return [] as CatalogEntry[];
    return data.detail.children.filter((c) => c.kind === 'album');
  });

  let artistOtherWorks = $derived.by(() => {
    if (!data || !isArtist) return [] as CatalogEntry[];
    return data.detail.children.filter((c) => c.kind !== 'album' && c.kind !== 'song');
  });

  let unifiedDiscography = $derived.by((): UnifiedDiscogItem[] => {
    if (!data || !isArtist) return [];
    const items: UnifiedDiscogItem[] = [];
    for (const child of artistMusicChildren) {
      const rt = data.child_release_types?.[child.id] ?? 'album';
      items.push({
        key: `lib:${child.id}`,
        source: 'library',
        title: child.title,
        release_year: child.release_year,
        release_type: rt,
        thumbnail_url: child.thumbnail_url,
        child,
        tier: data.child_tiers[child.id],
      });
    }
    for (let idx = 0; idx < data.external_discography.length; idx++) {
      const ext = data.external_discography[idx]!;
      items.push({
        key: externalAlbumKey(ext, idx),
        source: 'external',
        title: ext.title,
        release_year: ext.release_year,
        release_type: ext.release_type || 'album',
        thumbnail_url: ext.thumbnail_url,
        external: ext,
      });
    }
    items.sort((a, b) => {
      const ya = a.release_year ?? -1;
      const yb = b.release_year ?? -1;
      if (ya !== yb) return yb - ya;
      const ra = releaseTypeSortRank(a.release_type);
      const rb = releaseTypeSortRank(b.release_type);
      if (ra !== rb) return ra - rb;
      return a.title.toLowerCase().localeCompare(b.title.toLowerCase());
    });
    return items;
  });

  let discogTypeCounts = $derived.by(() => {
    const counts = new Map<string, number>();
    for (const item of unifiedDiscography) {
      const rt = item.release_type || 'album';
      counts.set(rt, (counts.get(rt) ?? 0) + 1);
    }
    return [...counts.entries()].sort(
      (a, b) => releaseTypeSortRank(a[0]) - releaseTypeSortRank(b[0]),
    );
  });

  let visibleDiscography = $derived(
    discogTypeFilter === 'all'
      ? unifiedDiscography
      : unifiedDiscography.filter((item) => item.release_type === discogTypeFilter),
  );

  let discogSummaryCount = $derived.by(() => {
    const total = unifiedDiscography.length;
    const owned = artistMusicChildren.length;
    if (total === 0) return '';
    if (data && data.external_discography.length > 0) {
      return `${owned} of ${total} in library`;
    }
    return `${owned} ${owned === 1 ? 'release' : 'releases'} in library`;
  });

  let artistNotesLogs = $derived(
    isArtist
      ? (data?.detail.log_history ?? []).filter((l) => Boolean(l.notes && l.notes.trim().length > 0))
      : [],
  );

  function externalAlbumKey(album: DiscographyAlbum, idx: number): string {
    if (album.apple_music_id) return `ext:am:${album.apple_music_id}:${idx}`;
    return `ext:${album.release_type || 'album'}:${album.title.toLowerCase()}:${album.release_year ?? ''}:${idx}`;
  }

  function formatReleaseMeta(releaseType: string, releaseYear: number | null, fallbackKind?: EntryKind): string {
    const label = releaseTypeLabel(releaseType, fallbackKind);
    return releaseYear ? `${label} · ${releaseYear}` : label;
  }

  function markImageFailed(url: string | null | undefined): void {
    if (!url || failedImages[url]) return;
    failedImages = { ...failedImages, [url]: true };
  }

  function hasValidImage(url: string | null | undefined): url is string {
    return Boolean(url && !failedImages[url]);
  }

  function entryLinkWithReturn(entryId: string): string {
    const base = `/entries/${encodeURIComponent(entryId)}`;
    const ret = router.pathname;
    return ret ? `${base}?return_to=${encodeURIComponent(ret)}` : base;
  }

  function syncEditForm(payload: EntryDetailRichPayload): void {
    const e = payload.detail.entry;
    editKind = e.kind;
    editTitle = e.title;
    editCreators = e.creators.join(', ');
    editPublishedDate = formatIsoDateInput(e.published_at);
    editReleaseYear = e.release_year ? String(e.release_year) : '';
    editSummary = e.summary ?? '';
    editUrl = e.url ?? '';
    editDoi = e.identifiers.find((i) => i.scheme === 'doi')?.value ?? '';
    editArxiv = e.identifiers.find((i) => i.scheme === 'arxiv')?.value ?? '';
    editIsbn = e.identifiers.find((i) => i.scheme === 'isbn')?.value ?? '';
    addListSlug = payload.available_manual_lists[0]?.slug ?? payload.available_manual_lists[0]?.id ?? '';
    const drafts: typeof logDrafts = {};
    for (const log of payload.detail.log_history) {
      drafts[log.id] = {
        status: log.status,
        date: formatIsoDateInput(log.ts),
        notes: log.notes ?? '',
      };
    }
    logDrafts = drafts;
  }

  async function openEditDrawer(): Promise<void> {
    if (data) syncEditForm(data);
    editOpen = true;
    await tick();
    editTitleInput?.focus();
  }

  function closeEditDrawer(restoreFocus = true): void {
    editOpen = false;
    if (data) syncEditForm(data);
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
      void tick().then(() => editTriggerBtn?.focus());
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
      const qs = mergePreviewParam
        ? `?merge_preview=${encodeURIComponent(mergePreviewParam)}`
        : '';
      const payload = await api.get<EntryDetailRichPayload>(
        `/api/v1/catalog/entries/${encodeURIComponent(id)}/detail${qs}`,
        activeSignal,
      );
      if (destroyed || activeSignal.aborted) return;
      data = payload;
      syncEditForm(payload);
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
      await api.post(`/api/v1/catalog/entries/${encodeURIComponent(entryId)}/enrich`);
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
    mergeQuery = mergePreviewParam;
    editOpen = false;
    pendingEditFocus = false;
    bioExpanded = false;
    bioOverflows = false;
    discogTypeFilter = 'all';
    failedImages = {};
    confirmDeleteLogId = null;
    confirmMergeId = null;
    loadController?.abort();
    const controller = new AbortController();
    loadController = controller;
    void loadEntry(true, controller.signal);
    return () => controller.abort();
  });

  $effect(() => {
    if (editQueryParam) {
      editOpen = true;
      pendingEditFocus = true;
    }
  });

  $effect(() => {
    if (editOpen && pendingEditFocus && editTitleInput) {
      pendingEditFocus = false;
      editTitleInput.focus();
    }
  });

  $effect(() => {
    const el = bioEl;
    const summaryHtml = data?.summary_html;
    if (!isArtist || !el || !summaryHtml) {
      bioOverflows = false;
      return;
    }
    const measure = () => {
      if (bioExpanded) return;
      bioOverflows = el.scrollHeight > el.clientHeight + 2;
    };
    measure();
    if (typeof ResizeObserver === 'undefined') return;
    const observer = new ResizeObserver(measure);
    observer.observe(el);
    return () => observer.disconnect();
  });

  $effect(() => {
    if (logStatus !== 'consumed') {
      logRankAfter = false;
    }
  });

  $effect(() => {
    if (
      discogTypeFilter !== 'all' &&
      !discogTypeCounts.some(([rt]) => rt === discogTypeFilter)
    ) {
      discogTypeFilter = 'all';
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

  async function handleSaveEdit(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    if (!data || busy) return;
    busy = true;
    try {
      const isEditingArtist = editKind === 'artist';
      const yr = editReleaseYear.trim() ? Number.parseInt(editReleaseYear.trim(), 10) : null;
      const cleanUrl = editUrl.trim() ? normalizeUrlInput(editUrl) : null;
      const body: Record<string, unknown> = {
        kind: editKind,
        title: editTitle.trim(),
        summary: editSummary.trim() || null,
        url: cleanUrl,
      };
      if (!isEditingArtist) {
        body.creators = parseCsvList(editCreators);
        body.published_date = editPublishedDate.trim() || null;
        body.release_year = yr && Number.isFinite(yr) ? yr : null;
        body.doi = editDoi.trim() || null;
        body.arxiv_id = editArxiv.trim() || null;
        body.isbn = editIsbn.trim() || null;
      }
      await api.patch(`/api/v1/catalog/entries/${encodeURIComponent(data.detail.entry.id)}`, body);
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
    const entryTitle = data.detail.entry.title;
    const wasStarred = isStarred;
    busy = true;
    let toggled = false;
    try {
      if (wasStarred) {
        await api.delete(`/api/v1/catalog/lists/starred/entries/${encodeURIComponent(entryId)}`);
      } else {
        await api.post('/api/v1/catalog/lists/starred/entries', { entry_id: entryId });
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
            await api.post('/api/v1/catalog/lists/starred/entries', { entry_id: entryId });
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
    let res: { in_queue: boolean; queue_title: string } | null = null;
    try {
      res = await api.post<{ in_queue: boolean; queue_title: string }>(
        `/api/v1/catalog/entries/${encodeURIComponent(entryId)}/queue-toggle`,
        {},
      );
      await loadEntry(false);
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to update queue.', { isError: true });
    } finally {
      busy = false;
    }
    if (res) {
      if (res.in_queue) {
        toast.show(`Added to ${res.queue_title}`);
      } else {
        toast.show(`Removed from ${res.queue_title}`, {
          onUndo: async () => {
            if (busy) return;
            await api.post(`/api/v1/catalog/entries/${encodeURIComponent(entryId)}/queue-toggle`, {});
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
      await api.post(`/api/v1/catalog/entries/${encodeURIComponent(data.detail.entry.id)}/refresh-metadata`);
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

  async function handleLogSubmit(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    if (!data || busy) return;
    busy = true;
    try {
      await api.post('/api/v1/catalog/log', {
        entry_id: data.detail.entry.id,
        status: logStatus,
        notes: logNotes.trim() || null,
      });
      logNotes = '';
      toast.show('Logged to Diary');
      const slug = defaultListSlug;
      if (logStatus === 'consumed' && logRankAfter && slug) {
        router.navigate(
          `/rank/${encodeURIComponent(slug)}?focus=${encodeURIComponent(data.detail.entry.id)}`,
        );
      } else {
        await loadEntry(false);
      }
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to log activity.', { isError: true });
    } finally {
      busy = false;
    }
  }

  async function handleUpdateLog(e: SubmitEvent, logId: string): Promise<void> {
    e.preventDefault();
    const formEl = e.currentTarget as HTMLFormElement | null;
    const draft = logDrafts[logId];
    if (!draft || busy) return;
    const orig = data?.detail.log_history.find((l) => l.id === logId);
    const dateChanged = Boolean(draft.date && draft.date !== formatIsoDateInput(orig?.ts));
    busy = true;
    try {
      await api.patch(`/api/v1/catalog/diary/${encodeURIComponent(logId)}`, {
        status: draft.status,
        ts: dateChanged ? `${draft.date}T12:00:00Z` : undefined,
        notes: draft.notes.trim() || null,
      });
      formEl?.closest('details')?.removeAttribute('open');
      toast.show('Updated diary entry');
      await loadEntry(false);
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to update log.', { isError: true });
    } finally {
      busy = false;
    }
  }

  async function handleDeleteLog(logId: string): Promise<void> {
    if (busy) return;
    busy = true;
    try {
      await api.delete(`/api/v1/catalog/diary/${encodeURIComponent(logId)}`);
      confirmDeleteLogId = null;
      toast.show('Deleted diary entry');
      await loadEntry(false);
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to delete log.', { isError: true });
    } finally {
      busy = false;
    }
  }

  async function handleAddToList(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    if (!data || !addListSlug || busy) return;
    busy = true;
    try {
      await api.post(`/api/v1/catalog/lists/${encodeURIComponent(addListSlug)}/entries`, {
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
      await api.delete(
        `/api/v1/catalog/lists/${encodeURIComponent(listSlug)}/entries/${encodeURIComponent(entryId)}`,
      );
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
          await api.post(`/api/v1/catalog/lists/${encodeURIComponent(listSlug)}/entries`, {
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
      const created = await api.post<{ id: string; title: string }>('/api/v1/catalog/entries', {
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
      toast.show(`Added '${created.title}' to library`, {
        undoLabel: 'Open →',
        onUndo: () => {
          router.navigate(entryLinkWithReturn(created.id));
        },
      });
      await tick();
      const addedLink = document.querySelector<HTMLAnchorElement>(
        `a[data-disco-entry-id="${CSS.escape(created.id)}"]`,
      );
      if (addedLink) {
        addedLink.focus();
      } else {
        discogHeadingEl?.focus();
      }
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

  function handleMergePreviewSubmit(e: SubmitEvent): void {
    e.preventDefault();
    const q = mergeQuery.trim();
    router.navigate(
      q
        ? `/entries/${encodeURIComponent(id)}?merge_preview=${encodeURIComponent(q)}`
        : `/entries/${encodeURIComponent(id)}`,
    );
  }

  async function handleConfirmMerge(canonicalId: string, canonicalTitle: string): Promise<void> {
    if (!data || busy) return;
    busy = true;
    try {
      await api.post(`/api/v1/catalog/entries/${encodeURIComponent(data.detail.entry.id)}/merge`, {
        canonical_id: canonicalId,
      });
      confirmMergeId = null;
      toast.show(`Merged into '${canonicalTitle}'`);
      router.navigate(`/entries/${encodeURIComponent(canonicalId)}`, { replace: true });
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Merge failed.', { isError: true });
    } finally {
      busy = false;
    }
  }

  function trackSpotifyUrl(uri: string | null): string | null {
    if (!uri) return null;
    const tid = uri.replace(/^spotify:track:/, '');
    return /^[A-Za-z0-9]{10,40}$/.test(tid) ? `https://open.spotify.com/track/${tid}` : null;
  }
</script>

{#if errorMsg}
  <div class="notice notice-error" role="alert">{errorMsg}</div>
{:else if loading && !data}
  <p class="empty">Loading entry…</p>
{:else if data}
  {@const entry = data.detail.entry}
  {@const doiVal = entry.identifiers.find((i) => i.scheme === 'doi')?.value}
  {@const arxivVal = entry.identifiers.find((i) => i.scheme === 'arxiv')?.value}
  {@const isbnVal = entry.identifiers.find((i) => i.scheme === 'isbn')?.value}
  {@const showHeroArt = isArtist || hasValidImage(entry.thumbnail_url)}
  {@const hasByline = isArtist
    ? Boolean(data.artist_subtitle || discogSummaryCount)
    : Boolean(entry.creators.length > 0 || entry.release_year || entry.published_at || albumTracks.length > 0)}
  <div class="layout-rail">
    <section
      class="entry-main"
      class:is-reloading={loading}
      aria-busy={loading}
      aria-label="Entry details"
    >
      <div class="list-detail-crumb entry-topbar">
        <nav aria-label="Breadcrumb">
          <a class="reader-back-link" href={backHref}>← {backLabel}</a>
        </nav>
        <div class="entry-topbar-utils">
          {#if data.can_refresh}
            <button
              type="button"
              class="btn btn-small btn-quiet"
              disabled={refreshing}
              aria-busy={refreshing}
              onclick={() => void handleRefreshMetadata()}
            >
              <span class="refresh-icon-wrap" class:is-spinning={refreshing}>
                <Icons name="refresh" size={14} />
              </span>
              <span>{refreshing ? 'Refreshing…' : 'Refresh'}</span>
            </button>
          {/if}
          <button
            bind:this={editTriggerBtn}
            type="button"
            class="btn btn-small btn-quiet"
            aria-expanded={editOpen}
            aria-controls={editOpen ? 'entry-edit-drawer' : undefined}
            aria-label="Edit entry metadata"
            onclick={() => {
              if (editOpen) {
                closeEditDrawer(false);
              } else {
                void openEditDrawer();
              }
            }}
          >
            <Icons name="pencil" size={14} />
            <span>Edit</span>
          </button>
        </div>
      </div>

      {#if enriching || refreshing}
        <div class="notice" role="status">
          {#if refreshing}
            Refreshing {entry.kind === 'artist' ? 'artist metadata & discography' : 'metadata'}…
          {:else if entry.kind === 'artist'}
            Fetching artist bio & discography…
          {:else if entry.kind === 'album'}
            Fetching album artwork & tracklist…
          {:else if entry.kind === 'paper'}
            Discovering paper metadata…
          {:else}
            Refreshing metadata…
          {/if}
        </div>
      {/if}

      <header
        class="entry-hero"
        class:has-art={showHeroArt}
        class:is-artist-hero={isArtist}
      >
        {#if isArtist}
          {#if hasValidImage(entry.thumbnail_url)}
            <img
              class="entry-art is-portrait"
              src={entry.thumbnail_url}
              alt=""
              referrerpolicy="no-referrer"
              onerror={() => markImageFailed(entry.thumbnail_url)}
            />
          {:else}
            <div class="entry-art is-portrait entry-art-monogram" aria-hidden="true">
              {faviconInitial(entry.title)}
            </div>
          {/if}
        {:else if hasValidImage(entry.thumbnail_url)}
          <img
            class="entry-art"
            src={entry.thumbnail_url}
            alt=""
            referrerpolicy="no-referrer"
            onerror={() => markImageFailed(entry.thumbnail_url)}
          />
        {/if}

        <div class="entry-hero-main">
          {#if showKindEyebrow}
            <div class="entry-eyebrow">{entryKindLabel(entry.kind)}</div>
          {/if}

          <h2>
            {#if entryHref}
              <a
                class="entry-title-link"
                href={entryHref}
                target="_blank"
                rel="noopener noreferrer"
              >
                <MathTitle html={data.title_html} text={entry.title} /><span class="title-ext-mark" aria-hidden="true">↗</span>
                <span class="sr-only"> (opens in new tab)</span>
              </a>
            {:else}
              <MathTitle html={data.title_html} text={entry.title} />
            {/if}
          </h2>

          {#if hasByline}
            <div class="entry-byline">
              {#if isArtist}
                {#if data.artist_subtitle}
                  <span class="byline-part">{data.artist_subtitle}</span>
                {/if}
                {#if discogSummaryCount}
                  <span class="byline-part byline-tabular">{discogSummaryCount}</span>
                {/if}
              {:else}
                {#if entry.creators.length > 0}
                  <span class="byline-part">
                    <CreatorLinks
                      creators={entry.creators}
                      artistLinks={data.artist_links}
                      returnTo={router.pathname}
                    />
                  </span>
                {/if}
                {#if entry.release_year}
                  <span class="byline-part byline-tabular">{entry.release_year}</span>
                {:else if entry.published_at}
                  <span class="byline-part">{formatShortDate(entry.published_at)}</span>
                {/if}
                {#if albumTracks.length > 0}
                  <span class="byline-part byline-tabular">
                    {albumTracks.length} {albumTracks.length === 1 ? 'track' : 'tracks'}
                  </span>
                  {#if formatAlbumTotalDuration(totalAlbumMs)}
                    <span class="byline-part byline-tabular">{formatAlbumTotalDuration(totalAlbumMs)}</span>
                  {/if}
                {/if}
              {/if}
            </div>
          {/if}

          {#if !isArtist && data.summary_html}
            <div class="entry-summary reader-prose">{@html data.summary_html}</div>
          {/if}

          <div class="entry-hero-sub" class:is-artist-sub={isArtist}>
            {#if doiVal || arxivVal || isbnVal || data.tags.length > 0}
              <div class="entry-facts" class:is-artist-tags={isArtist}>
                {#if doiVal}
                  <a class="badge" href={`https://doi.org/${encodeURIComponent(doiVal)}`} target="_blank" rel="noopener noreferrer">
                    DOI: {doiVal}<span class="sr-only"> (opens in new tab)</span>
                  </a>
                {/if}
                {#if arxivVal}
                  <a class="badge" href={`https://arxiv.org/abs/${encodeURIComponent(arxivVal)}`} target="_blank" rel="noopener noreferrer">
                    arXiv: {arxivVal}<span class="sr-only"> (opens in new tab)</span>
                  </a>
                {/if}
                {#if isbnVal}
                  <span class="badge">ISBN: {isbnVal}</span>
                {/if}
                {#each data.tags as tag (tag)}
                  <span class="genre-chip">{tag}</span>
                {/each}
              </div>
            {/if}

            <div class="entry-actions">
              {#if data.has_reader_item}
                <a class="btn btn-primary btn-small" href={`/reader/${encodeURIComponent(entry.id)}`}>
                  Open in Reader →
                </a>
              {/if}
              <button
                type="button"
                class="btn btn-small btn-ghost"
                class:is-starred={isStarred}
                aria-pressed={isStarred}
                disabled={busy}
                onclick={() => void handleStarToggle()}
              >
                <span aria-hidden="true">{isStarred ? '★' : '☆'}</span>
                <span>{isStarred ? 'Starred' : 'Star'}</span>
              </button>
              {#if !isArtist}
                <button
                  type="button"
                  class="btn btn-small btn-ghost"
                  class:is-in-queue={Boolean(data.want_queue_slug)}
                  aria-pressed={Boolean(data.want_queue_slug)}
                  disabled={busy}
                  onclick={() => void handleQueueToggle()}
                >
                  <Icons name={data.want_queue_slug ? 'queue_check' : 'queue_add'} size={14} />
                  <span>{data.want_queue_slug ? 'In Queue' : 'Queue'}</span>
                </button>
              {/if}
              {#if actionExternalLinks.length > 0}
                <span class="controls-sep" aria-hidden="true"></span>
                <ExternalLinks links={actionExternalLinks} compact />
              {/if}
            </div>
          </div>
        </div>
      </header>

      {#if isArtist && data.summary_html}
        <section class="artist-bio-block" aria-label="Biography">
          <div
            bind:this={bioEl}
            id="artist-bio-text"
            class="entry-summary reader-prose"
            class:is-clamped={!bioExpanded}
          >
            {@html data.summary_html}
          </div>
          {#if bioOverflows || bioExpanded}
            <button
              type="button"
              class="bio-toggle-btn"
              aria-expanded={bioExpanded}
              aria-controls="artist-bio-text"
              onclick={() => {
                bioExpanded = !bioExpanded;
              }}
            >
              {bioExpanded ? 'Show less' : 'Read more'}
            </button>
          {/if}
        </section>
      {/if}

      {#if editOpen}
        <section id="entry-edit-drawer" class="edit-drawer" aria-label="Edit entry metadata">
          <h3 class="mt-0">Edit Metadata</h3>
          <form class="rail-form" onsubmit={handleSaveEdit}>
            <div class="form-grid">
              <div class="field">
                <label for="edit-title">{editKind === 'artist' ? 'Name' : 'Title'}</label>
                <input
                  bind:this={editTitleInput}
                  id="edit-title"
                  type="text"
                  required
                  bind:value={editTitle}
                />
              </div>
              <div class="field">
                <label for="edit-kind">Type</label>
                <select id="edit-kind" bind:value={editKind}>
                  {#each ALL_SEARCHABLE_KINDS as k (k.value)}
                    <option value={k.value}>{k.label}</option>
                  {/each}
                </select>
              </div>
            </div>
            {#if editKind !== 'artist'}
              <div class="form-grid">
                <div class="field">
                  <label for="edit-creators">Creators (comma-separated)</label>
                  <input id="edit-creators" type="text" bind:value={editCreators} />
                </div>
                <div class="field">
                  <label for="edit-pub-date">Published Date</label>
                  <input
                    id="edit-pub-date"
                    type="text"
                    placeholder="YYYY-MM-DD"
                    bind:value={editPublishedDate}
                    oninput={() => {
                      const m = editPublishedDate.match(/^(\d{4})/);
                      if (m?.[1]) editReleaseYear = m[1];
                    }}
                  />
                </div>
                <div class="field">
                  <label for="edit-year">Year</label>
                  <input id="edit-year" type="number" min="1000" max="2100" bind:value={editReleaseYear} />
                </div>
              </div>
            {/if}
            <div class="field">
              <label for="edit-url">URL</label>
              <input id="edit-url" type="text" inputmode="url" bind:value={editUrl} />
            </div>
            {#if editKind !== 'artist'}
              <div class="form-grid">
                <div class="field">
                  <label for="edit-doi">DOI</label>
                  <input id="edit-doi" type="text" bind:value={editDoi} />
                </div>
                <div class="field">
                  <label for="edit-arxiv">arXiv ID</label>
                  <input id="edit-arxiv" type="text" bind:value={editArxiv} />
                </div>
                <div class="field">
                  <label for="edit-isbn">ISBN</label>
                  <input id="edit-isbn" type="text" bind:value={editIsbn} />
                </div>
              </div>
            {/if}
            <div class="field">
              <label for="edit-summary">{editKind === 'artist' ? 'Bio' : 'Summary'}</label>
              <textarea id="edit-summary" bind:value={editSummary}></textarea>
            </div>
            <div class="flex-row">
              <button type="submit" class="btn btn-primary btn-small" disabled={busy}>
                Save Changes
              </button>
              <button
                type="button"
                class="btn btn-small btn-ghost"
                onclick={() => closeEditDrawer(true)}
              >
                Cancel
              </button>
            </div>
          </form>
        </section>
      {/if}

      {#if albumTracks.length > 0}
        <section aria-labelledby="heading-tracklist">
          <div class="section-head">
            <h3 id="heading-tracklist">Tracklist</h3>
          </div>
          <table class="tracklist">
            <thead>
              <tr>
                <th class="track-num" scope="col">#</th>
                <th scope="col">Title</th>
                <th class="track-dur" scope="col">
                  <Icons name="clock" size={14} />
                  <span class="sr-only">Duration</span>
                </th>
              </tr>
            </thead>
            <tbody>
              {#each albumTracks as track, idx (`${idx}-${track.disc}-${track.number}-${track.title}`)}
                {@const prevDisc = idx > 0 ? albumTracks[idx - 1]?.disc : null}
                {#if hasMultiDisc && track.disc !== prevDisc}
                  <tr class="disc-row"><td colspan="3">Disc {track.disc}</td></tr>
                {/if}
                {@const spUrl = trackSpotifyUrl(track.spotify_uri)}
                <tr>
                  <td class="track-num">{track.number}</td>
                  <td>
                    {#if track.entry_id}
                      <a href={entryLinkWithReturn(track.entry_id)}>{track.title}</a>
                    {:else if spUrl}
                      <a href={spUrl} target="_blank" rel="noopener noreferrer">
                        {track.title}<span class="sr-only"> (opens in new tab)</span>
                      </a>
                    {:else}
                      {track.title}
                    {/if}
                    {#if track.artists.length > 0}
                      <span class="text-faint ml-xs">· {track.artists.join(', ')}</span>
                    {/if}
                  </td>
                  <td class="track-dur">{formatTrackDuration(track.duration_ms)}</td>
                </tr>
              {/each}
            </tbody>
          </table>
        </section>
      {/if}

      {#if isArtist}
        <section class="discography-section" aria-labelledby="heading-discography">
          <div class="section-head">
            <h3 bind:this={discogHeadingEl} id="heading-discography" tabindex="-1">Discography</h3>
            {#if discogSummaryCount}
              <span class="section-meta byline-tabular">{discogSummaryCount}</span>
            {/if}
          </div>

          {#if unifiedDiscography.length === 0}
            <p class="empty disco-empty">
              No releases found for {entry.title} yet.{#if data.can_refresh} Try refreshing metadata to fetch their discography.{/if}
            </p>
          {:else}
            {#if discogTypeCounts.length > 1}
              <div class="pill-bar discog-filter-bar" role="group" aria-label="Filter discography by release type">
                <button
                  type="button"
                  class="pill"
                  class:is-active={discogTypeFilter === 'all'}
                  aria-pressed={discogTypeFilter === 'all'}
                  onclick={() => {
                    discogTypeFilter = 'all';
                  }}
                >
                  All <span class="pill-count">{unifiedDiscography.length}</span>
                </button>
                {#each discogTypeCounts as [rt, count] (rt)}
                  <button
                    type="button"
                    class="pill"
                    class:is-active={discogTypeFilter === rt}
                    aria-pressed={discogTypeFilter === rt}
                    onclick={() => {
                      discogTypeFilter = rt;
                    }}
                  >
                    {releaseTypePluralLabel(rt)} <span class="pill-count">{count}</span>
                  </button>
                {/each}
              </div>
            {/if}

            <ul class="discography-grid">
              {#each visibleDiscography as item (item.key)}
                {#if item.source === 'library' && item.child}
                  {@const child = item.child}
                  <li class="disco-card">
                    <a
                      class="disco-link"
                      href={entryLinkWithReturn(child.id)}
                      data-disco-entry-id={child.id}
                    >
                      {#if hasValidImage(child.thumbnail_url)}
                        <img
                          class="disco-art"
                          src={child.thumbnail_url}
                          alt=""
                          loading="lazy"
                          referrerpolicy="no-referrer"
                          onerror={() => markImageFailed(child.thumbnail_url)}
                        />
                      {:else}
                        <div class="disco-art disco-art-placeholder" aria-hidden="true">
                          {faviconInitial(child.title)}
                        </div>
                      {/if}
                      <div class="disco-body">
                        <div class="disco-title">
                          <MathTitle html={data.child_title_html[child.id]} text={child.title} />
                        </div>
                        <div class="disco-sub byline-tabular">
                          {formatReleaseMeta(item.release_type, child.release_year, child.kind)}
                        </div>
                        <div class="disco-footer">
                          {#if item.tier}
                            <span class="tier-pill tier-{item.tier}">
                              <span class="sr-only">Tier </span>{item.tier}
                            </span>
                          {:else}
                            <span class="disco-status">In library</span>
                          {/if}
                        </div>
                      </div>
                    </a>
                  </li>
                {:else if item.external}
                  {@const album = item.external}
                  {@const isAdding = Boolean(addingKeys[item.key])}
                  {@const typeLbl = releaseTypeLabel(item.release_type)}
                  <li class="disco-card is-external">
                    <button
                      type="button"
                      class="disco-add-card"
                      disabled={isAdding}
                      aria-busy={isAdding}
                      aria-label={`Add ${album.title} (${typeLbl}${album.release_year ? `, ${album.release_year}` : ''}) to library`}
                      onclick={() => void handleAddExternalAlbum(album, item.key)}
                    >
                      {#if hasValidImage(album.thumbnail_url)}
                        <img
                          class="disco-art"
                          src={album.thumbnail_url}
                          alt=""
                          loading="lazy"
                          referrerpolicy="no-referrer"
                          onerror={() => markImageFailed(album.thumbnail_url)}
                        />
                      {:else}
                        <div class="disco-art disco-art-placeholder" aria-hidden="true">
                          {faviconInitial(album.title)}
                        </div>
                      {/if}
                      <div class="disco-body">
                        <div class="disco-title">{album.title}</div>
                        <div class="disco-sub byline-tabular">
                          {formatReleaseMeta(item.release_type, album.release_year)}
                        </div>
                        <div class="disco-footer">
                          <span class="disco-add-cue">
                            {#if isAdding}
                              Adding…
                            {:else}
                              <span aria-hidden="true">+</span> Add to library
                            {/if}
                          </span>
                        </div>
                      </div>
                    </button>
                  </li>
                {/if}
              {/each}
            </ul>
          {/if}
        </section>

        {#if artistOtherWorks.length > 0}
          <section class="discography-section" aria-labelledby="heading-other-works">
            <div class="section-head">
              <h3 id="heading-other-works">Other Works</h3>
              <span class="section-meta byline-tabular">{artistOtherWorks.length}</span>
            </div>
            <ul class="discography-grid">
              {#each artistOtherWorks as child (child.id)}
                {@const tier = data.child_tiers[child.id]}
                <li class="disco-card">
                  <a class="disco-link" href={entryLinkWithReturn(child.id)}>
                    {#if hasValidImage(child.thumbnail_url)}
                      <img
                        class="disco-art"
                        src={child.thumbnail_url}
                        alt=""
                        loading="lazy"
                        referrerpolicy="no-referrer"
                        onerror={() => markImageFailed(child.thumbnail_url)}
                      />
                    {:else}
                      <div class="disco-art disco-art-placeholder" aria-hidden="true">
                        {faviconInitial(child.title)}
                      </div>
                    {/if}
                    <div class="disco-body">
                      <div class="disco-title">
                        <MathTitle html={data.child_title_html[child.id]} text={child.title} />
                      </div>
                      <div class="disco-sub byline-tabular">
                        {formatReleaseMeta(child.kind, child.release_year, child.kind)}
                      </div>
                      <div class="disco-footer">
                        {#if tier}
                          <span class="tier-pill tier-{tier}">
                            <span class="sr-only">Tier </span>{tier}
                          </span>
                        {:else}
                          <span class="disco-status">In library</span>
                        {/if}
                      </div>
                    </div>
                  </a>
                </li>
              {/each}
            </ul>
          </section>
        {/if}
      {:else if data.detail.children.length > 0}
        <section class="discography-section" aria-labelledby="heading-contains">
          <div class="section-head">
            <h3 id="heading-contains">Contains</h3>
            <span class="section-meta byline-tabular">{data.detail.children.length}</span>
          </div>
          <ul class="discography-grid">
            {#each data.detail.children.slice(0, 100) as child (child.id)}
              {@const tier = data.child_tiers[child.id]}
              <li class="disco-card">
                <a class="disco-link" href={entryLinkWithReturn(child.id)}>
                  {#if hasValidImage(child.thumbnail_url)}
                    <img
                      class="disco-art"
                      src={child.thumbnail_url}
                      alt=""
                      loading="lazy"
                      referrerpolicy="no-referrer"
                      onerror={() => markImageFailed(child.thumbnail_url)}
                    />
                  {:else}
                    <div class="disco-art disco-art-placeholder" aria-hidden="true">
                      {faviconInitial(child.title)}
                    </div>
                  {/if}
                  <div class="disco-body">
                    <div class="disco-title">
                      <MathTitle html={data.child_title_html[child.id]} text={child.title} />
                    </div>
                    <div class="disco-sub byline-tabular">
                      {formatReleaseMeta(child.kind, child.release_year, child.kind)}
                    </div>
                    <div class="disco-footer">
                      {#if tier}
                        <span class="tier-pill tier-{tier}">
                          <span class="sr-only">Tier </span>{tier}
                        </span>
                      {:else}
                        <span class="disco-status">In library</span>
                      {/if}
                    </div>
                  </div>
                </a>
              </li>
            {/each}
          </ul>
          {#if data.detail.children.length > 100}
            <p class="meta mt-sm">Showing first 100 of {data.detail.children.length} items.</p>
          {/if}
        </section>
      {/if}
    </section>

    <aside class="entry-rail" aria-label={isArtist ? 'Rankings and lists' : 'Rankings, diary, and lists'}>
      {#if data.appearances.length > 0}
        <section class="rail-block rail-card" aria-labelledby="rail-heading-rankings">
          <h3 id="rail-heading-rankings" class="mt-0">Rankings</h3>
          <ul class="rail-simple-list">
            {#each data.appearances as app (app.slug)}
              {@const canRankApp = app.rank !== null ? app.total >= 2 : app.total >= 1}
              <li class="ranking-app-row">
                <div>
                  <a href={`/lists/${encodeURIComponent(app.slug)}`}>{app.title}</a>
                  <div class="text-faint ranking-sub byline-tabular">
                    {#if app.rank !== null}
                      #{app.rank} of {app.total}
                    {:else if app.total > 0}
                      Unranked · {app.total} in list
                    {:else}
                      Not yet ranked
                    {/if}
                  </div>
                </div>
                <div class="flex-row flex-center">
                  {#if app.tier}
                    <span class="tier-pill tier-{app.tier}">
                      <span class="sr-only">Tier </span>{app.tier}
                    </span>
                  {/if}
                  {#if canRankApp}
                    <a
                      class="btn btn-small btn-ghost"
                      aria-label={`Rank in ${app.title}`}
                      href={`/rank/${encodeURIComponent(app.slug)}?focus=${encodeURIComponent(entry.id)}`}
                    >
                      Rank
                    </a>
                  {/if}
                </div>
              </li>
            {/each}
          </ul>
        </section>
      {/if}

      {#if !isArtist}
        <section class="rail-block rail-card" aria-labelledby="rail-heading-diary">
          <h3 id="rail-heading-diary" class="mt-0">Diary ({data.detail.total_log_count})</h3>
          {#if data.detail.log_history.length > 0}
            <ul class="rail-simple-list mb-md">
              {#each data.detail.log_history as log (log.id)}
                {@const draft = logDrafts[log.id]}
                {@const logStatusText = consumptionStatusLabel(log.status)}
                {@const logDateText = formatShortDate(log.ts)}
                <li class="log-hist-row">
                  <div class="flex-row flex-center">
                    <span class="badge {statusBadgeClass(log.status)}">{logStatusText}</span>
                    <span class="text-faint">{logDateText}</span>
                    {#if confirmDeleteLogId === log.id}
                      <span class="inline-confirm ml-auto">
                        <button
                          type="button"
                          class="btn btn-small btn-danger"
                          disabled={busy}
                          onclick={() => void handleDeleteLog(log.id)}
                        >
                          Delete
                        </button>
                        <button
                          type="button"
                          class="btn btn-small btn-ghost"
                          disabled={busy}
                          onclick={() => {
                            confirmDeleteLogId = null;
                          }}
                        >
                          Cancel
                        </button>
                      </span>
                    {:else}
                      <button
                        type="button"
                        class="btn btn-small btn-ghost btn-danger-quiet ml-auto"
                        disabled={busy}
                        aria-label={`Delete ${logStatusText} log from ${logDateText}`}
                        onclick={() => {
                          confirmDeleteLogId = log.id;
                        }}
                      >
                        <span aria-hidden="true">×</span>
                      </button>
                    {/if}
                  </div>
                  {#if log.notes}
                    <p class="log-notes">{log.notes}</p>
                  {/if}
                  {#if draft}
                    <details class="log-edit-details">
                      <summary>Edit<span class="sr-only"> {logStatusText} log from {logDateText}</span></summary>
                      <form class="rail-form mt-sm" onsubmit={(e) => void handleUpdateLog(e, log.id)}>
                        <div class="field">
                          <label for={`log-st-${log.id}`}>Status</label>
                          <select id={`log-st-${log.id}`} bind:value={draft.status}>
                            <option value="consumed">Finished</option>
                            <option value="started">Started</option>
                            <option value="abandoned">Skipped</option>
                          </select>
                        </div>
                        <div class="field">
                          <label for={`log-dt-${log.id}`}>Date</label>
                          <input id={`log-dt-${log.id}`} type="date" bind:value={draft.date} />
                        </div>
                        <div class="field">
                          <label for={`log-nt-${log.id}`}>Notes</label>
                          <textarea id={`log-nt-${log.id}`} class="textarea-compact" bind:value={draft.notes}></textarea>
                        </div>
                        <button type="submit" class="btn btn-primary btn-small" disabled={busy}>Save</button>
                      </form>
                    </details>
                  {/if}
                </li>
              {/each}
            </ul>
          {/if}

          <form class="rail-form" onsubmit={handleLogSubmit}>
            <div class="field">
              <label for="entry-log-status">Log Activity</label>
              <select id="entry-log-status" bind:value={logStatus}>
                <option value="consumed">Finished</option>
                <option value="started">Started</option>
                <option value="abandoned">Skipped</option>
              </select>
            </div>
            <div class="field">
              <label for="entry-log-notes">Notes (optional)</label>
              <textarea id="entry-log-notes" class="textarea-compact" bind:value={logNotes}></textarea>
            </div>
            <div class="field field-check">
              <input
                id="entry-log-rank"
                type="checkbox"
                bind:checked={logRankAfter}
                disabled={logStatus !== 'consumed'}
              />
              <label for="entry-log-rank">Rank immediately</label>
            </div>
            <button type="submit" class="btn btn-primary btn-small" disabled={busy}>Log</button>
          </form>
        </section>
      {:else if artistNotesLogs.length > 0}
        <section class="rail-block rail-card" aria-labelledby="rail-heading-notes">
          <h3 id="rail-heading-notes" class="mt-0">Notes</h3>
          <ul class="rail-simple-list">
            {#each artistNotesLogs as log (log.id)}
              <li class="log-hist-row">
                <div class="text-faint ranking-sub">{formatShortDate(log.ts)}</div>
                <p class="log-notes">{log.notes}</p>
              </li>
            {/each}
          </ul>
        </section>
      {/if}

      <section class="rail-block rail-card" aria-labelledby="rail-heading-lists">
        <h3 id="rail-heading-lists" class="mt-0">Lists</h3>
        {#if data.parent_lists.length > 0}
          <ul class="rail-simple-list mb-md">
            {#each data.parent_lists as pl (pl.id)}
              <li class="ranking-app-row">
                <a href={`/lists/${encodeURIComponent(pl.slug)}`}>{pl.title}</a>
                {#if pl.is_editable_manual}
                  <button
                    type="button"
                    class="btn btn-small btn-ghost btn-danger-quiet"
                    disabled={busy}
                    aria-label={`Remove from ${pl.title}`}
                    onclick={() => void handleRemoveFromList(pl.slug, pl.title)}
                  >
                    <span aria-hidden="true">×</span>
                  </button>
                {/if}
              </li>
            {/each}
          </ul>
        {:else}
          <p class="meta mb-sm">Not in any custom lists.</p>
        {/if}

        {#if data.available_manual_lists.length > 0}
          <form class="flex-row" onsubmit={handleAddToList}>
            <label for="entry-add-list-select" class="sr-only">Add to list</label>
            <select id="entry-add-list-select" class="flex-1" bind:value={addListSlug}>
              {#each data.available_manual_lists as col (col.id)}
                <option value={col.slug ?? col.id}>{col.title}</option>
              {/each}
            </select>
            <button type="submit" class="btn btn-small btn-ghost" disabled={busy}>Add</button>
          </form>
        {/if}
      </section>

      <div class="rail-block rail-utility-block">
        <details class="editorial-panel rail-editorial-panel rail-merge-panel" open={Boolean(mergePreviewParam)}>
          <summary>Merge Duplicate…</summary>
          <form class="rail-form" onsubmit={handleMergePreviewSubmit}>
            <div class="field">
              <label for="merge-target-q">Canonical Entry Title or ID</label>
              <input
                id="merge-target-q"
                type="text"
                placeholder="Search target work…"
                bind:value={mergeQuery}
              />
            </div>
            <button type="submit" class="btn btn-small btn-ghost">Preview Merge</button>
          </form>

          {#if data.merge_preview_error}
            <div class="notice notice-error mt-sm" role="alert">{data.merge_preview_error}</div>
          {:else if data.merge_preview}
            {@const target = data.merge_preview}
            <div class="merge-preview-box mt-sm">
              <p class="meta mb-sm">
                Merge into <strong>{target.entry.title}</strong> ({entryKindLabel(target.entry.kind)},
                {target.total_log_count} logs)
              </p>
              {#if confirmMergeId === target.entry.id}
                <p class="meta mb-sm">This cannot be undone. Proceed with merge?</p>
                <div class="flex-row">
                  <button
                    type="button"
                    class="btn btn-danger btn-small"
                    disabled={busy}
                    onclick={() => void handleConfirmMerge(target.entry.id, target.entry.title)}
                  >
                    Yes, Merge
                  </button>
                  <button
                    type="button"
                    class="btn btn-ghost btn-small"
                    disabled={busy}
                    onclick={() => {
                      confirmMergeId = null;
                    }}
                  >
                    Cancel
                  </button>
                </div>
              {:else}
                <button
                  type="button"
                  class="btn btn-primary btn-small"
                  disabled={busy}
                  onclick={() => {
                    confirmMergeId = target.entry.id;
                  }}
                >
                  Confirm Merge
                </button>
              {/if}
            </div>
          {/if}
        </details>
      </div>
    </aside>
  </div>
{/if}

<style>
  .entry-main.is-reloading {
    opacity: 0.72;
    transition: opacity 0.15s ease;
  }

  .entry-topbar {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.75rem;
    flex-wrap: wrap;
  }

  .entry-topbar-utils {
    display: flex;
    align-items: center;
    gap: 0.25rem;
  }

  .btn-quiet {
    background: transparent;
    border-color: transparent;
    color: var(--ink-faint);
  }

  .btn-quiet:hover:not(:disabled) {
    background: var(--paper-deep);
    border-color: var(--rule-soft);
    color: var(--ink);
  }

  .refresh-icon-wrap {
    display: inline-flex;
    align-items: center;
  }

  .refresh-icon-wrap.is-spinning {
    animation: spin-refresh 0.85s linear infinite;
  }

  @keyframes spin-refresh {
    from {
      transform: rotate(0deg);
    }
    to {
      transform: rotate(360deg);
    }
  }

  .entry-hero {
    display: grid;
    grid-template-columns: 1fr;
    gap: 1.35rem;
    margin-bottom: 1.5rem;
    align-items: start;
  }

  .entry-hero.has-art {
    grid-template-columns: 10.5rem minmax(0, 1fr);
  }

  .entry-hero.is-artist-hero {
    grid-template-columns: 8.75rem minmax(0, 1fr);
    align-items: center;
    gap: 1.4rem;
    margin-bottom: 1.25rem;
  }

  .entry-art {
    width: 10.5rem;
    height: auto;
    max-height: 15rem;
    object-fit: cover;
    border-radius: 3px;
    border: 1px solid var(--rule);
    box-shadow: 0 6px 18px var(--shadow-art);
  }

  .entry-art.is-portrait {
    width: 8.75rem;
    height: 8.75rem;
    aspect-ratio: 1;
    border-radius: 50%;
    object-position: center 20%;
  }

  .entry-art-monogram {
    display: flex;
    align-items: center;
    justify-content: center;
    background: var(--paper-deep);
    color: var(--ink-faint);
    font-family: var(--display);
    font-style: italic;
    font-size: 2.8rem;
    user-select: none;
  }

  .entry-eyebrow {
    font-size: 0.7rem;
    font-weight: 600;
    letter-spacing: 0.09em;
    text-transform: uppercase;
    color: var(--ink-faint);
    margin-bottom: 0.25rem;
  }

  .entry-hero-main h2 {
    font-size: clamp(1.75rem, 2.6vw, 2.25rem);
    line-height: 1.15;
    letter-spacing: -0.015em;
    margin: 0 0 0.35rem;
  }

  .entry-title-link {
    color: inherit;
    text-decoration: none;
  }

  .entry-title-link:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .title-ext-mark {
    font-size: 0.52em;
    vertical-align: 0.28em;
    margin-left: 0.24em;
    color: var(--ink-faint);
  }

  .entry-byline {
    display: flex;
    flex-wrap: wrap;
    align-items: baseline;
    gap: 0.25rem 0;
    font-size: 0.94rem;
    color: var(--ink-soft);
    margin-bottom: 0.65rem;
  }

  .byline-part + .byline-part::before {
    content: '·';
    margin: 0 0.45rem;
    color: var(--ink-faint);
  }

  .byline-tabular {
    font-variant-numeric: lining-nums tabular-nums;
    font-feature-settings: 'lnum' 1, 'tnum' 1;
  }

  .artist-bio-block {
    margin-bottom: 1.6rem;
    padding-top: 0.2rem;
    max-width: var(--prose-measure);
  }

  .entry-summary {
    font-size: 0.95rem;
    line-height: 1.6;
    margin-bottom: 0.85rem;
    max-width: var(--prose-measure);
  }

  .artist-bio-block .entry-summary {
    margin-bottom: 0.35rem;
  }

  .entry-summary :global(p:last-child) {
    margin-bottom: 0;
  }

  .entry-summary.is-clamped {
    display: -webkit-box;
    -webkit-line-clamp: 4;
    line-clamp: 4;
    -webkit-box-orient: vertical;
    overflow: hidden;
  }

  .bio-toggle-btn {
    display: inline-flex;
    align-items: center;
    min-height: 24px;
    background: none;
    border: none;
    padding: 0.2rem 0;
    font-family: inherit;
    font-size: 0.84rem;
    font-weight: 500;
    color: var(--accent);
    cursor: pointer;
  }

  .bio-toggle-btn:hover {
    text-decoration: underline;
  }

  .entry-facts {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.35rem;
    margin-bottom: 0.8rem;
  }

  .entry-facts.is-artist-tags {
    margin-bottom: 0.7rem;
  }

  .genre-chip {
    display: inline-flex;
    align-items: center;
    padding: 0.12rem 0.48rem;
    font-size: 0.74rem;
    color: var(--ink-soft);
    background: transparent;
    border: 1px solid var(--rule);
    border-radius: 2px;
  }

  .disco-empty {
    margin: 0.5rem 0 0;
    text-align: left;
  }

  .entry-actions {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.4rem;
  }

  .edit-drawer {
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 2px;
    padding: 1rem 1.15rem;
    margin-bottom: 1.5rem;
  }

  table.tracklist {
    width: 100%;
    border-collapse: collapse;
    font-size: 0.9rem;
    margin-bottom: 1.5rem;
  }

  table.tracklist th,
  table.tracklist td {
    padding: 0.42rem 0.5rem;
    border-bottom: 1px solid var(--rule-soft);
    text-align: left;
  }

  table.tracklist th {
    font-size: 0.72rem;
    text-transform: uppercase;
    letter-spacing: 0.08em;
    color: var(--ink-faint);
    border-bottom-color: var(--rule);
  }

  .track-num {
    width: 2.2rem;
    font-family: var(--mono);
    font-size: 0.8rem;
    color: var(--ink-faint);
  }

  .track-dur {
    width: 3.5rem;
    text-align: right;
    font-family: var(--mono);
    font-size: 0.8rem;
    color: var(--ink-faint);
  }

  .disc-row td {
    font-size: 0.74rem;
    text-transform: uppercase;
    letter-spacing: 0.1em;
    color: var(--ink-soft);
    background: var(--paper-deep);
    font-weight: 600;
  }

  .discography-section {
    margin-bottom: 1.75rem;
  }

  .section-meta {
    font-size: 0.78rem;
    color: var(--ink-faint);
  }

  .discog-filter-bar {
    margin-bottom: 0.9rem;
  }

  .pill-count {
    margin-left: 0.28rem;
    font-size: 0.72rem;
    opacity: 0.75;
    font-variant-numeric: lining-nums tabular-nums;
    font-feature-settings: 'lnum' 1, 'tnum' 1;
  }

  ul.discography-grid {
    list-style: none;
    padding: 0;
    margin: 0;
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(10.5rem, 1fr));
    gap: 0.9rem;
  }

  .disco-card {
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 3px;
    display: flex;
    flex-direction: column;
    transition: border-color 0.15s ease, background-color 0.15s ease;
  }

  .disco-card:hover,
  .disco-card:focus-within {
    border-color: var(--ink-soft);
  }

  .disco-card.is-external {
    background: transparent;
    border-style: dashed;
    border-color: var(--rule);
  }

  .disco-card.is-external:hover,
  .disco-card.is-external:focus-within {
    background: var(--paper-deep);
    border-color: var(--ink-soft);
  }

  .disco-link,
  .disco-add-card {
    text-decoration: none;
    color: inherit;
    display: flex;
    flex-direction: column;
    flex: 1;
    padding: 0.55rem;
    gap: 0.45rem;
    background: transparent;
    border: none;
    text-align: left;
    font: inherit;
    cursor: pointer;
    width: 100%;
    border-radius: 2px;
  }

  .disco-add-card:disabled {
    cursor: wait;
    opacity: 0.72;
  }

  .disco-link:hover .disco-title,
  .disco-link:focus-visible .disco-title {
    color: var(--accent);
    text-decoration: underline;
  }

  .disco-art {
    width: 100%;
    aspect-ratio: 1;
    object-fit: cover;
    border-radius: 2px;
    border: 1px solid var(--rule-soft);
    display: block;
    transition: opacity 0.15s ease;
  }

  .disco-card.is-external .disco-art {
    opacity: 0.88;
  }

  .disco-card.is-external:hover .disco-art,
  .disco-card.is-external:focus-within .disco-art {
    opacity: 1;
  }

  .disco-art-placeholder {
    display: flex;
    align-items: center;
    justify-content: center;
    background: var(--paper);
    color: var(--ink-faint);
    font-family: var(--display);
    font-style: italic;
    font-size: 2.35rem;
  }

  .disco-body {
    display: flex;
    flex-direction: column;
    flex: 1;
    gap: 0.22rem;
  }

  .disco-title {
    font-family: var(--display);
    font-size: 0.92rem;
    line-height: 1.25;
    display: -webkit-box;
    -webkit-line-clamp: 2;
    line-clamp: 2;
    -webkit-box-orient: vertical;
    overflow: hidden;
  }

  .disco-sub {
    font-size: 0.76rem;
    color: var(--ink-faint);
    line-height: 1.3;
  }

  .disco-footer {
    margin-top: auto;
    padding-top: 0.35rem;
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.35rem;
    min-height: 1.5rem;
  }

  .disco-status {
    font-size: 0.72rem;
    font-weight: 500;
    color: var(--ink-soft);
  }

  .disco-add-cue {
    font-size: 0.76rem;
    font-weight: 500;
    color: var(--ink-soft);
    transition: color 0.15s ease;
  }

  .disco-card.is-external:hover .disco-add-cue,
  .disco-card.is-external:focus-within .disco-add-cue {
    color: var(--accent);
  }

  .rail-simple-list {
    list-style: none;
    padding: 0;
    margin: 0;
  }

  .ranking-app-row {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.5rem;
    padding: 0.42rem 0;
    border-bottom: 1px solid var(--rule-soft);
    font-size: 0.88rem;
  }

  .ranking-app-row a {
    display: inline-flex;
    align-items: center;
    min-height: 24px;
  }

  .ranking-app-row:last-child {
    border-bottom: none;
  }

  .ranking-sub {
    font-size: 0.76rem;
  }

  .log-hist-row {
    padding: 0.5rem 0;
    border-bottom: 1px solid var(--rule-soft);
    font-size: 0.84rem;
  }

  .log-hist-row:last-child {
    border-bottom: none;
    padding-bottom: 0;
  }

  .log-notes {
    margin: 0.3rem 0 0;
    color: var(--ink-soft);
    max-width: var(--prose-measure);
  }

  .log-edit-details summary {
    cursor: pointer;
    font-size: 0.76rem;
    color: var(--ink-faint);
    margin-top: 0.25rem;
  }

  .inline-confirm {
    display: inline-flex;
    align-items: center;
    gap: 0.3rem;
  }

  .rail-utility-block {
    padding: 0.25rem 0.15rem;
  }

  .rail-merge-panel :global(summary) {
    display: inline-flex;
    align-items: center;
    min-height: 24px;
    font-size: 0.78rem;
    color: var(--ink-faint);
  }

  .ml-auto {
    margin-left: auto;
  }

  .merge-preview-box {
    background: var(--paper);
    border: 1px solid var(--rule);
    padding: 0.65rem;
    border-radius: 2px;
  }

  @media (pointer: coarse) {
    .bio-toggle-btn,
    .rail-merge-panel :global(summary) {
      min-height: 44px;
    }
  }

  @media (min-width: 601px) and (max-width: 960px) {
    .entry-rail {
      display: grid;
      grid-template-columns: repeat(auto-fit, minmax(17.5rem, 1fr));
      gap: 1.15rem;
      align-items: start;
    }
    .entry-rail > .rail-block {
      margin-bottom: 0;
    }
  }

  @media (max-width: 600px) {
    .entry-hero.has-art:not(.is-artist-hero) {
      grid-template-columns: 1fr;
    }

    .entry-hero.is-artist-hero {
      grid-template-columns: 5.25rem minmax(0, 1fr);
      gap: 0.25rem 0.9rem;
      align-items: center;
    }

    .entry-hero.is-artist-hero .entry-hero-main {
      display: contents;
    }

    .entry-hero.is-artist-hero .entry-hero-main > h2,
    .entry-hero.is-artist-hero .entry-hero-main > .entry-byline {
      grid-column: 2;
      margin-bottom: 0;
    }

    .entry-hero.is-artist-hero .entry-art.is-portrait {
      grid-column: 1;
      grid-row: 1 / span 2;
      width: 5.25rem;
      height: 5.25rem;
    }

    .entry-hero.is-artist-hero .entry-hero-sub.is-artist-sub {
      grid-column: 1 / -1;
      margin-top: 0.55rem;
    }

    .entry-art-monogram {
      font-size: 1.8rem;
    }

    ul.discography-grid {
      grid-template-columns: repeat(2, minmax(0, 1fr));
      gap: 0.65rem;
    }
  }
</style>
