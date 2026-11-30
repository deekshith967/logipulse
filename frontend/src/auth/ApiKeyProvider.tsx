import { useQueryClient } from '@tanstack/react-query';
import { useCallback, useMemo, useState, useSyncExternalStore, type ReactNode } from 'react';
import { createApiClient } from '../api/client.ts';
import { ApiConnectionContext, type ApiConnection, type DisconnectReason } from './connection.ts';
import { apiKeyPrefix, createKeyStore, type KeyStore } from './keyStore.ts';

interface ApiKeyProviderProps {
  children: ReactNode;
  /** Injected in tests; the app uses a sessionStorage-backed store. */
  keyStore?: KeyStore;
  /** Defaults to VITE_API_BASE_URL ('' = same origin). */
  baseUrl?: string;
}

/**
 * Owns the API key and the API client. Must be rendered inside a QueryClientProvider: connecting, disconnecting and
 * a rejected key all clear the query cache, so data of one key (tenant) never shows under another.
 */
export function ApiKeyProvider({ children, keyStore, baseUrl = import.meta.env.VITE_API_BASE_URL ?? '' }: ApiKeyProviderProps) {
  const queryClient = useQueryClient();
  const [store] = useState<KeyStore>(() => keyStore ?? createKeyStore());
  const [disconnectReason, setDisconnectReason] = useState<DisconnectReason>(null);
  const apiKey = useSyncExternalStore(store.subscribe, store.get, store.get);

  const client = useMemo(
    () => createApiClient({
      baseUrl,
      getApiKey: store.get,
      onUnauthorized: () => {
        store.clear();
        queryClient.clear();
        setDisconnectReason('rejected');
      },
    }),
    [baseUrl, store, queryClient],
  );

  const connect = useCallback((key: string) => {
    queryClient.clear();
    store.set(key);
    setDisconnectReason(null);
  }, [queryClient, store]);

  const disconnect = useCallback((reason: DisconnectReason = null) => {
    store.clear();
    queryClient.clear();
    setDisconnectReason(reason);
  }, [queryClient, store]);

  const value = useMemo<ApiConnection>(() => ({
    client,
    isConnected: apiKey !== null,
    keyPrefix: apiKey === null ? null : apiKeyPrefix(apiKey),
    disconnectReason,
    connect,
    disconnect,
  }), [client, apiKey, disconnectReason, connect, disconnect]);

  return <ApiConnectionContext value={value}>{children}</ApiConnectionContext>;
}
