<script lang="ts">
  import type { Snippet } from 'svelte';
  import type { ClassValue, HTMLAttributes } from 'svelte/elements';
  import {
    observeGridColumns,
    type ArtworkAspect,
    type ObservedGridLayout,
    type WebTileDensity,
  } from '../lib/utils/viewMode';

  interface Props extends Omit<HTMLAttributes<HTMLUListElement>, 'class' | 'children'> {
    showLabels: boolean;
    aspect: ArtworkAspect;
    columns?: number | null;
    tileDensity?: WebTileDensity;
    scopeKey?: string | null;
    onGridLayout?: (layout: ObservedGridLayout) => void;
    /** Emit `data-grid-labels` and `data-grid-columns` on the `<ul>` itself (false when a parent group wrapper carries them). */
    emitGridDataAttrs?: boolean;
    class?: ClassValue;
    children: Snippet;
  }

  let {
    showLabels,
    aspect,
    columns = null,
    tileDensity = 'regular',
    scopeKey = null,
    onGridLayout,
    emitGridDataAttrs = true,
    class: className,
    style: extraStyle,
    children,
    ...rest
  }: Props = $props();

  let gridStyle = $derived(
    columns !== null
      ? extraStyle
        ? `--grid-columns: ${columns}; ${extraStyle}`
        : `--grid-columns: ${columns}`
      : extraStyle,
  );
  let hasGridLayoutObserver = $derived(Boolean(onGridLayout));
  let gridLayoutAttachment = $derived(
    hasGridLayoutObserver
      ? observeGridColumns({
          onLayout: (layout) => onGridLayout?.(layout),
          key: `${scopeKey ?? ''}:${showLabels}:${aspect}:${columns ?? 'auto'}`,
        })
      : undefined,
  );
</script>

<ul
  {...rest}
  class={[
    'visual-grid-list',
    className,
    showLabels ? 'is-grid' : 'is-gallery',
    `is-aspect-${aspect}`,
    columns !== null && 'has-custom-columns',
  ]}
  style={gridStyle}
  data-grid-labels={emitGridDataAttrs ? (showLabels ? 'on' : 'off') : undefined}
  data-grid-columns={emitGridDataAttrs && columns !== null ? columns : undefined}
  data-tile-density={tileDensity}
  {@attach gridLayoutAttachment}
>
  {@render children()}
</ul>
