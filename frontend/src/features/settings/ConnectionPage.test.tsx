import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';
import { API_KEY_HEADER } from '../../api/client.ts';
import { API_KEY_STORAGE_KEY, createKeyStore } from '../../auth/keyStore.ts';
import { apiUrl, server } from '../../test/server.ts';
import { memoryStorage, renderApp, TEST_API_KEY, TEST_API_KEY_PREFIX } from '../../test/utils.tsx';

const TENANT = { id: '6f1c2c1e-0000-4000-8000-000000000001', name: 'Acme Logistics', createdAt: '2026-01-01T00:00:00Z' };
const PAGE = '/settings/connection';

const unauthorized = () => HttpResponse.json(
  { type: 'about:blank', title: 'Unauthorized', status: 401, detail: 'A valid API key is required in the X-API-Key header.' },
  { status: 401, headers: { 'Content-Type': 'application/problem+json' } },
);

function healthUp() {
  server.use(http.get(apiUrl('/actuator/health'), () => HttpResponse.json({ status: 'UP' })));
}

/** The page content (the sidebar also shows the tenant name once connected). */
function page() {
  return within(screen.getByRole('main'));
}

describe('ConnectionPage', () => {
  it('shows the backend as online, or unreachable when the health check fails', async () => {
    healthUp();
    const first = renderApp(PAGE);
    expect(await page().findByText('Online')).toBeInTheDocument();
    first.unmount();

    server.use(http.get(apiUrl('/actuator/health'), () => HttpResponse.error()));
    renderApp(PAGE);
    expect(await page().findByText('Unreachable')).toBeInTheDocument();
    expect(page().getByText(/could not reach the logipulse api/i)).toBeInTheDocument();
  });

  it('rejects a malformed key locally without calling the API', async () => {
    healthUp();
    const user = userEvent.setup();
    const { keyStore } = renderApp(PAGE);

    await user.type(page().getByLabelText('API key'), 'definitely-not-a-key');
    await user.click(page().getByRole('button', { name: 'Connect' }));

    expect(await page().findByText(/API keys look like lp_/)).toBeInTheDocument();
    expect(keyStore.get()).toBeNull(); // and the strict mock API proves /v1/tenant was not requested
  });

  it('validates the key against /v1/tenant before storing it, then shows only its prefix', async () => {
    healthUp();
    const sent: { key: string | null; url: string }[] = [];
    server.use(http.get(apiUrl('/v1/tenant'), ({ request }) => {
      sent.push({ key: request.headers.get(API_KEY_HEADER), url: request.url });
      return HttpResponse.json(TENANT);
    }));
    const storage = memoryStorage();
    const user = userEvent.setup();
    renderApp(PAGE, { keyStore: createKeyStore(storage) });

    const input = page().getByLabelText('API key');
    expect(input).toHaveAttribute('type', 'password');
    expect(input).toHaveAttribute('autocomplete', 'off');
    await user.type(input, TEST_API_KEY);
    await user.click(page().getByRole('button', { name: 'Connect' }));

    expect(await page().findByText('Acme Logistics')).toBeInTheDocument();
    expect(page().getByText(TENANT.id)).toBeInTheDocument();
    expect(page().getByText(`${TEST_API_KEY_PREFIX}_…`)).toBeInTheDocument();
    expect(document.body.textContent).not.toContain(TEST_API_KEY);
    expect(storage.data.get(API_KEY_STORAGE_KEY)).toBe(TEST_API_KEY);
    expect(sent[0]).toEqual({ key: TEST_API_KEY, url: apiUrl('/v1/tenant') });
    expect(sent.every((request) => !request.url.includes('lp_'))).toBe(true);
  });

  it('does not store a key the API rejects', async () => {
    healthUp();
    server.use(http.get(apiUrl('/v1/tenant'), unauthorized));
    const user = userEvent.setup();
    const { keyStore } = renderApp(PAGE);

    await user.type(page().getByLabelText('API key'), TEST_API_KEY);
    await user.click(page().getByRole('button', { name: 'Connect' }));

    expect(await page().findByText(/was not accepted/)).toBeInTheDocument();
    expect(keyStore.get()).toBeNull();
    expect(page().queryByText('Disconnected')).not.toBeInTheDocument();
  });

  it('disconnects and explains why when the stored key is rejected (e.g. revoked)', async () => {
    healthUp();
    server.use(http.get(apiUrl('/v1/tenant'), unauthorized));
    const keyStore = createKeyStore(memoryStorage({ [API_KEY_STORAGE_KEY]: TEST_API_KEY }));
    renderApp(PAGE, { keyStore });

    expect(await page().findByText('Disconnected')).toBeInTheDocument();
    expect(keyStore.get()).toBeNull();
    expect(page().getByLabelText('API key')).toBeInTheDocument();
  });

  it('forgets the key on disconnect', async () => {
    healthUp();
    server.use(http.get(apiUrl('/v1/tenant'), () => HttpResponse.json(TENANT)));
    const storage = memoryStorage({ [API_KEY_STORAGE_KEY]: TEST_API_KEY });
    const user = userEvent.setup();
    renderApp(PAGE, { keyStore: createKeyStore(storage) });

    await page().findByText('Acme Logistics');
    await user.click(page().getByRole('button', { name: 'Disconnect' }));

    await waitFor(() => expect(page().getByLabelText('API key')).toBeInTheDocument());
    expect(storage.data.has(API_KEY_STORAGE_KEY)).toBe(false);
    expect(screen.queryByText('Acme Logistics')).not.toBeInTheDocument();
  });
});
