<script lang="ts">
  import { onMount } from 'svelte';
  import { router } from './lib/router.svelte';
  import { auth } from './lib/stores/auth.svelte';
  import { audioQueue } from './lib/stores/audioQueue.svelte';
  import { dearrow } from './lib/stores/dearrow.svelte';
  import { feedPrefs } from './lib/stores/feedPrefs.svelte';
  import { theme } from './lib/stores/theme.svelte';
  import { player } from './lib/stores/player.svelte';
  import { refresh } from './lib/stores/refresh.svelte';
  import { modals } from './lib/stores/modals.svelte';
  import { confirmDialog } from './lib/stores/confirm.svelte';
  import { pageSearch } from './lib/stores/pageSearch.svelte';
  import { chromecast } from './lib/cast/chromecast.svelte';
  import { smartTube } from './lib/cast/smarttube.svelte';
  import { safeLocalReturnTo } from './lib/returnTo';
  import { shouldIgnoreGlobalShortcut } from './lib/utils/keyboard';

  import Masthead from './components/Masthead.svelte';
  import RefreshBanner from './components/RefreshBanner.svelte';
  import Colophon from './components/Colophon.svelte';
  import AudioPlayerBar from './components/AudioPlayerBar.svelte';
  import ChromecastRemoteBar from './components/ChromecastRemoteBar.svelte';
  import SmartTubeBar from './components/SmartTubeBar.svelte';
  import ToastRegion from './components/ToastRegion.svelte';
  import QuickLogModal from './components/QuickLogModal.svelte';
  import ShortcutsModal from './components/ShortcutsModal.svelte';
  import CastModal from './components/CastModal.svelte';
  import TvCastConflictModal from './components/TvCastConflictModal.svelte';
  import CastAudioConflictModal from './components/CastAudioConflictModal.svelte';
  import ConfirmModal from './components/ConfirmModal.svelte';

  import AsyncRoute from './components/AsyncRoute.svelte';
  import LoginPage from './routes/LoginPage.svelte';
  import HomePage from './routes/HomePage.svelte';

  let bottomDockEl = $state<HTMLDivElement | null>(null);

  function triggerInPlaceReload(): void {
    refresh.invalidateData();
  }

  $effect(() => {
    if (auth.initialized && auth.authenticated && router.route.name === 'not_found') {
      router.setTitle('Not Found');
    }
  });

  $effect(() => {
    if (typeof document === 'undefined') return;
    const hasAudioBar = player.hasActiveTrack;
    const hasTvBar = auth.authenticated && smartTube.hasActivePlayback;
    const hasCastRemoteBar =
      chromecast.hasActiveRemoteMedia && !player.isCastingCurrentTrack;
    const active = hasAudioBar || hasTvBar || hasCastRemoteBar;
    document.body.classList.toggle('has-player-bar', active);
    document.documentElement.classList.toggle('has-player-bar', active);

    if (!active || !bottomDockEl) {
      document.documentElement.style.setProperty('--bottom-dock-height', '0px');
      return;
    }

    const syncDockHeight = () => {
      if (!bottomDockEl) return;
      const height = Math.ceil(bottomDockEl.getBoundingClientRect().height);
      document.documentElement.style.setProperty('--bottom-dock-height', `${height}px`);
    };

    syncDockHeight();

    if (typeof ResizeObserver === 'undefined') {
      return () => {
        document.documentElement.style.setProperty('--bottom-dock-height', '0px');
      };
    }

    const observer = new ResizeObserver(syncDockHeight);
    observer.observe(bottomDockEl);
    return () => {
      observer.disconnect();
      document.documentElement.style.setProperty('--bottom-dock-height', '0px');
    };
  });

  onMount(() => {
    theme.init();
    dearrow.init();
    router.init();

    void auth.bootstrap().then((status) => {
      refresh.syncInitial(
        status.is_refreshing,
        status.active_refresh_count,
        status.unread_items_count,
      );
      if (!status.authenticated && router.route.name !== 'login') {
        const ret = encodeURIComponent(router.fullPath);
        router.navigate(`/login?return_to=${ret}`, { replace: true });
      } else if (status.authenticated && router.route.name === 'login') {
        const dest = safeLocalReturnTo(router.route.query.get('return_to'), '/');
        router.navigate(dest, { replace: true });
      }
      if (status.authenticated) {
        player.restore();
        void smartTube.loadDevices();
        void audioQueue.load();
        // FeedsPage is loaded via an async route chunk, so starting feedPrefs.load() ahead of it
        // could settle before mount and trigger a second fetch; HomePage is statically imported and
        // coalesces via fetchFeedsList() while keeping feedPrefs attached across early navigation.
        if (router.route.name !== 'feeds') {
          void feedPrefs.load();
        }
      }
    });

    const onGlobalKeyDown = (e: KeyboardEvent) => {
      if (!auth.authenticated) return;

      if (e.key === '?') {
        const otherModalOpen = modals.anyOpen && !modals.shortcutsOpen;
        if (
          shouldIgnoreGlobalShortcut(e, otherModalOpen, {
            allowInsideDialog: modals.shortcutsOpen,
          })
        ) {
          return;
        }
        e.preventDefault();
        modals.toggleShortcuts();
        return;
      }
      if (shouldIgnoreGlobalShortcut(e, modals.anyOpen)) return;

      const isRank = router.route.name === 'rank';
      if (e.key === 'c' && !isRank) {
        e.preventDefault();
        modals.openQuickLog('media');
      } else if (e.key === '/' && !isRank) {
        e.preventDefault();
        pageSearch.focusSearch();
      }
    };

    window.addEventListener('keydown', onGlobalKeyDown);
    return () => {
      window.removeEventListener('keydown', onGlobalKeyDown);
    };
  });
</script>

{#if !auth.initialized}
  <main id="roche-main" tabindex="-1">
    <p class="empty">Loading Roche…</p>
  </main>
{:else if router.pathRoute.name === 'login' || (!auth.authenticated && !auth.sessionExpiredBanner)}
  <LoginPage />
{:else}
  <a class="skip-link" href="#roche-main">Skip to content</a>
  <Masthead />
  <RefreshBanner onReload={triggerInPlaceReload} />

  <main id="roche-main" tabindex="-1">
    {#if auth.sessionExpiredBanner}
      <div class="notice notice-error" role="alert">
        Session expired. Audio playback is unaffected —
        <a href={`/login?return_to=${encodeURIComponent(router.fullPath)}`}>sign in again</a>.
      </div>
    {/if}

    {#if router.pathRoute.name === 'home'}
      <HomePage />
    {:else if router.pathRoute.name === 'search'}
      <AsyncRoute route="search" />
    {:else if router.pathRoute.name === 'feeds'}
      <AsyncRoute route="feeds" />
    {:else if router.pathRoute.name === 'reader'}
      {#key router.pathRoute.id}
        <AsyncRoute route="reader" props={{ id: router.pathRoute.id }} />
      {/key}
    {:else if router.pathRoute.name === 'boards'}
      {#key router.pathRoute.boardId ?? ''}
        <AsyncRoute route="boards" props={{ boardId: router.pathRoute.boardId }} />
      {/key}
    {:else if router.pathRoute.name === 'board_reader'}
      {#key `${router.pathRoute.boardId}:${router.pathRoute.externalId}`}
        <AsyncRoute
          route="board_reader"
          props={{ boardId: router.pathRoute.boardId, externalId: router.pathRoute.externalId }}
        />
      {/key}
    {:else if router.pathRoute.name === 'lists'}
      <AsyncRoute route="lists" />
    {:else if router.pathRoute.name === 'list_detail'}
      {#key router.pathRoute.slug}
        <AsyncRoute route="list_detail" props={{ slug: router.pathRoute.slug }} />
      {/key}
    {:else if router.pathRoute.name === 'entry_detail'}
      {#key router.pathRoute.id}
        <AsyncRoute route="entry_detail" props={{ id: router.pathRoute.id }} />
      {/key}
    {:else if router.pathRoute.name === 'diary'}
      <AsyncRoute route="diary" />
    {:else if router.pathRoute.name === 'queue'}
      <AsyncRoute route="queue" />
    {:else if router.pathRoute.name === 'rank'}
      {#key router.pathRoute.slug}
        <AsyncRoute route="rank" props={{ slug: router.pathRoute.slug }} />
      {/key}
    {:else}
      <section>
        <h2>Not Found</h2>
        <p class="lede">The requested page does not exist.</p>
        <a class="btn btn-primary" href="/">Return Home</a>
      </section>
    {/if}
  </main>

  <Colophon />
  <QuickLogModal onSaved={triggerInPlaceReload} />
  <ShortcutsModal />
  <CastModal />
  <TvCastConflictModal />
  <CastAudioConflictModal />
  <ConfirmModal />
{/if}

<ToastRegion />

<div class="roche-bottom-dock" bind:this={bottomDockEl}>
  {#if auth.authenticated && smartTube.isCheckingBeforeCast && !smartTube.hasActivePlayback}
    <div class="tv-checking-pill" role="status" aria-live="polite">
      Checking {smartTube.activeDeviceLabel}…
    </div>
  {/if}
  {#if auth.authenticated && smartTube.hasActivePlayback}
    <SmartTubeBar />
  {/if}
  {#if chromecast.hasActiveRemoteMedia && !player.isCastingCurrentTrack}
    <ChromecastRemoteBar />
  {/if}
  {#if auth.authenticated || player.hasActiveTrack}
    <AudioPlayerBar />
  {/if}
</div>

<style>
  .roche-bottom-dock {
    position: fixed;
    left: 0;
    right: 0;
    bottom: 0;
    z-index: 80;
    display: flex;
    flex-direction: column;
    pointer-events: none;
  }

  .tv-checking-pill {
    align-self: center;
    margin-bottom: 0.4rem;
    padding: 0.3rem 0.75rem;
    background: var(--paper-deep);
    color: var(--ink-soft);
    border: 1px solid var(--rule);
    border-radius: 999px;
    font-size: 0.78rem;
    box-shadow: 0 2px 8px color-mix(in srgb, var(--ink) 12%, transparent);
    pointer-events: auto;
  }
</style>
