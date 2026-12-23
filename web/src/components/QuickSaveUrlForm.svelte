<script lang="ts">
  import { ApiError } from '../lib/api/client';
  import { endpoints } from '../lib/api/endpoints';
  import type { ItemDetail, SaveItemRequest } from '../lib/api/types';
  import { toast } from '../lib/stores/toast.svelte';
  import { normalizeUrlInput, parseCsvList } from '../lib/utils/format';
  import { isQuickSaveUrlDraftDirty } from '../lib/utils/unsavedChanges';
  import { isVideoItem } from '../lib/utils/video';

  interface Props {
    variant?: 'modal' | 'rail' | 'inline';
    urlId: string;
    titleId?: string;
    tagsId?: string;
    urlLabel?: string;
    urlPlaceholder?: string;
    titlePlaceholder?: string;
    showTitle?: boolean;
    showTags?: boolean;
    submitLabel?: string;
    errorMode?: 'toast' | 'callback';
    onError?: (msg: string | null) => void;
    onDirtyChange?: (dirty: boolean) => void;
    onBusyChange?: (busy: boolean) => void;
    onCancel?: () => void;
    onSaved?: (saved: ItemDetail) => void | Promise<void>;
  }

  let {
    variant = 'rail',
    urlId,
    titleId,
    tagsId,
    urlLabel = 'URL',
    urlPlaceholder = 'https://example.org/essay',
    titlePlaceholder = 'Auto-detected',
    showTitle = false,
    showTags = false,
    submitLabel = 'Save to Queue',
    errorMode = 'toast',
    onError,
    onDirtyChange,
    onBusyChange,
    onCancel,
    onSaved,
  }: Props = $props();

  let url = $state('');
  let title = $state('');
  let tags = $state('');
  let submitting = $state(false);

  $effect(() => {
    onDirtyChange?.(isQuickSaveUrlDraftDirty({ url, title, tags }));
  });

  $effect(() => {
    onBusyChange?.(submitting);
  });

  export function reset(): void {
    url = '';
    title = '';
    tags = '';
  }

  async function handleSubmit(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    const normalized = normalizeUrlInput(url);
    if (!normalized) {
      if (errorMode === 'callback') {
        onError?.('URL is required.');
      }
      return;
    }
    if (submitting) return;
    submitting = true;
    onError?.(null);
    try {
      const payload: SaveItemRequest = { url: normalized };
      if (showTitle) payload.title = title.trim() || null;
      if (showTags) payload.tags = parseCsvList(tags);
      const saved = await endpoints.items.save(payload);
      url = '';
      title = '';
      tags = '';
      const cleanSavedTitle = saved.title_plain || saved.title;
      toast.show(
        isVideoItem(saved)
          ? `Saved '${cleanSavedTitle}' to Video Queue`
          : `Saved '${cleanSavedTitle}' to Queue`,
      );
      await onSaved?.(saved);
    } catch (err) {
      const msg = err instanceof ApiError ? err.message : 'Unable to save URL.';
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

{#if variant === 'inline'}
  <form class="quick-save-form" onsubmit={handleSubmit}>
    <label for={urlId} class="sr-only">{urlLabel}</label>
    <input id={urlId} type="text" placeholder={urlPlaceholder} bind:value={url} />
    <button
      type="submit"
      class="btn btn-small btn-primary"
      disabled={submitting || !url.trim()}
    >
      {submitLabel}
    </button>
  </form>
{:else}
  <form class="rail-form" onsubmit={handleSubmit}>
    <div class="field">
      <label for={urlId}>{urlLabel}</label>
      <input
        id={urlId}
        type="text"
        inputmode={variant === 'modal' ? 'url' : undefined}
        required
        placeholder={urlPlaceholder}
        bind:value={url}
      />
    </div>
    {#if showTitle && titleId}
      <div class="field">
        <label for={titleId}>Title (optional)</label>
        <input id={titleId} type="text" placeholder={titlePlaceholder} bind:value={title} />
      </div>
    {/if}
    {#if showTags && tagsId}
      <div class="field">
        <label for={tagsId}>Tags (comma-separated, optional)</label>
        <input id={tagsId} type="text" placeholder="systems, typography" bind:value={tags} />
      </div>
    {/if}
    {#if onCancel}
      <div class="roche-modal-actions">
        <button type="button" class="btn btn-ghost js-modal-close" onclick={onCancel}>
          Cancel
        </button>
        <button type="submit" class="btn btn-primary" disabled={submitting}>
          {submitting ? 'Saving…' : submitLabel}
        </button>
      </div>
    {:else}
      <button type="submit" class="btn btn-primary btn-small" disabled={submitting}>
        {submitting ? 'Saving…' : submitLabel}
      </button>
    {/if}
  </form>
{/if}

<style>
  .quick-save-form {
    display: flex;
    gap: 0.4rem;
    margin: 0.65rem 0 0.5rem;
  }

  .quick-save-form input {
    flex: 1;
    min-width: 0;
    padding: 0.3rem 0.5rem;
    font-size: 0.84rem;
  }
</style>
