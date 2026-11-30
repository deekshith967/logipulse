import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { beforeAll, describe, expect, it } from 'vitest';
import { apiUrl, server } from '../test/server.ts';
import { connectedKeyStore, renderApp, TEST_API_KEY } from '../test/utils.tsx';

/**
 * Every sidebar link and every page address, with and without a connected key. Without a key, no handler is registered
 * for /v1/*, so any API request would fail the test (see test/setup.ts): the prompt really sends nothing.
 */

const TENANT = { id: 't-1', name: 'Acme Logistics', createdAt: '2026-01-01T00:00:00Z' };
const EMPTY_PAGE = { content: [], page: 0, size: 20, totalElements: 0, totalPages: 0 };
const KEY = { id: 'k-1', keyPrefix: 'lp_0123abcd', label: 'Dashboard', createdAt: '2026-01-01T00:00:00Z', revokedAt: null, active: true };

/** Sidebar label, its address, and the h1 of the real page when connected. */
const SIDEBAR = [
  { label: 'Overview', path: '/overview', heading: 'Overview' },
  { label: 'Shipments', path: '/shipments', heading: 'Shipments' },
  { label: 'Exceptions', path: '/exceptions', heading: 'Exceptions' },
  { label: 'Analytics', path: '/analytics', heading: 'Analytics' },
  { label: 'API keys', path: '/settings/api-keys', heading: 'API keys' },
] as const;

/** Every page that needs a key: address, the name the prompt uses, and the sidebar item that stays active. */
const KEYED_PAGES = [
  { path: '/overview', title: 'Overview', active: 'Overview' },
  { path: '/shipments?state=IN_TRANSIT', title: 'Shipments', active: 'Shipments' },
  { path: '/shipments/SHP-100', title: 'Shipment details', active: 'Shipments' },
  { path: '/exceptions', title: 'Exceptions', active: 'Exceptions' },
  { path: '/exceptions/ex-1', title: 'Exceptions', active: 'Exceptions' },
  { path: '/analytics', title: 'Analytics', active: 'Analytics' },
  { path: '/settings/api-keys', title: 'API keys', active: 'API keys' },
] as const;

function healthOk() {
  server.use(http.get(apiUrl('/actuator/health'), () => HttpResponse.json({ status: 'UP' })));
}

/** Enough of the API for every page to load (lists empty). */
function apiOk() {
  healthOk();
  server.use(
    http.get(apiUrl('/v1/tenant'), () => HttpResponse.json(TENANT)),
    http.get(apiUrl('/v1/shipments/summary'), () => HttpResponse.json({
      totalShipments: 0,
      byState: { PENDING: 0, LABEL_CREATED: 0, IN_TRANSIT: 0, OUT_FOR_DELIVERY: 0, DELIVERY_FAILED: 0, EXCEPTION: 0, RETURNING: 0, DELIVERED: 0, RETURNED: 0, CANCELLED: 0 },
      withExpectedDelivery: 0,
      withIgnoredEvents: 0,
    })),
    http.get(apiUrl('/v1/shipments'), () => HttpResponse.json({ ...EMPTY_PAGE, sort: 'createdAt,desc' })),
    http.get(apiUrl('/v1/exceptions'), () => HttpResponse.json(EMPTY_PAGE)),
    http.get(apiUrl('/v1/api-keys'), () => HttpResponse.json([KEY])),
  );
}

function heading() {
  return screen.getByRole('heading', { level: 1 });
}

function sidebar() {
  return screen.getByRole('complementary', { name: 'Main navigation' });
}

function prompt() {
  return screen.queryByRole('region', { name: 'Connection required' });
}

// The analytics page is a lazy route (its code loads before the navigation completes, with or without a key); load
// its module once up front so navigating to it is not a race against the first transform of the chart library.
beforeAll(async () => {
  await import('../features/analytics/AnalyticsPage.tsx');
}, 30_000);

describe('navigation without a connected key', () => {
  it('opens every sidebar destination at its own address, with a connection prompt instead of redirecting', async () => {
    healthOk();
    const user = userEvent.setup();
    const { router } = renderApp('/settings/connection');
    expect(heading()).toHaveTextContent('API configuration');

    for (const { label, path, heading: title } of SIDEBAR) {
      await user.click(within(sidebar()).getByRole('link', { name: label }));
      // The router's location changes before React has drawn the new page: wait for both.
      await waitFor(() => {
        expect(router.state.location.pathname).toBe(path);
        expect(heading()).toHaveTextContent(title);
      });
      expect(document.title).toBe(`${title} · LogiPulse`);
      expect(within(sidebar()).getByRole('link', { name: label })).toHaveAttribute('aria-current', 'page');
      expect(prompt()).toHaveTextContent(`Connect an API key to view ${title}`);
    }

    await user.click(within(sidebar()).getByRole('link', { name: 'API configuration' }));
    expect(router.state.location.pathname).toBe('/settings/connection');
    expect(heading()).toHaveTextContent('API configuration');
    expect(prompt()).not.toBeInTheDocument();
    expect(screen.getByLabelText('API key')).toBeInTheDocument();
  });

  it.each(KEYED_PAGES)('direct address and reload of $path keep the address and show the prompt', async ({ path, title, active }) => {
    // A reload of a tab without a key is the same as opening the address directly.
    for (let load = 0; load < 2; load++) {
      const { router, unmount } = renderApp(path);
      expect(await screen.findByRole('heading', { level: 1 })).toHaveTextContent(title);
      expect(`${router.state.location.pathname}${router.state.location.search}`).toBe(path);
      expect(within(sidebar()).getByRole('link', { name: active })).toHaveAttribute('aria-current', 'page');
      expect(prompt()).toHaveTextContent(`Connect an API key to view ${title}`);
      expect(within(prompt()!).getByRole('link', { name: 'Go to API configuration' })).toHaveAttribute('href', '/settings/connection');
      unmount();
    }
  });

  it('sends / to the overview, which shows the prompt', () => {
    const { router } = renderApp('/');
    expect(router.state.location.pathname).toBe('/overview');
    expect(heading()).toHaveTextContent('Overview');
    expect(prompt()).toBeInTheDocument();
  });

  it('explains how to get the first key only on the API-keys page', () => {
    const keys = renderApp('/settings/api-keys');
    const help = screen.getByRole('region', { name: 'No API key yet?' });
    expect(help).toHaveTextContent('cannot be created on this page');
    expect(help).toHaveTextContent('-Dspring-boot.run.profiles=bootstrap');
    expect(help).not.toHaveTextContent(/lp_[0-9a-f]{8}_/); // no key material, only the command
    keys.unmount();

    renderApp('/shipments');
    expect(screen.queryByRole('region', { name: 'No API key yet?' })).not.toBeInTheDocument();
  });

  it('still shows the not-found page for unknown addresses', () => {
    renderApp('/no-such-page');
    expect(heading()).toHaveTextContent('Page not found');
    expect(prompt()).not.toBeInTheDocument();
  });

  it('connects from the prompt and comes back to the same page and filters', async () => {
    apiOk();
    const user = userEvent.setup();
    const { router } = renderApp('/shipments?state=IN_TRANSIT');

    await user.click(within(prompt()!).getByRole('link', { name: 'Go to API configuration' }));
    expect(router.state.location.pathname).toBe('/settings/connection');
    await user.type(screen.getByLabelText('API key'), TEST_API_KEY);
    await user.click(screen.getByRole('button', { name: 'Connect' }));

    // Wait for the page itself, not only the router's location (which changes before React draws the page).
    await waitFor(() => expect(heading()).toHaveTextContent('Shipments'));
    expect(router.state.location.pathname).toBe('/shipments');
    expect(router.state.location.search).toBe('?state=IN_TRANSIT');
    expect(prompt()).not.toBeInTheDocument();
    expect(await screen.findByText('No shipments match these filters')).toBeInTheDocument();
  });

  it('replaces a page with the prompt in place when the API rejects the key', async () => {
    apiOk();
    server.use(http.get(apiUrl('/v1/exceptions'), () => HttpResponse.json(
      { type: 'about:blank', title: 'Unauthorized', status: 401, detail: 'A valid API key is required in the X-API-Key header.' },
      { status: 401, headers: { 'Content-Type': 'application/problem+json' } },
    )));
    const keyStore = connectedKeyStore();
    const { router } = renderApp('/exceptions', { keyStore });

    expect(await screen.findByText(/The API rejected the stored key/)).toBeInTheDocument();
    expect(router.state.location.pathname).toBe('/exceptions');
    expect(keyStore.get()).toBeNull();
    expect(prompt()).toHaveTextContent('Connect an API key to view Exceptions');
  });
});

describe('navigation with a connected key', () => {
  it('opens the real page for every sidebar link', async () => {
    apiOk();
    const user = userEvent.setup();
    const { router, queryClient } = renderApp('/settings/connection', { keyStore: connectedKeyStore() });

    for (const { label, path, heading: title } of SIDEBAR) {
      await user.click(within(sidebar()).getByRole('link', { name: label }));
      await waitFor(() => expect(router.state.location.pathname).toBe(path));
      await waitFor(() => expect(heading()).toHaveTextContent(title));
      expect(within(sidebar()).getByRole('link', { name: label })).toHaveAttribute('aria-current', 'page');
      expect(prompt()).not.toBeInTheDocument();
    }
    expect(await screen.findByRole('table', { name: 'API keys' })).toBeInTheDocument();

    await user.click(within(sidebar()).getByRole('link', { name: 'API configuration' }));
    expect(heading()).toHaveTextContent('API configuration');
    expect(await screen.findByText('Acme Logistics', { selector: 'dd' })).toBeInTheDocument();
    await waitFor(() => expect(queryClient.isFetching()).toBe(0));
  });

  it.each(SIDEBAR)('direct address and reload of $path open the real page', async ({ path, heading: title }) => {
    apiOk();
    // A connected tab keeps its key in session storage, so a reload starts connected (connectedKeyStore).
    for (let load = 0; load < 2; load++) {
      const { router, queryClient, unmount } = renderApp(path, { keyStore: connectedKeyStore() });
      await waitFor(() => expect(heading()).toHaveTextContent(title));
      expect(router.state.location.pathname).toBe(path);
      expect(prompt()).not.toBeInTheDocument();
      await waitFor(() => expect(queryClient.isFetching()).toBe(0));
      unmount();
    }
  });
});
