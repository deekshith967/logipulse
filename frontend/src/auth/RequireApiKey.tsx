import { Outlet } from 'react-router';
import { ConnectionRequired } from './ConnectionRequired.tsx';
import { useApiConnection } from './connection.ts';

/** Where the connection page returns to after connecting (set by the "Go to API configuration" link). */
export interface ConnectRedirectState {
  from?: { pathname: string; search: string };
}

/** Route `handle` of every page under the guard: the page's name, shown in the connection prompt. */
export interface PageHandle {
  title: string;
  /** Also explain how a tenant gets its first key (the API-key page cannot create it without a key). */
  firstKeyHelp?: boolean;
}

/**
 * Pages that call the API need a key. Without one, the page's address stays as it is and a connection prompt is shown
 * in its place, so navigation, the active sidebar item and a reload all keep working; the page itself (and with it
 * every API request it would make) is not rendered until a key is connected.
 */
export function RequireApiKey() {
  const { isConnected } = useApiConnection();
  return isConnected ? <Outlet /> : <ConnectionRequired />;
}
