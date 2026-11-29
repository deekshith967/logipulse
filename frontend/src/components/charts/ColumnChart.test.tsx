import { render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ColumnChart } from './ColumnChart.tsx';

const categories = [
  { label: 'Mon', fullLabel: 'Monday' },
  { label: 'Tue', fullLabel: 'Tuesday' },
  { label: 'Wed', fullLabel: 'Wednesday' },
];

describe('ColumnChart', () => {
  // jsdom has no ResizeObserver and no layout: report a fixed width so the chart draws.
  beforeEach(() => {
    vi.stubGlobal('ResizeObserver', class {
      readonly callback: ResizeObserverCallback;
      constructor(callback: ResizeObserverCallback) { this.callback = callback; }
      observe() { this.callback([{ contentRect: { width: 600 } } as ResizeObserverEntry], this as unknown as ResizeObserver); }
      disconnect() {}
      unobserve() {}
    });
  });
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('draws one column per non-zero value, hidden from assistive technology', () => {
    const { container } = render(
      <ColumnChart label="Deliveries per day" valueLabel="Delivered" categories={categories} series={[{ key: 'd', label: 'Delivered', color: '#2a78d6' }]} values={[[4, 0, 2]]} />,
    );
    expect(container.querySelector('svg')).not.toBeNull();
    expect(container.querySelector('svg')!.closest('[aria-hidden="true"]')).not.toBeNull();
    expect(container.querySelectorAll('.recharts-bar-rectangle path')).toHaveLength(2);
    expect(screen.queryByRole('list', { name: /legend/ })).not.toBeInTheDocument(); // one series: the card title names it
  });

  it('stacks several series with a legend carrying each total, and switches to an exact table', async () => {
    const user = userEvent.setup();
    const { container } = render(
      <ColumnChart
        label="Exceptions per day"
        valueLabel="Opened"
        categories={categories}
        series={[{ key: 'a', label: 'Stalled', color: '#2a78d6' }, { key: 'b', label: 'Late', color: '#eb6834' }]}
        values={[[1, 0, 3], [2, 1, 0]]}
      />,
    );
    expect(within(screen.getByRole('list', { name: 'Exceptions per day: legend' })).getAllByRole('listitem').map((li) => li.textContent)).toEqual(['Stalled4', 'Late3']);
    expect(container.querySelectorAll('.recharts-bar-rectangle path')).toHaveLength(4);

    const toggle = screen.getByRole('button', { name: 'View as table' });
    expect(toggle).toHaveAttribute('aria-pressed', 'false');
    await user.click(toggle);
    expect(screen.getByRole('button', { name: 'View as chart' })).toHaveAttribute('aria-pressed', 'true');
    const table = screen.getByRole('table', { name: 'Exceptions per day' });
    expect(within(table).getAllByRole('row').map((row) => row.textContent)).toEqual([
      'PeriodStalledLateTotal', 'Monday123', 'Tuesday011', 'Wednesday303',
    ]);
    expect(container.querySelector('svg.recharts-surface')).toBeNull();
  });
});
