import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { describe, expect, it, vi } from 'vitest';
import type { ExceptionRecord, ShipmentSummary } from '../../api/types.ts';
import { apiUrl, server } from '../../test/server.ts';
import { connectedKeyStore, renderApp } from '../../test/utils.tsx';

const SUMMARY: ShipmentSummary = {
  totalShipments: 100,
  byState: { PENDING: 2, LABEL_CREATED: 8, IN_TRANSIT: 30, OUT_FOR_DELIVERY: 10, DELIVERY_FAILED: 3, EXCEPTION: 5, RETURNING: 2, DELIVERED: 35, RETURNED: 5, CANCELLED: 0 },
  withExpectedDelivery: 60,
  withIgnoredEvents: 4,
};

const RECORD: ExceptionRecord = {
  id: 'x1', shipmentId: 's1', shipmentRef: 'SHP-7', type: 'LATE', detectionKey: 'ETA=2026-09-02T18:00:00Z', status: 'OPEN',
  details: { state: 'IN_TRANSIT', expectedDeliveryAt: '2026-09-02T18:00:00Z', grace: 'PT1H' }, openedAt: '2026-09-02T19:00:00Z',
  acknowledgedAt: null, acknowledgedBy: null, resolvedAt: null, resolvedBy: null, resolutionNote: null, conditionClearedAt: null,
};

const COUNTS: Record<string, number> = { ACTIVE: 9, OPEN: 6, 'ACTIVE/STALLED': 4, 'ACTIVE/LATE': 3, 'ACTIVE/ANOMALY': 2 };

function mockOverview(options: { summary?: ShipmentSummary | Response; counts?: Record<string, number> } = {}) {
  const exceptionQueries: string[] = [];
  const counts = options.counts ?? COUNTS;
  server.use(
    http.get(apiUrl('/v1/tenant'), () => HttpResponse.json({ id: 't', name: 'Acme', createdAt: '2026-01-01T00:00:00Z' })),
    http.get(apiUrl('/v1/shipments/summary'), () => options.summary instanceof Response ? options.summary : HttpResponse.json(options.summary ?? SUMMARY)),
    http.get(apiUrl('/v1/shipments'), ({ request }) => {
      expect(new URL(request.url).search).toBe('?sort=updatedAt%2Cdesc&page=0&size=5');
      return HttpResponse.json({
        content: [{ shipmentId: 'a', shipmentRef: 'SHP-1', state: 'DELIVERED', stateSince: null, expectedDeliveryAt: null, firstOccurredAt: null, lastOccurredAt: null, eventCount: 3, ignoredEventCount: 0, createdAt: '2026-09-01T00:00:00Z', updatedAt: '2026-09-03T00:00:00Z' }],
        page: 0, size: 5, totalElements: 1, totalPages: 1, sort: 'updatedAt,desc',
      });
    }),
    http.get(apiUrl('/v1/exceptions'), ({ request }) => {
      const params = new URL(request.url).searchParams;
      exceptionQueries.push(params.toString());
      const key = [params.get('status'), params.get('type')].filter(Boolean).join('/');
      const size = Number(params.get('size'));
      const total = counts[key] ?? 0;
      return HttpResponse.json({ content: size === 5 && total > 0 ? [RECORD] : [], page: 0, size, totalElements: total, totalPages: total ? 1 : 0 });
    }),
  );
  return exceptionQueries;
}

const figures = () => within(screen.getByRole('region', { name: 'Key figures' }));
/** The whole tile (link or box) whose label is `label`. */
const tileOf = (label: string) => figures().getByText(label).closest<HTMLElement>('.rounded-xl')!;

describe('OverviewPage', () => {
  it('shows headline figures computed from the summary and exception counts, each leading to its list', async () => {
    const exceptionQueries = mockOverview();
    renderApp('/overview', { keyStore: connectedKeyStore() });

    const shipments = await figures().findByRole('link', { name: /shipments 100/i });
    expect(shipments).toHaveAttribute('href', '/shipments');
    expect(shipments).toHaveTextContent('60 with an expected delivery');
    expect(tileOf('In progress')).toHaveTextContent('60'); // 2+8+30+10+3+5+2
    expect(figures().getByRole('link', { name: /out for delivery 10/i })).toHaveAttribute('href', '/shipments?state=OUT_FOR_DELIVERY');
    expect(tileOf('Needs attention')).toHaveTextContent('8'); // exception 5 + delivery failed 3
    const active = await figures().findByRole('link', { name: /active exceptions 9/i });
    expect(active).toHaveAttribute('href', '/exceptions');
    await waitFor(() => expect(active).toHaveTextContent('6 not yet acknowledged'));

    await waitFor(() => expect(exceptionQueries).toHaveLength(6));
    expect([...exceptionQueries].sort()).toEqual([
      'status=ACTIVE&page=0&size=1',
      'status=ACTIVE&page=0&size=5',
      'status=ACTIVE&type=ANOMALY&page=0&size=1',
      'status=ACTIVE&type=LATE&page=0&size=1',
      'status=ACTIVE&type=STALLED&page=0&size=1',
      'status=OPEN&page=0&size=1',
    ]);
  });

  it('lists every state in lifecycle order with figures, shares and links', async () => {
    mockOverview();
    renderApp('/overview', { keyStore: connectedKeyStore() });

    const states = await screen.findByRole('list', { name: 'Shipments by state' });
    const rows = within(states).getAllByRole('listitem');
    expect(rows.map((row) => row.textContent)).toEqual([
      'Pending22%', 'Label created88%', 'In transit3030%', 'Out for delivery1010%', 'Delivery failed33%',
      'Exception55%', 'Returning22%', 'Delivered3535%', 'Returned55%', 'Cancelled00%',
    ]);
    expect(within(states).getByRole('link', { name: /in transit/i })).toHaveAttribute('href', '/shipments?state=IN_TRANSIT');

    const types = await screen.findByRole('list', { name: 'Active exceptions by type' });
    expect(within(types).getAllByRole('listitem').map((row) => row.textContent)).toEqual(['Stalled4', 'Late3', 'Anomaly2']);
    expect(within(types).getByRole('link', { name: /late/i })).toHaveAttribute('href', '/exceptions?type=LATE');
  });

  it('shows the latest active exceptions and recently updated shipments', async () => {
    mockOverview();
    renderApp('/overview', { keyStore: connectedKeyStore() });

    const latest = await screen.findByRole('list', { name: 'Latest active exceptions' });
    expect(within(latest).getByRole('link')).toHaveAttribute('href', '/exceptions/x1');
    expect(within(latest).getByRole('link')).toHaveTextContent(/SHP-7 · Not delivered by .+ \(\+ 1 h grace\)/);

    const recent = await screen.findByRole('list', { name: 'Recently updated shipments' });
    expect(within(recent).getByRole('link', { name: 'SHP-1' })).toHaveAttribute('href', '/shipments/SHP-1');
    expect(within(recent).getByText('Delivered')).toBeInTheDocument();
  });

  it('welcomes an empty tenant without broken charts', async () => {
    mockOverview({
      summary: { totalShipments: 0, byState: Object.fromEntries(Object.keys(SUMMARY.byState).map((k) => [k, 0])) as ShipmentSummary['byState'], withExpectedDelivery: 0, withIgnoredEvents: 0 },
      counts: {},
    });
    server.use(http.get(apiUrl('/v1/shipments'), () => HttpResponse.json({ content: [], page: 0, size: 5, totalElements: 0, totalPages: 0, sort: 'updatedAt,desc' })));
    renderApp('/overview', { keyStore: connectedKeyStore() });

    expect(await screen.findAllByText('No shipments yet')).toHaveLength(2);
    expect(await screen.findAllByText('No active exceptions')).toHaveLength(2);
    expect(screen.queryByRole('list', { name: 'Shipments by state' })).not.toBeInTheDocument();
  });

  it('keeps the other cards working when the summary fails on first load, and retries just that section', async () => {
    const api = controllableOverview();
    api.failing.add('summary');
    const user = userEvent.setup();
    renderApp('/overview', { keyStore: connectedKeyStore() });

    expect(await screen.findByText('Summary temporarily unavailable.')).toBeInTheDocument();
    expect(await screen.findByRole('list', { name: 'Latest active exceptions' })).toBeInTheDocument();
    await figures().findByText('6 not yet acknowledged');
    // One error message (in the card that owns the request); the four summary tiles say they are unavailable and
    // are not marked stale (they never had data); no page notice (the card already explains).
    expect(screen.getAllByText('Summary temporarily unavailable.')).toHaveLength(1);
    expect(screen.getAllByRole('alert')).toHaveLength(1);
    expect(figures().getAllByText('Not available right now')).toHaveLength(4);
    expect(figures().queryByText('Stale')).not.toBeInTheDocument();
    expect(noticeRegion()).not.toBeInTheDocument();

    api.failing.clear();
    await user.click(screen.getByRole('button', { name: 'Retry section: Shipments by state' }));
    expect(await screen.findByRole('list', { name: 'Shipments by state' })).toBeInTheDocument();
    expect(screen.queryByRole('alert')).not.toBeInTheDocument();
    expect(figures().queryByText('Not available right now')).not.toBeInTheDocument();
  });

  it('labels the two retry scopes: a card retries its own section, the notice refreshes all eight requests', async () => {
    const api = controllableOverview();
    api.failing.add('latest'); // a card that never loads
    api.failing.add('OPEN'); // a count with no card: named in the page notice
    const user = userEvent.setup();
    renderApp('/overview', { keyStore: connectedKeyStore() });

    const sectionRetry = await screen.findByRole('button', { name: 'Retry section: Latest active exceptions' });
    expect(sectionRetry).toHaveTextContent('Retry section');
    const pageRetry = within(await screen.findByRole('region', { name: 'Some figures are not available' })).getByRole('button', { name: 'Refresh all figures' });
    await waitFor(() => expect(api.calls).toHaveLength(8));

    await user.click(sectionRetry);
    await waitFor(() => expect(api.calls).toHaveLength(9));
    expect(api.calls.slice(8)).toEqual(['latest']);

    await user.click(pageRetry);
    await waitFor(() => expect(api.calls).toHaveLength(17));
    expect([...api.calls.slice(9)].sort()).toEqual([...api.calls.slice(0, 8)].sort());
  });

  it('shows an unavailable active or unacknowledged count once, keeps the rest working, and recovers on Refresh', async () => {
    const api = controllableOverview();
    api.failing.add('ACTIVE');
    api.failing.add('OPEN');
    const user = userEvent.setup();
    renderApp('/overview', { keyStore: connectedKeyStore() });

    const notice = await screen.findByRole('region', { name: 'Some figures are not available' });
    expect(notice).toHaveTextContent('Not available: Active exceptions count, Unacknowledged count.');
    expect(screen.getAllByText('Exceptions temporarily unavailable.')).toHaveLength(1); // one reason, not one per count
    expect(screen.queryByRole('alert')).not.toBeInTheDocument();
    const tile = tileOf('Active exceptions');
    expect(tile).toHaveTextContent('Not available right now');
    expect(within(tile).queryByText('Stale')).not.toBeInTheDocument(); // never loaded: unavailable, not stale
    // Unrelated figures and cards are unaffected.
    expect(await figures().findByRole('link', { name: /shipments 100/i })).toBeInTheDocument();
    expect(await screen.findByRole('list', { name: 'Active exceptions by type' })).toBeInTheDocument();
    expect(screen.getByRole('list', { name: 'Latest active exceptions' })).toBeInTheDocument();

    // Only the unacknowledged count failing: named on the tile and in the notice.
    api.failing.delete('ACTIVE');
    await user.click(screen.getByRole('button', { name: 'Refresh' }));
    await waitFor(() => expect(tile).toHaveTextContent('Active exceptions9'));
    expect(tile).toHaveTextContent('Unacknowledged count not available');
    expect(noticeRegion()).toHaveTextContent('Not available: Unacknowledged count.');

    api.failing.delete('OPEN');
    await user.click(screen.getByRole('button', { name: 'Refresh' }));
    await waitFor(() => expect(tile).toHaveTextContent('6 not yet acknowledged'));
    expect(noticeRegion()).not.toBeInTheDocument();
  });

  it('keeps the last good figures when a background refresh fails, marks those tiles stale, and recovers', async () => {
    const api = controllableOverview();
    const user = userEvent.setup();
    const { queryClient } = renderApp('/overview', { keyStore: connectedKeyStore() });
    await screen.findByRole('list', { name: 'Shipments by state' });
    await screen.findByRole('list', { name: 'Latest active exceptions' });
    await figures().findByText('6 not yet acknowledged');
    expect(noticeRegion()).not.toBeInTheDocument();
    expect(figures().queryByText('Stale')).not.toBeInTheDocument();

    // The background path (what the one-minute interval runs), not the Refresh button.
    api.failing.add('summary');
    api.failing.add('latest');
    await queryClient.refetchQueries();

    const notice = await screen.findByRole('region', { name: 'Some figures may be out of date' });
    // Loaded together, so listed together with one time.
    expect(notice).toHaveTextContent(/Could not refresh, showing earlier data: Shipment summary, Latest active exceptions \(from [^)]+\)\./);
    expect(notice).toHaveTextContent('Summary temporarily unavailable.');
    // The earlier data stays on screen; no card turns into an error.
    expect(figures().getByRole('link', { name: /shipments/i })).toHaveTextContent('100');
    expect(screen.getByRole('list', { name: 'Shipments by state' })).toBeInTheDocument();
    expect(screen.getByRole('list', { name: 'Latest active exceptions' })).toBeInTheDocument();
    expect(screen.queryByText('Something went wrong')).not.toBeInTheDocument();
    expect(figures().queryByText('Not available right now')).not.toBeInTheDocument();
    // The four tiles fed by the summary are marked stale; the active exceptions tile refreshed fine.
    for (const label of ['Shipments', 'In progress', 'Out for delivery', 'Needs attention']) {
      expect(within(tileOf(label)).getByText('Stale')).toBeInTheDocument();
    }
    expect(within(tileOf('Active exceptions')).queryByText('Stale')).not.toBeInTheDocument();
    // The header shows the time of the oldest data on screen, which is the stale summary's.
    const staleAt = queryClient.getQueryState(['shipments', 'summary'])!.dataUpdatedAt;
    expect(screen.getByText(/^Last updated/).querySelector('time')).toHaveAttribute('datetime', new Date(staleAt).toISOString());

    api.failing.clear();
    await user.click(within(notice).getByRole('button', { name: 'Refresh all figures' }));
    await waitFor(() => expect(noticeRegion()).not.toBeInTheDocument());
    expect(figures().queryByText('Stale')).not.toBeInTheDocument();
    expect(queryClient.getQueryState(['shipments', 'summary'])!.status).toBe('success');
  });

  it('marks the active exceptions tile stale when only its unacknowledged count failed to refresh', async () => {
    const api = controllableOverview();
    const { queryClient } = renderApp('/overview', { keyStore: connectedKeyStore() });
    await figures().findByText('6 not yet acknowledged');

    api.failing.add('OPEN');
    await queryClient.refetchQueries();

    await screen.findByRole('region', { name: 'Some figures may be out of date' });
    expect(within(tileOf('Active exceptions')).getByText('Stale')).toBeInTheDocument();
    expect(tileOf('Active exceptions')).toHaveTextContent('6 not yet acknowledged'); // the earlier figure stays
    expect(figures().getAllByText('Stale')).toHaveLength(1);
  });

  it('announces problems politely, once per kind of problem, not on every further failed section', async () => {
    const api = controllableOverview();
    const user = userEvent.setup();
    const { queryClient } = renderApp('/overview', { keyStore: connectedKeyStore() });
    await screen.findByRole('list', { name: 'Latest active exceptions' });
    await figures().findByText('6 not yet acknowledged');

    // The polite live region exists before anything goes wrong (so a later change is announced) and is empty.
    const status = screen.getByRole('status', { name: '' });
    expect(status).toHaveTextContent(/^$/);

    api.failing.add('summary');
    await queryClient.refetchQueries();
    await waitFor(() => expect(status).toHaveTextContent('Some figures may be out of date'));
    expect(screen.queryByRole('alert')).not.toBeInTheDocument(); // nothing assertive

    // More sections go stale: the visible notice lists them, the announcement text does not change.
    const announced = status.textContent;
    api.failing.add('latest');
    api.failing.add('recent');
    await queryClient.refetchQueries();
    await waitFor(() => expect(noticeRegion()).toHaveTextContent('Latest active exceptions'));
    expect(status.textContent).toBe(announced);
    expect(screen.getAllByRole('status').filter((el) => el.textContent)).toEqual([status]);

    api.failing.clear();
    await user.click(screen.getByRole('button', { name: 'Refresh all figures' }));
    await waitFor(() => expect(status).toHaveTextContent(/^$/));
  });

  it('says in one sentence when every figure on the page is from an earlier refresh', async () => {
    const api = controllableOverview();
    const { queryClient } = renderApp('/overview', { keyStore: connectedKeyStore() });
    await screen.findByRole('list', { name: 'Shipments by state' });
    await figures().findByText('6 not yet acknowledged');
    await screen.findByRole('list', { name: 'Latest active exceptions' });

    for (const name of ['summary', 'recent', 'latest', 'ACTIVE', 'OPEN', 'ACTIVE/STALLED', 'ACTIVE/LATE', 'ACTIVE/ANOMALY']) {
      api.failing.add(name);
    }
    await queryClient.refetchQueries();

    const notice = await screen.findByRole('region', { name: 'Some figures may be out of date' });
    expect(notice).toHaveTextContent(/Could not refresh; everything shown is from [^.]+\./);
    expect(notice).not.toHaveTextContent('Shipment summary');
    expect(figures().getAllByText('Stale')).toHaveLength(5);
    expect(screen.getByRole('list', { name: 'Shipments by state' })).toBeInTheDocument();
    expect(screen.queryByText('Something went wrong')).not.toBeInTheDocument();
  });

  it('keeps Refresh busy until all eight requests finish, refetches each once, and ignores clicks meanwhile', async () => {
    const api = controllableOverview();
    const user = userEvent.setup();
    renderApp('/overview', { keyStore: connectedKeyStore() });
    await screen.findByRole('list', { name: 'Shipments by state' });
    await screen.findByRole('list', { name: 'Active exceptions by type' });
    await figures().findByText('6 not yet acknowledged');
    await screen.findByRole('list', { name: 'Latest active exceptions' });
    await waitFor(() => expect(api.calls).toHaveLength(8));

    // Hold the open count, one of the requests the button used to ignore.
    api.holdNext.add('OPEN');
    const refresh = screen.getByRole('button', { name: 'Refresh' });
    await user.click(refresh);
    await waitFor(() => expect(api.held.has('OPEN')).toBe(true));
    await waitFor(() => expect(api.calls).toHaveLength(16));
    expect(refresh).toBeDisabled();
    expect(refresh).toHaveAttribute('aria-busy', 'true');
    // The spinner only animates when the system allows motion; aria-busy and the disabled button still show the state.
    expect(refresh.querySelector('svg')).toHaveClass('motion-safe:animate-spin');
    expect(refresh.querySelector('svg')).not.toHaveClass('animate-spin');
    await user.click(refresh); // disabled: no second round
    expect(api.calls).toHaveLength(16);

    api.release('OPEN');
    await waitFor(() => expect(refresh).toBeEnabled());
    expect(refresh).toHaveAttribute('aria-busy', 'false');
    expect([...api.calls.slice(8)].sort()).toEqual([...api.calls.slice(0, 8)].sort());
  });

  it('refreshes all eight requests every minute without making the Refresh button look busy', async () => {
    // Only the interval timers are faked (TanStack Query schedules refetchInterval with the global setInterval), so
    // the test drives the real one-minute timer. Testing Library's waitFor also polls with setInterval, so while the
    // fake is installed the test waits only for page changes (which waitFor sees without polling), then restores real
    // timers right after moving the clock.
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
    try {
      const api = controllableOverview();
      const { queryClient } = renderApp('/overview', { keyStore: connectedKeyStore() });
      await screen.findByRole('list', { name: 'Shipments by state' });
      await screen.findByRole('list', { name: 'Active exceptions by type' });
      await screen.findByRole('list', { name: 'Latest active exceptions' });
      await screen.findByText('No shipments yet');
      await figures().findByText('6 not yet acknowledged');
      expect(api.calls).toHaveLength(8);
      expect(queryClient.isFetching()).toBe(0);

      // A refetch marks its query as fetching synchronously, before the request reaches the mock API.
      vi.advanceTimersByTime(59_999);
      expect(queryClient.isFetching()).toBe(0); // not yet

      api.holdNext.add('summary');
      vi.advanceTimersByTime(1);
      expect(queryClient.isFetching()).toBe(8); // all eight, at one minute
      vi.useRealTimers();
      await waitFor(() => expect(api.calls).toHaveLength(16));
      expect([...api.calls.slice(8)].sort()).toEqual([...api.calls.slice(0, 8)].sort());
      await waitFor(() => expect(api.held.has('summary')).toBe(true));
      const refresh = screen.getByRole('button', { name: 'Refresh' });
      expect(refresh).toBeEnabled();
      expect(refresh).toHaveAttribute('aria-busy', 'false');
      expect(refresh.querySelector('[class*="animate-spin"]')).toBeNull();
      api.release('summary');
    } finally {
      vi.useRealTimers();
    }
  });
});

/** The page notice, found by its heading (a labelled region); null when there is none. */
function noticeRegion() {
  return screen.queryByRole('region', { name: /^Some figures/ });
}

/**
 * The overview's eight requests with per-request control: `failing` makes a request answer 503, `holdNext` parks the
 * next call of a request until `release`. Request names: summary, recent, latest, ACTIVE, OPEN, ACTIVE/<TYPE>.
 */
function controllableOverview() {
  const failing = new Set<string>();
  const holdNext = new Set<string>();
  const held = new Map<string, () => void>();
  const calls: string[] = [];
  const unavailable = (detail: string) => HttpResponse.json({ title: 'Service Unavailable', status: 503, detail }, { status: 503, headers: { 'Content-Type': 'application/problem+json' } });
  async function gate(name: string) {
    calls.push(name);
    if (holdNext.delete(name)) {
      await new Promise<void>((resolve) => held.set(name, resolve));
    }
    return failing.has(name);
  }
  server.use(
    http.get(apiUrl('/v1/tenant'), () => HttpResponse.json({ id: 't', name: 'Acme', createdAt: '2026-01-01T00:00:00Z' })),
    http.get(apiUrl('/v1/shipments/summary'), async () => (await gate('summary')) ? unavailable('Summary temporarily unavailable.') : HttpResponse.json(SUMMARY)),
    http.get(apiUrl('/v1/shipments'), async () => (await gate('recent'))
      ? unavailable('Shipments temporarily unavailable.')
      : HttpResponse.json({ content: [], page: 0, size: 5, totalElements: 0, totalPages: 0, sort: 'updatedAt,desc' })),
    http.get(apiUrl('/v1/exceptions'), async ({ request }) => {
      const params = new URL(request.url).searchParams;
      const size = Number(params.get('size'));
      const key = [params.get('status'), params.get('type')].filter(Boolean).join('/');
      if (await gate(size === 5 ? 'latest' : key)) {
        return unavailable('Exceptions temporarily unavailable.');
      }
      return HttpResponse.json({ content: size === 5 ? [RECORD] : [], page: 0, size, totalElements: COUNTS[key] ?? 0, totalPages: 1 });
    }),
  );
  return {
    failing, holdNext, held, calls,
    release(name: string) { const resolve = held.get(name); held.delete(name); resolve?.(); },
  };
}
