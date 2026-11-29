import { render, screen } from '@testing-library/react';
import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';
import App from './App.tsx';
import { apiUrl, server } from './test/server.ts';

describe('App', () => {
  it('boots with the browser router and, without a key, opens the API configuration page', async () => {
    server.use(http.get(apiUrl('/actuator/health'), () => HttpResponse.json({ status: 'UP' })));
    render(<App />);

    expect(await screen.findByRole('heading', { level: 1, name: 'API configuration' })).toBeInTheDocument();
    expect(window.location.pathname).toBe('/settings/connection');
    const sidebar = screen.getByRole('complementary', { name: 'Main navigation' });
    for (const label of ['Overview', 'Shipments', 'Exceptions', 'Analytics', 'API configuration']) {
      expect(sidebar).toHaveTextContent(label);
    }
    expect(sidebar).toHaveTextContent('Not connected');
    expect(await screen.findByText('Online')).toBeInTheDocument();
  });
});
