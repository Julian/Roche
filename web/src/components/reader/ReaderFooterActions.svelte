<script lang="ts">
  import { apiErrorMessage } from '../../lib/api/client';
  import { endpoints } from '../../lib/api/endpoints';
  import type { ItemDetail, Tag } from '../../lib/api/types';
  import { toast } from '../../lib/stores/toast.svelte';
  import Icons from '../Icons.svelte';

  interface Props {
    isFinished: boolean;
    isDismissed: boolean;
    finishedLabel?: string;
    markFinishedLabel?: string;
    restoreLabel?: string;
    endPrompt?: string | null;
    subdueFinish?: boolean;
    triageDisabled?: boolean;
    canRank?: boolean;
    compareHref?: string | null;
    onFinishToggle: (rankAfter: boolean) => void | Promise<void>;
    onToggleDismiss: () => void | Promise<void>;
    tags?: Tag[];
    tagItemId?: string | null;
    tagInputId?: string;
    onTagsUpdated?: (tags: Tag[], updatedDetail?: ItemDetail) => void;
  }

  let {
    isFinished,
    isDismissed,
    finishedLabel = '✓ Finished',
    markFinishedLabel = 'Mark Finished',
    restoreLabel = 'Put Back to Inbox',
    endPrompt = null,
    subdueFinish = false,
    triageDisabled = false,
    canRank = false,
    compareHref = null,
    onFinishToggle,
    onToggleDismiss,
    tags = [],
    tagItemId = null,
    tagInputId = 'reader-add-tag',
    onTagsUpdated,
  }: Props = $props();

  let newTagName = $state('');
  let tagBusy = $state(false);

  async function handleAddTag(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    if (!tagItemId || !newTagName.trim() || tagBusy) return;
    tagBusy = true;
    try {
      const updated = await endpoints.items.addTag(tagItemId, { name: newTagName.trim() });
      newTagName = '';
      onTagsUpdated?.(updated.tags, updated);
    } catch (err) {
      toast.show(apiErrorMessage(err, 'Unable to add tag.'), { isError: true });
    } finally {
      tagBusy = false;
    }
  }

  async function handleRemoveTag(tagId: string): Promise<void> {
    if (!tagItemId || tagBusy) return;
    tagBusy = true;
    try {
      await endpoints.items.removeTag(tagItemId, tagId);
      onTagsUpdated?.(tags.filter((t) => t.id !== tagId));
    } catch (err) {
      toast.show(apiErrorMessage(err, 'Unable to remove tag.'), {
        isError: true,
      });
    } finally {
      tagBusy = false;
    }
  }
</script>

<section class="reader-end-card" aria-label="Finish and triage actions">
  <div class="reader-end-primary">
    {#if endPrompt}
      <span class="reader-end-prompt">{endPrompt}</span>
    {/if}
    <button
      type="button"
      class="btn"
      class:btn-primary={!isFinished && !subdueFinish}
      class:btn-ghost={isFinished || subdueFinish}
      class:is-done={isFinished}
      aria-pressed={isFinished}
      disabled={triageDisabled}
      onclick={() => void onFinishToggle(false)}
    >
      {isFinished ? finishedLabel : markFinishedLabel}
    </button>

    {#if !isFinished && canRank}
      <button
        type="button"
        class="btn btn-ghost"
        disabled={triageDisabled}
        onclick={() => void onFinishToggle(true)}
      >
        Finish &amp; Rank
      </button>
    {:else if isFinished && compareHref}
      <a class="btn btn-small btn-ghost" href={compareHref}>Compare →</a>
    {/if}
  </div>

  <div class="reader-end-secondary">
    <button
      type="button"
      class="btn btn-small btn-ghost"
      disabled={triageDisabled}
      onclick={() => void onToggleDismiss()}
    >
      {#if isDismissed}
        <Icons name="restore" />
        <span>{restoreLabel}</span>
      {:else}
        <Icons name="dismiss" />
        <span>Dismiss</span>
      {/if}
    </button>
  </div>
</section>

{#if tagItemId}
  <section class="reader-tags-section" aria-label="Tags">
    <h3>Tags</h3>
    <div class="flex-row flex-center">
      {#each tags as tag (tag.id)}
        <span class="tag-chip">
          <a href={`/?status=all&tag=${encodeURIComponent(tag.id)}`}>#{tag.name}</a>
          <button
            type="button"
            class="tag-remove-btn"
            aria-label={`Remove tag ${tag.name}`}
            onclick={() => void handleRemoveTag(tag.id)}
          >
            ×
          </button>
        </span>
      {/each}
      <form class="tag-add-form" onsubmit={handleAddTag}>
        <label for={tagInputId} class="sr-only">Add tag</label>
        <input
          id={tagInputId}
          type="text"
          class="tag-add-input"
          placeholder="Add tag…"
          bind:value={newTagName}
        />
        <button
          type="submit"
          class="btn btn-small btn-ghost"
          disabled={tagBusy || !newTagName.trim()}
        >
          Add
        </button>
      </form>
    </div>
  </section>
{/if}

<style>
  .reader-end-prompt {
    font-size: 0.9rem;
    color: var(--ink-soft);
  }

  .reader-end-card {
    margin: 2.5rem 0 1.75rem;
    padding: 1rem 1.25rem;
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 2px;
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.75rem;
  }

  .reader-end-primary,
  .reader-end-secondary {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0.55rem;
  }

  .reader-tags-section {
    margin-top: 1.25rem;
  }

  .tag-chip {
    display: inline-flex;
    align-items: center;
    gap: 0.25rem;
    padding: 0.14rem 0.45rem;
    background: var(--badge-bg);
    border: 1px solid var(--rule);
    border-radius: 2px;
    font-size: 0.82rem;
  }

  .tag-chip a {
    text-decoration: none;
  }

  .tag-remove-btn {
    background: none;
    border: none;
    color: var(--ink-faint);
    cursor: pointer;
    padding: 0 0.1rem;
  }

  .tag-add-form {
    display: inline-flex;
    gap: 0.35rem;
  }

  .tag-add-input {
    width: 9rem;
    padding: 0.22rem 0.45rem;
    font-size: 0.82rem;
  }
</style>
