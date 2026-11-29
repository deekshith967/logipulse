import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';
import type { Shipment, ShipmentPage } from '../../api/types.ts';
import { apiUrl, server } from '../../test/server.ts';
import { connectedKeyStore, renderApp } from '../../test/utils.tsx';

function shipment(n: number, overrides: Partial<Shipment> = {}): Shipment {
  return {
    shipmentId: `00000000-0000-4000-8000-${String(n).padStart(12, '0')}`,
    shipmentRef: `SHP-${n}`,
    state: 'IN_TRANSIT',
    stateSince: '2026-09-01T10:00:00Z',
    expectedDeliveryAt: null,
    firstOccurredAt: '2026-09-01T09:00:00Z',
    lastOccurredAt: '2026-09-01T10:00:00Z',
    eventCount: 2,
    ignoredEventCount: 0,
    createdAt: '2026-09-01T09:05:00Z',
    updatedAt: '2026-09-01T10:05:00Z',
    ...overrides,
  };
}

/** A fake GET /v1/shipments that records every request's query string and answers with `respond`. */
function mockShipments(respond: (params: URLSearchParams) => Partial<ShipmentPage> | Response) {
  const requests: URLSearchParams[] = [];
  server.use(
    http.get(apiUrl('/v1/tenant'), () => HttpResponse.json({ id: 't', name: 'Acme', createdAt: '2026-01-01T00:00:00Z' })),
    http.get(apiUrl('/v1/shipments'), ({ request }) => {
      const params = new URL(request.url).searchParams;
      requests.push(params);
      const result = respond(params);
      if (result instanceof Response) {
        return result;
      }
      const size = Number(params.get('size'));
      return HttpResponse.json({ content: [], page: Number(params.get('page')), size, totalElements: 0, totalPages: 0, sort: params.get('sort'), ...result });
    }),
  );
  return requests;
}

const results = () => within(screen.getByRole('region', { name: 'Shipment results' }));
const lastQuery = (requests: URLSearchParams[]) => requests.at(-1)!.toString();

describe('ShipmentsPage', () => {
  it('loads the first page with only the default parameters and links each shipment', async () => {
    const requests = mockShipments(() => ({
      content: [shipment(1), shipment(2, { state: 'DELIVERED', ignoredEventCount: 1, eventCount: 3 })],
      totalElements: 2,
      totalPages: 1,
    }));
    renderApp('/shipments', { keyStore: connectedKeyStore() });

    expect(await results().findByRole('link', { name: 'SHP-1' })).toHaveAttribute('href', '/shipments/SHP-1');
    expect(lastQuery(requests)).toBe('sort=createdAt%2Cdesc&page=0&size=20');
    expect(results().getByText('Delivered')).toBeInTheDocument();
    expect(results().getByText('(1 ignored)')).toBeInTheDocument();
    expect(screen.getByRole('navigation', { name: 'Pagination' })).toHaveTextContent('Showing 1–2 of 2');
    expect(results().getByRole('columnheader', { name: /created/i })).toHaveAttribute('aria-sort', 'descending');
  });

  it('sorts by a column header and toggles the direction', async () => {
    const requests = mockShipments(() => ({ content: [shipment(1)], totalElements: 1, totalPages: 1 }));
    const user = userEvent.setup();
    const { router } = renderApp('/shipments', { keyStore: connectedKeyStore() });
    await results().findByRole('link', { name: 'SHP-1' });

    await user.click(results().getByRole('button', { name: /reference/i }));
    await waitFor(() => expect(lastQuery(requests)).toBe('sort=shipmentRef%2Casc&page=0&size=20'));
    expect(router.state.location.search).toBe('?sort=shipmentRef%2Casc');
    expect(results().getByRole('columnheader', { name: /reference/i })).toHaveAttribute('aria-sort', 'ascending');

    await user.click(results().getByRole('button', { name: /reference/i }));
    await waitFor(() => expect(lastQuery(requests)).toBe('sort=shipmentRef%2Cdesc&page=0&size=20'));
  });

  it('applies the state filter immediately and resets to the first page', async () => {
    const requests = mockShipments(() => ({ content: [shipment(1)], totalElements: 30, totalPages: 2 }));
    const user = userEvent.setup();
    const { router } = renderApp('/shipments?page=2', { keyStore: connectedKeyStore() });
    await results().findByRole('link', { name: 'SHP-1' });
    expect(lastQuery(requests)).toBe('sort=createdAt%2Cdesc&page=1&size=20');

    await user.selectOptions(screen.getByLabelText('State'), 'Out for delivery');
    await waitFor(() => expect(lastQuery(requests)).toBe('state=OUT_FOR_DELIVERY&sort=createdAt%2Cdesc&page=0&size=20'));
    expect(router.state.location.search).toBe('?state=OUT_FOR_DELIVERY');
  });

  it('applies the reference and a local-time range as UTC instants', async () => {
    const requests = mockShipments(() => ({ content: [shipment(7)], totalElements: 1, totalPages: 1 }));
    const user = userEvent.setup();
    renderApp('/shipments', { keyStore: connectedKeyStore() });
    await results().findByRole('link', { name: 'SHP-7' });

    await user.type(screen.getByLabelText('Shipment reference (exact)'), '  SHP-7  ');
    fireEvent.change(screen.getByLabelText('Created from'), { target: { value: '2026-09-01T08:30' } });
    await user.click(screen.getByRole('button', { name: 'Apply filters' }));

    const expectedFrom = new Date('2026-09-01T08:30').toISOString();
    await waitFor(() => expect(requests.at(-1)!.get('createdFrom')).toBe(expectedFrom));
    expect(requests.at(-1)!.get('shipmentRef')).toBe('SHP-7');
    expect([...requests.at(-1)!.keys()]).toEqual(['shipmentRef', 'createdFrom', 'sort', 'page', 'size']);
  });

  it('does not send a time range whose start is after its end', async () => {
    const requests = mockShipments(() => ({ content: [shipment(1)], totalElements: 1, totalPages: 1 }));
    renderApp('/shipments', { keyStore: connectedKeyStore() });
    await results().findByRole('link', { name: 'SHP-1' });

    fireEvent.change(screen.getByLabelText('Updated from'), { target: { value: '2026-09-02T00:00' } });
    fireEvent.change(screen.getByLabelText('Updated to'), { target: { value: '2026-09-01T00:00' } });

    expect(screen.getByRole('alert')).toHaveTextContent('Updated: "from" must not be after "to".');
    expect(screen.getByRole('button', { name: 'Apply filters' })).toBeDisabled();
    expect(requests).toHaveLength(1);
  });

  it('pages forward and back and changes the page size', async () => {
    const requests = mockShipments((params) => ({
      content: [shipment(Number(params.get('page')) + 1)],
      totalElements: 45,
      totalPages: Math.ceil(45 / Number(params.get('size'))),
    }));
    const user = userEvent.setup();
    const { router } = renderApp('/shipments', { keyStore: connectedKeyStore() });
    const pagination = async () => screen.findByRole('navigation', { name: 'Pagination' });

    expect(await pagination()).toHaveTextContent('Showing 1–20 of 45');
    expect(await pagination()).toHaveTextContent('Page 1 of 3');
    expect(screen.getByRole('button', { name: 'Previous page' })).toBeDisabled();

    await user.click(screen.getByRole('button', { name: 'Next page' }));
    await waitFor(() => expect(lastQuery(requests)).toBe('sort=createdAt%2Cdesc&page=1&size=20'));
    expect(router.state.location.search).toBe('?page=2');
    expect(await pagination()).toHaveTextContent('Showing 21–40 of 45');

    await user.selectOptions(screen.getByLabelText('Rows per page'), '50');
    await waitFor(() => expect(lastQuery(requests)).toBe('sort=createdAt%2Cdesc&page=0&size=50'));
    expect(router.state.location.search).toBe('?size=50');
  });

  it('ignores invalid values in the page URL instead of forwarding them', async () => {
    const requests = mockShipments(() => ({ content: [shipment(1)], totalElements: 1, totalPages: 1 }));
    renderApp('/shipments?state=BOGUS&size=999&foo=1&page=-3&sort=hack', { keyStore: connectedKeyStore() });
    await results().findByRole('link', { name: 'SHP-1' });
    expect(lastQuery(requests)).toBe('sort=createdAt%2Cdesc&page=0&size=20');
  });

  it('explains an empty tenant, an empty filter result and a page past the end', async () => {
    const user = userEvent.setup();
    mockShipments(() => ({ content: [], totalElements: 0, totalPages: 0 }));
    const empty = renderApp('/shipments', { keyStore: connectedKeyStore() });
    expect(await results().findByText('No shipments yet')).toBeInTheDocument();
    empty.unmount();

    const filtered = renderApp('/shipments?state=RETURNED', { keyStore: connectedKeyStore() });
    expect(await results().findByText('No shipments match these filters')).toBeInTheDocument();
    await user.click(results().getByRole('button', { name: 'Clear filters' }));
    await waitFor(() => expect(filtered.router.state.location.search).toBe(''));
    filtered.unmount();

    mockShipments(() => ({ content: [], totalElements: 30, totalPages: 2 }));
    const beyond = renderApp('/shipments?page=9', { keyStore: connectedKeyStore() });
    expect(await results().findByText('No shipments on this page')).toBeInTheDocument();
    await user.click(results().getByRole('button', { name: 'Go to the last page' }));
    await waitFor(() => expect(beyond.router.state.location.search).toBe('?page=2'));
  });

  it("shows the backend's message on failure and recovers with Try again", async () => {
    let fail = true;
    mockShipments(() => fail
      ? HttpResponse.json({ title: 'Internal Server Error', status: 500, detail: 'Database unavailable.' }, { status: 500, headers: { 'Content-Type': 'application/problem+json' } })
      : { content: [shipment(1)], totalElements: 1, totalPages: 1 });
    const user = userEvent.setup();
    renderApp('/shipments', { keyStore: connectedKeyStore() });

    expect(await results().findByText('Database unavailable.')).toBeInTheDocument();
    fail = false;
    await user.click(results().getByRole('button', { name: 'Try again' }));
    expect(await results().findByRole('link', { name: 'SHP-1' })).toBeInTheDocument();
  });
});
