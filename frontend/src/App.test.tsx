import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';
import App from './App.tsx';
import { apiUrl, server } from './test/server.ts';

describe('App', () => {
  it('boots with the browser router and, without a key, opens the overview with a connection prompt', async () => {
    server.use(http.get(apiUrl('/actuator/health'), () => HttpResponse.json({ status: 'UP' })));
    render(<App />);

    expect(await screen.findByRole('heading', { level: 1, name: 'Overview' })).toBeInTheDocument();
    expect(window.location.pathname).toBe('/overview');
    expect(screen.getByRole('region', { name: 'Connection required' })).toBeInTheDocument();
    const sidebar = screen.getByRole('complementary', { name: 'Main navigation' });
    for (const label of ['Overview', 'Shipments', 'Exceptions', 'Analytics', 'API keys', 'API configuration']) {
      expect(sidebar).toHaveTextContent(label);
    }
    expect(sidebar).toHaveTextContent('Not connected');

    await userEvent.setup().click(screen.getByRole('link', { name: 'Go to API configuration' }));
    expect(window.location.pathname).toBe('/settings/connection');
    expect(await screen.findByText('Online')).toBeInTheDocument();
  });
});
