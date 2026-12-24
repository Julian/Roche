<script lang="ts">
  import { onDestroy, onMount, untrack } from 'svelte';
  import type { CatalogEntry, EntryKind, UpdateEntryRequest } from '../../lib/api/types';
  import { createFallbackImageState } from '../../lib/utils/fallbackImage.svelte';
  import { ALL_SEARCHABLE_KINDS, parseCsvList } from '../../lib/utils/format';
  import {
    createEntryEditDraft,
    isEntryEditDraftDirty,
    type EntryEditDraft,
  } from '../../lib/utils/unsavedChanges';
  import {
    isIconAssetUrl,
    isNonPublicHost,
    isNonThumbnailUrl,
    normalizeUrlInput,
    safeHttpHref,
    safeUsableArtworkUrl,
  } from '../../lib/utils/urlSecurity';

  interface Props {
    entry: CatalogEntry;
    busy: boolean;
    onDirtyChange?: (dirty: boolean) => void;
    onSave: (body: UpdateEntryRequest) => Promise<void> | void;
    onCancel: () => void;
  }

  let { entry, busy, onDirtyChange, onSave, onCancel }: Props = $props();

  let editTitleInput = $state<HTMLInputElement | null>(null);

  let initialDraft = $state<EntryEditDraft>(untrack(() => createEntryEditDraft(entry)));
  let editKind = $state<EntryKind>(untrack(() => initialDraft.kind));
  let editTitle = $state(untrack(() => initialDraft.title));
  let editCreators = $state(untrack(() => initialDraft.creators));
  let editPublishedDate = $state(untrack(() => initialDraft.publishedDate));
  let editReleaseYear = $state<string | number | null>(untrack(() => initialDraft.releaseYear));
  let editSummary = $state(untrack(() => initialDraft.summary));
  let editUrl = $state(untrack(() => initialDraft.url));
  let editThumbnailUrl = $state(untrack(() => initialDraft.thumbnailUrl));
  let editDoi = $state(untrack(() => initialDraft.doi));
  let editArxiv = $state(untrack(() => initialDraft.arxiv));
  let editIsbn = $state(untrack(() => initialDraft.isbn));

  function applyDraftSnapshot(next: EntryEditDraft): void {
    initialDraft = next;
    editKind = next.kind;
    editTitle = next.title;
    editCreators = next.creators;
    editPublishedDate = next.publishedDate;
    editReleaseYear = next.releaseYear;
    editSummary = next.summary;
    editUrl = next.url;
    editThumbnailUrl = next.thumbnailUrl;
    editDoi = next.doi;
    editArxiv = next.arxiv;
    editIsbn = next.isbn;
  }

  let currentDraft = $derived<EntryEditDraft>({
    kind: editKind,
    title: editTitle,
    creators: editCreators,
    publishedDate: editPublishedDate,
    releaseYear: editReleaseYear,
    summary: editSummary,
    url: editUrl,
    thumbnailUrl: editThumbnailUrl,
    doi: editDoi,
    arxiv: editArxiv,
    isbn: editIsbn,
  });

  let normalizedPreviewCandidate = $derived(
    editThumbnailUrl.trim() ? normalizeUrlInput(editThumbnailUrl) : null,
  );
  let isCleartextPublicHttpUrl = $derived.by(() => {
    if (!normalizedPreviewCandidate) return false;
    const safe = safeHttpHref(normalizedPreviewCandidate);
    if (!safe || !safe.startsWith('http://')) return false;
    try {
      const host = new URL(safe).hostname;
      return !isNonPublicHost(host) && !isNonThumbnailUrl(safe) && !isIconAssetUrl(safe);
    } catch {
      return false;
    }
  });
  const previewImg = createFallbackImageState({
    getSrc: () => normalizedPreviewCandidate,
    sanitize: safeUsableArtworkUrl,
  });

  let dirty = $derived(isEntryEditDraftDirty(initialDraft, currentDraft));

  let lastEntryId = untrack(() => entry.id);
  $effect(() => {
    const incoming = createEntryEditDraft(entry);
    const sameEntry = entry.id === lastEntryId;
    if (!sameEntry) {
      lastEntryId = entry.id;
      untrack(() => applyDraftSnapshot(incoming));
      return;
    }
    // If metadata refreshed in place while the drawer is still untouched, sync silently
    // so clean drawers don't flip dirty or overwrite freshly fetched fields on save.
    const currentlyDirty = untrack(() => dirty);
    if (!currentlyDirty && isEntryEditDraftDirty(untrack(() => initialDraft), incoming)) {
      untrack(() => applyDraftSnapshot(incoming));
    }
  });

  $effect(() => {
    onDirtyChange?.(dirty);
  });

  onMount(() => {
    editTitleInput?.focus();
  });

  onDestroy(() => {
    onDirtyChange?.(false);
  });

  function handleSubmit(e: SubmitEvent): void {
    e.preventDefault();
    if (busy) return;
    const isEditingArtist = editKind === 'artist';
    const yearText = String(editReleaseYear ?? '').trim();
    const yr = yearText ? Number.parseInt(yearText, 10) : null;
    const cleanUrl = editUrl.trim() ? normalizeUrlInput(editUrl) : null;
    const cleanThumb = editThumbnailUrl.trim() ? normalizeUrlInput(editThumbnailUrl) : null;
    const body: UpdateEntryRequest = {
      kind: editKind,
      title: editTitle.trim(),
      summary: editSummary.trim() || null,
      url: cleanUrl,
      thumbnail_url: cleanThumb,
    };
    if (!isEditingArtist) {
      body.creators = parseCsvList(editCreators);
      body.published_date = editPublishedDate.trim() || null;
      body.release_year = yr && Number.isFinite(yr) ? yr : null;
      body.doi = editDoi.trim() || null;
      body.arxiv_id = editArxiv.trim() || null;
      body.isbn = editIsbn.trim() || null;
    }
    void onSave(body);
  }
</script>

<section id="entry-edit-drawer" class="edit-drawer" aria-label="Edit entry metadata">
  <h3 class="mt-0">Edit Metadata</h3>
  <form class="rail-form" onsubmit={handleSubmit}>
    <div class="form-grid">
      <div class="field">
        <label for="edit-title">{editKind === 'artist' ? 'Name' : 'Title'}</label>
        <input
          bind:this={editTitleInput}
          id="edit-title"
          type="text"
          required
          bind:value={editTitle}
        />
      </div>
      <div class="field">
        <label for="edit-kind">Type</label>
        <select id="edit-kind" bind:value={editKind}>
          {#each ALL_SEARCHABLE_KINDS as k (k.value)}
            <option value={k.value}>{k.label}</option>
          {/each}
        </select>
      </div>
    </div>
    {#if editKind !== 'artist'}
      <div class="form-grid">
        <div class="field">
          <label for="edit-creators">Creators (comma-separated)</label>
          <input id="edit-creators" type="text" bind:value={editCreators} />
        </div>
        <div class="field">
          <label for="edit-pub-date">Published Date</label>
          <input
            id="edit-pub-date"
            type="text"
            placeholder="YYYY-MM-DD"
            bind:value={editPublishedDate}
            oninput={() => {
              const m = editPublishedDate.match(/^(\d{4})/);
              if (m?.[1]) editReleaseYear = m[1];
            }}
          />
        </div>
        <div class="field">
          <label for="edit-year">Year</label>
          <input id="edit-year" type="number" min="1000" max="2100" bind:value={editReleaseYear} />
        </div>
      </div>
    {/if}
    <div class="field">
      <label for="edit-url">URL</label>
      <input id="edit-url" type="text" inputmode="url" bind:value={editUrl} />
    </div>
    <div class="field">
      <label for="edit-thumbnail-url">Cover / Thumbnail URL</label>
      <div class="thumb-input-row">
        <input
          id="edit-thumbnail-url"
          type="text"
          inputmode="url"
          placeholder="https://…"
          bind:value={editThumbnailUrl}
        />
        {#if editThumbnailUrl.trim()}
          <button
            type="button"
            class="btn btn-small btn-ghost"
            onclick={() => {
              editThumbnailUrl = '';
            }}
          >
            Clear
          </button>
        {/if}
      </div>
      {#if editThumbnailUrl.trim()}
        <div class="thumb-preview-row">
          {#if previewImg.hasImage && previewImg.activeSrc}
            {#key previewImg.activeSrc}
              {@const expectedSrc = previewImg.activeSrc}
              <img
                class="thumb-preview-img"
                src={expectedSrc}
                alt="Cover preview"
                loading="lazy"
                decoding="async"
                referrerpolicy="no-referrer"
                onerror={() => previewImg.handleError(expectedSrc)}
              />
            {/key}
          {:else if previewImg.primaryFailed}
            <span class="thumb-preview-note">Preview could not load from that URL.</span>
          {:else if isCleartextPublicHttpUrl}
            <span class="thumb-preview-note">
              HTTP cover URL — live preview requires HTTPS (HTTP URLs can still be saved).
            </span>
          {:else}
            <span class="thumb-preview-note">
              Enter a public HTTPS image URL (icons and SVG files are skipped).
            </span>
          {/if}
        </div>
      {/if}
    </div>
    {#if editKind !== 'artist'}
      <div class="form-grid">
        <div class="field">
          <label for="edit-doi">DOI</label>
          <input id="edit-doi" type="text" bind:value={editDoi} />
        </div>
        <div class="field">
          <label for="edit-arxiv">arXiv ID</label>
          <input id="edit-arxiv" type="text" bind:value={editArxiv} />
        </div>
        <div class="field">
          <label for="edit-isbn">ISBN</label>
          <input id="edit-isbn" type="text" bind:value={editIsbn} />
        </div>
      </div>
    {/if}
    <div class="field">
      <label for="edit-summary">{editKind === 'artist' ? 'Bio' : 'Summary'}</label>
      <textarea id="edit-summary" bind:value={editSummary}></textarea>
    </div>
    <div class="flex-row">
      <button type="submit" class="btn btn-primary btn-small" disabled={busy}>
        Save Changes
      </button>
      <button
        type="button"
        class="btn btn-small btn-ghost"
        onclick={onCancel}
      >
        Cancel
      </button>
    </div>
  </form>
</section>

<style>
  .edit-drawer {
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 2px;
    padding: 1rem 1.15rem;
    margin-bottom: 1.5rem;
  }

  .thumb-input-row {
    display: flex;
    align-items: center;
    gap: 0.45rem;
  }

  .thumb-input-row input {
    flex: 1 1 0;
    min-width: 0;
  }

  .thumb-preview-row {
    display: flex;
    align-items: center;
    gap: 0.65rem;
    margin-top: 0.35rem;
  }

  .thumb-preview-img {
    width: 4.5rem;
    height: 4.5rem;
    object-fit: cover;
    border-radius: 2px;
    border: 1px solid var(--rule);
    background: var(--paper);
    display: block;
    flex-shrink: 0;
  }

  .thumb-preview-note {
    font-size: 0.78rem;
    color: var(--ink-faint);
  }
</style>
