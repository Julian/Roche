<script lang="ts">
  import type { Feed } from '../../lib/api/types';

  interface Props {
    feed: Feed;
    canToggleFullContent: boolean;
    busy: boolean;
    variant: 'compact' | 'rail';
    onToggleAutoFetch: () => void | Promise<void>;
    onToggleShowInInbox: () => void | Promise<void>;
  }

  let {
    feed,
    canToggleFullContent,
    busy,
    variant,
    onToggleAutoFetch,
    onToggleShowInInbox,
  }: Props = $props();
</script>

{#if variant === 'compact'}
  <div class="reader-compact-feed-prefs">
    {#if canToggleFullContent}
      <button
        type="button"
        class="btn btn-small btn-ghost"
        aria-pressed={Boolean(feed.fetch_full_content)}
        aria-busy={busy}
        disabled={busy}
        onclick={() => void onToggleAutoFetch()}
      >
        {#if feed.fetch_full_content}<span aria-hidden="true">✓ </span>{/if}Auto-fetch full articles
      </button>
    {/if}
    <button
      type="button"
      class="btn btn-small btn-ghost"
      aria-pressed={Boolean(feed.show_in_inbox)}
      aria-busy={busy}
      disabled={busy}
      onclick={() => void onToggleShowInInbox()}
    >
      {#if feed.show_in_inbox}<span aria-hidden="true">✓ </span>{/if}Show in Inbox
    </button>
  </div>
{:else}
  {#if canToggleFullContent}
    <button
      type="button"
      class="reader-rail-link reader-rail-link-btn"
      aria-pressed={Boolean(feed.fetch_full_content)}
      aria-busy={busy}
      disabled={busy}
      onclick={() => void onToggleAutoFetch()}
    >
      {#if feed.fetch_full_content}<span aria-hidden="true">✓ </span>{/if}Always fetch full articles for feed
    </button>
  {/if}
  <button
    type="button"
    class="reader-rail-link reader-rail-link-btn"
    aria-pressed={Boolean(feed.show_in_inbox)}
    aria-busy={busy}
    disabled={busy}
    onclick={() => void onToggleShowInInbox()}
  >
    {#if feed.show_in_inbox}<span aria-hidden="true">✓ </span>{/if}Show feed in Inbox
  </button>
{/if}

<style>
  .reader-compact-feed-prefs {
    display: inline-flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.45rem;
  }
</style>
