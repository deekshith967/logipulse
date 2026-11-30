import type { ExceptionListQuery, ShipmentListQuery } from './types.ts';

/**
 * TanStack Query keys, in one place so invalidation stays consistent. Keys never contain the API key: changing the
 * key clears the whole cache instead.
 */
export const queryKeys = {
  health: ['health'] as const,
  tenant: ['tenant'] as const,
  shipments: {
    all: ['shipments'] as const,
    summary: ['shipments', 'summary'] as const,
    list: (query: ShipmentListQuery) => ['shipments', 'list', query] as const,
    detail: (shipmentRef: string) => ['shipments', 'detail', shipmentRef] as const,
    timeline: (shipmentRef: string) => ['shipments', 'detail', shipmentRef, 'timeline'] as const,
    state: (shipmentRef: string, asOf: string) => ['shipments', 'detail', shipmentRef, 'state', asOf] as const,
  },
  exceptions: {
    all: ['exceptions'] as const,
    list: (query: ExceptionListQuery) => ['exceptions', 'list', query] as const,
    detail: (id: string) => ['exceptions', 'detail', id] as const,
  },
  /** The tenant's API keys (summaries only: the list never contains a secret). */
  apiKeys: ['apiKeys'] as const,
  /** Analytics sections, keyed by their window (ISO start and end) so another range or day is another entry. */
  analytics: {
    all: ['analytics'] as const,
    created: (start: string, end: string, range: string) => ['analytics', 'created', start, end, range] as const,
    cohort: (start: string, end: string) => ['analytics', 'cohort', start, end] as const,
    deliveries: (start: string, end: string) => ['analytics', 'deliveries', start, end] as const,
    exceptions: (start: string, end: string) => ['analytics', 'exceptions', start, end] as const,
    longest: ['analytics', 'longest'] as const,
  },
};
