/**
 * Where the API key lives in the browser: in memory, mirrored to sessionStorage so a page reload keeps the
 * connection for this tab only. It is never written to localStorage, cookies or the URL.
 *
 * Any script running on the page can read sessionStorage, which is why the app loads no third-party code and
 * renders API data as text only. See frontend/README.md ("Security rules").
 */

export const API_KEY_STORAGE_KEY = 'logipulse.apiKey';

/** Same rule as the backend's ApiKeyFormat: "lp_" + 8 hex + "_" + 43 base64url characters (55 in total). */
export const API_KEY_PATTERN = /^lp_[0-9a-f]{8}_[A-Za-z0-9_-]{43}$/;

const PREFIX_LENGTH = 11; // "lp_" + 8 hex: the non-secret, displayable part

export function isWellFormedApiKey(value: string): boolean {
  return API_KEY_PATTERN.test(value);
}

/** The non-secret prefix shown in the UI (e.g. "lp_3f2a9c01"); the secret part is never displayed. */
export function apiKeyPrefix(key: string): string {
  return key.slice(0, PREFIX_LENGTH);
}

type KeyStorage = Pick<Storage, 'getItem' | 'setItem' | 'removeItem'>;

export interface KeyStore {
  get(): string | null;
  set(key: string): void;
  clear(): void;
  /** Notifies on every change; returns an unsubscribe function (shape required by useSyncExternalStore). */
  subscribe(listener: () => void): () => void;
}

function defaultStorage(): KeyStorage | null {
  try {
    return typeof window === 'undefined' ? null : window.sessionStorage;
  }
  catch {
    return null; // storage disabled (privacy mode, sandboxed frame): memory only
  }
}

export function createKeyStore(storage: KeyStorage | null = defaultStorage()): KeyStore {
  const listeners = new Set<() => void>();
  let current: string | null = null;
  try {
    const saved = storage?.getItem(API_KEY_STORAGE_KEY) ?? null;
    current = saved && isWellFormedApiKey(saved) ? saved : null;
  }
  catch {
    current = null;
  }

  function emit() {
    for (const listener of listeners) {
      listener();
    }
  }

  return {
    get: () => current,
    set(key) {
      current = key;
      try {
        storage?.setItem(API_KEY_STORAGE_KEY, key);
      }
      catch {
        // Quota or disabled storage: keep the key in memory for this page only.
      }
      emit();
    },
    clear() {
      current = null;
      try {
        storage?.removeItem(API_KEY_STORAGE_KEY);
      }
      catch {
        // Nothing to remove.
      }
      emit();
    },
    subscribe(listener) {
      listeners.add(listener);
      return () => listeners.delete(listener);
    },
  };
}
