import type { ApiClient } from './client.ts';
import type { ExceptionListQuery, ExceptionPage } from './types.ts';

/** GET /v1/exceptions: one page of exception records (always newest first). */
export function listExceptions(client: ApiClient, query: ExceptionListQuery, signal?: AbortSignal): Promise<ExceptionPage> {
  return client.request<ExceptionPage>('/v1/exceptions', {
    signal,
    query: { status: query.status, type: query.type, shipmentRef: query.shipmentRef, page: query.page, size: query.size },
  });
}
