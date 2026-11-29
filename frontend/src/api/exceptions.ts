import { pathSegment, type ApiClient } from './client.ts';
import type { ExceptionListQuery, ExceptionPage, ExceptionRecord } from './types.ts';

/** GET /v1/exceptions: one page of exception records (always newest first). */
export function listExceptions(client: ApiClient, query: ExceptionListQuery, signal?: AbortSignal): Promise<ExceptionPage> {
  return client.request<ExceptionPage>('/v1/exceptions', {
    signal,
    query: { status: query.status, type: query.type, shipmentRef: query.shipmentRef, page: query.page, size: query.size },
  });
}

/** GET /v1/exceptions/{id} */
export function getException(client: ApiClient, id: string, signal?: AbortSignal): Promise<ExceptionRecord> {
  return client.request<ExceptionRecord>(`/v1/exceptions/${pathSegment(id)}`, { signal });
}

/**
 * POST /v1/exceptions/{id}/acknowledge (no body). Acknowledging again is a no-op (200); a resolved record is a
 * conflict (409). The acting API key is recorded by the backend.
 */
export function acknowledgeException(client: ApiClient, id: string): Promise<ExceptionRecord> {
  return client.request<ExceptionRecord>(`/v1/exceptions/${pathSegment(id)}/acknowledge`, { method: 'POST' });
}

/** Same limit as the backend: 1-1000 non-blank characters (after trimming). */
export const RESOLUTION_NOTE_MAX_LENGTH = 1000;

/** POST /v1/exceptions/{id}/resolve. Resolving again is a conflict (409); an empty or too long note is a 400. */
export function resolveException(client: ApiClient, id: string, resolutionNote: string): Promise<ExceptionRecord> {
  return client.request<ExceptionRecord>(`/v1/exceptions/${pathSegment(id)}/resolve`, { method: 'POST', body: { resolutionNote } });
}
