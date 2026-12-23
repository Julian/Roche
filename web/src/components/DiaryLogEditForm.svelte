<script lang="ts">
  import { ApiError } from '../lib/api/client';
  import { endpoints } from '../lib/api/endpoints';
  import type { ConsumptionStatus } from '../lib/api/types';
  import { toast } from '../lib/stores/toast.svelte';
  import { formatIsoDateInput } from '../lib/utils/format';
  import { registerUnsavedSurface } from '../lib/utils/unsavedChanges';

  interface Props {
    logId: string;
    status: ConsumptionStatus;
    ts: string;
    notes: string | null;
    idPrefix: string;
    summarySrText?: string;
    grid?: boolean;
    disabled?: boolean;
    onSaved?: () => void | Promise<void>;
  }

  let {
    logId,
    status,
    ts,
    notes,
    idPrefix,
    summarySrText = '',
    grid = false,
    disabled = false,
    onSaved,
  }: Props = $props();

  let draftStatus = $state<ConsumptionStatus>('consumed');
  let draftDate = $state('');
  let draftNotes = $state('');
  let saving = $state(false);
  let detailsEl = $state<HTMLDetailsElement | null>(null);

  let dirty = $derived(
    draftStatus !== status ||
      draftDate !== formatIsoDateInput(ts) ||
      draftNotes.trim() !== (notes ?? '').trim(),
  );

  $effect(() => {
    draftStatus = status;
    draftDate = formatIsoDateInput(ts);
    draftNotes = notes ?? '';
  });

  $effect(() => {
    if (!dirty) return;
    return registerUnsavedSurface(
      () => dirty,
      () => {
        draftStatus = status;
        draftDate = formatIsoDateInput(ts);
        draftNotes = notes ?? '';
        if (detailsEl) {
          detailsEl.open = false;
        }
      },
    );
  });

  async function handleSubmit(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    if (saving || disabled) return;
    const origDate = formatIsoDateInput(ts);
    const dateChanged = Boolean(draftDate && draftDate !== origDate);
    saving = true;
    try {
      await endpoints.catalog.updateDiaryLog(logId, {
        status: draftStatus,
        ts: dateChanged ? `${draftDate}T12:00:00Z` : undefined,
        notes: draftNotes.trim() || null,
      });
      if (detailsEl) {
        detailsEl.open = false;
      }
      toast.show('Updated diary entry');
      await onSaved?.();
    } catch (err) {
      toast.show(err instanceof ApiError ? err.message : 'Unable to update entry.', {
        isError: true,
      });
    } finally {
      saving = false;
    }
  }
</script>

{#snippet statusDateFields()}
  <div class="field">
    <label for={`${idPrefix}-st-${logId}`}>Status</label>
    <select id={`${idPrefix}-st-${logId}`} bind:value={draftStatus}>
      <option value="consumed">Finished</option>
      <option value="started">Started</option>
      <option value="abandoned">Skipped</option>
    </select>
  </div>
  <div class="field">
    <label for={`${idPrefix}-dt-${logId}`}>Date</label>
    <input id={`${idPrefix}-dt-${logId}`} type="date" bind:value={draftDate} />
  </div>
{/snippet}

<details bind:this={detailsEl} class="log-edit-details">
  <summary>
    Edit{#if summarySrText}<span class="sr-only"> {summarySrText}</span>{/if}{#if dirty} <span class="log-edit-unsaved">· unsaved</span>{/if}
  </summary>
  <form class="rail-form mt-sm" onsubmit={handleSubmit}>
    {#if grid}
      <div class="form-grid">{@render statusDateFields()}</div>
    {:else}
      {@render statusDateFields()}
    {/if}
    <div class="field">
      <label for={`${idPrefix}-nt-${logId}`}>Notes</label>
      <textarea
        id={`${idPrefix}-nt-${logId}`}
        class="textarea-compact"
        bind:value={draftNotes}
      ></textarea>
    </div>
    <button type="submit" class="btn btn-primary btn-small" disabled={saving || disabled}>
      Save
    </button>
  </form>
</details>

<style>
  .log-edit-details summary {
    cursor: pointer;
    font-size: 0.76rem;
    color: var(--ink-faint);
    margin-top: 0.25rem;
  }

  .log-edit-unsaved {
    color: var(--accent);
    font-weight: 600;
  }

  @media (pointer: coarse) {
    .log-edit-details summary {
      display: inline-flex;
      align-items: center;
      min-height: 44px;
    }
  }
</style>
