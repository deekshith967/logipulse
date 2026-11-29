import { screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';
import { API_KEY_HEADER } from '../../api/client.ts';
import { API_KEY_STORAGE_KEY, createKeyStore } from '../../auth/keyStore.ts';
import { apiUrl, server } from '../../test/server.ts';
import { memoryStorage, renderWithProviders, TEST_API_KEY, TEST_API_KEY_PREFIX } from '../../test/utils.tsx';
import { ConnectionPage } from './ConnectionPage.tsx';

const TENANT = { id: '6f1c2c1e-0000-4000-8000-000000000001', name: 'Acme Logistics', createdAt: '2026-01-01T00:00:00Z' };

const unauthorized = () => HttpResponse.json(
  { type: 'about:blank', title: 'Unauthorized', status: 401, detail: 'A valid API key is required in the X-API-Key header.' },
  { status: 401, headers: { 'Content-Type': 'application/problem+json' } },
);

function healthUp() {
  server.use(http.get(apiUrl('/actuator/health'), () => HttpResponse.json({ status: 'UP' })));
}

describe('ConnectionPage', () => {
  it('shows the backend as online, or unreachable when the health check fails', async () => {
    healthUp();
    const first = renderWithProviders(<ConnectionPage />);
    expect(await screen.findByText('Online')).toBeInTheDocument();
    first.unmount();

    server.use(http.get(apiUrl('/actuator/health'), () => HttpResponse.error()));
    renderWithProviders(<ConnectionPage />);
    expect(await screen.findByText('Unreachable')).toBeInTheDocument();
    expect(screen.getByText(/could not reach the logipulse api/i)).toBeInTheDocument();
  });

  it('rejects a malformed key locally without calling the API', async () => {
    healthUp();
    const user = userEvent.setup();
    const { keyStore } = renderWithProviders(<ConnectionPage />);

    await user.type(screen.getByLabelText('API key'), 'definitely-not-a-key');
    await user.click(screen.getByRole('button', { name: 'Connect' }));

    expect(await screen.findByText(/API keys look like lp_/)).toBeInTheDocument();
    expect(keyStore.get()).toBeNull(); // and onUnhandledFrame: 'error' proves /v1/tenant was not requested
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
    renderWithProviders(<ConnectionPage />, { keyStore: createKeyStore(storage) });

    const input = screen.getByLabelText('API key');
    expect(input).toHaveAttribute('type', 'password');
    expect(input).toHaveAttribute('autocomplete', 'off');
    await user.type(input, TEST_API_KEY);
    await user.click(screen.getByRole('button', { name: 'Connect' }));

    expect(await screen.findByText('Acme Logistics')).toBeInTheDocument();
    expect(screen.getByText(TENANT.id)).toBeInTheDocument();
    expect(screen.getByText(`${TEST_API_KEY_PREFIX}_…`)).toBeInTheDocument();
    expect(document.body.textContent).not.toContain(TEST_API_KEY);
    expect(storage.data.get(API_KEY_STORAGE_KEY)).toBe(TEST_API_KEY);
    expect(sent[0]).toEqual({ key: TEST_API_KEY, url: apiUrl('/v1/tenant') });
  });

  it('does not store a key the API rejects', async () => {
    healthUp();
    server.use(http.get(apiUrl('/v1/tenant'), unauthorized));
    const user = userEvent.setup();
    const { keyStore } = renderWithProviders(<ConnectionPage />);

    await user.type(screen.getByLabelText('API key'), TEST_API_KEY);
    await user.click(screen.getByRole('button', { name: 'Connect' }));

    expect(await screen.findByText(/was not accepted/)).toBeInTheDocument();
    expect(keyStore.get()).toBeNull();
    expect(screen.queryByText('Disconnected')).not.toBeInTheDocument();
  });

  it('disconnects and explains why when the stored key is rejected (e.g. revoked)', async () => {
    healthUp();
    server.use(http.get(apiUrl('/v1/tenant'), unauthorized));
    const keyStore = createKeyStore(memoryStorage({ [API_KEY_STORAGE_KEY]: TEST_API_KEY }));
    renderWithProviders(<ConnectionPage />, { keyStore });

    expect(await screen.findByText('Disconnected')).toBeInTheDocument();
    expect(keyStore.get()).toBeNull();
    expect(screen.getByLabelText('API key')).toBeInTheDocument();
  });

  it('forgets the key on disconnect', async () => {
    healthUp();
    server.use(http.get(apiUrl('/v1/tenant'), () => HttpResponse.json(TENANT)));
    const storage = memoryStorage({ [API_KEY_STORAGE_KEY]: TEST_API_KEY });
    const user = userEvent.setup();
    renderWithProviders(<ConnectionPage />, { keyStore: createKeyStore(storage) });

    await screen.findByText('Acme Logistics');
    await user.click(screen.getByRole('button', { name: 'Disconnect' }));

    await waitFor(() => expect(screen.getByLabelText('API key')).toBeInTheDocument());
    expect(storage.data.has(API_KEY_STORAGE_KEY)).toBe(false);
    expect(screen.queryByText('Acme Logistics')).not.toBeInTheDocument();
  });
});
