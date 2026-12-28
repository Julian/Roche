<script lang="ts">
  import type { ReaderLinksController } from '../../lib/utils/readerLinks.svelte';
  import ReaderLinkPopover from './ReaderLinkPopover.svelte';
  import ReaderLinkSheet from './ReaderLinkSheet.svelte';

  interface Props {
    links: ReaderLinksController;
    fallbackFocusEl?: HTMLElement | null;
  }

  let { links, fallbackFocusEl = null }: Props = $props();
</script>

<ReaderLinkPopover {links} />
<ReaderLinkSheet {links} {fallbackFocusEl} />
