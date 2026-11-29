import '@testing-library/jest-dom/vitest';
import { cleanup } from '@testing-library/react';
import { afterAll, afterEach, beforeAll } from 'vitest';
import { server } from './server.ts';

/**
 * Requests that reached the mock API without a handler. MSW's 'error' strategy only fails the request itself (which
 * the app may handle gracefully), so each test also fails explicitly if any request was unexpected: this is what lets
 * tests prove that a request was NOT sent.
 */
const unhandledRequests: string[] = [];

beforeAll(() => {
  server.listen({
    async onUnhandledFrame({ frame, defaults }) {
      const describe = (frame as { getUnhandledMessage?: () => Promise<string> }).getUnhandledMessage;
      unhandledRequests.push(describe ? await describe.call(frame) : 'unhandled request');
      defaults.error();
    },
  });
});

afterEach(() => {
  cleanup();
  server.resetHandlers();
  window.sessionStorage.clear();
  window.localStorage.clear();
  if (unhandledRequests.length > 0) {
    const requests = unhandledRequests.splice(0);
    throw new Error(`Unexpected API request(s) without a handler:\n${requests.join('\n')}`);
  }
});

afterAll(() => {
  server.close();
});
