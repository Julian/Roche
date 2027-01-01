import { render } from 'svelte/server';
import { afterEach, describe, expect, it } from 'vitest';
import type { Item } from '../lib/api/types';
import { audioQueue } from '../lib/stores/audioQueue.svelte';
import { feedPrefs } from '../lib/stores/feedPrefs.svelte';
import { player } from '../lib/stores/player.svelte';
import type { AudioTrack } from '../lib/stores/player/storage';
import AudioPlayerBar from './AudioPlayerBar.svelte';
import AudioQueueList from './AudioQueueList.svelte';
import PlaybackSettingsPopover from './PlaybackSettingsPopover.svelte';

function makeTrack(overrides: Partial<AudioTrack> = {}): AudioTrack {
  return {
    itemId: 'track-1',
    feedId: 'feed-1',
    mediaCategory: 'music',
    title: 'Blue in Green',
    titleHtml: null,
    feed: 'Kind of Blue',
    src: '/api/v1/items/track-1/audio',
    audioUrl: 'https://cdn.example.com/blue-in-green.mp3',
    artworkUrl: null,
    artworkFallbackUrl: null,
    currentTime: 42,
    duration: 337,
    rate: 1,
    ...overrides,
  };
}

function makeQueuedItem(id: string): Item {
  return {
    id,
    entry_kind: 'song',
    feed_id: 'feed-1',
    feed_url: 'https://example.com/feed.xml',
    feed_title: 'Kind of Blue',
    feed_thumbnail_url: null,
    feed_show_in_inbox: true,
    title: 'So What',
    url: `https://example.com/${id}`,
    author: 'Miles Davis',
    published_at: '2026-01-01T00:00:00Z',
    created_at: '2026-01-01T00:00:00Z',
    summary: null,
    content_html: null,
    thumbnail_url: null,
    audio_url: `https://cdn.example.com/${id}.mp3`,
    video_url: null,
    content_type: 'audio',
    status: 'unread',
    inbox_state: 'unread',
    in_want_to_read: false,
    is_favorite: false,
    is_finished: false,
    read_at: null,
    read_progress: 0,
    interaction_updated_at: null,
    thumbnail_media_id: null,
    duration: 562,
    tag_names: [],
    discussions: [],
    linked_count: 0,
    has_linked_audio: false,
    has_linked_video: false,
    is_rebroadcast: false,
    is_updated_rebroadcast: false,
    rebroadcast_edition_count: 0,
  };
}

describe('AudioPlayerBar & PlaybackSettingsPopover music adaptation', () => {
  afterEach(() => {
    player.track = null;
    player.isPlaying = false;
    player.rate = 1;
    player.globalRate = 1;
    audioQueue.items = [];
    feedPrefs.byId = {};
  });

  it('renders music-native transport and session speed copy for songs', () => {
    player.track = makeTrack();
    player.rate = 1;
    audioQueue.items = [makeQueuedItem('track-2')];
    feedPrefs.byId = {
      'feed-1': {
        custom_playback_speed: 1.5,
        skip_intro_secs: 30,
        skip_ending_secs: 15,
        volume_boost: 'heavy_boost',
      },
    };

    const bar = render(AudioPlayerBar);
    expect(bar.body).toContain('title="Restart track"');
    expect(bar.body).toContain('aria-label="Restart track"');
    expect(bar.body).toContain('Restart');
    expect(bar.body).not.toContain('-15s');
    expect(bar.body).not.toContain('+30s');
    expect(bar.body).toContain('title="Play next queued track"');
    expect(bar.body).toContain('aria-label="Play next queued track"');
    expect(bar.body).toContain('title="Playback settings · 1x · session speed"');
    expect(bar.body).toContain('aria-label="Playback speed settings"');
    expect(bar.body).not.toContain('override-dot');
    expect(bar.body).not.toContain('has-overrides');

    const popover = render(PlaybackSettingsPopover, { props: { onClose: () => {} } });
    expect(popover.body).toContain('Session speed');
    expect(popover.body).toContain('Open track details →');
    expect(popover.body).not.toContain('Open episode notes →');
    expect(popover.body).not.toContain('Intro &amp; Outro Trim');

    // Empty queue updates Next button labels to music-specific empty state and neutral queue copy
    audioQueue.items = [];
    const emptyQueueBar = render(AudioPlayerBar);
    expect(emptyQueueBar.body).toContain('title="No next track in Up Next"');
    expect(emptyQueueBar.body).toContain('aria-label="No next track in Up Next"');

    const emptyQueueList = render(AudioQueueList, { props: { compact: true } });
    expect(emptyQueueList.body).toContain('track or episode’s ⋯ menu.');
  });

  it('preserves podcast -15s/+30s transport, override hints, and episode labels for spoken word', () => {
    player.track = makeTrack({
      itemId: 'ep-1',
      mediaCategory: 'spoken_word',
      title: 'Async Rust Deep Dive',
      feed: 'Oxide and Friends',
    });
    player.rate = 1.5;
    audioQueue.items = [makeQueuedItem('ep-2')];
    feedPrefs.byId = {
      'feed-1': {
        custom_playback_speed: 1.5,
        skip_intro_secs: 30,
        skip_ending_secs: 15,
        volume_boost: null,
      },
    };

    const bar = render(AudioPlayerBar);
    expect(bar.body).toContain('title="Back 15 seconds"');
    expect(bar.body).toContain('-15s');
    expect(bar.body).toContain('title="Forward 30 seconds"');
    expect(bar.body).toContain('+30s');
    expect(bar.body).not.toContain('Restart track');
    expect(bar.body).toContain('title="Play next queued episode"');
    expect(bar.body).toContain('aria-label="Play next queued episode"');
    expect(bar.body).toContain('title="Playback settings · 1.5x · podcast speed · skip 30s/15s"');
    expect(bar.body).toContain('aria-label="Playback speed and trim settings"');
    expect(bar.body).toContain('override-dot');
    expect(bar.body).toContain('has-overrides');

    const popover = render(PlaybackSettingsPopover, { props: { onClose: () => {} } });
    expect(popover.body).toContain('Podcast override');
    expect(popover.body).toContain('Open episode notes →');
    expect(popover.body).toContain('Intro &amp; Outro Trim');
  });
});
