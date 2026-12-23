<script lang="ts">
  import type { FeedType } from '../lib/api/types';
  import type { PodcastSettingsDraft } from '../lib/utils/podcastSettings';
  import PodcastFeedSettingsFields from './PodcastFeedSettingsFields.svelte';

  interface Props {
    idPrefix: string;
    feedType: FeedType;
    includeShorts: boolean;
    fetchFullContent: boolean;
    showInInbox: boolean;
    podcast: PodcastSettingsDraft;
    podcastCollapsible?: boolean;
    spaced?: boolean;
  }

  let {
    idPrefix,
    feedType,
    includeShorts = $bindable(),
    fetchFullContent = $bindable(),
    showInInbox = $bindable(),
    podcast = $bindable(),
    podcastCollapsible = false,
    spaced = false,
  }: Props = $props();
</script>

{#if feedType === 'youtube'}
  <div class="field field-check" class:mb-sm={spaced}>
    <input
      id={`${idPrefix}-include-shorts`}
      type="checkbox"
      bind:checked={includeShorts}
    />
    <label for={`${idPrefix}-include-shorts`}>Include YouTube Shorts</label>
  </div>
{:else if feedType === 'rss'}
  <div class="field field-check" class:mb-sm={spaced}>
    <input
      id={`${idPrefix}-fetch-full-content`}
      type="checkbox"
      bind:checked={fetchFullContent}
    />
    <label for={`${idPrefix}-fetch-full-content`}>
      Fetch full articles from original web pages
    </label>
  </div>
{:else if feedType === 'podcast'}
  {#if podcastCollapsible}
    <details class="editorial-panel rail-editorial-panel">
      <summary>Podcast Settings (optional)</summary>
      <div class="mt-sm">
        <PodcastFeedSettingsFields
          idPrefix={`${idPrefix}-podcast`}
          bind:draft={podcast}
          compact
        />
      </div>
    </details>
  {:else}
    <PodcastFeedSettingsFields {idPrefix} bind:draft={podcast} />
  {/if}
{/if}

<div class="field-check-block" class:mb-sm={spaced}>
  <div class="field field-check">
    <input
      id={`${idPrefix}-show-in-inbox`}
      type="checkbox"
      aria-describedby={`${idPrefix}-show-in-inbox-hint`}
      bind:checked={showInInbox}
    />
    <label for={`${idPrefix}-show-in-inbox`}>Show in Inbox</label>
  </div>
  <p id={`${idPrefix}-show-in-inbox-hint`} class="field-hint">
    Show new items in the main Inbox stream. You can still read them directly from this feed.
  </p>
</div>

<style>
  .field-check-block {
    display: flex;
    flex-direction: column;
    gap: 0.15rem;
  }

  .field-hint {
    margin: 0.15rem 0 0;
    font-size: 0.78rem;
    line-height: 1.4;
    color: var(--ink-soft);
    overflow-wrap: break-word;
  }
</style>
