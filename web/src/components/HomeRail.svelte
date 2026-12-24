<script lang="ts">
  import type { FeedType, HomePayload } from '../lib/api/types';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import { dearrow } from '../lib/stores/dearrow.svelte';
  import { resolveCatalogEntryHref } from '../lib/utils/entryDetail';
  import {
    consumptionStatusLabel,
    formatMonthDay,
    statusBadgeClass,
  } from '../lib/utils/format';
  import { externalOnlyVideoHref, extractYouTubeVideoId } from '../lib/utils/video';
  import CreatorLinks from './CreatorLinks.svelte';
  import DrawSleeve from './DrawSleeve.svelte';
  import Icons from './Icons.svelte';
  import ItemRow from './ItemRow.svelte';
  import MathTitle from './MathTitle.svelte';
  import QuickSaveUrlForm from './QuickSaveUrlForm.svelte';
  import RowThumbnail from './RowThumbnail.svelte';

  interface Props {
    data: HomePayload;
    feedThumbnailById?: Record<string, string | null>;
    feedTypeById?: Record<string, FeedType>;
    tagIdByLowerName?: Record<string, string>;
    returnTo?: string;
    onWidgetsChanged?: () => void | Promise<void>;
    onWtrItemCompleted?: (id: string) => void | Promise<void>;
    onWtrItemRestored?: () => void | Promise<void>;
  }

  let {
    data,
    feedThumbnailById = {},
    feedTypeById = {},
    tagIdByLowerName = {},
    returnTo = '/',
    onWidgetsChanged,
    onWtrItemCompleted,
    onWtrItemRestored,
  }: Props = $props();

  let readerIds = $derived(new Set(data.reader_item_ids ?? []));
  let subscribedFeedIds = $derived(new Set(data.subscribed_feed_ids ?? []));
</script>

<div id="home-rail" class="home-rail">
  {#each data.active_generators as gen (gen.collection_id)}
    <DrawSleeve
      generator={gen}
      externalLinks={gen.current_entry ? (data.generator_external_links[gen.current_entry.id] ?? []) : []}
      tags={gen.current_entry ? (data.generator_tags[gen.current_entry.id] ?? []) : []}
      artistLinks={data.artist_links}
      {subscribedFeedIds}
      titleHtml={data.title_html}
      titlePlain={data.title_plain}
      onUpdated={onWidgetsChanged}
    />
  {/each}

  <section class="rail-block rail-card" aria-label="Reading Queue">
    <div class="section-head section-head-link mt-0">
      <h3>
        <a class="section-head-anchor" href="/queue">
          Queue ({data.want_to_read_total}{data.other_want_total > 0 ? ` + ${data.other_want_total}` : ''})
        </a>
      </h3>
      <span class="section-action">All →</span>
    </div>

    <QuickSaveUrlForm
      variant="inline"
      urlId="home-quick-save-url"
      urlLabel="Save URL to reading queue"
      urlPlaceholder="Add URL to queue…"
      submitLabel="Save"
      onSaved={() => onWidgetsChanged?.()}
    />

    {#if data.want_to_read_items.length === 0}
      {#if data.want_to_read_total > 0 && data.in_progress.length > 0}
        <p class="empty">All saved articles are currently in progress.</p>
      {:else if data.want_to_read_total > 0}
        <p class="empty">
          More saved articles are in your <a href="/queue">Queue →</a>
        </p>
      {:else if data.other_want_total > 0}
        <p class="empty">
          No saved articles. <a href="/queue">View {data.other_want_total} in other queues →</a>
        </p>
      {:else}
        <p class="empty">No saved articles in your reading queue.</p>
      {/if}
    {:else}
      <ul class="inbox-list">
        {#each data.want_to_read_items as item (item.id)}
          <ItemRow
            {item}
            variant="compact"
            titleHtml={data.title_html[item.id]}
            titlePlain={data.title_plain[item.id]}
            faviconCandidates={data.favicon_candidates[item.id] ?? []}
            feedThumbnailUrl={item.feed_id ? (feedThumbnailById[item.feed_id] ?? null) : null}
            feedType={item.feed_id ? (feedTypeById[item.feed_id] ?? null) : null}
            {tagIdByLowerName}
            {returnTo}
            onTriageRemoved={(id) => void onWtrItemCompleted?.(id)}
            onTriageRestored={() => void (onWtrItemRestored ?? onWidgetsChanged)?.()}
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
          {@const dearrowState = dearrow.resolveEntry(log.entry, data.title_plain, data.title_html)}
          {@const plainTitle = dearrowState.title}
          {@const extHref = externalOnlyVideoHref(log.entry)}
          {@const ytVideoId = log.entry.kind === 'channel' ? null : extractYouTubeVideoId(log.entry.url)}
          {@const canCastTv = Boolean(smartTube.activeDevice && ytVideoId)}
          {@const isEmbeddableYouTube = Boolean(ytVideoId)}
          {@const detailsHref = readerIds.has(log.entry.id)
            ? `/reader/${encodeURIComponent(log.entry.id)}?return_to=${encodeURIComponent(returnTo)}`
            : `/entries/${encodeURIComponent(log.entry.id)}`}
          {@const primaryHref =
            extHref ??
            (isEmbeddableYouTube
              ? detailsHref
              : resolveCatalogEntryHref(log.entry, { subscribedFeedIds }))}
          {@const tvCastTarget = {
            url: log.entry.url,
            itemId: readerIds.has(log.entry.id) ? log.entry.id : null,
            title: data.title_plain[log.entry.id] ?? log.entry.title,
            channel: log.entry.creators[0] ?? null,
          }}
          <li class="home-diary-row">
            <RowThumbnail
              src={dearrowState.thumbnailUrl}
              fallbackSrc={dearrowState.fallbackThumbnailUrl}
              title={plainTitle}
              href={primaryHref}
              target={extHref && !canCastTv ? '_blank' : undefined}
              rel={extHref ? 'noopener noreferrer' : undefined}
              onclick={ytVideoId ? (e) => smartTube.handleYouTubeLinkClick(e, tvCastTarget) : undefined}
              surface="paper"
            />
            <div class="home-diary-main">
              {#if extHref || canCastTv}
                <a
                  class="home-diary-title"
                  href={primaryHref}
                  target={extHref && !canCastTv ? '_blank' : undefined}
                  rel={extHref ? 'noopener noreferrer' : undefined}
                  onclick={ytVideoId ? (e) => smartTube.handleYouTubeLinkClick(e, tvCastTarget) : undefined}
                >
                  <MathTitle html={dearrowState.titleHtml} text={plainTitle} />{#if canCastTv}<span class="tv-cast-mark" aria-hidden="true"><Icons name="tv" /></span><span class="sr-only"> (casts to {smartTube.activeDevice?.name})</span>{:else}<span class="ext-link-mark" aria-hidden="true">↗</span><span class="sr-only"> (opens in new tab)</span>{/if}
                </a>
              {:else}
                <a
                  class="home-diary-title"
                  href={primaryHref}
                >
                  <MathTitle html={dearrowState.titleHtml} text={plainTitle} />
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
                    class="home-diary-details"
                    href={detailsHref}
                    aria-label={`Details for ${plainTitle}`}
                  >
                    Details
                  </a>
                {/if}
              </div>
            </div>
            <div class="home-diary-badge">
              {#if log.status !== 'consumed'}
                <span class="badge {statusBadgeClass(log.status)}">{consumptionStatusLabel(log.status)}</span>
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
  .home-diary-list {
    list-style: none;
    padding: 0;
    margin: 0.35rem 0 0;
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
    text-decoration: none;
  }

  .home-diary-details:hover {
    color: var(--accent);
    text-decoration: underline;
  }
</style>
