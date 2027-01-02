<script lang="ts">
  import type { HomePayload } from '../lib/api/types';
  import { modals } from '../lib/stores/modals.svelte';
  import { resolveCatalogEntryPresentation } from '../lib/utils/catalogEntryPresentation';
  import { consumptionStatusLabel, formatMonthDay, statusBadgeClass } from '../lib/utils/format';
  import { externalOnlyVideoHref } from '../lib/utils/video';
  import CreatorLinks from './CreatorLinks.svelte';
  import DrawSleeve from './DrawSleeve.svelte';
  import HomeQueueRow from './HomeQueueRow.svelte';
  import MathTitle from './MathTitle.svelte';
  import QuickSaveUrlForm from './QuickSaveUrlForm.svelte';
  import RowThumbnail from './RowThumbnail.svelte';
  import TvCastMark from './TvCastMark.svelte';

  interface Props {
    data: HomePayload;
    returnTo?: string;
    onWidgetsChanged?: () => void | Promise<void>;
    onQueueItemCompleted?: (id: string) => void | Promise<void>;
    onQueueItemRemoved?: (id: string) => void | Promise<void>;
    onQueueItemRestored?: () => void | Promise<void>;
  }

  let {
    data,
    returnTo = '/',
    onWidgetsChanged,
    onQueueItemCompleted,
    onQueueItemRemoved,
    onQueueItemRestored,
  }: Props = $props();

  let readerIds = $derived(new Set(data.reader_item_ids ?? []));
  let subscribedFeedIds = $derived(new Set(data.subscribed_feed_ids ?? []));
</script>

<div id="home-rail" class="home-rail">
  {#each data.active_generators as gen (gen.collection_id)}
    <DrawSleeve
      generator={gen}
      externalLinks={
        gen.current_entry ? (data.generator_external_links[gen.current_entry.id] ?? []) : []
      }
      tags={gen.current_entry ? (data.generator_tags[gen.current_entry.id] ?? []) : []}
      artistLinks={data.artist_links}
      readerItemIds={readerIds}
      {subscribedFeedIds}
      {returnTo}
      titleHtml={data.title_html}
      titlePlain={data.title_plain}
      onUpdated={onWidgetsChanged}
    />
  {/each}

  <section class="rail-block rail-card" aria-label="Queue">
    <div class="section-head section-head-link mt-0">
      <h3>
        <a class="section-head-anchor" href="/queue">Queue ({data.queue_total})</a>
      </h3>
      <span class="section-action">All →</span>
    </div>

    <QuickSaveUrlForm
      variant="inline"
      urlId="home-quick-save-url"
      urlLabel="Save URL to queue"
      urlPlaceholder="Add URL to queue…"
      submitLabel="Save"
      onSaved={() => onWidgetsChanged?.()}
    />
    <div class="home-queue-upload-row">
      <button
        type="button"
        class="link-btn home-queue-upload-btn"
        onclick={() => modals.openQuickLog('upload')}
      >
        + Upload EPUB / PDF…
      </button>
    </div>

    {#if data.queue_items.length === 0}
      {#if data.queue_total > 0 && data.in_progress.length > 0}
        <p class="empty">All queued items are currently in progress.</p>
      {:else if data.queue_total > 0}
        <p class="empty">More items are in your <a href="/queue">Queue →</a></p>
      {:else}
        <p class="empty">Your queue is empty.</p>
      {/if}
    {:else}
      <ul class="home-queue-list">
        {#each data.queue_items as qItem (qItem.entry.id)}
          <HomeQueueRow
            entry={qItem.entry}
            addedAt={qItem.added_at}
            titleHtml={data.title_html[qItem.entry.id]}
            titlePlain={data.title_plain[qItem.entry.id]}
            feedTitle={data.entry_feed_titles[qItem.entry.id]}
            faviconCandidates={data.favicon_candidates[qItem.entry.id] ?? []}
            foundInLinks={data.found_in_by_entry_id?.[qItem.entry.id] ?? []}
            artistLinks={data.artist_links}
            isReader={readerIds.has(qItem.entry.id)}
            isSubscribedFeed={subscribedFeedIds.has(qItem.entry.id)}
            durationSeconds={data.entry_durations[qItem.entry.id] ?? null}
            {returnTo}
            onCompleted={(id) =>
              onQueueItemCompleted ? onQueueItemCompleted(id) : onWidgetsChanged?.()
            }
            onRemoved={(id) => (onQueueItemRemoved ? onQueueItemRemoved(id) : onWidgetsChanged?.())}
            onRestored={() => (onQueueItemRestored ?? onWidgetsChanged)?.()}
          />
        {/each}
      </ul>
    {/if}
  </section>

  <section class="rail-block rail-card" aria-label="Recent Diary">
    <div class="section-head section-head-link mt-0">
      <h3><a class="section-head-anchor" href="/diary">Recent Diary</a></h3>
      <span class="section-action">All →</span>
    </div>

    {#if data.recent_diary.length === 0}
      <p class="empty">No diary logs yet.</p>
    {:else}
      <ul class="home-diary-list">
        {#each data.recent_diary as log (log.id)}
          {@const tier = data.diary_tiers[log.entry.id]}
          {@const p = resolveCatalogEntryPresentation(log.entry, {
            subscribedFeedIds,
            readerItemIds: readerIds,
            titlePlain: data.title_plain,
            titleHtml: data.title_html,
            openReaderOnPrimary: false,
          })}
          {@const extHref = externalOnlyVideoHref(log.entry)}
          {@const canCastTv = p.tvLink.canCast}
          {@const detailsHref = p.hasReader
            ? returnTo
              ? `${p.readerHref}?return_to=${encodeURIComponent(returnTo)}`
              : p.readerHref
            : p.entryHref}
          {@const primaryHref = extHref ?? (p.tvLink.videoId ? detailsHref : p.href)}
          <li class="home-diary-row">
            <RowThumbnail
              src={p.thumbnailUrl}
              fallbackSrc={p.fallbackThumbnailUrl}
              title={p.title}
              href={primaryHref}
              target={extHref && !canCastTv ? '_blank' : undefined}
              rel={extHref ? 'noopener noreferrer' : undefined}
              onclick={p.tvLink.onclick}
              surface="paper"
            />
            <div class="home-diary-main">
              {#if extHref || canCastTv}
                <a
                  class="home-diary-title"
                  href={primaryHref}
                  target={extHref && !canCastTv ? '_blank' : undefined}
                  rel={extHref ? 'noopener noreferrer' : undefined}
                  onclick={p.tvLink.onclick}
                >
                  <MathTitle html={p.titleHtml} text={p.title} />{#if canCastTv}
                    <TvCastMark deviceName={p.tvLink.deviceName} />
                  {:else}
                    <span class="ext-link-mark" aria-hidden="true">↗</span><span class="sr-only">
                      (opens in new tab)
                    </span>
                  {/if}
                </a>
              {:else}
                <a class="home-diary-title" href={primaryHref}>
                  <MathTitle html={p.titleHtml} text={p.title} />
                </a>
              {/if}
              <div class="home-diary-sub">
                <span class="home-diary-date">{formatMonthDay(log.ts)}</span>
                {#if log.entry.creators.length > 0}
                  <span class="home-diary-sep" aria-hidden="true">·</span>
                  <CreatorLinks creators={log.entry.creators} artistLinks={data.artist_links} />
                {/if}
                {#if extHref || canCastTv}
                  <span class="home-diary-sep" aria-hidden="true">·</span>
                  <a
                    class="meta-details-link home-diary-details"
                    href={detailsHref}
                    aria-label={`Details for ${p.title}`}
                  >
                    Details
                  </a>
                {/if}
              </div>
            </div>
            <div class="home-diary-badge">
              {#if log.status !== 'consumed'}
                <span class="badge {statusBadgeClass(log.status)}">
                  {consumptionStatusLabel(log.status)}
                </span>
              {:else if tier}
                <span class="tier-pill tier-{tier}">{tier}</span>
              {/if}
            </div>
          </li>
        {/each}
      </ul>
    {/if}
  </section>
</div>

<style>
  .home-queue-list,
  .home-diary-list {
    list-style: none;
    padding: 0;
    margin: 0.35rem 0 0;
  }

  .home-queue-upload-row {
    margin: -0.15rem 0 0.45rem;
  }

  .home-queue-upload-btn {
    font-size: 0.78rem;
    color: var(--ink-soft);
  }

  .home-queue-upload-btn:hover {
    color: var(--link);
  }

  .home-diary-row {
    --row-thumb-width: 2.85rem;
    --row-thumb-placeholder-size: 1.05rem;
    display: flex;
    align-items: stretch;
    gap: 0.55rem;
    padding: 0;
    border-bottom: 1px solid var(--rule-soft);
    font-size: 0.86rem;
  }

  .home-diary-main {
    flex: 1 1 0;
    min-width: 0;
    padding-block: 0.45rem;
    overflow-wrap: anywhere;
  }

  .home-diary-badge {
    align-self: center;
    flex-shrink: 0;
    padding-block: 0.45rem;
  }

  .home-diary-row:last-child {
    border-bottom: none;
  }

  .home-diary-date {
    font-family: var(--mono);
    font-size: 0.74rem;
    color: var(--ink-faint);
    white-space: nowrap;
  }

  .home-diary-title {
    display: inline-block;
    color: var(--ink);
    text-decoration: none;
    font-family: var(--display);
    font-size: 0.94rem;
    line-height: 1.35;
    padding: 0.1rem 0;
  }

  .home-diary-title:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .home-diary-sub {
    font-size: 0.76rem;
    color: var(--ink-faint);
    margin-top: 0.25rem;
    line-height: 1.5;
  }

  .home-diary-sub :global(a) {
    display: inline-block;
    padding: 0.15rem 0;
  }

  .home-diary-sep {
    margin: 0 0.32rem;
  }

  .home-diary-details {
    color: var(--ink-soft);
  }

  .home-diary-details:hover {
    color: var(--accent);
  }

  @media (pointer: coarse) {
    .home-diary-sub :global(a) {
      min-height: 44px;
      display: inline-flex;
      align-items: center;
    }
  }
</style>
