<script lang="ts" generics="K extends LazyRouteKey">
  import type { Component } from 'svelte';
  import {
    formatRouteLoadError,
    routeLoader,
    type LazyRouteKey,
    type LazyRoutePropsMap,
  } from '../lib/routeLoader';

  type Props = {
    route: K;
  } & (Record<string, never> extends LazyRoutePropsMap[K]
    ? { props?: LazyRoutePropsMap[K] }
    : { props: LazyRoutePropsMap[K] });

  let { route, props: routeProps }: Props = $props();

  let retryCount = $state(0);
  let loaded = $state.raw<{ key: LazyRouteKey; component: Component<LazyRoutePropsMap[K]> } | null>(
    null,
  );
  let error = $state<{ key: LazyRouteKey; message: string } | null>(null);

  let resolvedComponent = $derived(
    routeLoader.getCached(route) ?? (loaded?.key === route ? loaded.component : null),
  );
  let activeError = $derived(!resolvedComponent && error?.key === route ? error.message : null);

  $effect(() => {
    const key = route;
    void retryCount;
    if (routeLoader.getCached(key)) {
      error = null;
      return;
    }
    error = null;
    let cancelled = false;
    void routeLoader.load(key).then(
      (component) => {
        if (!cancelled) loaded = { key, component };
      },
      (err: unknown) => {
        if (!cancelled) error = { key, message: formatRouteLoadError(err) };
      },
    );
    return () => {
      cancelled = true;
    };
  });
</script>

{#if resolvedComponent}
  {@const RouteComponent = resolvedComponent}
  <RouteComponent {...(routeProps ?? ({} as LazyRoutePropsMap[K]))} />
{:else if activeError}
  <section class="route-load-error" role="alert">
    <h2>Couldn’t load page</h2>
    <p class="lede">{activeError}</p>
    <div class="flex-row flex-center">
      <button type="button" class="btn btn-primary" onclick={() => (retryCount += 1)}>Retry</button>
      <a class="btn btn-ghost" href="/">Return Home</a>
    </div>
  </section>
{:else}
  <p class="empty" role="status">Loading…</p>
{/if}
