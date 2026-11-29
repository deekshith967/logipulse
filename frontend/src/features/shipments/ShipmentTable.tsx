import { clsx } from 'clsx';
import { ArrowDown, ArrowUp, ArrowUpDown } from 'lucide-react';
import { Link } from 'react-router';
import type { Shipment, ShipmentSortField, SortDirection } from '../../api/types.ts';
import type { FromListState } from './detail/ShipmentDetailPage.tsx';
import { ShipmentStateBadge } from '../../components/status/StatusBadges.tsx';
import { DateTime } from '../../components/ui/DateTime.tsx';
import { formatNumber } from '../../lib/format.ts';

interface Column {
  key: string;
  label: string;
  /** Present for the API's whitelisted sort fields only. */
  sortField?: ShipmentSortField;
  /** Hidden below this breakpoint (the table also scrolls horizontally when needed). */
  className?: string;
  render: (shipment: Shipment, linkState: FromListState) => React.ReactNode;
}

const COLUMNS: Column[] = [
  {
    key: 'ref',
    label: 'Reference',
    sortField: 'shipmentRef',
    render: (s, linkState) => (
      <Link to={`/shipments/${encodeURIComponent(s.shipmentRef)}`} state={linkState} className="font-mono font-medium text-blue-700 hover:underline">
        {s.shipmentRef}
      </Link>
    ),
  },
  { key: 'state', label: 'State', render: (s) => <ShipmentStateBadge state={s.state} /> },
  { key: 'stateSince', label: 'State since', sortField: 'stateSince', className: 'hidden md:table-cell', render: (s) => <DateTime value={s.stateSince} /> },
  { key: 'eta', label: 'Expected delivery', sortField: 'expectedDeliveryAt', className: 'hidden lg:table-cell', render: (s) => <DateTime value={s.expectedDeliveryAt} /> },
  { key: 'lastEvent', label: 'Last event', sortField: 'lastOccurredAt', className: 'hidden xl:table-cell', render: (s) => <DateTime value={s.lastOccurredAt} /> },
  {
    key: 'events',
    label: 'Events',
    className: 'hidden sm:table-cell text-right',
    render: (s) => (
      <span className="tabular-nums">
        {formatNumber(s.eventCount)}
        {s.ignoredEventCount > 0 && <span className="ml-1 text-xs text-amber-700" title="Events the state machine could not apply">({formatNumber(s.ignoredEventCount)} ignored)</span>}
      </span>
    ),
  },
  { key: 'created', label: 'Created', sortField: 'createdAt', className: 'hidden md:table-cell', render: (s) => <DateTime value={s.createdAt} /> },
  { key: 'updated', label: 'Updated', sortField: 'updatedAt', render: (s) => <DateTime value={s.updatedAt} /> },
];

interface ShipmentTableProps {
  shipments: Shipment[];
  sortField: ShipmentSortField;
  sortDirection: SortDirection;
  onSort: (field: ShipmentSortField) => void;
  /** The list's query string ("?state=..."), handed to the detail page so its back link restores the list. */
  listSearch: string;
}

/** Shipments with sortable column headers (aria-sort on the active one). Fewer columns show on small screens. */
export function ShipmentTable({ shipments, sortField, sortDirection, onSort, listSearch }: ShipmentTableProps) {
  const linkState: FromListState = { fromList: listSearch };
  return (
    <div className="overflow-x-auto">
      <table className="min-w-full divide-y divide-slate-200 text-sm">
        <caption className="sr-only">Shipments</caption>
        <thead className="bg-slate-50">
          <tr>
            {COLUMNS.map((column) => {
              const active = column.sortField === sortField;
              const Icon = !active ? ArrowUpDown : sortDirection === 'asc' ? ArrowUp : ArrowDown;
              return (
                <th
                  key={column.key}
                  scope="col"
                  aria-sort={active ? (sortDirection === 'asc' ? 'ascending' : 'descending') : undefined}
                  className={clsx('px-4 py-2.5 text-left text-xs font-semibold tracking-wide text-slate-600 uppercase', column.className)}
                >
                  {column.sortField ? (
                    <button
                      type="button"
                      onClick={() => onSort(column.sortField!)}
                      className="inline-flex items-center gap-1 rounded uppercase hover:text-slate-900 focus-visible:outline-2 focus-visible:outline-blue-600"
                    >
                      {column.label}
                      <Icon aria-hidden="true" className={clsx('size-3.5', active ? 'text-slate-900' : 'text-slate-400')} />
                    </button>
                  ) : column.label}
                </th>
              );
            })}
          </tr>
        </thead>
        <tbody className="divide-y divide-slate-100 bg-white">
          {shipments.map((shipment) => (
            <tr key={shipment.shipmentId} className="hover:bg-slate-50">
              {COLUMNS.map((column) => (
                <td key={column.key} className={clsx('px-4 py-3 text-slate-700', column.className)}>{column.render(shipment, linkState)}</td>
              ))}
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}
