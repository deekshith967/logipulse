import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';
import { queryKeys } from '../../../api/queryKeys.ts';
import type { ExceptionRecord, HistoricalState, Shipment, ShipmentTimeline } from '../../../api/types.ts';
import { apiUrl, server } from '../../../test/server.ts';
import { connectedKeyStore, renderApp } from '../../../test/utils.tsx';

const SHIPMENT: Shipment = {
  shipmentId: '00000000-0000-4000-8000-000000000001',
  shipmentRef: 'SHP-1',
  state: 'OUT_FOR_DELIVERY',
  stateSince: '2026-09-01T12:00:00Z',
  expectedDeliveryAt: '2026-09-01T18:00:00Z',
  firstOccurredAt: '2026-09-01T09:00:00Z',
  lastOccurredAt: '2026-09-01T12:00:00Z',
  eventCount: 2,
  ignoredEventCount: 1,
  createdAt: '2026-09-01T09:05:00Z',
  updatedAt: '2026-09-01T12:05:00Z',
};

const TIMELINE: ShipmentTimeline = {
  shipmentId: SHIPMENT.shipmentId,
  shipmentRef: 'SHP-1',
  eventCount: 2,
  events: [
    { eventId: 'e1', eventType: 'PICKED_UP', occurredAt: '2026-09-01T09:00:00Z', location: 'BLR', payload: { weightKg: 12.5, note: '<img src=x onerror=alert(1)>' }, payloadSha256: 'ab'.repeat(32), receivedAt: '2026-09-01T09:05:00Z' },
    { eventId: 'e2', eventType: 'OUT_FOR_DELIVERY', occurredAt: '2026-09-01T12:00:00Z', location: null, payload: {}, payloadSha256: 'cd'.repeat(32), receivedAt: '2026-09-01T12:05:00Z' },
  ],
};

function historical(asOf: string): HistoricalState {
  return {
    shipmentId: SHIPMENT.shipmentId, shipmentRef: 'SHP-1', asOf, state: 'IN_TRANSIT', stateSince: '2026-09-01T09:00:00Z',
    expectedDeliveryAt: null, firstOccurredAt: '2026-09-01T09:00:00Z', lastOccurredAt: '2026-09-01T09:00:00Z',
    eventCount: 1, ignoredEventCount: 0, totalEventCount: 2, eventsAfterAsOf: 1,
  };
}

function anomaly(id: string, eventId: string, kind: string, conditionClearedAt: string | null = null): ExceptionRecord {
  return {
    id, shipmentId: SHIPMENT.shipmentId, shipmentRef: 'SHP-1', type: 'ANOMALY', detectionKey: `EVENT=${eventId}`, status: 'OPEN',
    details: { kind, stateBefore: 'DELIVERED', eventId, eventType: 'PICKED_UP', occurredAt: '2026-09-01T09:00:00Z', eventFingerprint: 'f' },
    openedAt: '2026-09-01T12:06:00Z', acknowledgedAt: null, acknowledgedBy: null, resolvedAt: null, resolvedBy: null,
    resolutionNote: null, conditionClearedAt,
  };
}

/** The timeline also loads the shipment's ANOMALY records, to mark events the state machine did not apply. */
function anomalyHandler(records: ExceptionRecord[] = []) {
  return http.get(apiUrl('/v1/exceptions'), () => HttpResponse.json({ content: records, page: 0, size: 100, totalElements: records.length, totalPages: records.length ? 1 : 0 }));
}

function baseHandlers(shipment: Shipment = SHIPMENT, anomalies: ExceptionRecord[] = []) {
  server.use(
    http.get(apiUrl('/v1/tenant'), () => HttpResponse.json({ id: 't', name: 'Acme', createdAt: '2026-01-01T00:00:00Z' })),
    http.get(apiUrl(`/v1/shipments/${encodeURIComponent(shipment.shipmentRef)}`), () => HttpResponse.json(shipment)),
    http.get(apiUrl(`/v1/shipments/${encodeURIComponent(shipment.shipmentRef)}/timeline`), () => HttpResponse.json({ ...TIMELINE, shipmentRef: shipment.shipmentRef })),
    anomalyHandler(anomalies),
  );
}

const main = () => within(screen.getByRole('main'));

describe('ShipmentDetailPage', () => {
  it('shows the header, the facts and the timeline, with payloads rendered as plain text', async () => {
    baseHandlers();
    const user = userEvent.setup();
    renderApp('/shipments/SHP-1', { keyStore: connectedKeyStore() });

    expect(await main().findByRole('heading', { level: 1, name: 'Shipment SHP-1' })).toBeInTheDocument();
    expect(main().getAllByText('Out for delivery').length).toBeGreaterThan(0);
    expect(within(screen.getByRole('region', { name: 'Shipment facts' })).getByText('(1 ignored)')).toBeInTheDocument();
    expect(document.title).toBe('Shipment SHP-1 · LogiPulse');

    const timeline = await main().findByRole('list', { name: 'Event timeline' });
    expect(within(timeline).getAllByRole('listitem')).toHaveLength(2);
    expect(within(timeline).getByText('Picked up')).toHaveAttribute('title', 'PICKED_UP');
    expect(within(timeline).getByText('BLR')).toBeInTheDocument();

    await user.click(within(timeline).getAllByRole('button', { name: 'Show payload' })[0]!);
    const payload = within(timeline).getByLabelText('Payload of PICKED_UP event');
    expect(payload).toHaveTextContent('"weightKg": 12.5');
    expect(payload).toHaveTextContent('<img src=x onerror=alert(1)>');
    expect(document.querySelector('img')).toBeNull(); // shown as text, never as markup
  });

  it('marks the events the state machine did not apply, from the shipment anomaly records', async () => {
    baseHandlers();
    let query = '';
    server.use(http.get(apiUrl('/v1/exceptions'), ({ request }) => {
      query = new URL(request.url).search;
      return HttpResponse.json({
        content: [
          anomaly('a1', 'e1', 'AFTER_TERMINAL'),
          anomaly('a2', 'e2', 'INVALID_TRANSITION', '2026-09-02T00:00:00Z'), // condition cleared: no longer describes e2
          { ...anomaly('s1', 'e2', 'AFTER_TERMINAL'), type: 'STALLED', details: { state: 'IN_TRANSIT', frontier: '2026-09-01T12:00:00Z', threshold: 'PT48H', progressPointEventId: 'e2', progressPointFingerprint: 'f' } },
        ],
        page: 0, size: 100, totalElements: 3, totalPages: 1,
      });
    }));
    renderApp('/shipments/SHP-1', { keyStore: connectedKeyStore() });

    const timeline = await main().findByRole('list', { name: 'Event timeline' });
    const [first, second] = within(timeline).getAllByRole('listitem');
    expect(await within(first!).findByText('Not applied: After terminal')).toHaveAttribute('title', 'AFTER_TERMINAL');
    expect(within(second!).queryByText(/Not applied/)).not.toBeInTheDocument();
    expect(query).toBe('?status=ALL&type=ANOMALY&shipmentRef=SHP-1&page=0&size=100');
  });

  it('labels an applied event whose expected delivery was invalid, and still shows the timeline if anomalies fail to load', async () => {
    baseHandlers(SHIPMENT, [anomaly('a1', 'e2', 'INVALID_ESTIMATED_DELIVERY')]);
    const first = renderApp('/shipments/SHP-1', { keyStore: connectedKeyStore() });
    const timeline = await main().findByRole('list', { name: 'Event timeline' });
    expect(await within(timeline).findByText('Expected delivery not used: invalid value')).toBeInTheDocument();
    expect(within(timeline).queryByText(/Not applied/)).not.toBeInTheDocument();
    first.unmount();

    server.use(http.get(apiUrl('/v1/exceptions'), () => HttpResponse.json({ title: 'Internal Server Error', status: 500 }, { status: 500, headers: { 'Content-Type': 'application/problem+json' } })));
    renderApp('/shipments/SHP-1', { keyStore: connectedKeyStore() });
    expect(await main().findByText(/Could not check which events were not applied/)).toBeInTheDocument();
    expect(within(main().getByRole('list', { name: 'Event timeline' })).getAllByRole('listitem')).toHaveLength(2);
  });

  it('Refresh also reloads the anomaly markers, without touching other shipments\' exception lists', async () => {
    baseHandlers(); // no anomalies yet
    const user = userEvent.setup();
    const { queryClient } = renderApp('/shipments/SHP-1', { keyStore: connectedKeyStore() });
    const timeline = await main().findByRole('list', { name: 'Event timeline' });
    await waitFor(() => expect(queryClient.isFetching()).toBe(0));
    expect(within(timeline).queryByText(/Not applied/)).not.toBeInTheDocument();
    const otherShipment = queryKeys.exceptions.list({ status: 'ALL', shipmentRef: 'OTHER', page: 0, size: 100 });
    queryClient.setQueryData(otherShipment, { content: [], page: 0, size: 100, totalElements: 0, totalPages: 0 });

    // The worker has since recorded an anomaly for e1.
    server.use(anomalyHandler([anomaly('a1', 'e1', 'AFTER_TERMINAL')]));
    await user.click(main().getByRole('button', { name: 'Refresh' }));

    expect(await within(main().getByRole('list', { name: 'Event timeline' })).findByText('Not applied: After terminal')).toBeInTheDocument();
    expect(queryClient.getQueryState(otherShipment)?.isInvalidated).toBe(false);
  });

  it('shows "Shipment not found" for an unknown or other-tenant ref', async () => {
    server.use(
      http.get(apiUrl('/v1/tenant'), () => HttpResponse.json({ id: 't', name: 'Acme', createdAt: '2026-01-01T00:00:00Z' })),
      http.get(apiUrl('/v1/shipments/NOPE'), () => HttpResponse.json({ title: 'Not Found', status: 404, detail: 'Shipment not found.' }, { status: 404, headers: { 'Content-Type': 'application/problem+json' } })),
    );
    renderApp('/shipments/NOPE', { keyStore: connectedKeyStore() });
    expect(await main().findByText('Shipment not found')).toBeInTheDocument();
    expect(main().queryByRole('button', { name: 'Try again' })).not.toBeInTheDocument();
    expect(main().getByRole('link', { name: 'Shipments' })).toHaveAttribute('href', '/shipments');
  });

  it('travels to the first event and to a chosen local time, keeping the instant in the URL', async () => {
    baseHandlers();
    const asOfs: string[] = [];
    server.use(http.get(apiUrl('/v1/shipments/SHP-1/state'), ({ request }) => {
      const asOf = new URL(request.url).searchParams.get('asOf')!;
      asOfs.push(asOf);
      return HttpResponse.json(historical(asOf));
    }));
    const user = userEvent.setup();
    const { router } = renderApp('/shipments/SHP-1', { keyStore: connectedKeyStore() });

    await user.click(await main().findByRole('tab', { name: 'Time travel' }));
    expect(router.state.location.search).toBe('?tab=replay');
    expect(main().getByRole('tab', { name: 'Time travel' })).toHaveAttribute('aria-selected', 'true');

    await user.click(main().getByRole('button', { name: 'At first event' }));
    const result = await main().findByRole('region', { name: 'Historical state' });
    expect(asOfs).toEqual(['2026-09-01T09:00:00Z']);
    expect(router.state.location.search).toBe('?tab=replay&asOf=2026-09-01T09%3A00%3A00Z');
    expect(result).toHaveTextContent('In transit');
    expect(result).toHaveTextContent('1 of 2');
    expect(result).toHaveTextContent('Now:');

    fireEvent.change(main().getByLabelText('Show the shipment as of (local time)'), { target: { value: '2026-09-01T10:30' } });
    await user.click(main().getByRole('button', { name: 'Show state' }));
    await waitFor(() => expect(asOfs.at(-1)).toBe(new Date('2026-09-01T10:30').toISOString()));
  });

  it('opens time travel straight from a shared URL, including a + offset', async () => {
    baseHandlers();
    const asOfs: string[] = [];
    server.use(http.get(apiUrl('/v1/shipments/SHP-1/state'), ({ request }) => {
      const asOf = new URL(request.url).searchParams.get('asOf')!;
      asOfs.push(asOf);
      return HttpResponse.json(historical(asOf));
    }));
    renderApp('/shipments/SHP-1?tab=replay&asOf=2026-09-01T15:00:00%2B05:30', { keyStore: connectedKeyStore() });
    expect(await main().findByRole('region', { name: 'Historical state' })).toBeInTheDocument();
    expect(asOfs).toEqual(['2026-09-01T15:00:00+05:30']);
  });

  it('lists the shipment exceptions of every status, linking to each record', async () => {
    baseHandlers();
    let query = '';
    server.use(http.get(apiUrl('/v1/exceptions'), ({ request }) => {
      query = new URL(request.url).search;
      return HttpResponse.json({
        content: [{
          id: 'x1', shipmentId: SHIPMENT.shipmentId, shipmentRef: 'SHP-1', type: 'STALLED', detectionKey: 'T=2026-09-01T12:00:00Z', status: 'RESOLVED',
          details: {}, openedAt: '2026-09-03T12:00:00Z', acknowledgedAt: null, acknowledgedBy: null, resolvedAt: '2026-09-03T13:00:00Z',
          resolvedBy: { keyId: 'k1', keyPrefix: 'lp_11111111' }, resolutionNote: 'ok', conditionClearedAt: null,
        }],
        page: 0, size: 100, totalElements: 1, totalPages: 1,
      });
    }));
    const user = userEvent.setup();
    renderApp('/shipments/SHP-1?tab=exceptions', { keyStore: connectedKeyStore() });

    expect(await main().findByText('Stalled')).toBeInTheDocument();
    expect(query).toBe('?status=ALL&shipmentRef=SHP-1&page=0&size=100');
    expect(main().getByTitle('RESOLVED')).toHaveTextContent('Resolved'); // the status badge (the column header says "Resolved" too)
    expect(main().getByRole('link', { name: /view/i })).toHaveAttribute('href', '/exceptions/x1');

    // keyboard: the tab list moves with the arrow keys
    main().getByRole('tab', { name: 'Exceptions' }).focus();
    await user.keyboard('{ArrowLeft}');
    expect(main().getByRole('tab', { name: 'Time travel' })).toHaveAttribute('aria-selected', 'true');
    expect(main().getByRole('tab', { name: 'Time travel' })).toHaveFocus();
  });

  it("loads a ref containing '/' through the list filter and explains the unavailable timeline", async () => {
    const slashRef = { ...SHIPMENT, shipmentRef: 'A/B' };
    server.use(
      http.get(apiUrl('/v1/tenant'), () => HttpResponse.json({ id: 't', name: 'Acme', createdAt: '2026-01-01T00:00:00Z' })),
      http.get(apiUrl('/v1/shipments'), ({ request }) => {
        expect(new URL(request.url).searchParams.get('shipmentRef')).toBe('A/B');
        return HttpResponse.json({ content: [slashRef], page: 0, size: 1, totalElements: 1, totalPages: 1, sort: 'createdAt,desc' });
      }),
    );
    renderApp(`/shipments/${encodeURIComponent('A/B')}`, { keyStore: connectedKeyStore() });

    expect(await main().findByRole('heading', { level: 1, name: 'Shipment A/B' })).toBeInTheDocument();
    expect(main().getByText('Not available for this reference')).toBeInTheDocument(); // and no timeline request was made
  });

  it("loads the ref 'summary' through the list filter and still shows its timeline", async () => {
    const summaryRef = { ...SHIPMENT, shipmentRef: 'summary' };
    server.use(
      http.get(apiUrl('/v1/tenant'), () => HttpResponse.json({ id: 't', name: 'Acme', createdAt: '2026-01-01T00:00:00Z' })),
      http.get(apiUrl('/v1/shipments'), () => HttpResponse.json({ content: [summaryRef], page: 0, size: 1, totalElements: 1, totalPages: 1, sort: 'createdAt,desc' })),
      http.get(apiUrl('/v1/shipments/summary/timeline'), () => HttpResponse.json({ ...TIMELINE, shipmentRef: 'summary' })),
      anomalyHandler(),
    );
    renderApp('/shipments/summary', { keyStore: connectedKeyStore() });
    expect(await main().findByRole('list', { name: 'Event timeline' })).toBeInTheDocument();
  });

  it('returns to the list with its filters from the back link', async () => {
    baseHandlers();
    server.use(http.get(apiUrl('/v1/shipments'), () => HttpResponse.json({ content: [SHIPMENT], page: 0, size: 20, totalElements: 1, totalPages: 1, sort: 'createdAt,desc' })));
    const user = userEvent.setup();
    const { router } = renderApp('/shipments?state=OUT_FOR_DELIVERY', { keyStore: connectedKeyStore() });

    await user.click(await main().findByRole('link', { name: 'SHP-1' }));
    expect(await main().findByRole('heading', { level: 1, name: 'Shipment SHP-1' })).toBeInTheDocument();
    // Switching tabs keeps the way back to the filtered list.
    server.use(http.get(apiUrl('/v1/exceptions'), () => HttpResponse.json({ content: [], page: 0, size: 100, totalElements: 0, totalPages: 0 })));
    await user.click(main().getByRole('tab', { name: 'Exceptions' }));
    expect(await main().findByText('No exceptions recorded for this shipment')).toBeInTheDocument();
    expect(main().getByRole('link', { name: 'Shipments' })).toHaveAttribute('href', '/shipments?state=OUT_FOR_DELIVERY');

    await user.click(main().getByRole('link', { name: 'Shipments' }));
    await waitFor(() => expect(router.state.location.search).toBe('?state=OUT_FOR_DELIVERY'));
  });
});
