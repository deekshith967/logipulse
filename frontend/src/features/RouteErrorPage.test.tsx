import { render, screen } from '@testing-library/react';
import { createMemoryRouter, RouterProvider } from 'react-router';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { isChunkLoadError } from '../lib/chunkLoadError.ts';
import { RouteErrorPage } from './RouteErrorPage.tsx';

function Broken(): never {
  throw new Error('Boom: internal detail that must not be shown');
}

describe('RouteErrorPage', () => {
  // React reports the caught render error on the console; keep the test output readable.
  afterEach(() => vi.restoreAllMocks());

  it('replaces the developer screen with a plain message, a reload and a way back, without error details', async () => {
    vi.spyOn(console, 'error').mockImplementation(() => {});
    const router = createMemoryRouter([{ path: '/', element: <Broken />, errorElement: <RouteErrorPage /> }]);
    render(<RouterProvider router={router} />);

    expect(await screen.findByRole('heading', { level: 1, name: 'Something went wrong' })).toBeInTheDocument();
    expect(screen.getByRole('alert')).toHaveTextContent('Reloading usually helps');
    expect(screen.getByRole('button', { name: 'Reload' })).toBeInTheDocument();
    expect(screen.getByRole('link', { name: 'Go to the overview' })).toHaveAttribute('href', '/overview');
    expect(document.body).not.toHaveTextContent('internal detail');
    expect(document.title).toBe('Something went wrong · LogiPulse');
  });

  it('explains a page whose code could not be loaded (a newer version was deployed)', async () => {
    const router = createMemoryRouter([{
      path: '/',
      lazy: () => Promise.reject(new TypeError('Failed to fetch dynamically imported module: http://localhost/assets/AnalyticsPage-abc123.js')),
      errorElement: <RouteErrorPage />,
    }]);
    render(<RouterProvider router={router} />);

    expect(await screen.findByRole('heading', { level: 1, name: 'A newer version of LogiPulse is available' })).toBeInTheDocument();
    expect(screen.getByRole('alert')).toHaveTextContent('Reload to get the latest version');
    expect(document.body).not.toHaveTextContent('AnalyticsPage-abc123');
  });

  it('recognises the common browser messages for a missing lazily loaded chunk, and nothing else', () => {
    expect(isChunkLoadError(new TypeError('Failed to fetch dynamically imported module: /x.js'))).toBe(true); // Chromium
    expect(isChunkLoadError(new TypeError('error loading dynamically imported module: /x.js'))).toBe(true); // Firefox
    expect(isChunkLoadError(new TypeError('Importing a module script failed.'))).toBe(true); // Safari
    expect(isChunkLoadError(Object.assign(new Error('Loading chunk 3 failed'), { name: 'ChunkLoadError' }))).toBe(true);
    expect(isChunkLoadError(new Error('Cannot read properties of undefined'))).toBe(false);
    expect(isChunkLoadError('not an error')).toBe(false);
  });
});
