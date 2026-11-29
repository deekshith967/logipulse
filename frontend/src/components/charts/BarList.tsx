import { clsx } from 'clsx';
import type { ReactNode } from 'react';
import { Link } from 'react-router';
import { formatNumber } from '../../lib/format.ts';

export interface BarListItem {
  key: string;
  label: ReactNode;
  value: number;
  /** The list or page behind this row. */
  to?: string;
}

interface BarListProps {
  items: BarListItem[];
  /** Accessible name of the list. */
  label: string;
  /** Show each row's share of the total next to its figure. */
  showShare?: boolean;
}

/**
 * A part-to-whole comparison as one bar per row (name, bar, figure), bars on a shared baseline in a single hue and
 * scaled to the largest row. Rows share one grid (subgrid), so every track has the same length whatever the width of
 * each row's figure; otherwise equal values would draw unequal bars. Rows keep the order they are given (e.g. a lifecycle order). The figures are printed,
 * so the list is its own text equivalent; zero rows stay visible but recede.
 */
export function BarList({ items, label, showShare = false }: BarListProps) {
  const max = Math.max(...items.map((item) => item.value), 0);
  const total = items.reduce((sum, item) => sum + item.value, 0);

  return (
    <ul aria-label={label} className="grid grid-cols-[minmax(5.5rem,auto)_minmax(3rem,1fr)_auto] gap-y-1 sm:grid-cols-[minmax(7rem,auto)_minmax(4rem,1fr)_auto]">
      {items.map((item) => {
        const width = max === 0 ? 0 : Math.max((item.value / max) * 100, item.value > 0 ? 2 : 0);
        const share = total === 0 ? 0 : Math.round((item.value / total) * 100);
        const row = (
          <>
            <span className={clsx('text-sm', item.value === 0 ? 'text-slate-500' : 'text-slate-700')}>{item.label}</span>
            <span aria-hidden="true" className="h-2 rounded-full bg-slate-100">
              <span className="block h-2 rounded-full bg-[#2a78d6]" style={{ width: `${width}%` }} />
            </span>
            <span className={clsx('text-right text-sm whitespace-nowrap tabular-nums', item.value === 0 ? 'text-slate-500' : 'font-medium text-slate-900')}>
              {formatNumber(item.value)}
              {showShare && <span className="ml-1.5 inline-block w-10 text-xs font-normal text-slate-500">{share}%</span>}
            </span>
          </>
        );
        const rowClass = 'col-span-3 grid grid-cols-subgrid items-center gap-x-3 rounded-md px-2 py-1.5';
        return (
          <li key={item.key} className="col-span-3 grid grid-cols-subgrid">
            {item.to ? (
              <Link to={item.to} className={clsx(rowClass, 'hover:bg-slate-50 focus-visible:outline-2 focus-visible:outline-blue-600')}>{row}</Link>
            ) : (
              <div className={rowClass}>{row}</div>
            )}
          </li>
        );
      })}
    </ul>
  );
}
