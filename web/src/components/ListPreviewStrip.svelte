<script lang="ts">
  import ListPreviewThumb from './ListPreviewThumb.svelte';

  interface Props {
    thumbs: ReadonlyArray<readonly [string, string]>;
    size?: 'sm' | 'md';
  }

  let { thumbs, size = 'md' }: Props = $props();
</script>

{#if thumbs.length > 0}
  <div class="preview-strip" class:is-sm={size === 'sm'} aria-hidden="true">
    {#each thumbs as [title, thumbUrl], thumbIdx (`${thumbIdx}-${thumbUrl}`)}
      <ListPreviewThumb {title} src={thumbUrl} {size} />
    {/each}
  </div>
{/if}

<style>
  .preview-strip {
    display: flex;
    gap: 0.35rem;
    margin-top: 0.45rem;
    flex-wrap: wrap;
  }

  .preview-strip.is-sm {
    gap: 0.28rem;
    margin-top: 0.35rem;
  }
</style>
