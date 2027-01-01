<script lang="ts">
  import type { ReaderFoundInLink } from '../lib/api/types';
  import { formatFoundInTooltip, resolveFoundInLinks } from '../lib/utils/foundIn';

  interface Props {
    links?: readonly ReaderFoundInLink[] | null;
    returnTo?: string | null;
    compact?: boolean;
  }

  let { links = [], returnTo = null, compact = false }: Props = $props();

  let resolved = $derived(resolveFoundInLinks(links, returnTo));
  let first = $derived(resolved[0] ?? null);
  let extraCount = $derived(Math.max(0, resolved.length - 1));
  let tooltip = $derived(formatFoundInTooltip(resolved));
</script>

{#if first}
  <span class="found-in-cue" class:is-compact={compact} title={tooltip}>
    <span class="found-in-cue-prefix">via</span>
    {#if first.kind === 'internal'}
      <a
        class="found-in-cue-link"
        href={first.href}
        aria-label={
          extraCount > 0
            ? `Found in ${first.title} and ${extraCount} more source${extraCount === 1 ? '' : 's'}`
            : `Found in ${first.title}`
        }
      >
        <span class="found-in-cue-title">{first.title}</span>
      </a>
    {:else if first.kind === 'external'}
      <a
        class="found-in-cue-link"
        href={first.href}
        target="_blank"
        rel="noopener noreferrer"
        aria-label={
          extraCount > 0
            ? `Found in ${first.title} and ${extraCount} more source${extraCount === 1 ? '' : 's'} (opens in new tab)`
            : `Found in ${first.title} (opens in new tab)`
        }
      >
        <span class="found-in-cue-title">{first.title}</span><span
          class="ext-link-mark"
          aria-hidden="true"
        >
          ↗
        </span>
      </a>
    {:else}
      <span class="found-in-cue-text">{first.title}</span>
    {/if}
    {#if extraCount > 0}
      <span class="found-in-cue-more" aria-hidden="true">+{extraCount}</span>
    {/if}
  </span>
{/if}

<style>
  .found-in-cue {
    display: inline-flex;
    align-items: center;
    gap: 0.25rem;
    min-width: 0;
    max-width: 100%;
    color: var(--ink-faint);
    font-size: 0.78rem;
    line-height: 1.3;
  }

  .found-in-cue.is-compact {
    font-size: 0.75rem;
  }

  .found-in-cue-prefix {
    flex-shrink: 0;
    font-style: italic;
  }

  .found-in-cue-link {
    display: inline-flex;
    align-items: center;
    min-height: 24px;
    min-width: 0;
    max-width: 18rem;
    color: var(--ink-soft);
    text-decoration: none;
  }

  .found-in-cue.is-compact .found-in-cue-link,
  .found-in-cue.is-compact .found-in-cue-text {
    max-width: 12.5rem;
  }

  .found-in-cue-link:hover {
    color: var(--accent);
    text-decoration: underline;
  }

  .found-in-cue-title,
  .found-in-cue-text {
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .found-in-cue-text {
    max-width: 18rem;
    color: var(--ink-soft);
  }

  .found-in-cue-more {
    flex-shrink: 0;
    font-family: var(--mono);
    font-size: 0.7rem;
    color: var(--ink-faint);
    font-variant-numeric: tabular-nums;
  }

  @media (pointer: coarse) {
    .found-in-cue-link {
      min-height: 44px;
    }
  }
</style>
