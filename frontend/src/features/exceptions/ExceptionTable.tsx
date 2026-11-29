import { Link } from 'react-router';
import type { ExceptionRecord } from '../../api/types.ts';
import { ExceptionStatusBadge, ExceptionTypeBadge } from '../../components/status/StatusBadges.tsx';
import { DateTime } from '../../components/ui/DateTime.tsx';
import { summarizeException } from './describeException.ts';

interface ExceptionTableProps {
  records: ExceptionRecord[];
  /** The page's query string, kept when opening a record so closing it returns to the same list. */
  listSearch: string;
}

const headerClass = 'px-4 py-2.5 text-left text-xs font-semibold tracking-wide text-slate-600 uppercase';

/** Exception records, newest first (the API's fixed order). Fewer columns show on small screens. */
export function ExceptionTable({ records, listSearch }: ExceptionTableProps) {
  return (
    <div className="overflow-x-auto">
      <table className="min-w-full divide-y divide-slate-200 text-sm">
        <caption className="sr-only">Exceptions, newest first</caption>
        <thead className="bg-slate-50">
          <tr>
            <th scope="col" className={headerClass}>Type</th>
            <th scope="col" className={headerClass}>Shipment</th>
            <th scope="col" className={headerClass}>Status</th>
            <th scope="col" className={`${headerClass} hidden lg:table-cell`}>Reason</th>
            <th scope="col" className={headerClass}>Opened</th>
            <th scope="col" className={`${headerClass} hidden md:table-cell`}>Condition cleared</th>
            <th scope="col" className={headerClass}><span className="sr-only">Details</span></th>
          </tr>
        </thead>
        <tbody className="divide-y divide-slate-100 bg-white">
          {records.map((record) => (
            <tr key={record.id} className="hover:bg-slate-50">
              <td className="px-4 py-3"><ExceptionTypeBadge type={record.type} /></td>
              <td className="px-4 py-3">
                <Link to={`/shipments/${encodeURIComponent(record.shipmentRef)}`} className="font-mono font-medium text-blue-700 hover:underline">
                  {record.shipmentRef}
                </Link>
              </td>
              <td className="px-4 py-3"><ExceptionStatusBadge status={record.status} /></td>
              <td className="hidden px-4 py-3 text-slate-600 lg:table-cell">{summarizeException(record)}</td>
              <td className="px-4 py-3 text-slate-700"><DateTime value={record.openedAt} /></td>
              <td className="hidden px-4 py-3 text-slate-700 md:table-cell"><DateTime value={record.conditionClearedAt} /></td>
              <td className="px-4 py-3 text-right">
                <Link
                  to={`/exceptions/${encodeURIComponent(record.id)}${listSearch}`}
                  aria-label={`View ${record.type.toLowerCase()} exception of ${record.shipmentRef}`}
                  className="font-medium text-blue-700 hover:underline"
                >
                  View
                </Link>
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}
