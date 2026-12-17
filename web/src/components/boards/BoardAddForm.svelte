<script module lang="ts">
  export const QUICK_HN_BOARDS = [
    { section: 'top', title: 'Hacker News', desc: 'Front page ranked stories' },
    { section: 'best', title: 'HN Best', desc: 'Highest-voted recent stories' },
    { section: 'ask', title: 'Ask HN', desc: 'Community questions & discussions' },
    { section: 'show', title: 'Show HN', desc: 'Projects shared by builders' },
  ] as const;

  export const HN_SECTION_OPTIONS = [
    { value: 'top', label: 'Top (Front Page)', shortLabel: 'Top' },
    { value: 'best', label: 'Best', shortLabel: 'Best' },
    { value: 'ask', label: 'Ask HN', shortLabel: 'Ask HN' },
    { value: 'show', label: 'Show HN', shortLabel: 'Show HN' },
    { value: 'new', label: 'Newest', shortLabel: 'Newest' },
  ] as const;
</script>

<script lang="ts">
  interface Props {
    idPrefix: string;
    formClass?: string;
    gridClass?: string;
    sectionLabel: string;
    titlePlaceholder: string;
    submitLabel: string;
    compactLabels?: boolean;
    busy: boolean;
    onAdd: (section: string, title: string) => Promise<boolean>;
  }

  let {
    idPrefix,
    formClass,
    gridClass,
    sectionLabel,
    titlePlaceholder,
    submitLabel,
    compactLabels = false,
    busy,
    onAdd,
  }: Props = $props();

  let section = $state('top');
  let title = $state('');

  async function handleSubmit(e: SubmitEvent): Promise<void> {
    e.preventDefault();
    const ok = await onAdd(section, title);
    if (ok) {
      title = '';
    }
  }
</script>

{#snippet fields()}
  <div class="field">
    <label for={`${idPrefix}-section`}>{sectionLabel}</label>
    <select id={`${idPrefix}-section`} bind:value={section}>
      {#each HN_SECTION_OPTIONS as opt (opt.value)}
        <option value={opt.value}>{compactLabels ? opt.shortLabel : opt.label}</option>
      {/each}
    </select>
  </div>
  <div class="field">
    <label for={`${idPrefix}-title`}>Title (optional)</label>
    <input
      id={`${idPrefix}-title`}
      type="text"
      placeholder={titlePlaceholder}
      bind:value={title}
    />
  </div>
{/snippet}

<form class={formClass ? `rail-form ${formClass}` : 'rail-form'} onsubmit={handleSubmit}>
  {#if gridClass}
    <div class={gridClass}>
      {@render fields()}
    </div>
  {:else}
    {@render fields()}
  {/if}
  <button type="submit" class="btn btn-primary btn-small" disabled={busy}>
    {submitLabel}
  </button>
</form>
