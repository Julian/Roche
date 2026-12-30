import { describe, expect, it } from 'vitest';
import { createDefaultPodcastSettingsDraft } from './podcastSettings';
import {
  buildCreateFeedRequest,
  resolveAutoSubscribeType,
  type SubscribeFormState,
} from './feedSubscribe';

function makeForm(overrides: Partial<SubscribeFormState> = {}): SubscribeFormState {
  return {
    url: 'https://feeds.simplecast.com/example',
    selectedType: 'auto',
    typeTouched: false,
    title: '',
    includeShorts: false,
    fetchFullContent: false,
    showInInbox: true,
    podcast: createDefaultPodcastSettingsDraft(),
    ...overrides,
  };
}

describe('feedSubscribe', () => {
  it('auto-switches untouched dropdown to youtube for channel handles and back to auto when cleared', () => {
    expect(resolveAutoSubscribeType('@3Blue1Brown', 'auto', false)).toBe('youtube');
    expect(resolveAutoSubscribeType('', 'youtube', false)).toBe('auto');
    expect(
      resolveAutoSubscribeType(
        'https://subscribeonandroid.com/example.com/feed/podcast/',
        'youtube',
        false,
      ),
    ).toBe('auto');
    expect(resolveAutoSubscribeType('https://podcast.example/rss.xml', 'auto', false)).toBe('auto');
    // Respects explicit user override
    expect(resolveAutoSubscribeType('@3Blue1Brown', 'rss', true)).toBe('rss');
    expect(resolveAutoSubscribeType('https://blog.example/rss.xml', 'youtube', true)).toBe(
      'youtube',
    );
  });

  it('omits feed_type when untouched so the server can auto-detect podcasts', () => {
    const payload = buildCreateFeedRequest(makeForm({ fetchFullContent: true }));
    expect('feed_type' in payload).toBe(false);
    expect(payload.feed_type).toBeUndefined();
    expect(payload.fetch_full_content).toBeUndefined();
    expect(payload).toEqual({
      url: 'https://feeds.simplecast.com/example',
      title: null,
      show_in_inbox: true,
    });
  });

  it('omits feed_type for untouched YouTube handles while still forwarding include_shorts', () => {
    const payload = buildCreateFeedRequest(
      makeForm({
        url: '@3Blue1Brown',
        selectedType: 'youtube',
        typeTouched: false,
        includeShorts: true,
      }),
    );
    expect('feed_type' in payload).toBe(false);
    expect(payload.include_shorts).toBe(true);
  });

  it('includes explicit feed_type and type-specific settings when user explicitly chooses a type', () => {
    const rssPayload = buildCreateFeedRequest(
      makeForm({
        url: 'https://blog.example/rss.xml',
        selectedType: 'rss',
        typeTouched: true,
        title: '  My Blog  ',
        fetchFullContent: true,
        showInInbox: false,
      }),
    );
    expect(rssPayload).toEqual({
      url: 'https://blog.example/rss.xml',
      feed_type: 'rss',
      title: 'My Blog',
      show_in_inbox: false,
      fetch_full_content: true,
    });

    const podcastDraft = createDefaultPodcastSettingsDraft();
    podcastDraft.skip_intro_secs = '30';
    const podcastPayload = buildCreateFeedRequest(
      makeForm({
        selectedType: 'podcast',
        typeTouched: true,
        podcast: podcastDraft,
      }),
    );
    expect(podcastPayload.feed_type).toBe('podcast');
    expect(podcastPayload.skip_intro_secs).toBe(30);
    expect(podcastPayload.fetch_full_content).toBeUndefined();
  });
});
