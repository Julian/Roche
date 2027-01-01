<script lang="ts">
  import { formatClockDuration } from '../lib/utils/format';

  interface Props {
    currentTime: number;
    duration: number;
    resetKey?: string | null;
    ariaLabel: string;
    scrubberClass?: string;
    timeClass?: string;
    onSeek: (seconds: number) => void;
  }

  let {
    currentTime,
    duration,
    resetKey = null,
    ariaLabel,
    scrubberClass = '',
    timeClass = '',
    onSeek,
  }: Props = $props();

  let draggingTime = $state<number | null>(null);

  let safeDuration = $derived(duration > 0 ? duration : 0);
  let displayTime = $derived(draggingTime !== null ? draggingTime : currentTime);
  let elapsedLabel = $derived(formatClockDuration(displayTime) ?? '0:00');
  let durationLabel = $derived(
    safeDuration > 0 ? (formatClockDuration(safeDuration) ?? '0:00') : null,
  );
  let valueText = $derived(
    durationLabel ? `${elapsedLabel} of ${durationLabel}` : elapsedLabel,
  );

  $effect(() => {
    void resetKey;
    draggingTime = null;
  });

  function handleInput(e: Event & { currentTarget: HTMLInputElement }): void {
    const val = Number(e.currentTarget.value);
    if (Number.isFinite(val)) {
      draggingTime = val;
    }
  }

  function handleChange(e: Event & { currentTarget: HTMLInputElement }): void {
    const val = Number(e.currentTarget.value);
    draggingTime = null;
    if (Number.isFinite(val)) {
      onSeek(val);
    }
  }
</script>

<input
  type="range"
  class={`media-scrubber ${scrubberClass}`.trim()}
  aria-label={ariaLabel}
  aria-valuetext={valueText}
  min="0"
  max={Math.max(1, Math.floor(safeDuration || displayTime || 1))}
  step="1"
  value={Math.floor(displayTime)}
  disabled={safeDuration <= 0}
  oninput={handleInput}
  onchange={handleChange}
/>
<span class={`media-scrubber-time ${timeClass}`.trim()} aria-live="off">
  {elapsedLabel}{#if durationLabel} / {durationLabel}{/if}
</span>

<style>
  .media-scrubber {
    width: clamp(6rem, 16vw, 13rem);
    max-width: 100%;
    accent-color: var(--accent);
    cursor: pointer;
  }

  @media (pointer: coarse) {
    .media-scrubber {
      min-height: 44px;
    }
  }

  .media-scrubber-time {
    font-family: var(--mono);
    font-size: 0.74rem;
    color: var(--ink-soft);
    font-variant-numeric: tabular-nums;
    white-space: nowrap;
  }

  @media (max-width: 600px) {
    .media-scrubber {
      flex: 1 1 auto;
      width: auto;
    }
  }
</style>
