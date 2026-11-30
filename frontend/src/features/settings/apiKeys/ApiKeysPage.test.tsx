import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';
import type { ApiKeySummary } from '../../../api/types.ts';
import { apiUrl, server } from '../../../test/server.ts';
import { connectedKeyStore, renderApp, TEST_API_KEY, TEST_API_KEY_PREFIX } from '../../../test/utils.tsx';

const NEW_KEY = `lp_89abcdef_${'B'.repeat(43)}`;

function key(id: string, over: Partial<ApiKeySummary> = {}): ApiKeySummary {
  return { id, keyPrefix: `lp_${id.padStart(8, '0')}`, label: `Key ${id}`, createdAt: '2026-11-01T09:00:00Z', revokedAt: null, active: true, ...over };
}

const CURRENT = key('current', { keyPrefix: TEST_API_KEY_PREFIX, label: 'Operations laptop' });
const OTHER = key('other', { keyPrefix: 'lp_11112222', label: 'Warehouse scanner' });
const OLD = key('old', { keyPrefix: 'lp_33334444', label: 'Old integration', active: false, revokedAt: '2026-11-10T12:00:00Z' });

/**
 * The API-key endpoints over a mutable list, logging every request (method, path, key header, body). `failDelete`
 * makes DELETE answer 404 (a key that no longer exists).
 */
function keysApi(initial: ApiKeySummary[]) {
  const keys = initial.map((k) => ({ ...k })); // copies: revoking must not leak into other tests
  const calls: { method: string; path: string; key: string | null; body?: unknown }[] = [];
  const state = { failDelete: false, failList: false };
  server.use(
    http.get(apiUrl('/v1/tenant'), () => HttpResponse.json({ id: 't', name: 'Acme', createdAt: '2026-01-01T00:00:00Z' })),
    http.get(apiUrl('/actuator/health'), () => HttpResponse.json({ status: 'UP' })),
    http.get(apiUrl('/v1/api-keys'), ({ request }) => {
      calls.push({ method: 'GET', path: new URL(request.url).pathname, key: request.headers.get('X-API-Key') });
      return state.failList
        ? HttpResponse.json({ title: 'Service Unavailable', status: 503, detail: 'Keys temporarily unavailable.' }, { status: 503, headers: { 'Content-Type': 'application/problem+json' } })
        : HttpResponse.json(keys);
    }),
    http.post(apiUrl('/v1/api-keys'), async ({ request }) => {
      const body = (await request.json()) as { label: string };
      calls.push({ method: 'POST', path: new URL(request.url).pathname, key: request.headers.get('X-API-Key'), body });
      const created = { id: 'new', keyPrefix: NEW_KEY.slice(0, 11), label: body.label, createdAt: '2026-11-29T10:00:00Z' };
      keys.push({ ...created, revokedAt: null, active: true });
      return HttpResponse.json({ ...created, apiKey: NEW_KEY }, { status: 201, headers: { 'Cache-Control': 'no-store' } });
    }),
    http.delete(apiUrl('/v1/api-keys/:id'), ({ request, params }) => {
      calls.push({ method: 'DELETE', path: new URL(request.url).pathname, key: request.headers.get('X-API-Key') });
      if (state.failDelete) {
        return HttpResponse.json({ title: 'Not Found', status: 404, detail: 'API key not found.' }, { status: 404, headers: { 'Content-Type': 'application/problem+json' } });
      }
      const found = keys.find((k) => k.id === params.id);
      if (found) {
        found.active = false;
        found.revokedAt = '2026-11-29T11:00:00Z';
      }
      return new HttpResponse(null, { status: 204 });
    }),
  );
  return { keys, calls, state, of: (method: string) => calls.filter((c) => c.method === method) };
}

const table = () => screen.getByRole('table', { name: 'API keys' });
const rowOf = (label: string) => within(table()).getByText(label).closest('tr')!;

describe('ApiKeysPage', () => {
  it('lists the keys with their status, marks this browser\'s key, and filters active, revoked and all', async () => {
    const api = keysApi([CURRENT, OTHER, OLD]);
    const user = userEvent.setup();
    renderApp('/settings/api-keys', { keyStore: connectedKeyStore() });

    expect(await screen.findByRole('heading', { level: 1, name: 'API keys' })).toBeInTheDocument();
    await screen.findByRole('table', { name: 'API keys' });
    // The label cell also carries the prefix (shown under the label on phones).
    expect(within(table()).getAllByRole('row').slice(1).map((r) => r.querySelector('td')!.textContent)).toEqual([`Operations laptopThis browser${TEST_API_KEY_PREFIX}…`, 'Warehouse scannerlp_11112222…']);
    expect(rowOf('Operations laptop')).toHaveTextContent(`${TEST_API_KEY_PREFIX}…`);
    expect(rowOf('Operations laptop')).toHaveTextContent('Active');
    expect(api.of('GET')[0]!.key).toBe(TEST_API_KEY); // the key travels only in the header

    await user.click(screen.getByRole('tab', { name: 'Revoked (1)' }));
    expect(within(table()).getAllByRole('row')).toHaveLength(2);
    expect(rowOf('Old integration')).toHaveTextContent('Revoked');
    expect(within(rowOf('Old integration')).queryByRole('button')).not.toBeInTheDocument(); // nothing to revoke

    await user.click(screen.getByRole('tab', { name: 'All (3)' }));
    expect(within(table()).getAllByRole('row')).toHaveLength(4);
  });

  it('validates the label without sending anything, then creates the key and shows it exactly once', async () => {
    const api = keysApi([CURRENT, OTHER]);
    const user = userEvent.setup();
    const { queryClient, router } = renderApp('/settings/api-keys', { keyStore: connectedKeyStore() });
    await screen.findByRole('table', { name: 'API keys' });

    await user.click(screen.getByRole('button', { name: 'Create key' }));
    const form = screen.getByRole('dialog', { name: 'Create API key' });
    expect(within(form).getByLabelText('Label')).toHaveFocus();
    await user.type(within(form).getByLabelText('Label'), '   ');
    await user.click(within(form).getByRole('button', { name: 'Create key' }));
    expect(within(form).getByText(/Enter a label/)).toBeInTheDocument();
    expect(api.of('POST')).toHaveLength(0);

    await user.clear(within(form).getByLabelText('Label'));
    await user.type(within(form).getByLabelText('Label'), '  Reporting job  ');
    await user.click(within(form).getByRole('button', { name: 'Create key' }));

    const reveal = await screen.findByRole('dialog', { name: 'Store your new API key' });
    expect(api.of('POST').map((c) => c.body)).toEqual([{ label: 'Reporting job' }]);
    expect(reveal).toHaveTextContent('This is the only time this key is shown');
    const field = within(reveal).getByLabelText('API key');
    expect(field).toHaveAttribute('type', 'password');
    expect(field).toHaveValue(NEW_KEY);
    await user.click(within(reveal).getByRole('button', { name: 'Show API key' }));
    expect(field).toHaveAttribute('type', 'text');

    // It cannot be dismissed until the key is confirmed stored.
    expect(within(reveal).getByRole('button', { name: 'Done' })).toBeDisabled();
    expect(within(reveal).queryByRole('button', { name: 'Close' })).not.toBeInTheDocument();
    await user.keyboard('{Escape}');
    expect(screen.getByRole('dialog', { name: 'Store your new API key' })).toBeInTheDocument();

    await user.click(within(reveal).getByRole('checkbox', { name: 'I have stored this key securely.' }));
    await user.click(within(reveal).getByRole('button', { name: 'Done' }));
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    expect(await within(table()).findByText('Reporting job')).toBeInTheDocument(); // the list refreshed

    // Gone: not on the page, not in storage, not in the URL, not in the query or mutation cache.
    expect(document.body.innerHTML).not.toContain(NEW_KEY);
    expect(JSON.stringify({ ...window.sessionStorage })).not.toContain(NEW_KEY);
    expect(JSON.stringify({ ...window.localStorage })).not.toContain(NEW_KEY);
    expect(router.state.location.pathname + router.state.location.search).not.toContain(NEW_KEY);
    expect(JSON.stringify(queryClient.getQueryCache().getAll().map((q) => q.state.data))).not.toContain(NEW_KEY);
    await waitFor(() => expect(JSON.stringify(queryClient.getMutationCache().getAll().map((m) => m.state))).not.toContain(NEW_KEY));
    expect(api.calls.every((c) => !c.path.includes(NEW_KEY))).toBe(true);
  });

  it('copies the one-time key to the clipboard, with a warning about clipboard managers', async () => {
    keysApi([CURRENT, OTHER]);
    const user = userEvent.setup(); // provides a clipboard stub
    renderApp('/settings/api-keys', { keyStore: connectedKeyStore() });
    await screen.findByRole('table', { name: 'API keys' });

    await user.click(screen.getByRole('button', { name: 'Create key' }));
    await user.type(screen.getByLabelText('Label'), 'CI pipeline');
    await user.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Create key' }));
    const reveal = await screen.findByRole('dialog', { name: 'Store your new API key' });
    await user.click(within(reveal).getByRole('button', { name: 'Copy API key' }));
    expect(await navigator.clipboard.readText()).toBe(NEW_KEY);
    expect(within(reveal).getByRole('status')).toHaveTextContent('Copied. Clipboard managers may keep a copy');
  });

  it('switches this browser to the new key on request', async () => {
    const api = keysApi([CURRENT, OTHER]);
    const user = userEvent.setup();
    const keyStore = connectedKeyStore();
    renderApp('/settings/api-keys', { keyStore });
    await screen.findByRole('table', { name: 'API keys' });

    await user.click(screen.getByRole('button', { name: 'Create key' }));
    await user.type(screen.getByLabelText('Label'), 'This laptop (rotated)');
    await user.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Create key' }));
    const reveal = await screen.findByRole('dialog', { name: 'Store your new API key' });
    expect(within(reveal).getByRole('button', { name: 'Use this key in this browser' })).toBeDisabled();
    await user.click(within(reveal).getByRole('checkbox'));
    await user.click(within(reveal).getByRole('button', { name: 'Use this key in this browser' }));

    expect(keyStore.get()).toBe(NEW_KEY);
    expect(await screen.findByText(/This browser now uses the new key lp_89abcdef/)).toBeInTheDocument();
    await waitFor(() => expect(api.of('GET').at(-1)!.key).toBe(NEW_KEY)); // later requests carry the new key
    expect(within(await screen.findByRole('table', { name: 'API keys' })).getByText('This laptop (rotated)').closest('tr')).toHaveTextContent('This browser');
  });

  it('revokes another key after confirmation', async () => {
    const api = keysApi([CURRENT, OTHER]);
    const user = userEvent.setup();
    renderApp('/settings/api-keys', { keyStore: connectedKeyStore() });
    await screen.findByRole('table', { name: 'API keys' });

    await user.click(within(rowOf('Warehouse scanner')).getByRole('button', { name: 'Revoke Warehouse scanner (lp_11112222)' }));
    const confirm = screen.getByRole('dialog', { name: 'Revoke API key?' });
    expect(confirm).toHaveTextContent('Every application using this key stops working immediately');
    expect(confirm).not.toHaveTextContent('This browser is using this key');
    await user.click(within(confirm).getByRole('button', { name: 'Revoke key' }));

    expect(await screen.findByText('Revoked “Warehouse scanner” (lp_11112222).')).toBeInTheDocument();
    expect(api.of('DELETE').map((c) => c.path)).toEqual(['/v1/api-keys/other']);
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    await waitFor(() => expect(within(table()).queryByText('Warehouse scanner')).not.toBeInTheDocument()); // now under Revoked
  });

  it('never lets the last active key be revoked, and sends nothing', async () => {
    const api = keysApi([CURRENT, OLD]);
    const user = userEvent.setup();
    renderApp('/settings/api-keys', { keyStore: connectedKeyStore() });
    await screen.findByRole('table', { name: 'API keys' });

    const revoke = within(rowOf('Operations laptop')).getByRole('button', { name: /Revoke Operations laptop/ });
    // aria-disabled, not disabled: it stays focusable so its explanation is announced, but does nothing.
    expect(revoke).toHaveAttribute('aria-disabled', 'true');
    expect(revoke).not.toBeDisabled();
    expect(revoke).toHaveAccessibleDescription(/only active key\. Revoking it would lock this tenant out permanently/);
    await user.click(revoke);
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    revoke.focus();
    expect(revoke).toHaveFocus();
    await user.keyboard('{Enter}');
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    await user.keyboard(' ');
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    expect(api.of('DELETE')).toHaveLength(0);
  });

  it('warns before revoking this browser\'s own key, then disconnects with an explanation', async () => {
    const api = keysApi([CURRENT, OTHER]);
    const user = userEvent.setup();
    const keyStore = connectedKeyStore();
    const { router } = renderApp('/settings/api-keys', { keyStore });
    await screen.findByRole('table', { name: 'API keys' });

    await user.click(within(rowOf('Operations laptop')).getByRole('button', { name: /Revoke Operations laptop/ }));
    const confirm = screen.getByRole('dialog', { name: 'Revoke API key?' });
    expect(confirm).toHaveTextContent('This browser is using this key');
    await user.click(within(confirm).getByRole('button', { name: 'Revoke key' }));

    // Wait for the connection page to be drawn: for one render the page shows the in-place prompt (with the same
    // message) before the navigation lands, and an element found there would be gone a moment later.
    expect(await screen.findByRole('heading', { level: 1, name: 'API configuration' })).toBeInTheDocument();
    expect(router.state.location.pathname).toBe('/settings/connection');
    expect(keyStore.get()).toBeNull();
    expect(api.of('DELETE').map((c) => c.path)).toEqual(['/v1/api-keys/current']);
    expect(await screen.findByText(/You revoked the key this browser was using/)).toBeInTheDocument();
  });

  it('re-checks a fresh list before revoking, so a stale page cannot revoke the last active key', async () => {
    const api = keysApi([CURRENT, OTHER]);
    const user = userEvent.setup();
    const keyStore = connectedKeyStore();
    renderApp('/settings/api-keys', { keyStore });
    await screen.findByRole('table', { name: 'API keys' });

    // Another client revokes the other key; this page still shows two active keys.
    const other = api.keys.find((k) => k.id === 'other')!;
    other.active = false;
    other.revokedAt = '2026-11-29T12:00:00Z';
    await user.click(within(rowOf('Operations laptop')).getByRole('button', { name: /Revoke Operations laptop/ }));
    const confirm = screen.getByRole('dialog', { name: 'Revoke API key?' });
    await user.click(within(confirm).getByRole('button', { name: 'Revoke key' }));

    expect(await within(confirm).findByText(/It is now the only active key \(the list was out of date and has been refreshed\)/)).toBeInTheDocument();
    expect(api.of('DELETE')).toHaveLength(0); // nothing was sent
    expect(within(confirm).getByRole('button', { name: 'Revoke key' })).toBeDisabled();
    expect(keyStore.get()).toBe(TEST_API_KEY); // still connected
    await user.click(within(confirm).getByRole('button', { name: 'Cancel' }));
    expect(within(rowOf('Operations laptop')).getByRole('button', { name: /Revoke Operations laptop/ })).toHaveAttribute('aria-disabled', 'true');
  });

  it('explains a key that no longer exists and refreshes the list', async () => {
    const api = keysApi([CURRENT, OTHER]);
    api.state.failDelete = true;
    const user = userEvent.setup();
    renderApp('/settings/api-keys', { keyStore: connectedKeyStore() });
    await screen.findByRole('table', { name: 'API keys' });

    await user.click(within(rowOf('Warehouse scanner')).getByRole('button', { name: /Revoke Warehouse scanner/ }));
    await user.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Revoke key' }));
    expect(await within(screen.getByRole('dialog')).findByText('This key no longer exists. The list has been refreshed.')).toBeInTheDocument();
    await waitFor(() => expect(api.of('GET')).toHaveLength(3)); // page load, the fresh check before DELETE, the refresh
  });

  it('shows a list that fails to load with a retry', async () => {
    const api = keysApi([CURRENT]);
    api.state.failList = true;
    const user = userEvent.setup();
    renderApp('/settings/api-keys', { keyStore: connectedKeyStore() });
    expect(await screen.findByText('Keys temporarily unavailable.')).toBeInTheDocument();
    api.state.failList = false;
    await user.click(screen.getByRole('button', { name: 'Try again' }));
    expect(await screen.findByRole('table', { name: 'API keys' })).toBeInTheDocument();
  });

  it('keeps focus inside a dialog, closes it with Escape and returns focus', async () => {
    keysApi([CURRENT, OTHER]);
    const user = userEvent.setup();
    renderApp('/settings/api-keys', { keyStore: connectedKeyStore() });
    await screen.findByRole('table', { name: 'API keys' });

    const opener = screen.getByRole('button', { name: 'Create key' });
    await user.click(opener);
    const dialog = screen.getByRole('dialog', { name: 'Create API key' });
    for (let i = 0; i < 6; i++) {
      await user.tab();
      expect(dialog).toContainElement(document.activeElement as HTMLElement);
    }
    await user.keyboard('{Escape}');
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    expect(opener).toHaveFocus();
  });

  it('makes the rest of the app inert while a dialog is open, and restores it', async () => {
    keysApi([CURRENT, OTHER]);
    const user = userEvent.setup();
    const { container } = renderApp('/settings/api-keys', { keyStore: connectedKeyStore() });
    await screen.findByRole('table', { name: 'API keys' });
    expect(container).not.toHaveAttribute('inert');

    await user.click(screen.getByRole('button', { name: 'Create key' }));
    const dialog = screen.getByRole('dialog', { name: 'Create API key' });
    expect(container).toHaveAttribute('inert'); // the app behind the dialog
    expect(container).not.toContainElement(dialog); // the dialog is outside it, at the end of <body>
    expect(dialog.closest('[inert]')).toBeNull();

    await user.keyboard('{Escape}');
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    expect(container).not.toHaveAttribute('inert');
    expect(screen.getByRole('button', { name: 'Create key' })).toHaveFocus();
    expect(document.querySelectorAll('[inert]')).toHaveLength(0);
  });

  it('is reachable from the sidebar and, without a key, explains how to connect without listing keys', async () => {
    const api = keysApi([CURRENT, OTHER]);
    const { router } = renderApp('/settings/api-keys'); // not connected
    expect(router.state.location.pathname).toBe('/settings/api-keys');
    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent('API keys');
    expect(screen.getByRole('region', { name: 'Connection required' })).toBeInTheDocument();
    expect(screen.getByRole('region', { name: 'No API key yet?' })).toBeInTheDocument();
    expect(screen.queryByRole('table', { name: 'API keys' })).not.toBeInTheDocument();
    expect(api.of('GET')).toHaveLength(0);
    const sidebar = screen.getByRole('complementary', { name: 'Main navigation' });
    expect(within(sidebar).getByRole('link', { name: 'API keys' })).toHaveAttribute('href', '/settings/api-keys');
  });
});
