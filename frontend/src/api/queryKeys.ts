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
};
