import type { ApiClient } from '../../api/client.ts';
import { listExceptions } from '../../api/exceptions.ts';
import { listShipments } from '../../api/shipments.ts';
import { SHIPMENT_STATES, TERMINAL_SHIPMENT_STATES, type ExceptionRecord, type Shipment, type ShipmentState } from '../../api/types.ts';
import type { AnalyticsWindow, Bucket } from './analyticsRange.ts';
import { collectWindow, SCAN_PAGE_SIZE, type Collected, type Limiter } from './collect.ts';

/**
 * The analytics requests. All use existing list endpoints: counts ask for one row and read totalElements; scans page
 * through a newest-first list (see collectWindow). Every request goes through the page's shared limiter.
 */

const iso = (date: Date) => date.toISOString();

async function countShipments(client: ApiClient, limit: Limiter, query: { createdFrom: string; createdTo: string; state?: ShipmentState }, signal?: AbortSignal) {
  const page = await limit(() => listShipments(client, { ...query, page: 0, size: 1 }, signal));
  return page.totalElements;
}

/** Shipments created in each bucket (by when the backend first received them). */
export function fetchCreatedCounts(client: ApiClient, limit: Limiter, buckets: readonly Bucket[], signal?: AbortSignal): Promise<number[]> {
  return Promise.all(buckets.map((b) => countShipments(client, limit, { createdFrom: iso(b.start), createdTo: iso(b.end) }, signal)));
}

/** Of the shipments created in the window, how many are in each state now. */
export async function fetchCohort(client: ApiClient, limit: Limiter, window: AnalyticsWindow, signal?: AbortSignal): Promise<Record<ShipmentState, number>> {
  const counts = await Promise.all(SHIPMENT_STATES.map((state) =>
    countShipments(client, limit, { createdFrom: iso(window.start), createdTo: iso(window.end), state }, signal)));
  return Object.fromEntries(SHIPMENT_STATES.map((state, i) => [state, counts[i]!])) as Record<ShipmentState, number>;
}

/** Shipments delivered in the window: DELIVERED is terminal, so stateSince is the delivery time. */
export function fetchDeliveries(client: ApiClient, limit: Limiter, window: AnalyticsWindow, signal?: AbortSignal): Promise<Collected<Shipment>> {
  return collectWindow({
    fetchPage: (page) => limit(() => listShipments(client, { state: 'DELIVERED', sort: 'stateSince,desc', page, size: SCAN_PAGE_SIZE }, signal)),
    timeOf: (s) => (s.stateSince ? new Date(s.stateSince).getTime() : -Infinity),
    idOf: (s) => s.shipmentId,
    start: window.start,
    end: window.end,
    signal,
  });
}

/** Exception records opened in the window, whatever their status now (the list is always newest-opened first). */
export function fetchExceptionsOpened(client: ApiClient, limit: Limiter, window: AnalyticsWindow, signal?: AbortSignal): Promise<Collected<ExceptionRecord>> {
  return collectWindow({
    fetchPage: (page) => limit(() => listExceptions(client, { status: 'ALL', page, size: SCAN_PAGE_SIZE }, signal)),
    timeOf: (r) => new Date(r.openedAt).getTime(),
    idOf: (r) => r.id,
    start: window.start,
    end: window.end,
    signal,
  });
}

/** In-progress states that have a state-change time (PENDING has none). */
export const LONGEST_STATES: readonly ShipmentState[] = SHIPMENT_STATES.filter((s) => !TERMINAL_SHIPMENT_STATES.includes(s) && s !== 'PENDING');
export const LONGEST_COUNT = 10;

/**
 * The in-progress shipments that have been in their current state longest. The overall top 10 is always within the
 * union of each state's top 10, so this is exact with one request per state.
 */
export async function fetchLongestInState(client: ApiClient, limit: Limiter, signal?: AbortSignal): Promise<Shipment[]> {
  const pages = await Promise.all(LONGEST_STATES.map((state) =>
    limit(() => listShipments(client, { state, sort: 'stateSince,asc', page: 0, size: LONGEST_COUNT }, signal))));
  return pages
    .flatMap((p) => p.content)
    .filter((s) => s.stateSince)
    .sort((a, b) => new Date(a.stateSince!).getTime() - new Date(b.stateSince!).getTime() || a.shipmentRef.localeCompare(b.shipmentRef))
    .slice(0, LONGEST_COUNT);
}
