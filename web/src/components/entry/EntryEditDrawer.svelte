<script lang="ts">
  import { onMount, untrack } from 'svelte';
  import type { CatalogEntry, EntryKind, UpdateEntryRequest } from '../../lib/api/types';
  import { formatIsoDateInput } from '../../lib/utils/dates';
  import { ALL_SEARCHABLE_KINDS, parseCsvList } from '../../lib/utils/format';
  import { normalizeUrlInput } from '../../lib/utils/urlSecurity';

  interface Props {
    entry: CatalogEntry;
    busy: boolean;
    onSave: (body: UpdateEntryRequest) => Promise<void> | void;
    onCancel: () => void;
  }

  let { entry, busy, onSave, onCancel }: Props = $props();

  let editTitleInput = $state<HTMLInputElement | null>(null);

  let editKind = $state<EntryKind>(untrack(() => entry.kind));
  let editTitle = $state(untrack(() => entry.title));
  let editCreators = $state(untrack(() => entry.creators.join(', ')));
  let editPublishedDate = $state(untrack(() => formatIsoDateInput(entry.published_at)));
  let editReleaseYear = $state<string | number | null>(
    untrack(() => (entry.release_year ? String(entry.release_year) : '')),
  );
  let editSummary = $state(untrack(() => entry.summary ?? ''));
  let editUrl = $state(untrack(() => entry.url ?? ''));
  let editDoi = $state(untrack(() => entry.identifiers.find((i) => i.scheme === 'doi')?.value ?? ''));
  let editArxiv = $state(untrack(() => entry.identifiers.find((i) => i.scheme === 'arxiv')?.value ?? ''));
  let editIsbn = $state(untrack(() => entry.identifiers.find((i) => i.scheme === 'isbn')?.value ?? ''));

  let entryId = $derived(entry.id);
  let lastEntryId = untrack(() => entry.id);
  $effect(() => {
    if (entryId !== lastEntryId) {
      lastEntryId = entryId;
      const e = untrack(() => entry);
      editKind = e.kind;
      editTitle = e.title;
      editCreators = e.creators.join(', ');
      editPublishedDate = formatIsoDateInput(e.published_at);
      editReleaseYear = e.release_year ? String(e.release_year) : '';
      editSummary = e.summary ?? '';
      editUrl = e.url ?? '';
      editDoi = e.identifiers.find((i) => i.scheme === 'doi')?.value ?? '';
      editArxiv = e.identifiers.find((i) => i.scheme === 'arxiv')?.value ?? '';
      editIsbn = e.identifiers.find((i) => i.scheme === 'isbn')?.value ?? '';
    }
  });

  onMount(() => {
    editTitleInput?.focus();
  });

  function handleSubmit(e: SubmitEvent): void {
    e.preventDefault();
    if (busy) return;
    const isEditingArtist = editKind === 'artist';
    const yearText = String(editReleaseYear ?? '').trim();
    const yr = yearText ? Number.parseInt(yearText, 10) : null;
    const cleanUrl = editUrl.trim() ? normalizeUrlInput(editUrl) : null;
    const body: UpdateEntryRequest = {
      kind: editKind,
      title: editTitle.trim(),
      summary: editSummary.trim() || null,
      url: cleanUrl,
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
</style>
