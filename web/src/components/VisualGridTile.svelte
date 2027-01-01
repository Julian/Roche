<script module lang="ts">
  import type { ArtworkAspect } from '../lib/utils/viewMode';

  export interface VisualGridTileArtwork {
    src?: string | null;
    fallbackSrc?: string | null;
    forceFallback?: boolean;
    aspect: ArtworkAspect;
    fit?: 'cover' | 'contain';
    focalTop?: boolean;
    hasTopOverlay?: boolean;
    hasTopEndDot?: boolean;
    kicker?: string;
    subtitle?: string;
  }
</script>

<script lang="ts">
  import type { Snippet } from 'svelte';
  import type { ClassValue, HTMLAttributes } from 'svelte/elements';
  import ArtworkTileFrame from './ArtworkTileFrame.svelte';
  import MathTitle from './MathTitle.svelte';
  import TvCastMark from './TvCastMark.svelte';

  interface Props extends Omit<HTMLAttributes<HTMLLIElement>, 'class' | 'children' | 'title'> {
    showLabels: boolean;
    href: string;
    opensExternally?: boolean;
    onLinkClick?: (e: MouseEvent) => void;
    title: string;
    titleHtml?: string | null;
    canCastTv?: boolean;
    tvDeviceName?: string | null;
    galleryAriaLabel?: string;
    circular?: boolean;
    artwork: VisualGridTileArtwork;
    duration?: string | null;
    progressPct?: number | null;
    /** BEM-style prefix (e.g. `'catalog'`, `'stream'`) emitting `${p}-tile`, `${p}-caption`, `${p}-title-link`, `${p}-title-row`, and `${p}-gallery-*` hooks. */
    classPrefix?: string;
    class?: ClassValue;
    /** Override default `${classPrefix}-title-link` (kept for `FeedsVisualGrid`'s `.feed-tile-title` hook tested in `web-a11y/tests/view-modes.spec.ts`). */
    titleClass?: ClassValue;
    artworkFallback?: Snippet;
    artworkOverlay?: Snippet;
    titleTrailing?: Snippet;
    captionMeta?: Snippet;
    galleryActions?: Snippet;
    galleryExtra?: Snippet;
    scrimMeta?: Snippet;
  }

  let {
    showLabels,
    href,
    opensExternally = false,
    onLinkClick,
    title,
    titleHtml = null,
    canCastTv = false,
    tvDeviceName = undefined,
    galleryAriaLabel = undefined,
    circular = false,
    artwork,
    duration = null,
    progressPct = null,
    classPrefix,
    class: className,
    titleClass,
    artworkFallback,
    artworkOverlay,
    titleTrailing,
    captionMeta,
    galleryActions,
    galleryExtra,
    scrimMeta,
    ...rest
  }: Props = $props();

  let target = $derived(opensExternally && !canCastTv ? '_blank' : undefined);
  let rel = $derived(opensExternally ? 'noopener noreferrer' : undefined);
</script>

{#snippet tileArtworkOverlay()}
  {#if artworkOverlay}
    {@render artworkOverlay()}
  {/if}
  {#if duration}
    <span
      class={[
        'art-overlay-pill',
        'art-overlay-duration',
        classPrefix &&
          (showLabels ? `${classPrefix}-duration-pill` : `${classPrefix}-gallery-duration`),
      ]}
      aria-hidden="true"
    >
      {duration}
    </span>
  {/if}
  {#if progressPct !== null}
    <div class="art-progress-track" aria-hidden="true">
      <div class="art-progress-fill" style:width={`${progressPct}%`}></div>
    </div>
  {/if}
{/snippet}

{#snippet tileArtwork()}
  <ArtworkTileFrame
    src={artwork.src}
    fallbackSrc={artwork.fallbackSrc}
    forceFallback={artwork.forceFallback}
    {showLabels}
    aspect={artwork.aspect}
    fit={artwork.fit}
    focalTop={artwork.focalTop}
    {circular}
    hasTopOverlay={artwork.hasTopOverlay}
    hasTopEndDot={artwork.hasTopEndDot}
    hasBottomOverlay={Boolean(duration)}
    {title}
    titleHtml={titleHtml ?? undefined}
    kicker={artwork.kicker}
    subtitle={artwork.subtitle}
    fallback={artworkFallback}
    overlay={artworkOverlay || duration || progressPct !== null ? tileArtworkOverlay : undefined}
  />
{/snippet}

{#snippet gridTitleLink()}
  <a
    class={['visual-grid-title', titleClass ?? (classPrefix && `${classPrefix}-title-link`)]}
    {href}
    {target}
    {rel}
    onclick={onLinkClick}
  >
    <MathTitle html={titleHtml} text={title} />{#if canCastTv}
      <TvCastMark deviceName={tvDeviceName} />
    {:else if opensExternally}
      <span class="ext-link-mark" aria-hidden="true">↗</span><span class="sr-only">
        {' '}(opens in new tab)
      </span>
    {/if}
  </a>
{/snippet}

{#if showLabels}
  <li
    {...rest}
    class={[
      classPrefix && `${classPrefix}-tile`,
      className,
      'visual-grid-tile',
      'is-grid',
      circular && 'is-circular-artist',
    ]}
  >
    <a
      class="visual-grid-art-link"
      {href}
      {target}
      {rel}
      tabindex="-1"
      aria-hidden="true"
      onclick={onLinkClick}
    >
      {@render tileArtwork()}
    </a>

    <div class={['visual-grid-caption', classPrefix && `${classPrefix}-caption`]}>
      {#if titleTrailing}
        <div class={['visual-grid-title-row', classPrefix && `${classPrefix}-title-row`]}>
          {@render gridTitleLink()}
          {@render titleTrailing()}
        </div>
      {:else}
        {@render gridTitleLink()}
      {/if}

      {#if captionMeta}
        {@render captionMeta()}
      {/if}
    </div>
  </li>
{:else}
  <li {...rest} class={[classPrefix && `${classPrefix}-tile`, className, 'is-gallery']}>
    <div class={['visual-gallery-surface', classPrefix && `${classPrefix}-gallery-surface`]}>
      {@render tileArtwork()}

      <a
        class={['visual-gallery-cover-link', classPrefix && `${classPrefix}-gallery-cover-link`]}
        {href}
        {target}
        {rel}
        aria-label={galleryAriaLabel}
        onclick={onLinkClick}
      >
        <span class="sr-only">{title}</span>
      </a>

      {#if galleryActions}
        <div class={['visual-gallery-actions', classPrefix && `${classPrefix}-gallery-actions`]}>
          {@render galleryActions()}
        </div>
      {/if}

      {#if galleryExtra}
        {@render galleryExtra()}
      {/if}

      {#if scrimMeta}
        <div
          class={['visual-gallery-scrim', classPrefix && `${classPrefix}-gallery-scrim`]}
          aria-hidden="true"
        >
          <span class="visual-scrim-title">
            <MathTitle html={titleHtml} text={title} />{#if canCastTv}
              <TvCastMark variant="scrim" />
            {/if}
          </span>
          <span class="visual-scrim-meta">
            {@render scrimMeta()}
          </span>
        </div>
      {/if}
    </div>
  </li>
{/if}

<style>
  li {
    min-width: 0;
  }
</style>
