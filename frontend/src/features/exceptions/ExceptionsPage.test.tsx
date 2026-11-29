import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';
import type { ExceptionRecord } from '../../api/types.ts';
import { apiUrl, server } from '../../test/server.ts';
import { connectedKeyStore, renderApp } from '../../test/utils.tsx';

const STALLED: ExceptionRecord = {
  id: '11111111-0000-4000-8000-000000000001', shipmentId: 's1', shipmentRef: 'SHP-1', type: 'STALLED', detectionKey: 'T=2026-09-01T10:00:00Z',
  status: 'OPEN', details: { state: 'IN_TRANSIT', frontier: '2026-09-01T10:00:00Z', threshold: 'PT48H', progressPointEventId: 'e1', progressPointFingerprint: 'f' },
  openedAt: '2026-09-03T10:00:00Z', acknowledgedAt: null, acknowledgedBy: null, resolvedAt: null, resolvedBy: null, resolutionNote: null,
  conditionClearedAt: null,
};

const LATE: ExceptionRecord = {
  ...STALLED, id: '22222222-0000-4000-8000-000000000002', shipmentRef: 'SHP-2', type: 'LATE', detectionKey: 'ETA=2026-09-02T18:00:00Z',
  status: 'ACKNOWLEDGED', details: { state: 'IN_TRANSIT', expectedDeliveryAt: '2026-09-02T18:00:00Z', grace: 'PT1H' },
  acknowledgedAt: '2026-09-03T11:00:00Z', acknowledgedBy: { keyId: 'k1', keyPrefix: 'lp_aaaaaaaa' },
};

const problem = (status: number, title: string, detail: string) =>
  HttpResponse.json({ type: 'about:blank', title, status, detail }, { status, headers: { 'Content-Type': 'application/problem+json' } });

/** Fake exception API with a mutable store, recording list queries and mutation calls. */
function mockExceptions(initial: ExceptionRecord[] = [STALLED, LATE]) {
  const store = new Map(initial.map((r) => [r.id, structuredClone(r)]));
  const lists: string[] = [];
  const calls: { path: string; body: unknown; search: string }[] = [];
  server.use(
    http.get(apiUrl('/v1/tenant'), () => HttpResponse.json({ id: 't', name: 'Acme', createdAt: '2026-01-01T00:00:00Z' })),
    http.get(apiUrl('/v1/exceptions'), ({ request }) => {
      const params = new URL(request.url).searchParams;
      lists.push(params.toString());
      const status = params.get('status');
      const content = [...store.values()].filter((r) =>
        (status === 'ALL' || (status === 'ACTIVE' ? r.status !== 'RESOLVED' : r.status === status))
        && (!params.get('type') || r.type === params.get('type'))
        && (!params.get('shipmentRef') || r.shipmentRef === params.get('shipmentRef')));
      return HttpResponse.json({ content, page: Number(params.get('page')), size: Number(params.get('size')), totalElements: content.length, totalPages: content.length ? 1 : 0 });
    }),
    http.get(apiUrl('/v1/exceptions/:id'), ({ params }) => {
      const r = store.get(String(params.id));
      return r ? HttpResponse.json(r) : problem(404, 'Not Found', 'Exception record not found.');
    }),
    http.post(apiUrl('/v1/exceptions/:id/acknowledge'), async ({ params, request }) => {
      calls.push({ path: 'acknowledge', body: await request.text(), search: new URL(request.url).search });
      const r = store.get(String(params.id))!;
      if (r.status === 'RESOLVED') {
        return problem(409, 'Conflict', 'Exception record is already resolved.');
      }
      if (r.status === 'OPEN') {
        Object.assign(r, { status: 'ACKNOWLEDGED', acknowledgedAt: '2026-09-04T09:00:00Z', acknowledgedBy: { keyId: 'k9', keyPrefix: 'lp_0123abcd' } });
      }
      return HttpResponse.json(r);
    }),
    http.post(apiUrl('/v1/exceptions/:id/resolve'), async ({ params, request }) => {
      const body = await request.json() as { resolutionNote?: string };
      calls.push({ path: 'resolve', body, search: new URL(request.url).search });
      const r = store.get(String(params.id))!;
      if (r.status === 'RESOLVED') {
        return problem(409, 'Conflict', 'Exception record is already resolved.');
      }
      Object.assign(r, { status: 'RESOLVED', resolvedAt: '2026-09-04T10:00:00Z', resolvedBy: { keyId: 'k9', keyPrefix: 'lp_0123abcd' }, resolutionNote: body.resolutionNote });
      return HttpResponse.json(r);
    }),
  );
  return { store, lists, calls };
}

const results = () => within(screen.getByRole('region', { name: 'Exception results' }));
const dialog = () => screen.getByRole('dialog');

describe('ExceptionsPage', () => {
  it('lists active exceptions by default with a reason, shipment links and status badges', async () => {
    const { lists } = mockExceptions();
    renderApp('/exceptions', { keyStore: connectedKeyStore() });

    expect(await results().findByRole('link', { name: 'SHP-1' })).toHaveAttribute('href', '/shipments/SHP-1');
    expect(lists).toEqual(['status=ACTIVE&page=0&size=20']);
    expect(results().getByText(/No progress since .+ \(threshold 48 h\)/)).toBeInTheDocument();
    expect(results().getByText(/Not delivered by .+ \(\+ 1 h grace\)/)).toBeInTheDocument();
    expect(results().getByTitle('OPEN')).toHaveTextContent('Open');
    expect(results().getByTitle('ACKNOWLEDGED')).toHaveTextContent('Acknowledged');
    expect(screen.getByRole('tab', { name: 'Active' })).toHaveAttribute('aria-selected', 'true');
  });

  it('switches status tabs and filters by type and shipment, all in the URL', async () => {
    const { lists } = mockExceptions();
    const user = userEvent.setup();
    const { router } = renderApp('/exceptions', { keyStore: connectedKeyStore() });
    await results().findByRole('link', { name: 'SHP-1' });

    await user.click(screen.getByRole('tab', { name: 'All' }));
    await waitFor(() => expect(lists.at(-1)).toBe('status=ALL&page=0&size=20'));
    expect(router.state.location.search).toBe('?status=ALL');

    await user.selectOptions(screen.getByLabelText('Type'), 'Late');
    await waitFor(() => expect(lists.at(-1)).toBe('status=ALL&type=LATE&page=0&size=20'));

    await user.type(screen.getByLabelText('Shipment reference (exact)'), 'SHP-2{Enter}');
    await waitFor(() => expect(lists.at(-1)).toBe('status=ALL&type=LATE&shipmentRef=SHP-2&page=0&size=20'));
    expect(router.state.location.search).toBe('?status=ALL&type=LATE&shipmentRef=SHP-2');
    expect(await results().findByRole('link', { name: 'SHP-2' })).toBeInTheDocument();
  });

  it('opens a record in a drawer and acknowledges it (POST without body or query), refreshing the list', async () => {
    const { calls, lists } = mockExceptions();
    const user = userEvent.setup();
    const { router } = renderApp('/exceptions?type=STALLED', { keyStore: connectedKeyStore() });
    await results().findByRole('link', { name: 'SHP-1' });

    await user.click(results().getByRole('link', { name: /view stalled exception of SHP-1/i }));
    expect(router.state.location.pathname).toBe(`/exceptions/${STALLED.id}`);
    expect(router.state.location.search).toBe('?type=STALLED');
    expect(await within(dialog()).findByRole('heading', { name: 'Stalled exception' })).toBeInTheDocument();
    expect(within(dialog()).getByText('48 h')).toBeInTheDocument();
    expect(within(dialog()).getByRole('button', { name: 'Close' })).toHaveFocus();

    const listCalls = lists.length;
    await user.click(within(dialog()).getByRole('button', { name: 'Acknowledge' }));
    expect(await within(dialog()).findByText('Acknowledged.')).toBeInTheDocument();
    expect(calls).toEqual([{ path: 'acknowledge', body: '', search: '' }]);
    expect(within(dialog()).getByTitle('ACKNOWLEDGED')).toBeInTheDocument();
    expect(within(dialog()).getByText('by lp_0123abcd')).toBeInTheDocument();
    expect(within(dialog()).queryByRole('button', { name: 'Acknowledge' })).not.toBeInTheDocument();
    await waitFor(() => expect(lists.length).toBeGreaterThan(listCalls)); // the list behind the drawer was refreshed
  });

  it('requires a non-blank note to resolve and sends it trimmed', async () => {
    const { calls } = mockExceptions();
    const user = userEvent.setup();
    renderApp(`/exceptions/${LATE.id}`, { keyStore: connectedKeyStore() });

    await user.click(await within(await screen.findByRole('dialog')).findByRole('button', { name: 'Resolve…' }));
    const note = within(dialog()).getByLabelText('Resolution note');
    expect(note).toHaveAttribute('maxlength', '1000');

    await user.type(note, '   ');
    await user.click(within(dialog()).getByRole('button', { name: 'Resolve exception' }));
    expect(within(dialog()).getByRole('alert')).toHaveTextContent('Enter a resolution note.');
    expect(calls).toHaveLength(0);

    await user.clear(note);
    await user.type(note, '  Carrier confirmed delivery slot.  ');
    await user.click(within(dialog()).getByRole('button', { name: 'Resolve exception' }));
    expect(await within(dialog()).findByText('Resolved.')).toBeInTheDocument();
    expect(calls).toEqual([{ path: 'resolve', body: { resolutionNote: 'Carrier confirmed delivery slot.' }, search: '' }]);
    expect(within(dialog()).getByText('Carrier confirmed delivery slot.')).toBeInTheDocument();
    expect(within(dialog()).queryByRole('button', { name: 'Resolve…' })).not.toBeInTheDocument();
  });

  it('explains a conflict when someone else resolved the record first, and shows its current state', async () => {
    const { store } = mockExceptions();
    const user = userEvent.setup();
    renderApp(`/exceptions/${STALLED.id}`, { keyStore: connectedKeyStore() });
    await user.click(await within(await screen.findByRole('dialog')).findByRole('button', { name: 'Resolve…' }));

    Object.assign(store.get(STALLED.id)!, { status: 'RESOLVED', resolvedAt: '2026-09-04T08:00:00Z', resolvedBy: { keyId: 'k2', keyPrefix: 'lp_bbbbbbbb' }, resolutionNote: 'Done elsewhere' });
    await user.type(within(dialog()).getByLabelText('Resolution note'), 'Mine');
    await user.click(within(dialog()).getByRole('button', { name: 'Resolve exception' }));

    expect(await within(dialog()).findByText('Exception record is already resolved.')).toBeInTheDocument();
    expect(await within(dialog()).findByText('Done elsewhere')).toBeInTheDocument(); // refetched
    expect(within(dialog()).getByText('by lp_bbbbbbbb')).toBeInTheDocument();
  });

  it('closes the drawer with Escape and returns to the same filtered list', async () => {
    mockExceptions();
    const user = userEvent.setup();
    const { router } = renderApp(`/exceptions/${STALLED.id}?status=ALL`, { keyStore: connectedKeyStore() });
    await within(await screen.findByRole('dialog')).findByRole('heading', { name: 'Stalled exception' });

    await user.keyboard('{Escape}');
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
    expect(router.state.location.pathname).toBe('/exceptions');
    expect(router.state.location.search).toBe('?status=ALL');
  });

  it('shows "Exception not found" for an unknown id and a positive empty state when nothing is active', async () => {
    mockExceptions([]);
    renderApp('/exceptions/00000000-0000-4000-8000-00000000dead', { keyStore: connectedKeyStore() });
    expect(await within(await screen.findByRole('dialog')).findByText('Exception not found')).toBeInTheDocument();
    expect(await results().findByText('No active exceptions')).toBeInTheDocument();
  });
});
