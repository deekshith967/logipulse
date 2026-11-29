import { Navigate, Outlet, useLocation } from 'react-router';
import { useApiConnection } from './connection.ts';

/** Where the guard sends the user, remembering where they wanted to go. */
export interface ConnectRedirectState {
  from?: { pathname: string; search: string };
}

/**
 * Pages that call the API need a key: without one, go to the API configuration page and come back afterwards.
 * Only the path and query string are remembered (never anything key-related).
 */
export function RequireApiKey() {
  const { isConnected } = useApiConnection();
  const location = useLocation();
  if (!isConnected) {
    const state: ConnectRedirectState = { from: { pathname: location.pathname, search: location.search } };
    return <Navigate to="/settings/connection" replace state={state} />;
  }
  return <Outlet />;
}
