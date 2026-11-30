import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse, type JsonBodyType } from 'msw';
import { describe, expect, it } from 'vitest';
import type { ExceptionRecord, Shipment, ShipmentState } from '../../api/types.ts';
import { SHIPMENT_STATES } from '../../api/types.ts';
import { apiUrl, server } from '../../test/server.ts';
import { connectedKeyStore, renderApp } from '../../test/utils.tsx';
import { LONGEST_STATES } from './analyticsData.ts';
import { buildWindow, type RangeKey } from './analyticsRange.ts';
// Imported up front (not only through the lazy route) so the chart library is transformed before the tests run.
import './AnalyticsPage.tsx';

const HOUR = 3_600_000;
const DAY = 24 * HOUR;
const isoAt = (ms: number) => new Date(ms).toISOString();

function shipment(ref: string, over: Partial<Shipment>): Shipment {
  return {
    shipmentId: `id-${ref}`, shipmentRef: ref, state: 'DELIVERED', stateSince: null, expectedDeliveryAt: null, firstOccurredAt: null,
    lastOccurredAt: null, eventCount: 3, ignoredEventCount: 0, createdAt: '2026-11-01T00:00:00Z', updatedAt: '2026-11-01T00:00:00Z', ...over,
  };
}

function record(id: string, type: ExceptionRecord['type'], openedAt: string, over: Partial<ExceptionRecord> = {}): ExceptionRecord {
  return {
    id, shipmentId: 's', shipmentRef: `SHP-${id}`, type, detectionKey: `k-${id}`, status: 'OPEN', details: {} as never, openedAt,
    acknowledgedAt: null, acknowledgedBy: null, resolvedAt: null, resolvedBy: null, resolutionNote: null, conditionClearedAt: null, ...over,
  } as ExceptionRecord;
}

interface Fixture {
  created?: number[];
  cohort?: Partial<Record<ShipmentState, number>>;
  /** Newest first by stateSince, like the API. */
  delivered?: Shipment[];
  /** Newest first by openedAt, like the API. */
  exceptions?: ExceptionRecord[];
  longest?: Partial<Record<ShipmentState, Shipment[]>>;
  ignored?: number;
}

type Kind = 'created' | 'cohort' | 'deliveries' | 'exceptions' | 'longest' | 'summary';

/**
 * The backend as the analytics page uses it, answering from a fixture. Every request is logged with its kind and
 * parameters; `failing` makes a kind answer 503; `holdAll` parks every request until released (to observe how many
 * run at once).
 */
function analyticsApi(range: RangeKey, fixture: Fixture) {
  const period = buildWindow(range);
  const calls: { kind: Kind; params: URLSearchParams }[] = [];
  const failing = new Set<Kind>();
  const parked: (() => void)[] = [];
  const state = { holdAll: false, active: 0, peak: 0 };
  const page = <T,>(items: T[], params: URLSearchParams) => {
    const size = Number(params.get('size'));
    const index = Number(params.get('page'));
    return { content: items.slice(index * size, (index + 1) * size), page: index, size, totalElements: items.length, totalPages: Math.ceil(items.length / size) };
  };
  async function answer(kind: Kind, params: URLSearchParams, body: () => JsonBodyType) {
    calls.push({ kind, params });
    state.active++;
    state.peak = Math.max(state.peak, state.active);
    try {
      if (state.holdAll) {
        await new Promise<void>((resolve) => parked.push(resolve));
      }
      if (failing.has(kind)) {
        return HttpResponse.json({ title: 'Service Unavailable', status: 503, detail: `${kind} temporarily unavailable.` }, { status: 503, headers: { 'Content-Type': 'application/problem+json' } });
      }
      return HttpResponse.json(body());
    } finally {
      state.active--;
    }
  }
  server.use(
    http.get(apiUrl('/v1/tenant'), () => HttpResponse.json({ id: 't', name: 'Acme', createdAt: '2026-01-01T00:00:00Z' })),
    http.get(apiUrl('/v1/shipments/summary'), ({ request }) => answer('summary', new URL(request.url).searchParams, () => ({
      totalShipments: 100, byState: Object.fromEntries(SHIPMENT_STATES.map((s) => [s, 0])), withExpectedDelivery: 0, withIgnoredEvents: fixture.ignored ?? 0,
    }))),
    http.get(apiUrl('/v1/shipments'), ({ request }) => {
      const params = new URL(request.url).searchParams;
      const stateParam = params.get('state') as ShipmentState | null;
      if (params.has('createdFrom') && stateParam) {
        return answer('cohort', params, () => ({ ...page([], params), totalElements: fixture.cohort?.[stateParam] ?? 0 }));
      }
      if (params.has('createdFrom')) {
        const index = period.buckets.findIndex((b) => b.start.toISOString() === params.get('createdFrom'));
        return answer('created', params, () => ({ ...page([], params), totalElements: fixture.created?.[index] ?? 0 }));
      }
      if (stateParam === 'DELIVERED' && params.get('sort') === 'stateSince,desc') {
        return answer('deliveries', params, () => page(fixture.delivered ?? [], params));
      }
      return answer('longest', params, () => page(fixture.longest?.[stateParam!] ?? [], params));
    }),
    http.get(apiUrl('/v1/exceptions'), ({ request }) => answer('exceptions', new URL(request.url).searchParams, () => page(fixture.exceptions ?? [], new URL(request.url).searchParams))),
  );
  return {
    period, calls, failing, state,
    of: (kind: Kind) => calls.filter((c) => c.kind === kind),
    releaseAll() { parked.splice(0).forEach((resolve) => resolve()); },
    parkedCount: () => parked.length,
  };
}

/** A realistic week: deliveries on and after their ETA, three exceptions, a few long-waiting shipments. */
function weekFixture(range: RangeKey = '7d'): Fixture {
  const { buckets, start } = buildWindow(range);
  const at = (day: number, hour = 12) => buckets[day]!.start.getTime() + hour * HOUR;
  const now = Date.now();
  return {
    created: [3, 0, 5, 1, 0, 2, 4],
    cohort: { IN_TRANSIT: 6, DELIVERED: 7, EXCEPTION: 2 },
    delivered: [
      shipment('D-3', { stateSince: isoAt(at(3, 18)), firstOccurredAt: isoAt(at(3, 12)) }), // no ETA; 6 h to delivery
      shipment('D-2', { stateSince: isoAt(at(3)), firstOccurredAt: isoAt(at(3) - 72 * HOUR), expectedDeliveryAt: isoAt(at(3) - 2 * HOUR) }), // 2 h late
      shipment('D-1', { stateSince: isoAt(at(0)), firstOccurredAt: isoAt(at(0) - 24 * HOUR), expectedDeliveryAt: isoAt(at(0)) }), // on the ETA
      shipment('D-old', { stateSince: isoAt(start.getTime() - HOUR), firstOccurredAt: isoAt(start.getTime() - DAY) }), // before the window
    ],
    exceptions: [
      record('3', 'STALLED', isoAt(at(5, 9)), { status: 'ACKNOWLEDGED', acknowledgedAt: isoAt(at(5, 11)) }),
      record('2', 'LATE', isoAt(at(1, 9)), { status: 'RESOLVED', resolvedAt: isoAt(at(1, 12)) }),
      record('1', 'STALLED', isoAt(at(1, 9)), { status: 'RESOLVED', acknowledgedAt: isoAt(at(1, 10)), resolvedAt: isoAt(at(1, 14)) }),
      record('0', 'ANOMALY', isoAt(start.getTime() - HOUR)), // before the window
    ],
    longest: {
      IN_TRANSIT: [shipment('T-5d', { state: 'IN_TRANSIT', stateSince: isoAt(now - 5 * DAY) })],
      EXCEPTION: [shipment('X-9d', { state: 'EXCEPTION', stateSince: isoAt(now - 9 * DAY) })],
      OUT_FOR_DELIVERY: [shipment('O-1d', { state: 'OUT_FOR_DELIVERY', stateSince: isoAt(now - DAY) })],
    },
    ignored: 4,
  };
}

const figures = () => within(screen.getByRole('region', { name: 'Key figures' }));
const tileOf = (label: string) => figures().getByText(label).closest<HTMLElement>('.rounded-xl')!;
const card = (title: string) => screen.getByRole('heading', { level: 2, name: title }).closest<HTMLElement>('section')!;

async function loaded(api: ReturnType<typeof analyticsApi>, queryClient: { isFetching: () => number }) {
  await screen.findByRole('heading', { level: 1, name: 'Analytics' }, { timeout: 5000 });
  await waitFor(() => expect(api.calls.length).toBeGreaterThan(0));
  await waitFor(() => expect(queryClient.isFetching()).toBe(0));
}

describe('AnalyticsPage', () => {
  it('shows exact figures for the week, each from the documented requests', async () => {
    const api = analyticsApi('7d', weekFixture());
    const user = userEvent.setup();
    const { queryClient } = renderApp('/analytics?range=7d', { keyStore: connectedKeyStore() });
    await loaded(api, queryClient);

    expect(tileOf('Shipments created')).toHaveTextContent('15');
    expect(tileOf('Delivered')).toHaveTextContent('3');
    expect(tileOf('Delivered on time')).toHaveTextContent('50%');
    expect(tileOf('Delivered on time')).toHaveTextContent('1 of 2 with an ETA');
    expect(tileOf('Median time to delivery')).toHaveTextContent('24 h');
    expect(tileOf('Median time to delivery')).toHaveTextContent('From the first tracking event');
    expect(tileOf('Exceptions opened')).toHaveTextContent('3');
    expect(tileOf('Shipments with ignored events')).toHaveTextContent('4');
    expect(tileOf('Shipments with ignored events')).toHaveTextContent('Of 100 in total (all time)');

    // Created: one count per day, contiguous half-open ranges, one row each.
    const created = api.of('created');
    expect(created).toHaveLength(7);
    created.forEach(({ params }, i) => {
      expect(params.get('createdFrom')).toBe(api.period.buckets[i]!.start.toISOString());
      expect(params.get('createdTo')).toBe(api.period.buckets[i]!.end.toISOString());
      expect([params.get('page'), params.get('size')]).toEqual(['0', '1']);
    });
    // Cohort: one count per state over the whole window.
    expect(api.of('cohort').map((c) => c.params.get('state')).sort()).toEqual([...SHIPMENT_STATES].sort());
    expect(api.of('cohort').every((c) => c.params.get('createdFrom') === api.period.start.toISOString() && c.params.get('createdTo') === api.period.end.toISOString())).toBe(true);
    // Scans stop at the first record older than the window: one page each.
    expect(api.of('deliveries').map((c) => c.params.toString())).toEqual(['state=DELIVERED&sort=stateSince%2Cdesc&page=0&size=100']);
    expect(api.of('exceptions').map((c) => c.params.toString())).toEqual(['status=ALL&page=0&size=100']);
    expect(api.of('longest').map((c) => c.params.get('state')).sort()).toEqual([...LONGEST_STATES].sort());
    expect(api.of('longest').every((c) => c.params.get('sort') === 'stateSince,asc' && c.params.get('size') === '10')).toBe(true);

    // Created per day, as a table.
    await user.click(within(card('Shipments created')).getByRole('button', { name: 'View as table' }));
    const createdRows = within(within(card('Shipments created')).getByRole('table', { name: 'Shipments created per period' })).getAllByRole('row').slice(1);
    expect(createdRows.map((row) => row.lastElementChild!.textContent)).toEqual(['3', '0', '5', '1', '0', '2', '4']);
    expect(createdRows[0]).toHaveTextContent(api.period.buckets[0]!.fullLabel);

    // Where this period's shipments are now: links to the exact list behind each count.
    const cohort = within(card("Where this period's shipments are now")).getByRole('list', { name: 'Current state of shipments created in the window' });
    expect(within(cohort).getByRole('link', { name: /in transit/i })).toHaveAttribute('href', `/shipments?${new URLSearchParams({ state: 'IN_TRANSIT', createdFrom: api.period.start.toISOString(), createdTo: api.period.end.toISOString() })}`);
    expect(within(cohort).getByRole('link', { name: /in transit/i })).toHaveTextContent('640%');

    // Deliveries: time to delivery and ETA figures.
    const deliveries = card('Deliveries');
    // What the time-to-delivery figure is, and is not (pinned: it was the one review note without a test).
    expect(deliveries).toHaveTextContent("From the shipment's earliest tracking event of any type (label created, ETA update, scan) to the delivery event. This is not pickup-to-delivery: the API does not expose a pickup time.");
    const expectedStats: [string, string][] = [['With an ETA', '2'], ['On time', '1 (50%)'], ['Late', '1 (50%)'], ['Median lateness', '2 h'], ['Without an ETA', '1'], ['Median', '24 h']];
    for (const [term, value] of expectedStats) {
      expect(within(deliveries).getByText(term, { selector: 'dt' }).nextElementSibling).toHaveTextContent(value);
    }
    expect(within(within(deliveries).getByRole('list', { name: 'Time to delivery distribution' })).getAllByRole('listitem').map((li) => li.textContent))
      .toEqual(['Under 1 day133%', '1–2 days133%', '2–3 days00%', '3–5 days133%', '5–7 days00%', '7 days or more00%']);

    // Exceptions: per day by type (table view) and handling.
    const exceptions = card('Exceptions');
    const legend = within(exceptions).getByRole('list', { name: /legend/ });
    expect(legend).toHaveTextContent('Stalled2Late1Anomaly0');
    // The validated colours (each at least 3:1 on white; Anomaly darkened from #1baf7a, which was 2.82:1).
    expect(within(legend).getAllByRole('listitem').map((li) => li.querySelector<HTMLElement>('[aria-hidden="true"]')!.style.backgroundColor))
      .toEqual(['rgb(42, 120, 214)', 'rgb(235, 104, 52)', 'rgb(25, 158, 112)']);
    await user.click(within(exceptions).getByRole('button', { name: 'View as table' }));
    const perDay = within(exceptions).getByRole('table', { name: 'Exceptions opened per period, by type' });
    expect(within(perDay).getAllByRole('row')[2]).toHaveTextContent(`${api.period.buckets[1]!.fullLabel}1102`);
    const handling = within(exceptions).getByRole('table', { name: /Handling of exceptions/ });
    // Acknowledged after 1 h and 2 h (median 1 h 30 min); resolved after 5 h and 3 h (median 4 h); one still active.
    expect(within(handling).getByRole('row', { name: /All types/ }).textContent).toBe('All types321 h 30 min90%: 1 h 54 min2 (67%)4 h90%: 4 h 48 min1');

    // Longest in current state: oldest first.
    const longest = within(card('Longest in current state')).getAllByRole('row').slice(1);
    expect(longest.map((row) => row.querySelector('a')!.textContent)).toEqual(['X-9d', 'T-5d', 'O-1d']);
    expect(longest[0]).toHaveTextContent('9 d');
    // The description gives the limit, never a count that disagrees with the 3 rows shown.
    expect(card('Longest in current state')).toHaveTextContent('The in-progress shipments (up to 10) that have been');
  });

  it('defaults to 30 days, ignores an unknown range, and switches range from the picker', async () => {
    const api = analyticsApi('30d', {});
    const user = userEvent.setup();
    const { queryClient, router } = renderApp('/analytics?range=1y', { keyStore: connectedKeyStore() });
    await loaded(api, queryClient);

    const picker = screen.getByRole('navigation', { name: 'Time range' });
    expect(within(picker).getByRole('link', { name: 'Last 30 days' })).toHaveAttribute('aria-current', 'page');
    expect(api.of('created')).toHaveLength(30);

    await user.click(within(picker).getByRole('link', { name: 'Last 90 days' }));
    expect(router.state.location.search).toBe('?range=90d');
    await waitFor(() => expect(api.of('created')).toHaveLength(30 + 13)); // weekly buckets
    await waitFor(() => expect(queryClient.isFetching()).toBe(0));
    expect(within(picker).getByRole('link', { name: 'Last 90 days' })).toHaveAttribute('aria-current', 'page');
  });

  it('says when a scan stopped at its cap and the figures are partial', async () => {
    const { buckets } = buildWindow('7d');
    // 2,100 deliveries in the window, newest first: more than 20 pages of 100.
    const delivered = Array.from({ length: 2_100 }, (_, i) => {
      const time = buckets[6]!.start.getTime() + 20 * HOUR - i * 4 * 60_000;
      return shipment(`D-${i}`, { stateSince: isoAt(time), firstOccurredAt: isoAt(time - DAY) });
    });
    const api = analyticsApi('7d', { delivered });
    const { queryClient } = renderApp('/analytics?range=7d', { keyStore: connectedKeyStore() });
    await loaded(api, queryClient);

    expect(api.of('deliveries').map((c) => c.params.get('page'))).toEqual(Array.from({ length: 20 }, (_, i) => String(i)));
    expect(card('Deliveries')).toHaveTextContent(/Partial: only the latest 2,000 deliveries were read, back to .+\. Earlier days in this window are undercounted\./);
    expect(tileOf('Delivered')).toHaveTextContent('2,000');
    expect(tileOf('Delivered')).toHaveTextContent('Partial: see Deliveries');
    expect(card('Exceptions')).not.toHaveTextContent('Partial');
  });

  it('shows a section that fails to load with its own retry, and keeps the rest working', async () => {
    const api = analyticsApi('7d', weekFixture());
    api.failing.add('exceptions');
    const user = userEvent.setup();
    const { queryClient } = renderApp('/analytics?range=7d', { keyStore: connectedKeyStore() });
    await loaded(api, queryClient);

    expect(within(card('Exceptions')).getByText('exceptions temporarily unavailable.')).toBeInTheDocument();
    expect(figures().getByText('Exceptions opened').closest('.rounded-xl')).toHaveTextContent('Not available right now');
    expect(tileOf('Delivered')).toHaveTextContent('3');
    expect(screen.getAllByRole('alert')).toHaveLength(1);

    const before = api.calls.length;
    api.failing.clear();
    await user.click(screen.getByRole('button', { name: 'Retry section: Exceptions' }));
    await waitFor(() => expect(within(card('Exceptions')).getByRole('table', { name: /Handling of exceptions/ })).toBeInTheDocument());
    expect(api.calls.slice(before).map((c) => c.kind)).toEqual(['exceptions']); // that section only
  });

  it('keeps a section\'s figures when its refresh fails, says so, and marks its tiles stale', async () => {
    const api = analyticsApi('7d', weekFixture());
    const { queryClient } = renderApp('/analytics?range=7d', { keyStore: connectedKeyStore() });
    await loaded(api, queryClient);

    api.failing.add('deliveries');
    await queryClient.refetchQueries({ queryKey: ['analytics', 'deliveries'] });

    const deliveries = card('Deliveries');
    await waitFor(() => expect(deliveries).toHaveTextContent(/Could not refresh this section; showing data from .+\./));
    expect(within(deliveries).getByRole('button', { name: 'Retry section: Deliveries' })).toBeInTheDocument();
    expect(within(deliveries).getByText('With an ETA', { selector: 'dt' }).nextElementSibling).toHaveTextContent('2'); // the earlier data stays
    for (const label of ['Delivered', 'Delivered on time', 'Median time to delivery']) {
      expect(within(tileOf(label)).getByText('Stale')).toBeInTheDocument();
    }
    expect(within(tileOf('Shipments created')).queryByText('Stale')).not.toBeInTheDocument();
  });

  it('shows empty states, not empty charts, for a quiet period', async () => {
    const api = analyticsApi('7d', {});
    const { queryClient } = renderApp('/analytics?range=7d', { keyStore: connectedKeyStore() });
    await loaded(api, queryClient);

    expect(tileOf('Delivered on time')).toHaveTextContent('—');
    expect(tileOf('Median time to delivery')).toHaveTextContent('—');
    expect(card("Where this period's shipments are now")).toHaveTextContent('No shipments created in this period');
    expect(card('Deliveries')).toHaveTextContent('No deliveries in this period');
    expect(card('Exceptions')).toHaveTextContent('No exceptions opened in this period');
    expect(card('Longest in current state')).toHaveTextContent('No shipments in progress');
  });

  it('runs at most six requests at once, and Refresh stays busy until every section has refetched', async () => {
    const api = analyticsApi('7d', weekFixture());
    api.state.holdAll = true;
    const user = userEvent.setup();
    const { queryClient } = renderApp('/analytics?range=7d', { keyStore: connectedKeyStore() });
    await screen.findByRole('heading', { level: 1, name: 'Analytics' }, { timeout: 5000 });

    // 30+ requests are queued: the first burst parks exactly six, and a seventh never starts while they are held.
    // (Waiting for the full burst before releasing matters: releasing at the first arrival let a slow run peak at
    // five and fail spuriously.)
    await waitFor(() => expect(api.parkedCount()).toBe(6));
    for (let i = 0; i < 3; i++) {
      await new Promise((resolve) => setTimeout(resolve, 0)); // let anything else that could start, start
    }
    expect(api.parkedCount()).toBe(6);
    // Release parked requests a batch at a time until the first load is done; never more than six were in flight.
    while (queryClient.isFetching() > 0) {
      await waitFor(() => expect(api.parkedCount()).toBeGreaterThan(0));
      api.releaseAll();
      await new Promise((resolve) => setTimeout(resolve, 0));
    }
    expect(api.state.peak).toBe(6); // 30+ requests queued, six at a time
    const limitedPeak = api.state.peak;

    const refresh = screen.getByRole('button', { name: 'Refresh' });
    const before = api.calls.length;
    await user.click(refresh);
    expect(refresh).toBeDisabled();
    expect(refresh).toHaveAttribute('aria-busy', 'true');
    while (refresh.hasAttribute('disabled')) {
      await waitFor(() => expect(api.parkedCount() > 0 || !refresh.hasAttribute('disabled')).toBe(true));
      api.releaseAll();
      await new Promise((resolve) => setTimeout(resolve, 0));
    }
    expect(refresh).toHaveAttribute('aria-busy', 'false');
    const kinds = new Set(api.calls.slice(before).map((c) => c.kind));
    expect(kinds).toEqual(new Set(['created', 'cohort', 'deliveries', 'exceptions', 'longest', 'summary']));
    expect(limitedPeak).toBeGreaterThan(1);
  });
});
