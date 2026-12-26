import { attachProseVideoEmbedHandlers } from './video';

export interface TocHeading {
  id: string;
  text: string;
  level: number;
}

export interface HeadingLike {
  id: string;
  tagName: string;
  textContent: string | null;
}

/**
 * Deduplicates/assigns heading IDs in place and extracts a table of contents
 * when at least two non-empty headings exist.
 */
export function assignHeadingIdsAndExtractToc(
  headings: readonly HeadingLike[],
  idPrefix = 'sec',
): TocHeading[] {
  const nextToc: TocHeading[] = [];
  const usedIds = new Set<string>();
  headings.forEach((h, idx) => {
    let hid = h.id.trim() || `${idPrefix}-${idx + 1}`;
    if (usedIds.has(hid)) {
      let suffix = 2;
      while (usedIds.has(`${hid}-${suffix}`)) suffix += 1;
      hid = `${hid}-${suffix}`;
    }
    h.id = hid;
    usedIds.add(hid);
    const text = h.textContent?.trim() ?? '';
    if (text) {
      nextToc.push({ id: hid, text, level: Number(h.tagName.slice(1)) });
    }
  });
  return nextToc.length >= 2 ? nextToc : [];
}

export interface ProcessReaderProseOptions {
  idPrefix?: string;
  getFallbackTitle: () => string | null | undefined;
  onYouTubeClick?: (e: MouseEvent, target: { url: string; title: string }) => void;
  onEmbedPlay?: (iframe: HTMLIFrameElement) => void;
  onActiveHeadingChange: (id: string) => void;
  tvDeviceName?: string | null;
}

/**
 * Post-processes rendered reader prose: deduplicates heading IDs & builds TOC
 * entries, wires prose video embeds, and tracks the currently visible heading
 * via IntersectionObserver.
 */
export function processReaderProse(
  proseEl: HTMLElement,
  options: ProcessReaderProseOptions,
): {
  tocItems: TocHeading[];
  cleanup: () => void;
  pauseVideoEmbeds: () => void;
  updateVideoPosterLabels: (tvDeviceName: string | null) => void;
} {
  const headings = Array.from(proseEl.querySelectorAll<HTMLElement>('h2, h3, h4'));
  const tocItems = assignHeadingIdsAndExtractToc(headings, options.idPrefix ?? 'sec');

  const videoEmbeds = attachProseVideoEmbedHandlers(
    proseEl,
    options.getFallbackTitle,
    options.onYouTubeClick,
    options.onEmbedPlay,
    options.tvDeviceName ?? null,
  );

  let obs: IntersectionObserver | null = null;
  if (tocItems.length >= 2 && typeof IntersectionObserver !== 'undefined') {
    obs = new IntersectionObserver(
      (entries) => {
        for (const entry of entries) {
          if (entry.isIntersecting) {
            options.onActiveHeadingChange(entry.target.id);
            break;
          }
        }
      },
      { rootMargin: '-15% 0px -70% 0px' },
    );
    for (const h of headings) obs.observe(h);
  }

  return {
    tocItems,
    pauseVideoEmbeds: videoEmbeds.pauseAll,
    updateVideoPosterLabels: videoEmbeds.updatePosterLabels,
    cleanup: () => {
      videoEmbeds.cleanup();
      obs?.disconnect();
    },
  };
}
