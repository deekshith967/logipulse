import { QueryClientProvider, type QueryClient } from '@tanstack/react-query';
import { useState, type ReactNode } from 'react';
import { ApiKeyProvider } from '../auth/ApiKeyProvider.tsx';
import type { KeyStore } from '../auth/keyStore.ts';
import { createQueryClient } from './queryClient.ts';

interface AppProvidersProps {
  children: ReactNode;
  /** Injected in tests. */
  queryClient?: QueryClient;
  keyStore?: KeyStore;
}

export function AppProviders({ children, queryClient, keyStore }: AppProvidersProps) {
  const [client] = useState(() => queryClient ?? createQueryClient());
  return (
    <QueryClientProvider client={client}>
      <ApiKeyProvider keyStore={keyStore}>{children}</ApiKeyProvider>
    </QueryClientProvider>
  );
}
