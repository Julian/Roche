<script lang="ts">
  import { untrack } from 'svelte';
  import { apiErrorMessage } from '../lib/api/client';
  import { endpoints } from '../lib/api/endpoints';
  import type { EntryKind, QuickLogRequest, QuickLogResponse } from '../lib/api/types';
  import { router } from '../lib/router.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import { LOGGABLE_KINDS, parseCsvList } from '../lib/utils/format';
  import { isQuickLogDraftDirty } from '../lib/utils/unsavedChanges';
  import { buildQuickLogRankHref } from '../lib/utils/wantEntry';

  type QuickLogAction = 'consumed' | 'want' | 'started' | 'abandoned';

  const DEFAULT_ACTION_OPTIONS: ReadonlyArray<{ value: QuickLogAction; label: string }> = [
    { value: 'consumed', label: 'Finished' },
    { value: 'want', label: 'Queue' },
    { value: 'started', label: 'Started' },
    { value: 'abandoned', label: 'Skipped' },
  ];

  interface Props {
    idPrefix: string;
    layout?: 'modal' | 'rail';
    defaultKind?: EntryKind;
    defaultAction?: QuickLogAction;
    fixedAction?: QuickLogAction;
    actionLabel?: string;
    actionOptions?: ReadonlyArray<{ value: QuickLogAction; label: string }>;
    defaultRankAfter?: boolean;
    hideRankWhenDisabled?: boolean;
    rankCheckboxIdSuffix?: string;
    rankLabel?: string;
    prioritizeLabel?: string;
    wantRankKind?: EntryKind | null;
    showIdentifier?: boolean;
    showNotes?: boolean;
    notesLabel?: string;
    notesPlaceholder?: string;
    titlePlaceholder?: string;
    creatorsPlaceholder?: string;
    yearPlaceholder?: string;
    submitLabel?: string;
    disabled?: boolean;
    errorMode?: 'toast' | 'callback';
    onError?: (msg: string | null) => void;
    onDirtyChange?: (dirty: boolean) => void;
    onBusyChange?: (busy: boolean) => void;
    onCancel?: () => void;
    onCompleted?: (res: QuickLogResponse) => void;
    onSaved?: (res: QuickLogResponse) => void | Promise<void>;
  }

  let {
    idPrefix,
    layout = 'rail',
    defaultKind = 'album',
    defaultAction = 'consumed',
    fixedAction,
    actionLabel = 'Status',
    actionOptions = DEFAULT_ACTION_OPTIONS,
    defaultRankAfter = true,
    hideRankWhenDisabled = false,
    rankCheckboxIdSuffix = 'rank',
    rankLabel = 'Rank immediately',
    prioritizeLabel = 'Prioritize immediately',
    wantRankKind = null,
    showIdentifier = false,
    showNotes = false,
    notesLabel = 'Notes',
    notesPlaceholder = '',
    titlePlaceholder = 'e.g. Kind of Blue',
    creatorsPlaceholder = 'Miles Davis',
    yearPlaceholder = '1959',
    submitLabel = 'Save',
    disabled = false,
    errorMode = 'toast',
    onError,
    onDirtyChange,
    onBusyChange,
    onCancel,
    onCompleted,
    onSaved,
  }: Props = $props();

  let title = $state('');
  let kind = $state<EntryKind>(untrack(() => defaultKind));
  let action = $state<QuickLogAction>(untrack(() => fixedAction ?? defaultAction));
  let creators = $state('');
  let releaseYear = $state<string | number | null>('');
  let identifier = $state('');
  let notes = $state('');
  let rankAfter = $state(untrack(() => defaultRankAfter));
  let submitting = $state(false);

  let effectiveAction = $derived(fixedAction ?? action);
  let canRankAfter = $derived(effectiveAction === 'consumed' || effectiveAction === 'want');
  let effectiveRankLabel = $derived(
    effectiveAction === 'want' ? prioritizeLabel : rankLabel,
  );

  $effect(() => {
    if (!canRankAfter) {
      rankAfter = false;
    }
  });

  $effect(() => {
    onDirtyChange?.(
      isQuickLogDraftDirty({
        title,
        creators,
        releaseYear,
        identifier,
        notes,
      }),
    );
  });

  $effect(() => {
    onBusyChange?.(submitting);
  });

  export function reset(): void {
    title = '';
    kind = defaultKind;
    action = fixedAction ?? defaultAction;
    creators = '';
    releaseYear = '';
    identifier = '';
    notes = '';
    rankAfter = defaultRankAfter;
  }

  async function handleSubmit(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    const cleanTitle = title.trim();
    if (!cleanTitle) {
      if (errorMode === 'callback') {
        onError?.('Title is required.');
      }
      return;
    }
    if (submitting || disabled) return;
    submitting = true;
    onError?.(null);
    try {
      const yearStr = String(releaseYear ?? '').trim();
      const yearNum = yearStr ? Number.parseInt(yearStr, 10) : null;
      const payload: QuickLogRequest = {
        title: cleanTitle,
        kind,
        action: effectiveAction,
        creators: parseCsvList(creators),
        release_year: yearNum && Number.isFinite(yearNum) ? yearNum : null,
        rank_after: canRankAfter && rankAfter,
      };
      if (showIdentifier) {
        payload.identifier = identifier.trim() || null;
      }
      if (showNotes) {
        payload.notes = notes.trim() || null;
      }
      const res = await endpoints.catalog.quickLog(payload);

      reset();
      onCompleted?.(res);

      const rankHref = buildQuickLogRankHref(res, wantRankKind);
      if (rankHref) {
        toast.show(res.action === 'want' ? 'Added to Queue' : 'Logged to Diary');
        router.navigate(rankHref);
      } else {
        const cleanEntryTitle = res.title_plain || res.entry.title;
        toast.show(
          res.action === 'want'
            ? `Added '${cleanEntryTitle}' to ${res.queue_title || 'Queue'}`
            : res.action === 'started'
              ? `Started '${cleanEntryTitle}'`
              : res.action === 'abandoned'
                ? `Skipped '${cleanEntryTitle}'`
                : `Logged '${cleanEntryTitle}' to Diary`,
        );
        await onSaved?.(res);
      }
    } catch (err) {
      const msg = apiErrorMessage(err, 'Unable to save entry.');
      if (errorMode === 'callback') {
        onError?.(msg);
      } else {
        toast.show(msg, { isError: true });
      }
    } finally {
      submitting = false;
    }
  }
</script>

{#snippet kindActionFields()}
  <div class="field">
    <label for={`${idPrefix}-kind`}>Type</label>
    <select id={`${idPrefix}-kind`} bind:value={kind}>
      {#each LOGGABLE_KINDS as k (k.value)}
        <option value={k.value}>{k.label}</option>
      {/each}
    </select>
  </div>
  {#if !fixedAction}
    <div class="field">
      <label for={`${idPrefix}-action`}>{actionLabel}</label>
      <select id={`${idPrefix}-action`} bind:value={action}>
        {#each actionOptions as opt (opt.value)}
          <option value={opt.value}>{opt.label}</option>
        {/each}
      </select>
    </div>
  {/if}
{/snippet}

{#snippet creatorsYearFields()}
  <div class="field">
    <label for={`${idPrefix}-creators`}>Creators</label>
    <input
      id={`${idPrefix}-creators`}
      type="text"
      bind:value={creators}
      placeholder={creatorsPlaceholder}
    />
  </div>
  <div class="field">
    <label for={`${idPrefix}-year`}>Year</label>
    <input
      id={`${idPrefix}-year`}
      type="number"
      min="1000"
      max="2100"
      bind:value={releaseYear}
      placeholder={yearPlaceholder}
    />
  </div>
{/snippet}

<form class="rail-form" onsubmit={handleSubmit}>
  <div class="field">
    <label for={`${idPrefix}-title`}>Title</label>
    <input
      id={`${idPrefix}-title`}
      type="text"
      required
      bind:value={title}
      placeholder={titlePlaceholder}
    />
  </div>

  {#if layout === 'modal'}
    <div class="roche-modal-grid">{@render kindActionFields()}</div>
    <div class="roche-modal-grid">{@render creatorsYearFields()}</div>
  {:else}
    {@render kindActionFields()}
    {@render creatorsYearFields()}
  {/if}

  {#if showIdentifier}
    <div class="field">
      <label for={`${idPrefix}-identifier`}>URL or Identifier (optional)</label>
      <input
        id={`${idPrefix}-identifier`}
        type="text"
        bind:value={identifier}
        placeholder="Spotify URL, IMDb ID, ISBN…"
      />
    </div>
  {/if}

  {#if showNotes}
    <div class="field">
      <label for={`${idPrefix}-notes`}>{notesLabel}</label>
      <textarea
        id={`${idPrefix}-notes`}
        class="textarea-compact"
        bind:value={notes}
        placeholder={notesPlaceholder || undefined}
      ></textarea>
    </div>
  {/if}

  {#if !hideRankWhenDisabled || canRankAfter}
    <div class="field field-check">
      <input
        id={`${idPrefix}-${rankCheckboxIdSuffix}`}
        type="checkbox"
        bind:checked={rankAfter}
        disabled={!canRankAfter}
      />
      <label for={`${idPrefix}-${rankCheckboxIdSuffix}`}>{effectiveRankLabel}</label>
    </div>
  {/if}

  {#if onCancel}
    <div class="roche-modal-actions">
      <button type="button" class="btn btn-ghost js-modal-close" onclick={onCancel}>
        Cancel
      </button>
      <button type="submit" class="btn btn-primary" disabled={submitting || disabled}>
        {submitting ? 'Saving…' : submitLabel}
      </button>
    </div>
  {:else}
    <button type="submit" class="btn btn-primary btn-small" disabled={submitting || disabled}>
      {submitting ? 'Saving…' : submitLabel}
    </button>
  {/if}
</form>
