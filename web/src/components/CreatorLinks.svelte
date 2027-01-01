<script lang="ts">
  interface Props {
    creators: string[];
    artistLinks?: Record<string, string>;
    openNewTab?: boolean;
    returnTo?: string;
  }

  let { creators, artistLinks = {}, openNewTab = false, returnTo = '' }: Props = $props();

  function artistHref(artistId: string): string {
    const base = `/entries/${encodeURIComponent(artistId)}`;
    return returnTo && !openNewTab ? `${base}?return_to=${encodeURIComponent(returnTo)}` : base;
  }
</script>

{#each creators as creator, idx (creator + idx)}
  {#if idx > 0},{/if}
  {@const artistId = artistLinks[creator.trim().toLowerCase()]}
  {#if artistId}
    <a
      href={artistHref(artistId)}
      target={openNewTab ? '_blank' : undefined}
      rel={openNewTab ? 'noopener' : undefined}
    >
      {creator}
    </a>
  {:else}
    {creator}
  {/if}
{/each}
