<script lang="ts">
  import { router, type NavSection } from '../lib/router.svelte';
  import { chromecast } from '../lib/cast/chromecast.svelte';
  import { dearrow } from '../lib/stores/dearrow.svelte';
  import { theme } from '../lib/stores/theme.svelte';
  import { modals } from '../lib/stores/modals.svelte';
  import { pageSearch, registerGlobalSearch } from '../lib/stores/pageSearch.svelte';
  import { refresh } from '../lib/stores/refresh.svelte';
  import { toast } from '../lib/stores/toast.svelte';
  import { smartTube } from '../lib/cast/smarttube.svelte';
  import Icons from './Icons.svelte';

  const NAV_ITEMS: Array<{ section: Exclude<NavSection, null>; href: string; label: string }> = [
    { section: 'home', href: '/', label: 'Home' },
    { section: 'boards', href: '/boards', label: 'Boards' },
    { section: 'starred', href: '/lists/starred', label: 'Starred' },
    { section: 'feeds', href: '/feeds', label: 'Feeds' },
    { section: 'lists', href: '/lists', label: 'Lists' },
    { section: 'queue', href: '/queue', label: 'Queue' },
    { section: 'diary', href: '/diary', label: 'Diary' },
  ];

  let searchOpen = $state(false);
  let searchValue = $state('');
  let navEl = $state<HTMLElement | null>(null);
  let searchInputEl = $state<HTMLInputElement | null>(null);
  let hideGlobalSearchKbd = $derived(
    router.route.name === 'rank' || pageSearch.hasActivePageSearch,
  );
  let castActive = $derived(smartTube.isConnected || chromecast.isConnected);
  let castLabel = $derived.by(() => {
    const tvName = smartTube.activeDevice?.name ?? null;
    const ccName = chromecast.isConnected ? (chromecast.deviceName ?? 'Chromecast') : null;
    if (tvName && ccName) return `Cast & TV connected: ${tvName}, ${ccName}`;
    if (tvName) return `TV connected: ${tvName}`;
    if (ccName) return `Chromecast connected: ${ccName}`;
    return 'Cast & TV settings';
  });

  $effect(() => {
    const r = router.route;
    if (r.name === 'search') {
      searchValue = r.query.get('q') ?? '';
    } else if (!searchInputEl || document.activeElement !== searchInputEl) {
      searchValue = '';
    }
  });

  $effect(() => {
    // Auto-scroll active nav link into view on narrow mobile screens.
    void router.activeNav;
    if (!navEl) return;
    const activeLink = navEl.querySelector<HTMLElement>('a.is-active');
    if (activeLink && navEl.scrollWidth > navEl.clientWidth) {
      activeLink.scrollIntoView({ block: 'nearest', inline: 'center' });
    }
  });

  function handleSearchSubmit(e: SubmitEvent): void {
    e.preventDefault();
    const q = searchValue.trim();
    searchOpen = false;
    router.navigate(q ? `/search?q=${encodeURIComponent(q)}` : '/search');
  }

  function toggleDeArrow(): void {
    dearrow.toggle();
    toast.show(
      dearrow.enabled
        ? 'DeArrow enabled for YouTube titles & thumbnails'
        : 'DeArrow disabled — showing original YouTube titles & thumbnails',
    );
  }

  function toggleMobileSearch(): void {
    searchOpen = !searchOpen;
    if (searchOpen) {
      queueMicrotask(() => searchInputEl?.focus());
    }
  }
</script>

<header class="masthead" class:is-search-open={searchOpen}>
  <div class="masthead-top">
    <h1><a href="/">Roche</a></h1>

    <form
      class="masthead-search search-kbd-wrap"
      role="search"
      aria-label="Global search"
      onsubmit={handleSearchSubmit}
    >
      <Icons name="search" class="icon search-icon" />
      <label for="roche-global-search" class="sr-only">Search Roche</label>
      <input
        id="roche-global-search"
        bind:this={searchInputEl}
        bind:value={searchValue}
        class="masthead-search-input"
        type="search"
        name="q"
        placeholder="Search…"
        autocomplete="off"
        {@attach registerGlobalSearch}
      />
      {#if !hideGlobalSearchKbd}
        <kbd class="search-kbd-hint" aria-hidden="true">/</kbd>
      {/if}
    </form>

    <div class="masthead-utils">
      <button
        type="button"
        class="util-btn masthead-search-toggle"
        aria-label="Toggle search"
        aria-expanded={searchOpen}
        onclick={toggleMobileSearch}
      >
        <Icons name="search" />
      </button>

      <button
        type="button"
        id="roche-quick-log-btn"
        class="util-btn masthead-quick-log"
        title="Quick Log, Save URL, or Upload EPUB / PDF (c)"
        onclick={() => modals.openQuickLog('media')}
      >
        <span>+ Log</span>
      </button>

      <button
        type="button"
        class="util-btn"
        title="Refresh all active feeds and boards"
        aria-label="Refresh all feeds and boards"
        disabled={refresh.isRefreshing}
        onclick={() => void refresh.triggerRefreshAll()}
      >
        <Icons name="refresh" />
        <span class="util-label">Refresh</span>
      </button>

      <button
        type="button"
        id="roche-cast-btn"
        class="util-btn util-toggle-btn"
        class:is-toggle-active={castActive}
        title={castLabel}
        aria-label={castLabel}
        aria-haspopup="dialog"
        onclick={() => modals.openCastModal()}
      >
        <Icons name="cast" />
        {#if castActive}
          <span class="util-active-dot" aria-hidden="true"></span>
        {/if}
      </button>

      <button
        type="button"
        id="roche-dearrow-toggle"
        class="util-btn util-toggle-btn"
        class:is-toggle-active={dearrow.enabled}
        title={
          dearrow.enabled
            ? 'DeArrow for YouTube: On — click to disable crowdsourced titles & thumbnails'
            : 'DeArrow for YouTube: Off — click to replace clickbait titles & thumbnails'
        }
        aria-label="DeArrow for YouTube"
        aria-pressed={dearrow.enabled}
        onclick={toggleDeArrow}
      >
        <Icons name="dearrow" />
        {#if dearrow.enabled}
          <span class="util-active-dot" aria-hidden="true"></span>
        {/if}
      </button>

      <button
        type="button"
        id="roche-theme-toggle"
        class="util-btn"
        title={theme.mode === 'dark' ? 'Switch to light theme' : 'Switch to dark theme'}
        aria-label={theme.mode === 'dark' ? 'Switch to light theme' : 'Switch to dark theme'}
        aria-pressed={theme.mode === 'dark'}
        onclick={() => theme.toggle()}
      >
        {#if theme.mode === 'dark'}
          <Icons name="sun" />
        {:else}
          <Icons name="moon" />
        {/if}
      </button>
    </div>
  </div>

  <nav id="roche-nav" bind:this={navEl} class="primary-nav" aria-label="Primary">
    {#each NAV_ITEMS as item (item.section)}
      <a
        href={item.href}
        class:is-active={router.activeNav === item.section}
        aria-current={router.activeNav === item.section ? 'page' : undefined}
      >
        {item.label}
      </a>
    {/each}
  </nav>
</header>

<style>
  header.masthead {
    border-bottom: 3px double var(--rule);
    padding-bottom: 0.9rem;
    margin-bottom: 1.95rem;
  }

  .masthead-top {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.6rem 0.65rem;
    flex-wrap: wrap;
  }

  header.masthead h1 {
    font-family: var(--display);
    font-weight: 400;
    font-style: italic;
    font-size: 1.95rem;
    letter-spacing: -0.01em;
    margin: 0 auto 0 0;
    line-height: 1.1;
  }

  header.masthead h1 a {
    color: var(--ink);
    text-decoration: none;
  }

  .masthead-utils {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.35rem;
  }

  .masthead-search {
    margin: 0;
  }

  .masthead-search :global(.search-icon) {
    position: absolute;
    left: 0.5rem;
    color: var(--ink-faint);
    pointer-events: none;
    width: 0.85rem;
    height: 0.85rem;
  }

  .masthead-search input.masthead-search-input {
    width: 11.5rem;
    padding: 0.28rem 1.85rem 0.28rem 1.85rem;
    font-size: 0.84rem;
    background: var(--paper-deep);
    border: 1px solid var(--rule);
    border-radius: 2px;
    color: var(--ink);
    transition:
      width 150ms ease,
      border-color 120ms ease,
      background 120ms ease;
  }

  .masthead-search input.masthead-search-input:focus {
    width: 15rem;
    background: var(--paper-input);
    border-color: var(--accent);
  }

  .util-btn {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    gap: 0.32rem;
    min-width: 30px;
    min-height: 30px;
    padding: 0.24rem 0.5rem;
    background: transparent;
    border: 1px solid transparent;
    border-radius: 2px;
    font-family: var(--serif);
    font-size: 0.75rem;
    letter-spacing: 0.06em;
    text-transform: uppercase;
    color: var(--ink-soft);
    cursor: pointer;
    transition:
      background 120ms ease,
      border-color 120ms ease,
      color 120ms ease;
  }

  .util-btn.masthead-search-toggle {
    display: none;
  }

  .masthead-quick-log {
    white-space: nowrap;
  }

  .util-btn:hover {
    background: var(--paper-deep);
    border-color: var(--rule);
    color: var(--ink);
  }

  .util-toggle-btn {
    position: relative;
  }

  .util-toggle-btn.is-toggle-active {
    color: var(--accent);
    background: var(--paper-deep);
    border-color: color-mix(in srgb, var(--accent) 42%, var(--rule));
  }

  .util-active-dot {
    position: absolute;
    top: 4px;
    right: 4px;
    width: 6px;
    height: 6px;
    border-radius: 50%;
    background: var(--accent);
  }

  @media (forced-colors: active) {
    .util-toggle-btn.is-toggle-active {
      border-color: Highlight;
      border-width: 2px;
      color: Highlight;
    }

    .util-toggle-btn.is-toggle-active:focus-visible {
      outline: 2px solid Highlight;
      outline-offset: 2px;
    }

    .util-active-dot {
      forced-color-adjust: none;
      background: Highlight;
    }
  }

  @media (pointer: coarse) {
    .util-btn {
      min-width: 44px;
      min-height: 44px;
    }
  }

  .util-btn :global(.icon) {
    width: 0.92rem;
    height: 0.92rem;
  }

  nav.primary-nav {
    margin-top: 0.75rem;
    font-size: 0.8rem;
    letter-spacing: 0.08em;
    text-transform: uppercase;
    font-feature-settings:
      'kern' 1,
      'liga' 1,
      'lnum' 1,
      'tnum' 1;
    font-variant-numeric: lining-nums tabular-nums;
    color: var(--ink-soft);
    display: flex;
    flex-wrap: wrap;
    gap: 0.35rem 1.15rem;
    align-items: baseline;
  }

  nav.primary-nav a {
    color: var(--ink-soft);
    text-decoration: none;
    padding: 0.15rem 0;
    white-space: nowrap;
  }

  nav.primary-nav a:hover,
  nav.primary-nav a.is-active {
    color: var(--accent);
  }

  nav.primary-nav a.is-active {
    border-bottom: 1.5px solid var(--accent);
  }

  @media (max-width: 600px) {
    header.masthead {
      padding-bottom: 0.7rem;
      margin-bottom: 1.35rem;
    }
    .masthead-top {
      gap: 0.4rem 0.3rem;
    }
    header.masthead h1 {
      font-size: 1.65rem;
    }
    .masthead-utils {
      gap: 0.12rem;
    }
    .util-btn {
      padding: 0.2rem 0.34rem;
    }
    .masthead-search {
      display: none;
      order: 20;
      flex-basis: 100%;
      margin-top: 0.4rem;
    }
    header.masthead.is-search-open .masthead-search {
      display: flex;
    }
    .masthead-search input.masthead-search-input,
    .masthead-search input.masthead-search-input:focus {
      width: 100%;
      padding-right: 0.7rem;
    }
    .util-btn.masthead-search-toggle {
      display: inline-flex;
    }
    .util-btn .util-label {
      display: none;
    }
    nav.primary-nav {
      flex-wrap: nowrap;
      overflow-x: auto;
      scrollbar-width: none;
      gap: 0 0.85rem;
      font-size: 0.75rem;
      padding: 0 1.25rem 0.15rem 0;
      margin-top: 0.65rem;
      mask-image: linear-gradient(to right, #000 86%, transparent);
      -webkit-mask-image: linear-gradient(to right, #000 86%, transparent);
    }
    nav.primary-nav::-webkit-scrollbar {
      display: none;
    }
  }
</style>
