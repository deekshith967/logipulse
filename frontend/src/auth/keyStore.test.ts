import { describe, expect, it, vi } from 'vitest';
import { memoryStorage, TEST_API_KEY } from '../test/utils.tsx';
import { API_KEY_STORAGE_KEY, apiKeyPrefix, createKeyStore, isWellFormedApiKey } from './keyStore.ts';

describe('API key format', () => {
  it('accepts exactly the backend format', () => {
    expect(isWellFormedApiKey(TEST_API_KEY)).toBe(true);
    expect(isWellFormedApiKey(`lp_0123ABCD_${'A'.repeat(43)}`)).toBe(false); // hex must be lower case
    expect(isWellFormedApiKey(`lp_0123abcd_${'A'.repeat(42)}`)).toBe(false);
    expect(isWellFormedApiKey(` ${TEST_API_KEY}`)).toBe(false);
    expect(isWellFormedApiKey('')).toBe(false);
  });

  it('exposes only the non-secret prefix', () => {
    expect(apiKeyPrefix(TEST_API_KEY)).toBe('lp_0123abcd');
  });
});

describe('createKeyStore', () => {
  it('keeps the key in memory and the given (session) storage, and clears both', () => {
    const storage = memoryStorage();
    const store = createKeyStore(storage);
    store.set(TEST_API_KEY);
    expect(store.get()).toBe(TEST_API_KEY);
    expect(storage.data.get(API_KEY_STORAGE_KEY)).toBe(TEST_API_KEY);
    store.clear();
    expect(store.get()).toBeNull();
    expect(storage.data.has(API_KEY_STORAGE_KEY)).toBe(false);
  });

  it('defaults to sessionStorage and never writes localStorage', () => {
    const store = createKeyStore();
    store.set(TEST_API_KEY);
    expect(window.sessionStorage.getItem(API_KEY_STORAGE_KEY)).toBe(TEST_API_KEY);
    expect(window.localStorage.length).toBe(0);
  });

  it('restores a stored key after a reload, but ignores a malformed one', () => {
    expect(createKeyStore(memoryStorage({ [API_KEY_STORAGE_KEY]: TEST_API_KEY })).get()).toBe(TEST_API_KEY);
    expect(createKeyStore(memoryStorage({ [API_KEY_STORAGE_KEY]: 'not-a-key' })).get()).toBeNull();
  });

  it('falls back to memory only when storage throws', () => {
    const broken = {
      getItem: () => { throw new Error('denied'); },
      setItem: () => { throw new Error('denied'); },
      removeItem: () => { throw new Error('denied'); },
    };
    const store = createKeyStore(broken);
    store.set(TEST_API_KEY);
    expect(store.get()).toBe(TEST_API_KEY);
    store.clear();
    expect(store.get()).toBeNull();
  });

  it('notifies subscribers on change until they unsubscribe', () => {
    const store = createKeyStore(memoryStorage());
    const listener = vi.fn();
    const unsubscribe = store.subscribe(listener);
    store.set(TEST_API_KEY);
    store.clear();
    unsubscribe();
    store.set(TEST_API_KEY);
    expect(listener).toHaveBeenCalledTimes(2);
  });
});
