import { pathSegment, type ApiClient } from './client.ts';
import { ApiError } from './errors.ts';
import type { HistoricalState, IsoInstant, Shipment, ShipmentListQuery, ShipmentPage, ShipmentSummary, ShipmentTimeline } from './types.ts';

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

/**
 * Refs the per-shipment routes cannot address: an encoded '/' (%2F) is rejected by the server, and the literal ref
 * "summary" is taken by GET /v1/shipments/summary. Such shipments are still reachable through the list filter.
 */
export function refNeedsListLookup(shipmentRef: string): boolean {
  return shipmentRef.includes('/') || shipmentRef === 'summary';
}

/** The per-shipment routes (timeline, time travel) cannot address refs that contain '/'. */
export function refSupportsSubresources(shipmentRef: string): boolean {
  return !shipmentRef.includes('/');
}

function shipmentNotFound(): ApiError {
  return new ApiError('http', 404, 'Not Found', 'Shipment not found.');
}

/** GET /v1/shipments/{ref}, or the exact-ref list filter for refs that route cannot address. */
export async function getShipment(client: ApiClient, shipmentRef: string, signal?: AbortSignal): Promise<Shipment> {
  if (refNeedsListLookup(shipmentRef)) {
    const page = await listShipments(client, { shipmentRef, page: 0, size: 1 }, signal);
    const match = page.content[0];
    if (!match) {
      throw shipmentNotFound();
    }
    return match;
  }
  return client.request<Shipment>(`/v1/shipments/${pathSegment(shipmentRef)}`, { signal });
}

/** GET /v1/shipments/{ref}/timeline: every stored event, in the state machine's processing order. */
export function getShipmentTimeline(client: ApiClient, shipmentRef: string, signal?: AbortSignal): Promise<ShipmentTimeline> {
  return client.request<ShipmentTimeline>(`/v1/shipments/${pathSegment(shipmentRef)}/timeline`, { signal });
}

/** GET /v1/shipments/{ref}/state?asOf=: the shipment as derived from the events that occurred by `asOf`. */
export function getHistoricalState(client: ApiClient, shipmentRef: string, asOf: IsoInstant, signal?: AbortSignal): Promise<HistoricalState> {
  return client.request<HistoricalState>(`/v1/shipments/${pathSegment(shipmentRef)}/state`, { signal, query: { asOf } });
}

/** GET /v1/shipments/summary: counts per state (every state present, 0 if none) and two tenant-wide totals. */
export function getShipmentSummary(client: ApiClient, signal?: AbortSignal): Promise<ShipmentSummary> {
  return client.request<ShipmentSummary>('/v1/shipments/summary', { signal });
}
