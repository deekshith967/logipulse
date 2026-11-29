import { render, screen } from '@testing-library/react';
import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';
import App from './App.tsx';
import { apiUrl, server } from './test/server.ts';

describe('App', () => {
  it('renders the shell with the API configuration page while not connected', async () => {
    server.use(http.get(apiUrl('/actuator/health'), () => HttpResponse.json({ status: 'UP' })));
    render(<App />);

    expect(screen.getByRole('heading', { level: 1, name: 'API configuration' })).toBeInTheDocument();
    const navigation = screen.getByRole('complementary', { name: 'Main navigation' });
    for (const label of ['Overview', 'Shipments', 'Exceptions', 'Analytics', 'API configuration']) {
      expect(navigation).toHaveTextContent(label);
    }
    expect(navigation).toHaveTextContent('Not connected');
    expect(await screen.findByText('Online')).toBeInTheDocument();
  });
});
