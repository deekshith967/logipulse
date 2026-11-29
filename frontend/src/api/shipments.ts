import type { ApiClient } from './client.ts';
import type { ShipmentListQuery, ShipmentPage } from './types.ts';

/** GET /v1/shipments: one page of the tenant's shipments under the given filters and sort. */
export function listShipments(client: ApiClient, query: ShipmentListQuery, signal?: AbortSignal): Promise<ShipmentPage> {
  return client.request<ShipmentPage>('/v1/shipments', {
    signal,
    query: {
      state: query.state,
      shipmentRef: query.shipmentRef,
      createdFrom: query.createdFrom,
      createdTo: query.createdTo,
      updatedFrom: query.updatedFrom,
      updatedTo: query.updatedTo,
      sort: query.sort,
      page: query.page,
      size: query.size,
    },
  });
}
