import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it, vi } from 'vitest';
import { ApiError } from '../api/errors.ts';
import { EXCEPTION_STATUSES, EXCEPTION_TYPES, SHIPMENT_STATES } from '../api/types.ts';
import {
  EXCEPTION_STATUS_LABELS,
  EXCEPTION_TYPE_LABELS,
  SHIPMENT_STATE_LABELS,
  SHIPMENT_STATE_STYLES,
} from '../lib/constants.ts';
import { ExceptionStatusBadge, ExceptionTypeBadge, ShipmentStateBadge } from './status/StatusBadges.tsx';
import { EmptyState, ErrorState, LoadingState } from './ui/States.tsx';

describe('status badges', () => {
  it('give every shipment state a text label, its API value as tooltip and a distinct colour', () => {
    for (const state of SHIPMENT_STATES) {
      const { unmount } = render(<ShipmentStateBadge state={state} />);
      const badge = screen.getByText(SHIPMENT_STATE_LABELS[state]);
      expect(badge).toHaveAttribute('title', state);
      unmount();
    }
    expect(new Set(Object.values(SHIPMENT_STATE_STYLES)).size).toBe(SHIPMENT_STATES.length);
  });

  it('label every exception type and status', () => {
    for (const type of EXCEPTION_TYPES) {
      const { unmount } = render(<ExceptionTypeBadge type={type} />);
      expect(screen.getByText(EXCEPTION_TYPE_LABELS[type])).toHaveAttribute('title', type);
      unmount();
    }
    for (const status of EXCEPTION_STATUSES) {
      const { unmount } = render(<ExceptionStatusBadge status={status} />);
      expect(screen.getByText(EXCEPTION_STATUS_LABELS[status])).toHaveAttribute('title', status);
      unmount();
    }
  });
});

describe('loading, empty and error states', () => {
  it('announces loading', () => {
    render(<LoadingState label="Loading shipments" />);
    expect(screen.getByRole('status', { name: 'Loading shipments' })).toBeInTheDocument();
  });

  it('shows an empty state with its action', () => {
    render(<EmptyState title="No shipments yet" description="Ingest events to create shipments." action={<button type="button">Refresh</button>} />);
    expect(screen.getByText('No shipments yet')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Refresh' })).toBeInTheDocument();
  });

  it("shows the backend's message and retries server errors", async () => {
    const onRetry = vi.fn();
    render(<ErrorState error={new ApiError('http', 503, 'Service Unavailable', 'The LogiPulse API is not reachable.')} onRetry={onRetry} />);
    expect(screen.getByRole('alert')).toHaveTextContent('The LogiPulse API is not reachable.');
    await userEvent.setup().click(screen.getByRole('button', { name: 'Try again' }));
    expect(onRetry).toHaveBeenCalledTimes(1);
  });

  it('presents a 404 as not found, without a retry', () => {
    render(<ErrorState error={new ApiError('http', 404, 'Not Found', 'Shipment not found.')} onRetry={vi.fn()} notFoundTitle="Shipment not found" />);
    expect(screen.getByText('Shipment not found')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Try again' })).not.toBeInTheDocument();
  });
});
