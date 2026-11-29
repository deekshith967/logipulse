import { QueryClient } from '@tanstack/react-query';
import { render } from '@testing-library/react';
import type { ReactElement } from 'react';
import { createMemoryRouter, RouterProvider } from 'react-router';
import { AppProviders } from '../app/AppProviders.tsx';
import { appRoutes } from '../app/routes.tsx';
import { API_KEY_STORAGE_KEY, createKeyStore, type KeyStore } from '../auth/keyStore.ts';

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

/** A key store that starts connected with TEST_API_KEY (as after a page reload in a connected tab). */
export function connectedKeyStore(): KeyStore {
  return createKeyStore(memoryStorage({ [API_KEY_STORAGE_KEY]: TEST_API_KEY }));
}

/** Renders the real application routes at `path`, with an in-memory router and isolated providers. */
export function renderApp(path: string, options: { keyStore?: KeyStore } = {}) {
  const keyStore = options.keyStore ?? createKeyStore(memoryStorage());
  const queryClient = testQueryClient();
  const router = createMemoryRouter(appRoutes, { initialEntries: [path] });
  const result = render(
    <AppProviders queryClient={queryClient} keyStore={keyStore}>
      <RouterProvider router={router} />
    </AppProviders>,
  );
  return { ...result, keyStore, queryClient, router };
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
