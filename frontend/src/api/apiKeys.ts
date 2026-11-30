import { pathSegment, type ApiClient } from './client.ts';
import type { ApiKeySummary, CreatedApiKey } from './types.ts';

/** Same rule as the backend: 1-100 non-blank characters, after trimming. */
export const API_KEY_LABEL_MAX_LENGTH = 100;

/** GET /v1/api-keys: every key of the tenant, active and revoked, oldest first (no paging; never a secret). */
export function listApiKeys(client: ApiClient, signal?: AbortSignal): Promise<ApiKeySummary[]> {
  return client.request<ApiKeySummary[]>('/v1/api-keys', { signal });
}

/**
 * POST /v1/api-keys: issues a key. The response is the only place the plaintext key ever appears (the backend
 * stores a hash and sends it with Cache-Control: no-store); callers must show it once and keep it nowhere.
 */
export function createApiKey(client: ApiClient, label: string): Promise<CreatedApiKey> {
  return client.request<CreatedApiKey>('/v1/api-keys', { method: 'POST', body: { label: label.trim() } });
}

/**
 * DELETE /v1/api-keys/{id}: revokes (never deletes) a key; idempotent (204). The revoked key is rejected from the next
 * request on, including when it is the caller's own key. Another tenant's or an unknown id is a 404.
 */
export function revokeApiKey(client: ApiClient, id: string): Promise<void> {
  return client.request<void>(`/v1/api-keys/${pathSegment(id)}`, { method: 'DELETE' });
}
