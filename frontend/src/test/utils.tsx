import { QueryClient } from '@tanstack/react-query';
import { render } from '@testing-library/react';
import type { ReactElement } from 'react';
import { AppProviders } from '../app/AppProviders.tsx';
import { createKeyStore, type KeyStore } from '../auth/keyStore.ts';

/** A well-formed key that exists only in tests (the format of the backend's ApiKeyFormat). */
export const TEST_API_KEY = `lp_0123abcd_${'A'.repeat(43)}`;
export const TEST_API_KEY_PREFIX = 'lp_0123abcd';

/** Map-backed stand-in for sessionStorage, so tests can see exactly what was stored. */
export function memoryStorage(initial: Record<string, string> = {}) {
  const data = new Map(Object.entries(initial));
  return {
    data,
    getItem: (key: string) => data.get(key) ?? null,
    setItem: (key: string, value: string) => void data.set(key, value),
    removeItem: (key: string) => void data.delete(key),
  };
}

export function testQueryClient(): QueryClient {
  return new QueryClient({ defaultOptions: { queries: { retry: false, gcTime: Infinity }, mutations: { retry: false } } });
}

/** Renders inside the real providers with an isolated query client and key store. */
export function renderWithProviders(ui: ReactElement, options: { keyStore?: KeyStore } = {}) {
  const keyStore = options.keyStore ?? createKeyStore(memoryStorage());
  const queryClient = testQueryClient();
  const result = render(
    <AppProviders queryClient={queryClient} keyStore={keyStore}>
      {ui}
    </AppProviders>,
  );
  return { ...result, keyStore, queryClient };
}
