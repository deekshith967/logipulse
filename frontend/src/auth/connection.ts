import { createContext, useContext } from 'react';
import type { ApiClient } from '../api/client.ts';

/**
 * Why the app is not connected, when that is worth telling the user: the API rejected the stored key, or the user
 * revoked the key this browser was using.
 */
export type DisconnectReason = 'rejected' | 'revoked-own-key' | null;

/**
 * What components see of the connection. Deliberately no raw key: only the non-secret prefix. Requests go through
 * `client`, which reads the key from the key store itself.
 */
export interface ApiConnection {
  client: ApiClient;
  isConnected: boolean;
  /** e.g. "lp_3f2a9c01", or null when not connected. */
  keyPrefix: string | null;
  /** Set when the stored key was rejected by the API (revoked or unknown) and the app disconnected. */
  disconnectReason: DisconnectReason;
  /** Store a key that the API has already accepted, and start from an empty cache. */
  connect(apiKey: string): void;
  /** Forget the key and every cached response; `reason` is shown on the connection page. */
  disconnect(reason?: DisconnectReason): void;
}

export const ApiConnectionContext = createContext<ApiConnection | null>(null);

export function useApiConnection(): ApiConnection {
  const connection = useContext(ApiConnectionContext);
  if (!connection) {
    throw new Error('useApiConnection must be used inside <ApiKeyProvider>');
  }
  return connection;
}
