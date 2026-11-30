import { useState } from 'react';
import { Bar, BarChart, CartesianGrid, Tooltip, XAxis, YAxis, type TooltipContentProps } from 'recharts';
import { formatNumber } from '../../lib/format.ts';
import { useElementWidth } from './useElementWidth.ts';

export interface ChartSeries {
  key: string;
  label: string;
  /** A validated categorical colour; text never uses it (labels stay in ink colours). */
  color: string;
}

export interface ChartCategory {
  /** Short axis label. */
  label: string;
  /** Full label for the tooltip and the table. */
  fullLabel: string;
}

interface ColumnChartProps {
  /** What the chart shows; the table caption and the chart's accessible name. */
  label: string;
  /** Name of the counted thing, for the table header and tooltip, e.g. "Shipments". */
  valueLabel: string;
  categories: readonly ChartCategory[];
  series: readonly ChartSeries[];
  /** values[s][c]: series s, category c. */
  values: readonly (readonly number[])[];
  height?: number;
}

/**
 * Columns on one baseline and one axis: a single series, or several stacked (with a legend that also carries each
 * series' total, so identity never rests on colour alone). Hovering a column shows its figures. Every chart has a
 * "View as table" switch with the exact numbers, which is also what assistive technology gets: the drawing itself is
 * hidden from it.
 */
export function ColumnChart({ label, valueLabel, categories, series, values, height = 220 }: ColumnChartProps) {
  const [asTable, setAsTable] = useState(false);
  const [ref, width] = useElementWidth<HTMLDivElement>();
  const stacked = series.length > 1;
  const totals = series.map((_, s) => values[s]!.reduce((sum, v) => sum + v, 0));
  const rows = categories.map((category, c) => ({
    ...category,
    ...Object.fromEntries(series.map((one, s) => [one.key, values[s]![c] ?? 0])),
  }));

  return (
    <figure className="flex flex-col gap-3">
      <div className="flex flex-wrap items-center justify-between gap-x-4 gap-y-2">
        {stacked ? (
          <ul aria-label={`${label}: legend`} className="flex flex-wrap gap-x-4 gap-y-1 text-sm text-slate-700">
            {series.map((one, s) => (
              <li key={one.key} className="flex items-center gap-1.5">
                <span aria-hidden="true" className="size-2.5 rounded-sm" style={{ backgroundColor: one.color }} />
                {one.label}
                <span className="font-medium text-slate-900 tabular-nums">{formatNumber(totals[s]!)}</span>
              </li>
            ))}
          </ul>
        ) : <span />}
        <button
          type="button"
          onClick={() => setAsTable((v) => !v)}
          aria-pressed={asTable}
          className="rounded-md px-2 py-1 text-sm font-medium text-blue-700 hover:bg-slate-50 focus-visible:outline-2 focus-visible:outline-blue-600"
        >
          {asTable ? 'View as chart' : 'View as table'}
        </button>
      </div>

      {asTable ? (
        <div className="max-h-80 overflow-auto rounded-lg border border-slate-200">
          <table className="w-full text-sm">
            <caption className="sr-only">{label}</caption>
            <thead className="sticky top-0 bg-slate-50 text-left text-xs font-medium text-slate-500">
              <tr>
                <th scope="col" className="px-3 py-2">Period</th>
                {series.map((one) => <th key={one.key} scope="col" className="px-3 py-2 text-right">{stacked ? one.label : valueLabel}</th>)}
                {stacked && <th scope="col" className="px-3 py-2 text-right">Total</th>}
              </tr>
            </thead>
            <tbody className="divide-y divide-slate-100">
              {categories.map((category, c) => (
                <tr key={category.fullLabel}>
                  <th scope="row" className="px-3 py-1.5 text-left font-normal text-slate-700">{category.fullLabel}</th>
                  {series.map((one, s) => <td key={one.key} className="px-3 py-1.5 text-right tabular-nums">{formatNumber(values[s]![c] ?? 0)}</td>)}
                  {stacked && <td className="px-3 py-1.5 text-right font-medium tabular-nums">{formatNumber(series.reduce((sum, _, s) => sum + (values[s]![c] ?? 0), 0))}</td>}
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      ) : (
        <div ref={ref} aria-hidden="true" style={{ height }} className="w-full">
          {width > 0 && (
            <BarChart width={width} height={height} data={rows} margin={{ top: 4, right: 4, bottom: 0, left: 0 }} barCategoryGap="20%">
              <CartesianGrid vertical={false} stroke="#e2e8f0" />
              <XAxis dataKey="label" tickLine={false} axisLine={{ stroke: '#cbd5e1' }} tick={{ fontSize: 12, fill: '#64748b' }} minTickGap={12} />
              <YAxis allowDecimals={false} tickLine={false} axisLine={false} tick={{ fontSize: 12, fill: '#64748b' }} width={36} />
              {/* Hover band: slate-50 keeps every series at 3:1 or more while hovered (Late is 3.06:1 on it). */}
              <Tooltip cursor={{ fill: '#f8fafc' }} content={(props) => <ChartTooltip {...props} series={series} valueLabel={valueLabel} />} isAnimationActive={false} />
              {series.map((one, s) => (
                <Bar
                  key={one.key}
                  dataKey={one.key}
                  name={one.label}
                  stackId={stacked ? 'stack' : undefined}
                  fill={one.color}
                  maxBarSize={32}
                  // Rounded data end on the top segment only; a 2px surface gap between stacked segments.
                  radius={!stacked || s === series.length - 1 ? [4, 4, 0, 0] : 0}
                  stroke={stacked ? '#ffffff' : undefined}
                  strokeWidth={stacked ? 2 : 0}
                  isAnimationActive={false}
                />
              ))}
            </BarChart>
          )}
        </div>
      )}
    </figure>
  );
}

function ChartTooltip({ active, payload, series, valueLabel }: TooltipContentProps & { series: readonly ChartSeries[]; valueLabel: string }) {
  if (!active || !payload?.length) {
    return null;
  }
  const row = payload[0]!.payload as ChartCategory & Record<string, number>;
  const total = series.reduce((sum, one) => sum + (row[one.key] ?? 0), 0);
  return (
    <div className="rounded-md border border-slate-200 bg-white px-3 py-2 text-xs shadow-md">
      <p className="mb-1 font-medium text-slate-900">{row.fullLabel}</p>
      {series.length > 1 ? (
        <>
          {series.map((one) => (
            <p key={one.key} className="flex items-center justify-between gap-4 text-slate-700">
              <span className="flex items-center gap-1.5"><span className="size-2 rounded-sm" style={{ backgroundColor: one.color }} />{one.label}</span>
              <span className="tabular-nums">{formatNumber(row[one.key] ?? 0)}</span>
            </p>
          ))}
          <p className="mt-1 flex justify-between gap-4 border-t border-slate-100 pt-1 font-medium text-slate-900"><span>Total</span><span className="tabular-nums">{formatNumber(total)}</span></p>
        </>
      ) : (
        <p className="flex justify-between gap-4 text-slate-700"><span>{valueLabel}</span><span className="font-medium text-slate-900 tabular-nums">{formatNumber(total)}</span></p>
      )}
    </div>
  );
}
