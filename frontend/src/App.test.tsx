import { render, screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import App from './App.tsx';

describe('App scaffold', () => {
  it('renders the dashboard heading and the main navigation', () => {
    render(<App />);

    expect(screen.getByRole('heading', { level: 1, name: 'LogiPulse dashboard' })).toBeInTheDocument();
    const navigation = screen.getByRole('complementary', { name: 'Main navigation' });
    for (const label of ['Overview', 'Shipments', 'Exceptions', 'Analytics', 'API configuration']) {
      expect(navigation).toHaveTextContent(label);
    }
  });
});
