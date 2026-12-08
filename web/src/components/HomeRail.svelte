<script lang="ts">
  import { api, ApiError } from '../lib/api/client';
  import type { HomePayload, ItemDetail } from '../lib/api/types';
  import { toast } from '../lib/stores/toast.svelte';
  import {
    consumptionStatusLabel,
    formatMonthDay,
    normalizeUrlInput,
    statusBadgeClass,
  } from '../lib/utils/format';
  import { isVideoItem, videoExternalHref } from '../lib/utils/video';
  import CreatorLinks from './CreatorLinks.svelte';
  import DrawSleeve from './DrawSleeve.svelte';
  import ItemRow from './ItemRow.svelte';
  import MathTitle from './MathTitle.svelte';

  interface Props {
    data: HomePayload;
    feedThumbnailById?: Record<string, string | null>;
    tagIdByLowerName?: Record<string, string>;
    returnTo?: string;
    onWidgetsChanged?: () => void | Promise<void>;
    onWtrItemCompleted?: (id: string) => void | Promise<void>;
    onWtrItemRestored?: () => void | Promise<void>;
  }

  let {
    data,
    feedThumbnailById = {},
    tagIdByLowerName = {},
    returnTo = '/',
    onWidgetsChanged,
    onWtrItemCompleted,
    onWtrItemRestored,
  }: Props = $props();

  let quickSaveUrl = $state('');
  let saveBusy = $state(false);
  let readerIds = $derived(new Set(data.reader_item_ids ?? []));

  async function handleQuickSave(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    const url = normalizeUrlInput(quickSaveUrl);
    if (!url || saveBusy) return;
    saveBusy = true;
    try {
      const saved = await api.post<ItemDetail>('/api/v1/items/save', { url });
      quickSaveUrl = '';
      toast.show(
        isVideoItem(saved)
          ? `Saved '${saved.title}' to Video Queue`
          : `Saved '${saved.title}' to Queue`,
      );
      await onWidgetsChanged?.();
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to save URL.', { isError: true });
    } finally {
      saveBusy = false;
    }
  }
</script>

<div id="home-rail" class="home-rail">
  {#each data.active_generators as gen (gen.collection_id)}
    <DrawSleeve
      generator={gen}
      externalLinks={gen.current_entry ? (data.generator_external_links[gen.current_entry.id] ?? []) : []}
      tags={gen.current_entry ? (data.generator_tags[gen.current_entry.id] ?? []) : []}
      artistLinks={data.artist_links}
      titleHtml={data.title_html}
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

    <form class="quick-save-form" onsubmit={handleQuickSave}>
      <label for="home-quick-save-url" class="sr-only">Save URL to reading queue</label>
      <input
        id="home-quick-save-url"
        type="text"
        placeholder="Add URL to queue…"
        bind:value={quickSaveUrl}
      />
      <button type="submit" class="btn btn-small btn-primary" disabled={saveBusy || !quickSaveUrl.trim()}>
        Save
      </button>
    </form>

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
            titleHtml={data.title_html[item.id]}
            feedThumbnailUrl={item.feed_id ? (feedThumbnailById[item.feed_id] ?? null) : null}
            {tagIdByLowerName}
            {returnTo}
            compact
            primaryMode="done"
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
          {@const extHref = videoExternalHref(log.entry)}
          {@const detailsHref = readerIds.has(log.entry.id)
            ? `/reader/${encodeURIComponent(log.entry.id)}?return_to=${encodeURIComponent(returnTo)}`
            : `/entries/${encodeURIComponent(log.entry.id)}`}
          <li class="home-diary-row">
            <span class="home-diary-date">{formatMonthDay(log.ts)}</span>
            <div class="home-diary-main">
              {#if extHref}
                <a
                  class="home-diary-title"
                  href={extHref}
                  target="_blank"
                  rel="noopener noreferrer"
                >
                  <MathTitle html={data.title_html[log.entry.id]} text={log.entry.title} /><span class="ext-link-mark" aria-hidden="true">↗</span><span class="sr-only"> (opens in new tab)</span>
                </a>
              {:else}
                <a class="home-diary-title" href={`/entries/${encodeURIComponent(log.entry.id)}`}>
                  <MathTitle html={data.title_html[log.entry.id]} text={log.entry.title} />
                </a>
              {/if}
              {#if log.entry.creators.length > 0 || extHref}
                <div class="home-diary-sub">
                  {#if log.entry.creators.length > 0}
                    <CreatorLinks creators={log.entry.creators} artistLinks={data.artist_links} />
                  {/if}
                  {#if extHref}
                    {#if log.entry.creators.length > 0}
                      <span class="home-diary-sep" aria-hidden="true">·</span>
                    {/if}
                    <a
                      class="home-diary-details"
                      href={detailsHref}
                      aria-label={`Details for ${log.entry.title}`}
                    >
                      Details
                    </a>
                  {/if}
                </div>
              {/if}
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
  .quick-save-form {
    display: flex;
    gap: 0.4rem;
    margin: 0.65rem 0 0.5rem;
  }

  .quick-save-form input {
    flex: 1;
    min-width: 0;
    padding: 0.3rem 0.5rem;
    font-size: 0.84rem;
  }

  .home-diary-list {
    list-style: none;
    padding: 0;
    margin: 0.35rem 0 0;
  }

  .home-diary-row {
    display: grid;
    grid-template-columns: 3.6rem minmax(0, 1fr) auto;
    gap: 0.55rem;
    align-items: baseline;
    padding: 0.42rem 0;
    border-bottom: 1px solid var(--rule-soft);
    font-size: 0.86rem;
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
