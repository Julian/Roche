const THEME_STORAGE_KEY = 'roche_theme_v1';

export type ThemeMode = 'light' | 'dark';

function parseThemeMode(raw: string | null): ThemeMode | null {
  return raw === 'dark' || raw === 'light' ? raw : null;
}

function readStoredTheme(): ThemeMode | null {
  try {
    return parseThemeMode(localStorage.getItem(THEME_STORAGE_KEY));
  } catch {
    return null;
  }
}

function writeThemeCookie(mode: ThemeMode): void {
  if (typeof document === 'undefined') return;
  const secure =
    typeof window !== 'undefined' && window.location?.protocol === 'https:' ? '; Secure' : '';
  document.cookie = `roche_theme=${mode}; Path=/; Max-Age=31536000; SameSite=Lax${secure}`;
}

class ThemeStore {
  mode = $state<ThemeMode>('light');

  init(): void {
    if (typeof document === 'undefined') {
      this.mode = 'light';
      return;
    }

    const explicitAttr = parseThemeMode(document.documentElement.getAttribute('data-theme'));
    const stored = readStoredTheme();

    if (stored) {
      document.documentElement.setAttribute('data-theme', stored);
      this.mode = stored;
      if (explicitAttr !== stored) {
        writeThemeCookie(stored);
      }
      return;
    }

    if (explicitAttr) {
      this.mode = explicitAttr;
      return;
    }

    this.mode =
      typeof window !== 'undefined' && window.matchMedia?.('(prefers-color-scheme: dark)').matches
        ? 'dark'
        : 'light';
  }

  #set(next: ThemeMode): void {
    this.mode = next;
    if (typeof document !== 'undefined') {
      document.documentElement.setAttribute('data-theme', next);
      writeThemeCookie(next);
    }
    try {
      localStorage.setItem(THEME_STORAGE_KEY, next);
    } catch {
      // Ignore
    }
  }

  toggle(): void {
    this.#set(this.mode === 'dark' ? 'light' : 'dark');
  }
}

export const theme = new ThemeStore();
