import { afterEach, describe, expect, it, vi } from 'vitest';
import { theme } from './theme.svelte';

interface MockEnv {
  attrs: Map<string, string>;
  cookies: string[];
  storage: Map<string, string>;
  getAttributeSpy: ReturnType<typeof vi.fn>;
  getItemSpy: ReturnType<typeof vi.fn>;
}

function installDomEnv(
  opts: {
    htmlAttr?: string | null;
    stored?: string | null;
    storageThrows?: boolean;
    prefersDark?: boolean;
    protocol?: 'http:' | 'https:';
  } = {},
): MockEnv {
  const attrs = new Map<string, string>();
  if (opts.htmlAttr !== undefined && opts.htmlAttr !== null) {
    attrs.set('data-theme', opts.htmlAttr);
  }
  const cookies: string[] = [];
  const storage = new Map<string, string>();
  if (opts.stored !== undefined && opts.stored !== null) {
    storage.set('roche_theme_v1', opts.stored);
  }

  const getAttributeSpy = vi.fn((name: string) => attrs.get(name) ?? null);
  const setAttributeSpy = vi.fn((name: string, val: string) => {
    attrs.set(name, val);
  });

  const doc = {
    documentElement: {
      getAttribute: getAttributeSpy,
      setAttribute: setAttributeSpy,
    },
    get cookie() {
      return cookies.join('; ');
    },
    set cookie(val: string) {
      cookies.push(val);
    },
  };

  const getItemSpy = vi.fn((key: string) => {
    if (opts.storageThrows) throw new Error('storage blocked');
    return storage.get(key) ?? null;
  });
  const setItemSpy = vi.fn((key: string, val: string) => {
    if (opts.storageThrows) throw new Error('storage blocked');
    storage.set(key, val);
  });

  vi.stubGlobal('document', doc);
  vi.stubGlobal('localStorage', { getItem: getItemSpy, setItem: setItemSpy });
  vi.stubGlobal('window', {
    location: { protocol: opts.protocol ?? 'http:' },
    matchMedia: vi.fn(() => ({ matches: Boolean(opts.prefersDark) })),
  });

  return { attrs, cookies, storage, getAttributeSpy, getItemSpy };
}

describe('ThemeStore', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  it('defaults to light when document is unavailable (SSR)', () => {
    vi.stubGlobal('document', undefined);
    theme.mode = 'dark';

    theme.init();
    expect(theme.mode).toBe('light');
  });

  it('prefers localStorage over data-theme, updates DOM attribute, and syncs cookie only when different', () => {
    const env = installDomEnv({ htmlAttr: 'light', stored: 'dark', protocol: 'https:' });

    theme.init();
    expect(theme.mode).toBe('dark');
    expect(env.attrs.get('data-theme')).toBe('dark');
    expect(env.cookies).toEqual([
      'roche_theme=dark; Path=/; Max-Age=31536000; SameSite=Lax; Secure',
    ]);
    // Single pass: each source is read once.
    expect(env.getAttributeSpy).toHaveBeenCalledTimes(1);
    expect(env.getItemSpy).toHaveBeenCalledTimes(1);

    // When data-theme already matches stored theme, do not rewrite the cookie.
    const matchingEnv = installDomEnv({ htmlAttr: 'dark', stored: 'dark' });
    theme.init();
    expect(theme.mode).toBe('dark');
    expect(matchingEnv.cookies).toEqual([]);
  });

  it('falls back to explicit data-theme when localStorage is absent or throws', () => {
    const env = installDomEnv({ htmlAttr: 'dark', stored: null, prefersDark: false });
    theme.init();
    expect(theme.mode).toBe('dark');
    expect(env.cookies).toEqual([]);

    const throwingEnv = installDomEnv({
      htmlAttr: 'light',
      storageThrows: true,
      prefersDark: true,
    });
    theme.init();
    expect(theme.mode).toBe('light');
    expect(throwingEnv.cookies).toEqual([]);
  });

  it('falls back to prefers-color-scheme when neither localStorage nor data-theme is valid', () => {
    const darkEnv = installDomEnv({ htmlAttr: 'invalid', stored: 'invalid', prefersDark: true });
    theme.init();
    expect(theme.mode).toBe('dark');
    expect(darkEnv.cookies).toEqual([]);

    const lightEnv = installDomEnv({ htmlAttr: null, stored: null, prefersDark: false });
    theme.init();
    expect(theme.mode).toBe('light');
    expect(lightEnv.cookies).toEqual([]);
  });

  it('toggle() flips mode and persists to DOM, cookie, and localStorage', () => {
    const env = installDomEnv({ htmlAttr: null, stored: null, prefersDark: false });
    theme.init();
    expect(theme.mode).toBe('light');

    theme.toggle();
    expect(theme.mode).toBe('dark');
    expect(env.attrs.get('data-theme')).toBe('dark');
    expect(env.storage.get('roche_theme_v1')).toBe('dark');
    expect(env.cookies).toEqual(['roche_theme=dark; Path=/; Max-Age=31536000; SameSite=Lax']);

    theme.toggle();
    expect(theme.mode).toBe('light');
    expect(env.attrs.get('data-theme')).toBe('light');
    expect(env.storage.get('roche_theme_v1')).toBe('light');
    expect(env.cookies).toHaveLength(2);
  });
});
