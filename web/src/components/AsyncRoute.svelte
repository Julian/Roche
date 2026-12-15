<script lang="ts" generics="K extends LazyRouteKey">
  import { onDestroy, untrack } from 'svelte';
  import {
    createRouteLoadController,
    routeLoader,
    type LazyRouteComponent,
    type LazyRouteKey,
    type LazyRoutePropsMap,
    type RouteLoadState,
  } from '../lib/routeLoader';

  type Props = {
    route: K;
  } & (Record<string, never> extends LazyRoutePropsMap[K]
    ? { props?: LazyRoutePropsMap[K] }
    : { props: LazyRoutePropsMap[K] });

  const EMPTY_PROPS: Record<string, never> = {};

  let componentProps: Props = $props();
  let route = $derived(componentProps.route);
  let routeProps = $derived((componentProps.props ?? EMPTY_PROPS) as LazyRoutePropsMap[K]);

  const initialRoute = untrack(() => componentProps.route);
  const initialCached = routeLoader.getCached(initialRoute);
  let loadState = $state.raw<RouteLoadState<LazyRouteComponent<K>, K>>(
    initialCached
      ? { status: 'ready', key: initialRoute, component: initialCached, error: null }
      : { status: 'loading', key: initialRoute, component: null, error: null },
  );

  const controller = createRouteLoadController(routeLoader, (nextState) => {
    if (
      loadState.status === nextState.status &&
      loadState.key === nextState.key &&
      loadState.component === nextState.component &&
      loadState.error === nextState.error
    ) {
      return;
    }
    loadState = nextState as RouteLoadState<LazyRouteComponent<K>, K>;
  });

  let cachedForCurrent = $derived(routeLoader.getCached(route));
  let resolvedComponent = $derived(
    cachedForCurrent ??
      (loadState.status === 'ready' && loadState.key === route ? loadState.component : null),
  );
  let activeError = $derived(
    !resolvedComponent && loadState.status === 'error' && loadState.key === route
      ? loadState.error
      : null,
  );

  $effect(() => {
    const currentRoute = route;
    untrack(() => {
      void controller.activate(currentRoute);
    });
  });

  onDestroy(() => {
    controller.dispose();
  });

  function handleRetry(): void {
    void controller.retry();
  }
</script>

{#if resolvedComponent}
  {@const RouteComponent = resolvedComponent}
  <RouteComponent {...routeProps} />
{:else if activeError}
  <section class="route-load-error" role="alert">
    <h2>Couldn’t load page</h2>
    <p class="lede">{activeError}</p>
    <div class="flex-row flex-center">
      <button type="button" class="btn btn-primary" onclick={handleRetry}>Retry</button>
      <a class="btn btn-ghost" href="/">Return Home</a>
    </div>
  </section>
{:else}
  <p class="empty" role="status">Loading…</p>
{/if}
