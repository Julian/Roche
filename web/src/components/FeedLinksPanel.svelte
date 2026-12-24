<script lang="ts">
  import { onMount, tick, untrack } from 'svelte';
  import { ApiError } from '../lib/api/client';
  import { endpoints } from '../lib/api/endpoints';
  import type {
    Feed,
    FeedLinkSuggestionView,
    FeedLinkView,
    FeedType,
  } from '../lib/api/types';
  import { audioQueue } from '../lib/stores/audioQueue.svelte';
  import { refresh } from '../lib/stores/refresh.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import { feedLabel, feedTypeLabel } from '../lib/utils/format';
  import { createRouteFetch, watchDataRevision } from '../lib/utils/routeFetch.svelte';
  import {
    filterLinkableCounterpartFeeds,
    formatFeedLinkCreatedToast,
    formatFeedLinkPairAccessibleLabel,
    formatFeedLinkPairSummary,
    formatFeedMatchReason,
    formatSimulcastScanToast,
    resolveYoutubeSideFeed,
  } from '../lib/utils/simulcast';
  import { compareTitlesIgnoringArticles } from '../lib/utils/sort';
  import FeedListAvatar from './FeedListAvatar.svelte';

  interface Props {
    feeds: Feed[];
    feedTitlePlain?: Record<string, string>;
  }

  let { feeds, feedTitlePlain = {} }: Props = $props();

  const linksFetch = createRouteFetch({
    initialLoading: false,
    fallbackError: 'Unable to load simulcast feed links.',
  });

  let links = $state<FeedLinkView[]>([]);
  let suggestions = $state<FeedLinkSuggestionView[]>([]);
  let expanded = $state(false);
  let userToggled = $state(false);
  let showCreateForm = $state(false);

  let scanning = $state(false);
  let createBusy = $state(false);
  let busyPairKeys = $state<Set<string>>(new Set());
  let actionError = $state<string | null>(null);

  let selectedFeedAId = $state('');
  let selectedFeedBId = $state('');
  let createStaticVideo = $state(false);

  let toggleBtnEl = $state<HTMLButtonElement | null>(null);
  let linkFeedsBtnEl = $state<HTMLButtonElement | null>(null);
  let suggestionsListEl = $state<HTMLUListElement | null>(null);
  let linksListEl = $state<HTMLUListElement | null>(null);

  let loading = $derived(linksFetch.loading);
  let loadError = $derived(linksFetch.error);
  let createFormVisible = $derived(expanded && showCreateForm);
  let hasAnyRowBusy = $derived(busyPairKeys.size > 0);

  function displayFeedName(feed: Feed): string {
    return feedLabel(feed, feedTitlePlain[feed.id]);
  }

  function displayPairFeedTitle(
    feedId: string,
    serverTitle: string | null | undefined,
    feedType: FeedType,
  ): string {
    const cleanServer = serverTitle?.trim();
    if (cleanServer) return cleanServer;
    const local = feeds.find((f) => f.id === feedId);
    if (local) return displayFeedName(local);
    return feedTypeLabel(feedType);
  }

  function pairKey(a: string, b: string): string {
    return a < b ? `${a}::${b}` : `${b}::${a}`;
  }

  function setPairBusy(key: string, busy: boolean): void {
    const next = new Set(busyPairKeys);
    if (busy) {
      next.add(key);
    } else {
      next.delete(key);
    }
    busyPairKeys = next;
  }

  function focusSafely(el: HTMLElement | null | undefined): boolean {
    if (el && el.isConnected && typeof el.focus === 'function') {
      el.focus();
      return true;
    }
    return false;
  }

  async function restoreListFocus(
    getListEl: () => HTMLUListElement | null,
    removedIndex: number,
  ): Promise<void> {
    await tick();
    if (linksFetch.destroyed) return;
    const listEl = getListEl();
    if (listEl?.isConnected) {
      const rows = listEl.querySelectorAll<HTMLLIElement>(':scope > li');
      if (rows.length > 0) {
        const targetRow = rows[Math.min(removedIndex, rows.length - 1)];
        const focusable = targetRow?.querySelector<HTMLElement>(
          '.feed-link-actions button:not(:disabled), a.feed-link-name',
        );
        if (focusSafely(focusable)) {
          return;
        }
      }
    }
    focusSafely(toggleBtnEl);
  }

  let sortedFeeds = $derived(
    [...feeds].sort((a, b) =>
      compareTitlesIgnoringArticles(displayFeedName(a), displayFeedName(b)),
    ),
  );

  let counterpartFeeds = $derived(
    filterLinkableCounterpartFeeds(sortedFeeds, selectedFeedAId, links, displayFeedName),
  );

  let selectedFeedA = $derived(sortedFeeds.find((f) => f.id === selectedFeedAId) ?? null);
  let selectedFeedB = $derived(counterpartFeeds.find((f) => f.id === selectedFeedBId) ?? null);
  let selectedPairBusy = $derived(
    Boolean(
      selectedFeedA && selectedFeedB && busyPairKeys.has(pairKey(selectedFeedA.id, selectedFeedB.id)),
    ),
  );

  let createFormYoutubeSide = $derived.by(() => {
    if (!selectedFeedA || !selectedFeedB) return null;
    return resolveYoutubeSideFeed({
      feed_a_id: selectedFeedA.id,
      feed_a_type: selectedFeedA.feed_type,
      feed_b_id: selectedFeedB.id,
      feed_b_type: selectedFeedB.feed_type,
      static_video_feed_id: null,
    });
  });

  let feedsSignature = $derived(
    feeds
      .map((f) => `${f.id}:${f.feed_type}:${f.title ?? ''}`)
      .sort()
      .join('|'),
  );
  let lastLoadedSignature = '';

  let shouldRenderPanel = $derived(
    feeds.length >= 2 || links.length > 0 || suggestions.length > 0,
  );

  async function loadFeedLinks(): Promise<void> {
    if (feeds.length < 2) return;
    await linksFetch.run((signal) => endpoints.simulcast.listFeedLinks(signal), {
      onSuccess: (res) => {
        links = res.links;
        suggestions = res.suggestions;
        if (!userToggled && res.suggestions.length > 0) {
          expanded = true;
        }
      },
    });
  }

  const revisionWatcher = watchDataRevision(() => {
    if (feeds.length >= 2) {
      void loadFeedLinks();
    }
  });

  function notifyWorkspaceChanged(panelAlive: boolean): void {
    refresh.invalidateData();
    if (panelAlive) {
      revisionWatcher.sync();
    }
    void refresh.syncUnread();
    if (audioQueue.loaded) {
      void audioQueue.load(true);
    }
  }

  onMount(() => {
    const unsubRefresh = refresh.onRefreshComplete(() => {
      if (feeds.length >= 2) {
        void loadFeedLinks();
      }
    });
    return () => {
      unsubRefresh();
    };
  });

  $effect(() => {
    if (feeds.length < 2) {
      untrack(() => {
        linksFetch.reset();
        links = [];
        suggestions = [];
        lastLoadedSignature = '';
        showCreateForm = false;
      });
      return;
    }
    const sig = feedsSignature;
    if (sig === lastLoadedSignature) return;
    lastLoadedSignature = sig;
    untrack(() => {
      void loadFeedLinks();
    });
  });

  $effect(() => {
    if (!createFormVisible) return;
    const validA = sortedFeeds.some((f) => f.id === selectedFeedAId);
    if (!validA) {
      selectedFeedAId = sortedFeeds[0]?.id ?? '';
    }
  });

  $effect(() => {
    if (!createFormVisible) return;
    const validB = counterpartFeeds.some((f) => f.id === selectedFeedBId);
    if (!validB) {
      selectedFeedBId = counterpartFeeds[0]?.id ?? '';
    }
  });

  $effect(() => {
    if (!createFormYoutubeSide && createStaticVideo) {
      createStaticVideo = false;
    }
  });

  function handleToggleExpanded(): void {
    userToggled = true;
    const nextExpanded = !expanded;
    expanded = nextExpanded;
    if (!nextExpanded) {
      showCreateForm = false;
    }
  }

  async function closeCreateForm(restoreFocus: boolean): Promise<void> {
    showCreateForm = false;
    actionError = null;
    if (restoreFocus) {
      await tick();
      if (!linksFetch.destroyed) {
        focusSafely(linkFeedsBtnEl ?? toggleBtnEl);
      }
    }
  }

  function toggleCreateForm(): void {
    actionError = null;
    if (createFormVisible) {
      void closeCreateForm(true);
      return;
    }
    expanded = true;
    userToggled = true;
    createStaticVideo = false;
    const firstWithCounterpart =
      sortedFeeds.find(
        (f) => filterLinkableCounterpartFeeds(sortedFeeds, f.id, links, displayFeedName).length > 0,
      ) ?? sortedFeeds[0];
    selectedFeedAId = firstWithCounterpart?.id ?? '';
    const initialCounterparts = filterLinkableCounterpartFeeds(
      sortedFeeds,
      selectedFeedAId,
      links,
      displayFeedName,
    );
    selectedFeedBId = initialCounterparts[0]?.id ?? '';
    showCreateForm = true;
  }

  async function handleScanSimulcasts(): Promise<void> {
    if (scanning || createBusy || busyPairKeys.size > 0) return;
    linksFetch.abort();
    scanning = true;
    actionError = null;
    try {
      const report = await endpoints.simulcast.scanSimulcasts({ dry_run: false });
      const panelAlive = !linksFetch.destroyed;
      if (panelAlive) {
        await loadFeedLinks();
        if (report.feed_links_created > 0 || report.suggested_feed_links.length > 0) {
          expanded = true;
        }
      }
      if (report.feed_links_created > 0 || report.entry_links_created > 0) {
        notifyWorkspaceChanged(panelAlive);
      }
      toast.show(formatSimulcastScanToast(report));
    } catch (err) {
      if (!linksFetch.destroyed) {
        expanded = true;
        actionError =
          err instanceof ApiError ? err.message : 'Unable to scan for simulcast feeds.';
      }
    } finally {
      scanning = false;
    }
  }

  async function handleCreateManualLink(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    if (scanning || createBusy || !selectedFeedA || !selectedFeedB) return;
    const key = pairKey(selectedFeedA.id, selectedFeedB.id);
    if (busyPairKeys.has(key)) return;
    linksFetch.abort();
    createBusy = true;
    setPairBusy(key, true);
    actionError = null;
    const ytSide = createFormYoutubeSide;
    try {
      const created = await endpoints.simulcast.createFeedLink({
        feed_a_id: selectedFeedA.id,
        feed_b_id: selectedFeedB.id,
        static_video_feed_id: ytSide && createStaticVideo ? ytSide.id : null,
      });
      const panelAlive = !linksFetch.destroyed;
      notifyWorkspaceChanged(panelAlive);
      toast.show(formatFeedLinkCreatedToast(created));
      if (panelAlive) {
        createStaticVideo = false;
        await loadFeedLinks();
        await closeCreateForm(true);
      }
    } catch (err) {
      if (!linksFetch.destroyed) {
        actionError = err instanceof ApiError ? err.message : 'Unable to link feed pair.';
      }
    } finally {
      createBusy = false;
      setPairBusy(key, false);
    }
  }

  async function handleAcceptSuggestion(
    suggestion: FeedLinkSuggestionView,
    index: number,
  ): Promise<void> {
    const key = pairKey(suggestion.feed_a_id, suggestion.feed_b_id);
    if (scanning || busyPairKeys.has(key)) return;
    linksFetch.abort();
    setPairBusy(key, true);
    actionError = null;
    try {
      const created = await endpoints.simulcast.createFeedLink({
        feed_a_id: suggestion.feed_a_id,
        feed_b_id: suggestion.feed_b_id,
      });
      const panelAlive = !linksFetch.destroyed;
      notifyWorkspaceChanged(panelAlive);
      toast.show(formatFeedLinkCreatedToast(created));
      if (panelAlive) {
        await loadFeedLinks();
        await restoreListFocus(() => suggestionsListEl, index);
      }
    } catch (err) {
      if (!linksFetch.destroyed) {
        actionError = err instanceof ApiError ? err.message : 'Unable to link suggested feeds.';
      }
    } finally {
      setPairBusy(key, false);
    }
  }

  async function handleDismissSuggestion(
    suggestion: FeedLinkSuggestionView,
    index: number,
  ): Promise<void> {
    const key = pairKey(suggestion.feed_a_id, suggestion.feed_b_id);
    if (scanning || busyPairKeys.has(key)) return;
    linksFetch.abort();
    setPairBusy(key, true);
    actionError = null;
    try {
      await endpoints.simulcast.deleteFeedLink(suggestion.feed_a_id, suggestion.feed_b_id);
      toast.show('Dismissed suggestion — you can still link these feeds manually');
      if (!linksFetch.destroyed) {
        suggestions = suggestions.filter((s) => pairKey(s.feed_a_id, s.feed_b_id) !== key);
        await restoreListFocus(() => suggestionsListEl, index);
      }
    } catch (err) {
      if (!linksFetch.destroyed) {
        actionError =
          err instanceof ApiError ? err.message : 'Unable to dismiss feed link suggestion.';
      }
    } finally {
      setPairBusy(key, false);
    }
  }

  async function handleToggleStaticVideo(
    link: FeedLinkView,
    ytSide: { id: string; isStatic: boolean },
  ): Promise<void> {
    const key = pairKey(link.feed_a_id, link.feed_b_id);
    if (scanning || busyPairKeys.has(key)) return;
    linksFetch.abort();
    const prevStaticId = link.static_video_feed_id;
    const nextStaticId = ytSide.isStatic ? null : ytSide.id;
    setPairBusy(key, true);
    actionError = null;
    links = links.map((item) =>
      pairKey(item.feed_a_id, item.feed_b_id) === key
        ? { ...item, static_video_feed_id: nextStaticId }
        : item,
    );
    try {
      const updated = await endpoints.simulcast.updateFeedLink({
        feed_a_id: link.feed_a_id,
        feed_b_id: link.feed_b_id,
        static_video_feed_id: nextStaticId,
      });
      const panelAlive = !linksFetch.destroyed;
      refresh.invalidateData();
      if (panelAlive) {
        revisionWatcher.sync();
        links = links.map((item) =>
          pairKey(item.feed_a_id, item.feed_b_id) === key ? updated : item,
        );
      }
      toast.show(
        nextStaticId
          ? 'Marked YouTube uploads as static image'
          : 'Cleared static image video setting',
      );
    } catch (err) {
      if (!linksFetch.destroyed) {
        links = links.map((item) =>
          pairKey(item.feed_a_id, item.feed_b_id) === key
            ? { ...item, static_video_feed_id: prevStaticId }
            : item,
        );
        actionError =
          err instanceof ApiError ? err.message : 'Unable to update static video setting.';
      }
    } finally {
      setPairBusy(key, false);
    }
  }

  async function handleUnlinkPair(link: FeedLinkView, index: number): Promise<void> {
    const key = pairKey(link.feed_a_id, link.feed_b_id);
    if (scanning || busyPairKeys.has(key)) return;
    linksFetch.abort();
    const titleA = displayPairFeedTitle(link.feed_a_id, link.feed_a_title, link.feed_a_type);
    const titleB = displayPairFeedTitle(link.feed_b_id, link.feed_b_title, link.feed_b_type);
    const pairLabel = formatFeedLinkPairSummary(titleA, link.feed_a_type, titleB, link.feed_b_type);
    setPairBusy(key, true);
    let releasedBusy = false;
    actionError = null;
    try {
      await endpoints.simulcast.deleteFeedLink(link.feed_a_id, link.feed_b_id);
      const panelAlive = !linksFetch.destroyed;
      if (panelAlive) {
        await loadFeedLinks();
      }
      notifyWorkspaceChanged(!linksFetch.destroyed);
      setPairBusy(key, false);
      releasedBusy = true;
      let undoInFlight = false;
      toast.show(`Unlinked ${pairLabel}`, {
        onUndo: async () => {
          if (undoInFlight || (!linksFetch.destroyed && (scanning || busyPairKeys.has(key)))) {
            return;
          }
          undoInFlight = true;
          if (!linksFetch.destroyed) {
            linksFetch.abort();
            setPairBusy(key, true);
          }
          try {
            await endpoints.simulcast.createFeedLink({
              feed_a_id: link.feed_a_id,
              feed_b_id: link.feed_b_id,
              static_video_feed_id: link.static_video_feed_id,
            });
            const aliveOnUndo = !linksFetch.destroyed;
            notifyWorkspaceChanged(aliveOnUndo);
            if (aliveOnUndo) {
              await loadFeedLinks();
            }
            toast.show(`Restored link between ${pairLabel}`);
          } catch (err) {
            toast.show(
              err instanceof ApiError ? err.message : 'Unable to restore feed link.',
              { isError: true },
            );
          } finally {
            undoInFlight = false;
            if (!linksFetch.destroyed) setPairBusy(key, false);
          }
        },
      });
      if (!linksFetch.destroyed) {
        await restoreListFocus(() => linksListEl, index);
      }
    } catch (err) {
      if (!linksFetch.destroyed) {
        actionError = err instanceof ApiError ? err.message : 'Unable to unlink feed pair.';
      }
    } finally {
      if (!releasedBusy) {
        setPairBusy(key, false);
      }
    }
  }
</script>

{#if shouldRenderPanel}
  <section class="feed-links-panel" aria-labelledby="roche-feed-links-heading">
    <div class="feed-links-header">
      <h3 id="roche-feed-links-heading" class="feed-links-heading">
        <button
          bind:this={toggleBtnEl}
          type="button"
          class="feed-links-toggle"
          aria-expanded={expanded}
          aria-controls={expanded ? 'roche-feed-links-body' : undefined}
          onclick={handleToggleExpanded}
        >
          <span class="feed-links-chevron" aria-hidden="true">{expanded ? '▾' : '▸'}</span>
          <span>Simulcast Feed Links</span>
          {#if links.length > 0}
            <span class="list-count-badge">{links.length}</span>
          {/if}
          {#if suggestions.length > 0}
            <span class="badge badge-suggestion">
              +{suggestions.length} suggestion{suggestions.length === 1 ? '' : 's'}
            </span>
          {/if}
        </button>
      </h3>

      <div class="feed-links-header-actions" role="group" aria-label="Simulcast feed link actions">
        <button
          type="button"
          class="btn btn-small btn-ghost"
          disabled={scanning || createBusy || hasAnyRowBusy}
          aria-busy={scanning}
          onclick={() => void handleScanSimulcasts()}
        >
          {scanning ? 'Scanning…' : 'Scan for simulcasts'}
        </button>
        {#if feeds.length >= 2}
          <button
            bind:this={linkFeedsBtnEl}
            type="button"
            class="btn btn-small btn-ghost"
            aria-expanded={createFormVisible}
            aria-controls={createFormVisible ? 'roche-feed-link-create-form' : undefined}
            onclick={toggleCreateForm}
          >
            {createFormVisible ? 'Close' : 'Link feeds'}
          </button>
        {/if}
      </div>
    </div>

    {#if expanded}
      <div id="roche-feed-links-body" class="feed-links-body">
        {#if loadError}
          <div class="notice notice-error feed-links-alert" role="alert">
            <span>{loadError}</span>
            <button
              type="button"
              class="btn btn-small btn-ghost"
              onclick={() => void loadFeedLinks()}
            >
              Retry
            </button>
          </div>
        {/if}

        {#if actionError}
          <div class="notice notice-error feed-links-alert" role="alert">
            <span>{actionError}</span>
            <button
              type="button"
              class="btn btn-small btn-ghost feed-links-error-dismiss"
              aria-label="Dismiss error"
              onclick={() => {
                actionError = null;
                void tick().then(() => {
                  if (!linksFetch.destroyed) focusSafely(toggleBtnEl);
                });
              }}
            >
              ×
            </button>
          </div>
        {/if}

        {#if createFormVisible}
          <form
            id="roche-feed-link-create-form"
            class="feed-links-create-form"
            onsubmit={handleCreateManualLink}
          >
            <div class="feed-links-form-grid">
              <div class="field">
                <label for="roche-simulcast-feed-a">First feed</label>
                <select
                  id="roche-simulcast-feed-a"
                  bind:value={selectedFeedAId}
                  disabled={createBusy || scanning}
                >
                  {#each sortedFeeds as feed (feed.id)}
                    <option value={feed.id}>
                      {displayFeedName(feed)} ({feedTypeLabel(feed.feed_type)})
                    </option>
                  {/each}
                </select>
              </div>

              <div class="field">
                <label for="roche-simulcast-feed-b">Counterpart feed</label>
                <select
                  id="roche-simulcast-feed-b"
                  bind:value={selectedFeedBId}
                  disabled={createBusy || scanning || counterpartFeeds.length === 0}
                >
                  {#if counterpartFeeds.length === 0}
                    <option value="">No other unlinked feeds available</option>
                  {:else}
                    {#each counterpartFeeds as feed (feed.id)}
                      <option value={feed.id}>
                        {displayFeedName(feed)} ({feedTypeLabel(feed.feed_type)})
                      </option>
                    {/each}
                  {/if}
                </select>
              </div>
            </div>

            {#if createFormYoutubeSide}
              <div class="field field-check feed-links-static-check">
                <input
                  id="roche-simulcast-static-video"
                  type="checkbox"
                  bind:checked={createStaticVideo}
                  disabled={createBusy || scanning}
                />
                <label for="roche-simulcast-static-video">
                  YouTube video is static image (show compact link instead of video hero)
                </label>
              </div>
            {/if}

            <div class="feed-links-form-actions">
              <button
                type="submit"
                class="btn btn-small btn-primary"
                disabled={createBusy || scanning || selectedPairBusy || !selectedFeedA || !selectedFeedB}
                aria-busy={createBusy}
              >
                {createBusy ? 'Linking…' : 'Link Feed Pair'}
              </button>
              <button
                type="button"
                class="btn btn-small btn-ghost"
                disabled={createBusy}
                onclick={() => void closeCreateForm(true)}
              >
                Cancel
              </button>
            </div>
          </form>
        {/if}

        {#if loading && links.length === 0 && suggestions.length === 0}
          <p class="feed-links-empty">Loading simulcast feed links…</p>
        {:else}
          {#if suggestions.length > 0}
            <div class="feed-links-group">
              <h4 class="feed-links-subhead">Suggested Pairs ({suggestions.length})</h4>
              <ul bind:this={suggestionsListEl} class="feed-links-list">
                {#each suggestions as s, idx (`${s.feed_a_id}::${s.feed_b_id}`)}
                  {@const key = pairKey(s.feed_a_id, s.feed_b_id)}
                  {@const rowBusy = scanning || busyPairKeys.has(key)}
                  {@const titleA = displayPairFeedTitle(s.feed_a_id, s.feed_a_title, s.feed_a_type)}
                  {@const titleB = displayPairFeedTitle(s.feed_b_id, s.feed_b_title, s.feed_b_type)}
                  {@const pairAccessible = formatFeedLinkPairAccessibleLabel({
                    feed_a_title: titleA,
                    feed_a_type: s.feed_a_type,
                    feed_b_title: titleB,
                    feed_b_type: s.feed_b_type,
                  })}
                  <li class="feed-link-row is-suggestion">
                    <div class="feed-link-pair">
                      <span class="feed-link-side">
                        <FeedListAvatar
                          title={titleA}
                          feedType={s.feed_a_type}
                          thumbnailUrl={s.feed_a_thumbnail_url}
                          faviconCandidates={s.feed_a_favicon_candidates}
                          size="sm"
                        />
                        <a
                          class="feed-link-name"
                          href={`/?status=all&feed=${encodeURIComponent(s.feed_a_id)}`}
                        >
                          {titleA}
                        </a>
                        <span class="badge badge-kind">{feedTypeLabel(s.feed_a_type)}</span>
                      </span>
                      <span class="feed-link-sep" aria-hidden="true">↔</span>
                      <span class="feed-link-side">
                        <FeedListAvatar
                          title={titleB}
                          feedType={s.feed_b_type}
                          thumbnailUrl={s.feed_b_thumbnail_url}
                          faviconCandidates={s.feed_b_favicon_candidates}
                          size="sm"
                        />
                        <a
                          class="feed-link-name"
                          href={`/?status=all&feed=${encodeURIComponent(s.feed_b_id)}`}
                        >
                          {titleB}
                        </a>
                        <span class="badge badge-kind">{feedTypeLabel(s.feed_b_type)}</span>
                      </span>
                      <span class="badge badge-reason">
                        {formatFeedMatchReason(s.reason, s.observed_cross_links)}
                      </span>
                    </div>

                    <div class="feed-link-actions">
                      <button
                        type="button"
                        class="btn btn-small btn-primary"
                        disabled={rowBusy}
                        aria-label={`Link ${pairAccessible}`}
                        onclick={() => void handleAcceptSuggestion(s, idx)}
                      >
                        Link
                      </button>
                      <button
                        type="button"
                        class="btn btn-small btn-ghost btn-danger-quiet"
                        disabled={rowBusy}
                        aria-label={`Dismiss suggestion for ${pairAccessible}`}
                        onclick={() => void handleDismissSuggestion(s, idx)}
                      >
                        Dismiss
                      </button>
                    </div>
                  </li>
                {/each}
              </ul>
            </div>
          {/if}

          {#if links.length > 0}
            <div class="feed-links-group">
              <h4 class="feed-links-subhead">Linked Pairs ({links.length})</h4>
              <ul bind:this={linksListEl} class="feed-links-list">
                {#each links as link, idx (`${link.feed_a_id}::${link.feed_b_id}`)}
                  {@const key = pairKey(link.feed_a_id, link.feed_b_id)}
                  {@const rowBusy = scanning || busyPairKeys.has(key)}
                  {@const titleA = displayPairFeedTitle(
                    link.feed_a_id,
                    link.feed_a_title,
                    link.feed_a_type,
                  )}
                  {@const titleB = displayPairFeedTitle(
                    link.feed_b_id,
                    link.feed_b_title,
                    link.feed_b_type,
                  )}
                  {@const pairAccessible = formatFeedLinkPairAccessibleLabel({
                    feed_a_title: titleA,
                    feed_a_type: link.feed_a_type,
                    feed_b_title: titleB,
                    feed_b_type: link.feed_b_type,
                  })}
                  {@const ytSide = resolveYoutubeSideFeed(link)}
                  <li class="feed-link-row">
                    <div class="feed-link-pair">
                      <span class="feed-link-side">
                        <FeedListAvatar
                          title={titleA}
                          feedType={link.feed_a_type}
                          thumbnailUrl={link.feed_a_thumbnail_url}
                          faviconCandidates={link.feed_a_favicon_candidates}
                          size="sm"
                        />
                        <a
                          class="feed-link-name"
                          href={`/?status=all&feed=${encodeURIComponent(link.feed_a_id)}`}
                        >
                          {titleA}
                        </a>
                        <span class="badge badge-kind">{feedTypeLabel(link.feed_a_type)}</span>
                      </span>
                      <span class="feed-link-sep" aria-hidden="true">↔</span>
                      <span class="feed-link-side">
                        <FeedListAvatar
                          title={titleB}
                          feedType={link.feed_b_type}
                          thumbnailUrl={link.feed_b_thumbnail_url}
                          faviconCandidates={link.feed_b_favicon_candidates}
                          size="sm"
                        />
                        <a
                          class="feed-link-name"
                          href={`/?status=all&feed=${encodeURIComponent(link.feed_b_id)}`}
                        >
                          {titleB}
                        </a>
                        <span class="badge badge-kind">{feedTypeLabel(link.feed_b_type)}</span>
                      </span>
                      <span class="badge">
                        {link.origin === 'auto' ? 'Auto' : 'Manual'}
                      </span>
                    </div>

                    <div class="feed-link-actions">
                      {#if ytSide}
                        <label class="static-video-toggle">
                          <input
                            type="checkbox"
                            checked={ytSide.isStatic}
                            disabled={rowBusy}
                            onchange={() => void handleToggleStaticVideo(link, ytSide)}
                          />
                          <span>
                            Static image video<span class="sr-only"> for {pairAccessible}</span>
                          </span>
                        </label>
                      {/if}
                      <button
                        type="button"
                        class="btn btn-small btn-ghost btn-danger-quiet"
                        disabled={rowBusy}
                        aria-label={`Unlink ${pairAccessible}`}
                        onclick={() => void handleUnlinkPair(link, idx)}
                      >
                        Unlink
                      </button>
                    </div>
                  </li>
                {/each}
              </ul>
            </div>
          {/if}

          {#if links.length === 0 && suggestions.length === 0 && !createFormVisible}
            <p class="feed-links-empty">
              Link a podcast feed with its YouTube channel or website to combine matching episodes
              in one unified Reader. Click <strong>Scan for simulcasts</strong> or
              <strong>Link feeds</strong> to get started.
            </p>
          {/if}
        {/if}
      </div>
    {/if}
  </section>
{/if}

<style>
  .feed-links-panel {
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 2px;
    padding: 0.55rem 0.85rem;
    margin-bottom: 1rem;
  }

  .feed-links-header {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.45rem 0.75rem;
  }

  .feed-links-heading {
    margin: 0;
    padding: 0;
    border: none;
    font-family: var(--serif);
    font-size: 0.82rem;
    font-weight: 600;
    letter-spacing: 0.08em;
    text-transform: uppercase;
    color: var(--ink-soft);
    min-width: 0;
    max-width: 100%;
  }

  .feed-links-toggle {
    display: inline-flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.42rem;
    min-height: 28px;
    padding: 0.1rem 0;
    background: none;
    border: none;
    color: inherit;
    font: inherit;
    letter-spacing: inherit;
    text-transform: inherit;
    text-align: left;
    cursor: pointer;
    max-width: 100%;
  }

  .feed-links-toggle:hover {
    color: var(--ink);
  }

  .feed-links-chevron {
    font-size: 0.85rem;
    line-height: 1;
    color: var(--ink-faint);
  }

  .feed-links-header-actions {
    display: inline-flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.4rem;
  }

  .badge-suggestion {
    color: var(--status-started);
    border-color: var(--status-started);
    background: var(--badge-bg);
    text-transform: none;
    letter-spacing: 0.02em;
  }

  .badge-reason {
    color: var(--ink-soft);
    border-color: var(--control-border);
    background: var(--paper);
    text-transform: none;
    letter-spacing: 0.02em;
  }

  .feed-links-body {
    margin-top: 0.65rem;
    padding-top: 0.65rem;
    border-top: 1px solid var(--rule);
    display: flex;
    flex-direction: column;
    gap: 0.85rem;
  }

  .feed-links-alert {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.5rem;
    margin: 0;
  }

  .feed-links-create-form {
    background: var(--paper);
    border: 1px solid var(--rule);
    border-radius: 2px;
    padding: 0.75rem 0.85rem;
    display: flex;
    flex-direction: column;
    gap: 0.6rem;
  }

  .feed-links-form-grid {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(min(13rem, 100%), 1fr));
    gap: 0.65rem;
  }

  .feed-links-form-grid .field {
    min-width: 0;
    max-width: 100%;
  }

  .feed-links-form-grid select {
    width: 100%;
    min-width: 0;
    max-width: 100%;
  }

  .feed-links-static-check {
    padding-top: 0.1rem;
  }

  .feed-links-form-actions {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.45rem;
  }

  .feed-links-group {
    display: flex;
    flex-direction: column;
    gap: 0.4rem;
  }

  .feed-links-subhead {
    margin: 0;
    font-family: var(--serif);
    font-size: 0.72rem;
    font-weight: 700;
    letter-spacing: 0.1em;
    text-transform: uppercase;
    color: var(--ink-faint);
  }

  .feed-links-list {
    list-style: none;
    margin: 0;
    padding: 0;
    display: flex;
    flex-direction: column;
    gap: 0.45rem;
  }

  .feed-link-row {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.5rem 0.75rem;
    padding: 0.5rem 0.65rem;
    background: var(--paper);
    border: 1px solid var(--rule);
    border-radius: 2px;
  }

  .feed-link-row.is-suggestion {
    border-left: 3px solid var(--status-started);
  }

  .feed-link-pair {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.3rem 0.45rem;
    min-width: 0;
    flex: 1 1 15rem;
    max-width: 100%;
  }

  .feed-link-side {
    display: inline-flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.3rem;
    min-width: 0;
    max-width: 100%;
  }

  .feed-link-name {
    display: inline-flex;
    align-items: center;
    min-height: 24px;
    max-width: 100%;
    font-family: var(--display);
    font-size: 0.92rem;
    color: var(--ink);
    text-decoration: none;
    overflow-wrap: anywhere;
  }

  .feed-link-name:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .feed-link-sep {
    color: var(--ink-faint);
    font-size: 0.85rem;
    flex-shrink: 0;
  }

  .feed-link-actions {
    display: inline-flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.45rem;
    max-width: 100%;
  }

  .static-video-toggle {
    display: inline-flex;
    align-items: center;
    gap: 0.35rem;
    min-height: 26px;
    font-size: 0.8rem;
    color: var(--ink-soft);
    cursor: pointer;
    user-select: none;
  }

  .static-video-toggle input[type='checkbox'] {
    cursor: pointer;
    margin: 0;
  }

  .feed-links-empty {
    margin: 0;
    font-size: 0.86rem;
    color: var(--ink-soft);
    line-height: 1.45;
  }

  @media (pointer: coarse) {
    .feed-links-toggle,
    .feed-link-name,
    .static-video-toggle {
      min-height: 44px;
    }

    .feed-links-error-dismiss {
      min-width: 44px;
      min-height: 44px;
    }

    .static-video-toggle input[type='checkbox'] {
      width: 1.2rem;
      height: 1.2rem;
      flex-shrink: 0;
    }
  }
</style>
