<script lang="ts">
  import { untrack } from 'svelte';
  import { ApiError } from '../lib/api/client';
  import { endpoints } from '../lib/api/endpoints';
  import type { CollectionGeneratorState, WebExternalLink } from '../lib/api/types';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { router } from '../lib/router.svelte';
  import { dearrow } from '../lib/stores/dearrow.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import { resolveCatalogEntryHref } from '../lib/utils/entryDetail';
  import { createFallbackImageState } from '../lib/utils/fallbackImage.svelte';
  import { entryKindLabel } from '../lib/utils/format';
  import { createDiscardGuard, registerUnsavedSurface } from '../lib/utils/unsavedChanges';
  import CreatorLinks from './CreatorLinks.svelte';
  import Icons from './Icons.svelte';
  import MathTitle from './MathTitle.svelte';
  import TvCastMark from './TvCastMark.svelte';

  interface Props {
    generator: CollectionGeneratorState;
    externalLinks?: WebExternalLink[];
    tags?: string[];
    artistLinks?: Record<string, string>;
    readerItemIds?: ReadonlySet<string>;
    subscribedFeedIds?: ReadonlySet<string>;
    returnTo?: string;
    titleHtml?: Record<string, string>;
    titlePlain?: Record<string, string>;
    onUpdated?: () => void | Promise<void>;
  }

  let {
    generator,
    externalLinks = [],
    tags = [],
    artistLinks = {},
    readerItemIds = new Set(),
    subscribedFeedIds = new Set(),
    returnTo = undefined,
    titleHtml = {},
    titlePlain = {},
    onUpdated,
  }: Props = $props();

  let openDrawer = $state<'finish' | 'skip' | null>(null);
  let finishNotes = $state('');
  let skipNotes = $state('');
  let busy = $state(false);
  let pendingNextDrawer: 'finish' | 'skip' | null = null;

  let activeDrawerDirty = $derived(
    (openDrawer === 'finish' && finishNotes.trim().length > 0) ||
      (openDrawer === 'skip' && skipNotes.trim().length > 0),
  );
  let anyNotesDirty = $derived(finishNotes.trim().length > 0 || skipNotes.trim().length > 0);

  const drawerDiscardGuard = createDiscardGuard({
    isOpen: () => openDrawer !== null,
    isDirty: () => activeDrawerDirty,
    isBusy: () => busy,
    onConfirmDiscard: () => {
      finishNotes = '';
      skipNotes = '';
      openDrawer = pendingNextDrawer;
      pendingNextDrawer = null;
    },
    onKeepEditing: () => {
      pendingNextDrawer = null;
    },
  });

  function requestToggleDrawer(target: 'finish' | 'skip'): void {
    if (openDrawer === target) {
      pendingNextDrawer = null;
      void drawerDiscardGuard.requestClose();
    } else if (openDrawer !== null) {
      pendingNextDrawer = target;
      void drawerDiscardGuard.requestClose();
    } else {
      openDrawer = target;
    }
  }

  $effect(() => {
    if (!anyNotesDirty) return;
    return registerUnsavedSurface(
      () => anyNotesDirty,
      () => {
        finishNotes = '';
        skipNotes = '';
        pendingNextDrawer = null;
        openDrawer = null;
      },
    );
  });

  let listSlug = $derived(generator.collection_slug ?? generator.collection_id);
  let collectionTitle = $derived(generator.collection_title);
  let drawn = $derived(generator.current_entry);
  let lastDrawnId = untrack(() => generator.current_entry?.id ?? null);
  $effect(() => {
    const nextId = drawn?.id ?? null;
    if (nextId === lastDrawnId) return;
    lastDrawnId = nextId;
    untrack(() => {
      finishNotes = '';
      skipNotes = '';
      pendingNextDrawer = null;
      openDrawer = null;
    });
  });
  let drawnHref = $derived(
    drawn
      ? resolveCatalogEntryHref(drawn, {
          subscribedFeedIds,
          readerItemIds,
          returnTo,
        })
      : '',
  );
  let drawnDearrow = $derived(
    drawn ? dearrow.resolveEntry(drawn, titlePlain, titleHtml) : null,
  );
  let drawnPlainTitle = $derived(drawnDearrow?.title ?? '');
  let drawnTvLink = $derived.by(() => {
    if (!drawn) {
      return { videoId: null, canCast: false, deviceName: null, onclick: undefined };
    }
    const hasReader = readerItemIds.has(drawn.id);
    return smartTube.resolveLink({
      url: drawn.url,
      kind: drawn.kind,
      itemId: hasReader ? drawn.id : null,
      title: titlePlain[drawn.id] ?? drawn.title,
      channel: drawn.creators[0] ?? null,
      preferServerResume: hasReader,
    });
  });
  const coverImg = createFallbackImageState({
    getSrc: () => drawnDearrow?.thumbnailUrl ?? null,
    getFallbackSrc: () => drawnDearrow?.fallbackThumbnailUrl ?? null,
  });
  let completedCount = $derived(generator.consumed_count + generator.abandoned_count);
  let progressPct = $derived(
    generator.total_pool > 0 ? Math.min(100, Math.round((completedCount / generator.total_pool) * 100)) : 0,
  );
  let spotifyLink = $derived(externalLinks.find((l) => l.icon === 'spotify'));
  let wikiLink = $derived(externalLinks.find((l) => l.icon === 'wikipedia'));
  let otherLinks = $derived(externalLinks.filter((l) => l.icon !== 'spotify' && l.icon !== 'wikipedia'));

  async function handleFinish(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    if (!drawn || busy) return;
    busy = true;
    try {
      const res = await endpoints.catalog.finishGenerator(listSlug, {
        notes: finishNotes.trim() || null,
      });
      finishNotes = '';
      skipNotes = '';
      pendingNextDrawer = null;
      openDrawer = null;
      toast.show(
        `Finished '${dearrow.peekTitle(res.completed_entry.url, res.completed_title_plain || res.completed_entry.title)}' — ready to rank`,
      );
      router.navigate(
        `/rank/${encodeURIComponent(listSlug)}?focus=${encodeURIComponent(res.completed_entry.id)}`,
      );
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to finish draw.', {
        isError: true,
      });
    } finally {
      busy = false;
    }
  }

  async function handleSkip(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    if (!drawn || busy) return;
    busy = true;
    try {
      const res = await endpoints.catalog.abandonGenerator(listSlug, {
        notes: skipNotes.trim() || null,
      });
      finishNotes = '';
      skipNotes = '';
      pendingNextDrawer = null;
      openDrawer = null;
      toast.show(
        `Skipped '${dearrow.peekTitle(drawn.url, res.completed_title_plain || drawnPlainTitle)}' & drew next work`,
      );
      await onUpdated?.();
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to skip draw.', {
        isError: true,
      });
    } finally {
      busy = false;
    }
  }
</script>

{#if generator.enabled}
  {#if !drawn}
    <section class="rail-block album-sleeve">
      <div>
        <div class="album-kicker">{collectionTitle} Completed</div>
        <h2 class="album-title">All {generator.total_pool} Works Completed</h2>
        <p class="meta">
          {generator.consumed_count} finished · {generator.abandoned_count} skipped.
          <a href={`/lists/${encodeURIComponent(listSlug)}`}>View ranked list →</a>
        </p>
      </div>
    </section>
  {:else}
    <section class="rail-block album-sleeve" aria-label={`Active draw: ${collectionTitle}`}>
      <div class="sleeve-head">
        <div class="album-kicker">
          <a href={`/lists/${encodeURIComponent(listSlug)}`}>{collectionTitle}</a>
        </div>
        <span class="sleeve-count">
          #{Math.min(completedCount + 1, generator.total_pool)} of {generator.total_pool}
        </span>
      </div>

      <div class="sleeve-body">
        <a
          href={drawnHref}
          class="sleeve-art-link"
          aria-label={drawnTvLink.canCast
            ? `${drawnPlainTitle} (casts to ${drawnTvLink.deviceName?.trim() || 'TV'})`
            : drawnPlainTitle}
          onclick={drawnTvLink.onclick}
        >
          {#if coverImg.hasImage && coverImg.activeSrc}
            {#key coverImg.activeSrc}
              {@const expectedSrc = coverImg.activeSrc}
              <img
                class="album-cover"
                src={expectedSrc}
                alt=""
                loading="lazy"
                referrerpolicy="no-referrer"
                onerror={() => coverImg.handleError(expectedSrc)}
              />
            {/key}
          {:else}
            <div class="album-cover-placeholder" aria-hidden="true">
              {entryKindLabel(drawn.kind).slice(0, 1)}
            </div>
          {/if}
        </a>

        <div class="sleeve-info">
          <h3 class="album-title">
            <a href={drawnHref} onclick={drawnTvLink.onclick}>
              <MathTitle html={drawnDearrow?.titleHtml} text={drawnPlainTitle} />{#if drawnTvLink.canCast}<TvCastMark
                  deviceName={drawnTvLink.deviceName}
                />{/if}
            </a>
          </h3>

          {#if drawn.creators.length > 0 || drawn.release_year || drawnTvLink.canCast}
            <div class="sleeve-meta">
              {#if drawn.creators.length > 0}
                <CreatorLinks creators={drawn.creators} {artistLinks} />
              {/if}
              {#if drawn.release_year}
                {#if drawn.creators.length > 0} · {/if}
                {drawn.release_year}
              {/if}
              {#if drawnTvLink.canCast}
                {#if drawn.creators.length > 0 || drawn.release_year} · {/if}
                <a
                  class="meta-details-link"
                  href={drawnHref}
                  aria-label={`Details for ${drawnPlainTitle}`}
                >
                  Details
                </a>
              {/if}
            </div>
          {/if}

          {#if tags.length > 0}
            <div class="sleeve-tags">
              {#each tags.slice(0, 5) as tag (tag)}
                <span class="badge">{tag}</span>
              {/each}
            </div>
          {/if}

          {#if spotifyLink || wikiLink || otherLinks.length > 0}
            <div class="sleeve-links">
              {#if spotifyLink}
                <a
                  href={spotifyLink.href}
                  target="_blank"
                  rel="noopener noreferrer"
                  class="btn btn-small sleeve-spotify-btn"
                >
                  <Icons name="spotify_mark" size={14} />
                  <span>Spotify</span>
                </a>
              {/if}
              {#if wikiLink}
                <a
                  href={wikiLink.href}
                  target="_blank"
                  rel="noopener noreferrer"
                  class="btn btn-small btn-ghost"
                >
                  <Icons name="wiki_mark" size={14} />
                  <span>Wikipedia</span>
                </a>
              {/if}
              {#each otherLinks.slice(0, 2) as lnk (lnk.href)}
                {@const extTvLink = smartTube.resolveLink({
                  url: lnk.href,
                  kind: drawn.kind,
                  itemId: readerItemIds.has(drawn.id) ? drawn.id : null,
                  title: titlePlain[drawn.id] ?? drawn.title,
                  channel: drawn.creators[0] ?? null,
                  preferServerResume: readerItemIds.has(drawn.id),
                })}
                <a
                  href={lnk.href}
                  target={extTvLink.canCast ? undefined : '_blank'}
                  rel="noopener noreferrer"
                  class="btn btn-small btn-ghost"
                  onclick={extTvLink.onclick}
                >
                  <Icons name={extTvLink.canCast ? 'tv' : lnk.icon} size={14} />
                  <span>{extTvLink.canCast ? `Cast to ${extTvLink.deviceName?.trim() || 'TV'}` : lnk.label}</span>
                </a>
              {/each}
            </div>
          {/if}
        </div>
      </div>

      <div class="sleeve-actions">
        <button
          type="button"
          class="btn btn-small btn-primary"
          aria-expanded={openDrawer === 'finish'}
          onclick={() => requestToggleDrawer('finish')}
        >
          Finish &amp; Rank
        </button>
        <button
          type="button"
          class="btn btn-small btn-ghost"
          aria-expanded={openDrawer === 'skip'}
          onclick={() => requestToggleDrawer('skip')}
        >
          Skip
        </button>
      </div>

      {#if openDrawer === 'finish'}
        <form class="sleeve-drawer-form" onsubmit={handleFinish}>
          <div class="field">
            <label for={`draw-finish-notes-${generator.collection_id}`}>Notes (optional)</label>
            <textarea
              id={`draw-finish-notes-${generator.collection_id}`}
              class="textarea-compact"
              bind:value={finishNotes}
              placeholder="Impressions before ranking…"
            ></textarea>
          </div>
          <div class="flex-row">
            <button type="submit" class="btn btn-small btn-primary" disabled={busy}>
              {busy ? 'Saving…' : 'Confirm Finish & Rank'}
            </button>
            <button
              type="button"
              class="btn btn-small btn-ghost"
              onclick={() => void drawerDiscardGuard.requestClose()}
            >
              Cancel
            </button>
          </div>
        </form>
      {:else if openDrawer === 'skip'}
        <form class="sleeve-drawer-form" onsubmit={handleSkip}>
          <div class="field">
            <label for={`draw-skip-notes-${generator.collection_id}`}>Reason (optional)</label>
            <textarea
              id={`draw-skip-notes-${generator.collection_id}`}
              class="textarea-compact"
              bind:value={skipNotes}
              placeholder="Why skip this one?"
            ></textarea>
          </div>
          <div class="flex-row">
            <button type="submit" class="btn btn-small" disabled={busy}>
              {busy ? 'Skipping…' : 'Confirm Skip'}
            </button>
            <button
              type="button"
              class="btn btn-small btn-ghost"
              onclick={() => void drawerDiscardGuard.requestClose()}
            >
              Cancel
            </button>
          </div>
        </form>
      {/if}

      <div class="sleeve-progress">
        <progress value={completedCount} max={Math.max(1, generator.total_pool)}></progress>
        <span class="text-faint">{progressPct}% · {generator.remaining_count} left</span>
      </div>
    </section>
  {/if}
{/if}

<style>
  .album-sleeve {
    container-type: inline-size;
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 2px;
    padding: 0.95rem 1.05rem;
  }

  .sleeve-head {
    display: flex;
    align-items: baseline;
    justify-content: space-between;
    gap: 0.5rem;
    margin-bottom: 0.65rem;
  }

  .album-kicker a {
    color: inherit;
    text-decoration: none;
  }

  .album-kicker a:hover {
    color: var(--accent);
  }

  .sleeve-count {
    font-family: var(--mono);
    font-size: 0.74rem;
    color: var(--ink-faint);
  }

  .sleeve-body {
    display: grid;
    grid-template-columns: 6.25rem minmax(0, 1fr);
    gap: 0.85rem;
    align-items: start;
  }

  .sleeve-art-link {
    display: block;
    text-decoration: none;
  }

  .album-cover,
  .album-cover-placeholder {
    width: 6.25rem;
    height: 6.25rem;
    border-radius: 2px;
    border: 1px solid var(--rule);
    box-shadow: 0 4px 12px var(--shadow-art);
    display: flex;
    align-items: center;
    justify-content: center;
    object-fit: cover;
    background: var(--paper);
    color: var(--ink-faint);
    font-family: var(--display);
    font-size: 2rem;
  }

  .sleeve-info {
    min-width: 0;
  }

  .album-title {
    font-family: var(--display);
    font-size: 1.2rem;
    font-weight: 400;
    line-height: 1.2;
    text-transform: none;
    letter-spacing: 0;
    border: none;
    padding: 0;
    margin: 0 0 0.25rem;
    color: var(--ink);
  }

  .album-title a {
    color: inherit;
    text-decoration: none;
  }

  .album-title a:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .sleeve-meta {
    font-size: 0.84rem;
    color: var(--ink-soft);
    margin-bottom: 0.4rem;
  }

  .sleeve-tags {
    display: flex;
    flex-wrap: wrap;
    gap: 0.28rem;
    margin-bottom: 0.45rem;
  }

  .sleeve-links {
    display: flex;
    flex-wrap: wrap;
    gap: 0.35rem;
  }

  .sleeve-spotify-btn {
    background: var(--paper);
    border-color: var(--control-border);
    color: var(--ink);
  }

  .sleeve-actions {
    display: flex;
    flex-wrap: wrap;
    gap: 0.45rem;
    margin-top: 0.75rem;
  }

  .sleeve-drawer-form {
    margin-top: 0.65rem;
    padding-top: 0.65rem;
    border-top: 1px solid var(--rule);
    display: flex;
    flex-direction: column;
    gap: 0.5rem;
  }

  .sleeve-progress {
    display: flex;
    align-items: center;
    gap: 0.55rem;
    margin-top: 0.75rem;
    font-size: 0.74rem;
  }

  .sleeve-progress progress {
    flex: 1;
    height: 5px;
    accent-color: var(--accent);
  }

  @container (max-width: 315px) {
    .sleeve-body {
      grid-template-columns: 4.75rem minmax(0, 1fr);
      gap: 0.7rem;
    }
    .album-cover,
    .album-cover-placeholder {
      width: 4.75rem;
      height: 4.75rem;
      font-size: 1.65rem;
    }
  }

  @media (max-width: 600px) {
    .sleeve-body {
      grid-template-columns: 5.25rem 1fr;
      gap: 0.75rem;
    }
    .album-cover,
    .album-cover-placeholder {
      width: 5.25rem;
      height: 5.25rem;
    }
  }
</style>
