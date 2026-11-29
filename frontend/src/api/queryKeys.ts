import type { ShipmentListQuery } from './types.ts';

/**
 * TanStack Query keys, in one place so invalidation stays consistent. Keys never contain the API key: changing the
 * key clears the whole cache instead.
 */
export const queryKeys = {
  health: ['health'] as const,
  tenant: ['tenant'] as const,
  shipments: {
    all: ['shipments'] as const,
    list: (query: ShipmentListQuery) => ['shipments', 'list', query] as const,
  },
};
