import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { beforeAll, describe, expect, it } from 'vitest';
import { apiUrl, server } from '../test/server.ts';
import { connectedKeyStore, renderApp, TEST_API_KEY } from '../test/utils.tsx';

const TENANT = { id: 't-1', name: 'Acme Logistics', createdAt: '2026-01-01T00:00:00Z' };

function tenantOk() {
  server.use(
    http.get(apiUrl('/v1/tenant'), () => HttpResponse.json(TENANT)),
    // The shipments page (F4) loads its list as soon as it opens.
    http.get(apiUrl('/v1/shipments'), () => HttpResponse.json({ content: [], page: 0, size: 20, totalElements: 0, totalPages: 0, sort: 'createdAt,desc' })),
    // The overview (F7) loads the summary; this must come before the /v1/shipments/:ref handler below.
    http.get(apiUrl('/v1/shipments/summary'), () => HttpResponse.json({
      totalShipments: 0,
      byState: { PENDING: 0, LABEL_CREATED: 0, IN_TRANSIT: 0, OUT_FOR_DELIVERY: 0, DELIVERY_FAILED: 0, EXCEPTION: 0, RETURNING: 0, DELIVERED: 0, RETURNED: 0, CANCELLED: 0 },
      withExpectedDelivery: 0,
      withIgnoredEvents: 0,
    })),
    // The shipment detail page (F5) loads the shipment and its timeline.
    http.get(apiUrl('/v1/shipments/:ref'), ({ params }) => HttpResponse.json({
      shipmentId: 's-1', shipmentRef: params.ref, state: 'IN_TRANSIT', stateSince: '2026-09-01T10:00:00Z', expectedDeliveryAt: null,
      firstOccurredAt: '2026-09-01T09:00:00Z', lastOccurredAt: '2026-09-01T10:00:00Z', eventCount: 1, ignoredEventCount: 0,
      createdAt: '2026-09-01T09:05:00Z', updatedAt: '2026-09-01T10:05:00Z',
    })),
    http.get(apiUrl('/v1/shipments/:ref/timeline'), ({ params }) => HttpResponse.json({ shipmentId: 's-1', shipmentRef: params.ref, eventCount: 0, events: [] })),
    // The exceptions page (F6) loads its list as soon as it opens.
    http.get(apiUrl('/v1/exceptions'), () => HttpResponse.json({ content: [], page: 0, size: 20, totalElements: 0, totalPages: 0 })),
  );
}

function heading() {
  return screen.getByRole('heading', { level: 1 });
}

describe('routing and the key guard', () => {
  // The analytics page is a lazy route; load its module once up front (the chart library takes a few seconds to
  // transform on first import), so navigating to it in a test is not a race against that.
  beforeAll(async () => {
    await import('../features/analytics/AnalyticsPage.tsx');
  }, 30_000);

  it('shows an unconnected visitor a prompt at the same address, and comes back after connecting', async () => {
    server.use(http.get(apiUrl('/actuator/health'), () => HttpResponse.json({ status: 'UP' })));
    tenantOk();
    const user = userEvent.setup();
    const { router } = renderApp('/shipments?state=IN_TRANSIT');

    expect(heading()).toHaveTextContent('Shipments');
    expect(router.state.location.pathname).toBe('/shipments');
    await user.click(screen.getByRole('link', { name: 'Go to API configuration' }));
    expect(heading()).toHaveTextContent('API configuration');

    await user.type(screen.getByLabelText('API key'), TEST_API_KEY);
    await user.click(screen.getByRole('button', { name: 'Connect' }));

    await waitFor(() => expect(heading()).toHaveTextContent('Shipments'));
    expect(router.state.location.pathname).toBe('/shipments');
    expect(router.state.location.search).toBe('?state=IN_TRANSIT');
    // Let the page's list request finish inside this test; otherwise it can land after cleanup and be reported
    // as an unhandled request in the next test.
    expect(await screen.findByText('No shipments match these filters')).toBeInTheDocument();
  });

  it('redirects / to the overview and marks the current page in the navigation', async () => {
    tenantOk();
    const { router } = renderApp('/', { keyStore: connectedKeyStore() });

    expect(heading()).toHaveTextContent('Overview');
    expect(router.state.location.pathname).toBe('/overview');
    expect(document.title).toBe('Overview · LogiPulse');
    const sidebar = screen.getByRole('complementary', { name: 'Main navigation' });
    expect(within(sidebar).getByRole('link', { name: 'Overview' })).toHaveAttribute('aria-current', 'page');
    expect(within(sidebar).getByRole('link', { name: 'Shipments' })).not.toHaveAttribute('aria-current');
    expect(await within(sidebar).findByText('Acme Logistics')).toBeInTheDocument();
  });

  it('navigates with the sidebar and keeps the section active on detail pages', async () => {
    tenantOk();
    const user = userEvent.setup();
    const { router } = renderApp('/overview', { keyStore: connectedKeyStore() });
    const sidebar = screen.getByRole('complementary', { name: 'Main navigation' });

    await user.click(within(sidebar).getByRole('link', { name: 'Exceptions' }));
    expect(heading()).toHaveTextContent('Exceptions');

    await router.navigate('/shipments/SHP%20100');
    await waitFor(() => expect(heading()).toHaveTextContent('Shipment SHP 100'));
    expect(within(sidebar).getByRole('link', { name: 'Shipments' })).toHaveAttribute('aria-current', 'page');
  });

  it('shows a not-found page for unknown addresses', () => {
    tenantOk();
    renderApp('/no-such-page', { keyStore: connectedKeyStore() });
    expect(heading()).toHaveTextContent('Page not found');
    expect(screen.getByRole('link', { name: 'Go to the overview' })).toHaveAttribute('href', '/overview');
  });

  it('opens the mobile navigation drawer, closes it with Escape, and closes it after navigating', async () => {
    tenantOk();
    const user = userEvent.setup();
    const { queryClient } = renderApp('/overview', { keyStore: connectedKeyStore() });

    await user.click(screen.getByRole('button', { name: 'Open navigation' }));
    const drawer = screen.getByRole('dialog', { name: 'Navigation' });
    expect(screen.getByRole('button', { name: 'Close navigation' })).toHaveAttribute('aria-expanded', 'true');
    expect(drawer).toContainElement(document.activeElement as HTMLElement); // focus moved into the drawer
    expect(within(drawer).getByRole('link', { name: 'LogiPulse' })).toHaveFocus();

    await user.keyboard('{Escape}');
    expect(screen.queryByRole('dialog', { name: 'Navigation' })).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Open navigation' })).toHaveFocus();

    await user.click(screen.getByRole('button', { name: 'Open navigation' }));
    await user.click(within(screen.getByRole('dialog', { name: 'Navigation' })).getByRole('link', { name: 'Analytics' }));
    // The analytics page is loaded on first visit.
    await waitFor(() => expect(heading()).toHaveTextContent('Analytics'));
    expect(screen.queryByRole('dialog', { name: 'Navigation' })).not.toBeInTheDocument();
    // Its requests are queued (a few at a time); let them all finish inside this test.
    await waitFor(() => expect(queryClient.isFetching()).toBe(0));
  });
});
