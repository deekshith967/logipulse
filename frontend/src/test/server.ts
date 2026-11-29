import { setupServer } from 'msw/node';

/**
 * Mock API for tests. Each test registers the handlers it needs with `server.use(...)`; any request without a
 * handler fails the test (onUnhandledFrame: 'error'), which also proves when a request was NOT sent.
 */
export const server = setupServer();

/** Absolute URL of an API path as the client builds it in jsdom (origin http://localhost:3000). */
export function apiUrl(path: string): string {
  return new URL(path, window.location.origin).toString();
}
