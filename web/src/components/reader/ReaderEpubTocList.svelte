<script lang="ts">
  import type { EpubTocEntry } from '../../lib/api/types';

  interface Props {
    entries: EpubTocEntry[];
    activeIndex: number | null;
    onSelect: (entry: EpubTocEntry) => void;
  }

  let { entries, activeIndex, onSelect }: Props = $props();
</script>

<ul class="reader-toc reader-epub-toc">
  {#each entries as entry (entry.index)}
    {@const depth = Math.min(Math.max(0, entry.depth), 4)}
    <li class:toc-sub={depth > 0} style:--toc-depth={depth}>
      {#if entry.spine_index !== null}
        <button
          type="button"
          class="epub-toc-btn"
          class:is-current={activeIndex === entry.index}
          aria-current={activeIndex === entry.index ? 'location' : undefined}
          onclick={() => onSelect(entry)}
        >
          {entry.label}
        </button>
      {:else}
        <span class="epub-toc-heading">{entry.label}</span>
      {/if}
    </li>
  {/each}
</ul>

<style>
  .reader-epub-toc {
    list-style: none;
    padding: 0;
    margin: 0;
  }

  .reader-epub-toc li {
    margin-bottom: 0.28rem;
    padding-left: calc(var(--toc-depth, 0) * 0.72rem);
    line-height: 1.32;
  }

  .reader-epub-toc li.toc-sub {
    font-size: 0.76rem;
  }

  .epub-toc-btn {
    display: inline-flex;
    align-items: center;
    width: 100%;
    padding: 0.14rem 0;
    margin: 0;
    border: 0;
    background: none;
    color: var(--ink-soft);
    font: inherit;
    text-align: left;
    cursor: pointer;
    overflow-wrap: anywhere;
  }

  .epub-toc-btn:hover,
  .epub-toc-btn.is-current {
    color: var(--accent);
  }

  .epub-toc-btn.is-current {
    font-weight: 600;
  }

  .epub-toc-heading {
    display: block;
    padding: 0.14rem 0;
    color: var(--ink-faint);
    font-weight: 600;
  }

  @media (pointer: coarse) {
    .epub-toc-btn {
      min-height: 44px;
      padding: 0.35rem 0;
    }
  }
</style>
