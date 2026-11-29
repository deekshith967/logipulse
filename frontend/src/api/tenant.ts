import type { ApiClient } from './client.ts';
import type { Health, Tenant } from './types.ts';

/** GET /v1/tenant: the tenant the key belongs to. With `apiKey`, validates that key instead of the stored one. */
export function getTenant(client: ApiClient, options: { apiKey?: string; signal?: AbortSignal } = {}): Promise<Tenant> {
  return client.request<Tenant>('/v1/tenant', options);
}

/** GET /actuator/health: whether the backend is up. Needs no key. */
export function getHealth(client: ApiClient, options: { signal?: AbortSignal } = {}): Promise<Health> {
  return client.request<Health>('/actuator/health', { ...options, authenticated: false });
}
