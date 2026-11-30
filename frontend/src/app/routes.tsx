import { Navigate, type RouteObject } from 'react-router';
import { RequireApiKey, type PageHandle } from '../auth/RequireApiKey.tsx';
import { AppShell } from '../components/layout/AppShell.tsx';
import { ExceptionDetailDrawer } from '../features/exceptions/ExceptionDetailDrawer.tsx';
import { ExceptionsPage } from '../features/exceptions/ExceptionsPage.tsx';
import { NotFoundPage } from '../features/NotFoundPage.tsx';
import { RouteErrorPage } from '../features/RouteErrorPage.tsx';
import { OverviewPage } from '../features/overview/OverviewPage.tsx';
import { ApiKeysPage } from '../features/settings/apiKeys/ApiKeysPage.tsx';
import { ConnectionPage } from '../features/settings/ConnectionPage.tsx';
import { ShipmentDetailPage } from '../features/shipments/detail/ShipmentDetailPage.tsx';
import { ShipmentsPage } from '../features/shipments/ShipmentsPage.tsx';

/**
 * All routes. Page URLs carry only navigation state (filters, refs, ids), never an API key. Pages that call the API
 * sit under RequireApiKey, which shows a connection prompt in their place while no key is connected (the address
 * stays); the API configuration page is always reachable.
 */
export const appRoutes: RouteObject[] = [
  {
    element: <AppShell />,
    // Any error while rendering or loading a page (including a lazily loaded page whose code is gone after a deploy).
    errorElement: <RouteErrorPage />,
    children: [
      { index: true, element: <Navigate to="/overview" replace /> },
      { path: 'settings/connection', element: <ConnectionPage /> },
      {
        element: <RequireApiKey />,
        children: [
          { path: 'overview', element: <OverviewPage />, handle: { title: 'Overview' } satisfies PageHandle },
          { path: 'shipments', element: <ShipmentsPage />, handle: { title: 'Shipments' } satisfies PageHandle },
          { path: 'shipments/:shipmentRef', element: <ShipmentDetailPage />, handle: { title: 'Shipment details' } satisfies PageHandle },
          {
            path: 'exceptions',
            element: <ExceptionsPage />,
            handle: { title: 'Exceptions' } satisfies PageHandle,
            children: [{ path: ':exceptionId', element: <ExceptionDetailDrawer /> }],
          },
          { path: 'settings/api-keys', element: <ApiKeysPage />, handle: { title: 'API keys', firstKeyHelp: true } satisfies PageHandle },
          // Loaded on first visit, so the chart library stays out of the main bundle.
          {
            path: 'analytics',
            handle: { title: 'Analytics' } satisfies PageHandle,
            lazy: async () => ({ Component: (await import('../features/analytics/AnalyticsPage.tsx')).AnalyticsPage }),
          },
        ],
      },
      { path: '*', element: <NotFoundPage /> },
    ],
  },
];
