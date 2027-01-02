<script module lang="ts">
  import type { Component } from 'svelte';
  import ArchiveArrowUp from '@lucide/svelte/icons/archive-arrow-up';
  import ArrowUp from '@lucide/svelte/icons/arrow-up';
  import Book from '@lucide/svelte/icons/book';
  import BookOpen from '@lucide/svelte/icons/book-open';
  import BookmarkCheck from '@lucide/svelte/icons/bookmark-check';
  import BookmarkPlus from '@lucide/svelte/icons/bookmark-plus';
  import Cast from '@lucide/svelte/icons/cast';
  import ChevronLeft from '@lucide/svelte/icons/chevron-left';
  import ChevronRight from '@lucide/svelte/icons/chevron-right';
  import Clock from '@lucide/svelte/icons/clock';
  import CornerUpLeft from '@lucide/svelte/icons/corner-up-left';
  import Download from '@lucide/svelte/icons/download';
  import Ellipsis from '@lucide/svelte/icons/ellipsis';
  import ExternalLink from '@lucide/svelte/icons/external-link';
  import EyeOff from '@lucide/svelte/icons/eye-off';
  import FileText from '@lucide/svelte/icons/file-text';
  import Film from '@lucide/svelte/icons/film';
  import Gamepad2 from '@lucide/svelte/icons/gamepad-2';
  import GripVertical from '@lucide/svelte/icons/grip-vertical';
  import Headphones from '@lucide/svelte/icons/headphones';
  import LayoutGrid from '@lucide/svelte/icons/layout-grid';
  import List from '@lucide/svelte/icons/list';
  import Menu from '@lucide/svelte/icons/menu';
  import MessageSquare from '@lucide/svelte/icons/message-square';
  import Monitor from '@lucide/svelte/icons/monitor';
  import Moon from '@lucide/svelte/icons/moon';
  import Pencil from '@lucide/svelte/icons/pencil';
  import RotateCw from '@lucide/svelte/icons/rotate-cw';
  import Rss from '@lucide/svelte/icons/rss';
  import Search from '@lucide/svelte/icons/search';
  import Sun from '@lucide/svelte/icons/sun';
  import Upload from '@lucide/svelte/icons/upload';
  import X from '@lucide/svelte/icons/x';
  import type { LucideProps } from '@lucide/svelte';

  const LUCIDE_ICONS = {
    search: Search,
    refresh: RotateCw,
    moon: Moon,
    sun: Sun,
    dismiss: X,
    restore: ArchiveArrowUp,
    pencil: Pencil,
    queue_add: BookmarkPlus,
    queue_check: BookmarkCheck,
    top_arrow: ArrowUp,
    grip: GripVertical,
    external: ExternalLink,
    wikipedia: BookOpen,
    spotify: Headphones,
    film: Film,
    book: Book,
    paper: FileText,
    game: Gamepad2,
    rss: Rss,
    discussion: MessageSquare,
    clock: Clock,
    compact_view: Menu,
    previews_view: LayoutGrid,
    list_view: List,
    grid_view: LayoutGrid,
    more_dots: Ellipsis,
    cast: Cast,
    tv: Monitor,
    eye_off: EyeOff,
    chevron_left: ChevronLeft,
    chevron_right: ChevronRight,
    download: Download,
    upload: Upload,
    jump_back: CornerUpLeft,
  } satisfies Record<string, Component<LucideProps>>;

  export type IconName = keyof typeof LUCIDE_ICONS | 'spotify_mark' | 'wiki_mark' | 'dearrow';
</script>

<script lang="ts">
  interface Props {
    name: IconName;
    class?: string;
    size?: number;
  }

  let { name, class: className = 'icon', size }: Props = $props();
</script>

{#if name === 'spotify_mark'}
  <svg
    class={className}
    width={size ?? 14}
    height={size ?? 14}
    viewBox="0 0 24 24"
    fill="currentColor"
    aria-hidden="true"
  >
    <path
      d="M12 2a10 10 0 1 0 0 20 10 10 0 0 0 0-20zm4.58 14.42a.62.62 0 0 1-.86.2c-2.35-1.44-5.31-1.76-8.8-.96a.62.62 0 1 1-.28-1.22c3.82-.87 7.1-.5 9.74 1.12a.62.62 0 0 1 .2.86zm1.22-2.72a.78.78 0 0 1-1.07.26c-2.69-1.65-6.79-2.13-9.97-1.17a.78.78 0 1 1-.45-1.49c3.63-1.1 8.15-.57 11.23 1.33a.78.78 0 0 1 .26 1.07zm.1-2.83C14.68 8.95 9.37 8.78 6.29 9.71a.94.94 0 1 1-.54-1.8c3.53-1.07 9.4-.87 13.11 1.34a.94.94 0 0 1-.96 1.62z"
    />
  </svg>
{:else if name === 'wiki_mark'}
  <svg
    class={className}
    width={size ?? 14}
    height={size ?? 14}
    viewBox="0 0 24 24"
    fill="currentColor"
    aria-hidden="true"
  >
    <path
      d="M12.09 13.119c-.936 1.932-2.217 4.548-2.853 5.728-.616 1.074-1.127.931-1.532.029-1.406-3.321-4.293-9.144-5.651-12.409-.251-.601-.441-.987-.619-1.139-.181-.15-.554-.24-1.122-.271C.103 5.033 0 4.982 0 4.898v-.455l.052-.045c.924-.005 5.401 0 5.401 0l.051.045v.434c0 .119-.075.176-.225.176l-.564.031c-.485.029-.727.164-.727.436 0 .135.053.33.166.601 1.082 2.646 4.818 10.521 4.818 10.521l.136.046 2.411-4.81-.482-1.067-1.658-3.264s-.318-.654-.428-.872c-.728-1.443-.712-1.518-1.447-1.617-.207-.023-.313-.05-.313-.149v-.468l.06-.045h4.292l.113.037v.451c0 .105-.076.15-.227.15l-.308.047c-.792.061-.661.381-.136 1.422l1.582 3.252 1.758-3.504c.293-.64.233-.801.111-.947-.07-.084-.305-.22-.812-.24l-.201-.021c-.052 0-.098-.015-.145-.051-.045-.031-.067-.076-.067-.129v-.427l.061-.045c1.247-.008 4.043 0 4.043 0l.059.045v.436c0 .121-.059.178-.193.178-.646.03-.782.095-1.023.439-.12.186-.375.589-.646 1.039l-2.301 4.273-.065.135 2.792 5.712.17.048 4.396-10.438c.154-.422.129-.722-.064-.895-.197-.172-.346-.273-.857-.295l-.42-.016c-.061 0-.105-.014-.152-.045-.043-.029-.072-.075-.072-.119v-.436l.059-.045h4.961l.041.045v.437c0 .119-.074.18-.209.18-.648.03-1.127.18-1.443.421-.314.255-.557.616-.736 1.067 0 0-4.043 9.258-5.426 12.339-.525 1.007-1.053.917-1.503-.031-.571-1.171-1.773-3.786-2.646-5.711l.053-.036z"
    />
  </svg>
{:else if name === 'dearrow'}
  <svg
    class={className}
    width={size}
    height={size}
    viewBox="0 0 16 16"
    fill="none"
    stroke="currentColor"
    stroke-width="1.45"
    stroke-linecap="round"
    stroke-linejoin="round"
    aria-hidden="true"
  >
    <path d="M3 13 6.2 9.8M9.8 6.2 13 3" />
    <path d="M8.75 3H13v4.25" />
    <path d="M2.75 2.75 13.25 13.25" />
  </svg>
{:else}
  {@const LucideIcon = LUCIDE_ICONS[name]}
  <LucideIcon class={className} size={size ?? 14} aria-hidden="true" />
{/if}
