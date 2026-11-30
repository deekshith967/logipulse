import { clsx } from 'clsx';
import type { ReactNode } from 'react';
import { Link } from 'react-router';
import { formatNumber } from '../../lib/format.ts';
import { Skeleton } from './States.tsx';

interface StatTileProps {
  label: string;
  /** A count (formatted here) or ready-made text such as "92%" or "2 d 4 h"; undefined while loading or unavailable. */
  value: number | string | undefined;
  /** The figure could not be loaded; the card that owns the request shows the error and its retry. */
  unavailable?: boolean;
  /** The figure is from an earlier load: its latest refresh failed. The page explains; the tile only marks it. */
  stale?: boolean;
  /** A short line under the figure. */
  detail?: ReactNode;
  /** Where the tile leads (e.g. the filtered list behind the number). */
  to?: string;
  /** Draws attention when the figure needs action (e.g. active exceptions above zero). */
  attention?: boolean;
  className?: string;
}

/** One headline number. The figure is plain text in ink colours; an attention state adds a coloured top rule. */
export function StatTile({ label, value, unavailable = false, stale = false, detail, to, attention, className: extraClass }: StatTileProps) {
  const body = (
    <>
      <p className="text-sm font-medium text-slate-500">{label}</p>
      {unavailable ? (
        <>
          <p className="mt-1 text-3xl font-semibold tracking-tight text-slate-400" aria-hidden="true">–</p>
          <p className="mt-1 text-xs text-slate-500">Not available right now</p>
        </>
      ) : value === undefined ? (
        <Skeleton className="mt-2 h-8 w-20" />
      ) : (
        <div className="mt-1 flex items-center gap-2">
          <p className="text-3xl font-semibold tracking-tight text-slate-900 tabular-nums">{typeof value === 'number' ? formatNumber(value) : value}</p>
          {stale && (
            <span className="rounded px-1.5 py-0.5 text-[11px] leading-4 font-medium text-amber-800 ring-1 ring-amber-300 ring-inset">
              Stale
            </span>
          )}
        </div>
      )}
      {detail && !unavailable && <p className="mt-1 text-xs text-slate-500">{detail}</p>}
    </>
  );
  const className = clsx(
    'block rounded-xl border border-slate-200 bg-white px-4 py-4 shadow-sm sm:px-5',
    attention && 'border-t-4 border-t-red-500',
    extraClass,
    to && 'motion-safe:transition-colors hover:border-slate-300 hover:bg-slate-50 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-blue-600',
  );
  return to ? <Link to={to} className={className}>{body}</Link> : <div className={className}>{body}</div>;
}
