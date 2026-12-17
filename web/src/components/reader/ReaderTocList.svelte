<script lang="ts">
  import type { TocHeading } from '../../lib/utils/readerProse';

  interface Props {
    items: TocHeading[];
    activeId: string | null;
  }

  let { items, activeId }: Props = $props();
</script>

<ul class="reader-toc">
  {#each items as heading (heading.id)}
    <li class:toc-sub={heading.level >= 4}>
      <a href={`#${heading.id}`} class:is-current={activeId === heading.id}>
        {heading.text}
      </a>
    </li>
  {/each}
</ul>

<style>
  .reader-toc {
    list-style: none;
    padding: 0;
    margin: 0;
  }

  .reader-toc li {
    margin-bottom: 0.32rem;
    line-height: 1.32;
  }

  .reader-toc li.toc-sub {
    padding-left: 0.75rem;
    font-size: 0.76rem;
  }

  .reader-toc a {
    color: var(--ink-soft);
    text-decoration: none;
  }

  .reader-toc a:hover,
  .reader-toc a.is-current {
    color: var(--accent);
  }

  .reader-toc a.is-current {
    font-weight: 600;
  }
</style>
