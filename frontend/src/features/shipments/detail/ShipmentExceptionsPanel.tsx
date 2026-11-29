import { useQuery } from '@tanstack/react-query';
import { ShieldCheck } from 'lucide-react';
import { Link } from 'react-router';
import { listExceptions } from '../../../api/exceptions.ts';
import { queryKeys } from '../../../api/queryKeys.ts';
import type { ExceptionListQuery } from '../../../api/types.ts';
import { useApiConnection } from '../../../auth/connection.ts';
import { ExceptionStatusBadge, ExceptionTypeBadge } from '../../../components/status/StatusBadges.tsx';
import { DateTime } from '../../../components/ui/DateTime.tsx';
import { EmptyState, ErrorState, LoadingState } from '../../../components/ui/States.tsx';
import { formatNumber } from '../../../lib/format.ts';

const MAX_ROWS = 100;

/** Every exception record of the shipment, any status (GET /v1/exceptions?status=ALL&shipmentRef=), newest first. */
export function ShipmentExceptionsPanel({ shipmentRef }: { shipmentRef: string }) {
  const { client } = useApiConnection();
  const query: ExceptionListQuery = { status: 'ALL', shipmentRef, page: 0, size: MAX_ROWS };
  const exceptions = useQuery({
    queryKey: queryKeys.exceptions.list(query),
    queryFn: ({ signal }) => listExceptions(client, query, signal),
  });

  if (exceptions.isPending) {
    return <LoadingState lines={3} label="Loading exceptions" />;
  }
  if (exceptions.isError) {
    return <ErrorState error={exceptions.error} onRetry={() => void exceptions.refetch()} />;
  }
  const { content, totalElements } = exceptions.data;
  if (content.length === 0) {
    return <EmptyState icon={ShieldCheck} title="No exceptions recorded for this shipment" />;
  }

  return (
    <div className="flex flex-col gap-3">
      {totalElements > content.length && (
        <p className="text-sm text-slate-500">Showing the newest {formatNumber(content.length)} of {formatNumber(totalElements)}.</p>
      )}
      <div className="overflow-x-auto">
        <table className="min-w-full divide-y divide-slate-200 text-sm">
          <caption className="sr-only">Exceptions of this shipment</caption>
          <thead className="bg-slate-50">
            <tr>
              {['Type', 'Status', 'Opened', 'Condition cleared', 'Resolved', ''].map((label, i) => (
                <th key={i} scope="col" className="px-4 py-2.5 text-left text-xs font-semibold tracking-wide text-slate-600 uppercase">
                  {label || <span className="sr-only">Details</span>}
                </th>
              ))}
            </tr>
          </thead>
          <tbody className="divide-y divide-slate-100">
            {content.map((record) => (
              <tr key={record.id}>
                <td className="px-4 py-3"><ExceptionTypeBadge type={record.type} /></td>
                <td className="px-4 py-3"><ExceptionStatusBadge status={record.status} /></td>
                <td className="px-4 py-3 text-slate-700"><DateTime value={record.openedAt} /></td>
                <td className="px-4 py-3 text-slate-700"><DateTime value={record.conditionClearedAt} /></td>
                <td className="px-4 py-3 text-slate-700"><DateTime value={record.resolvedAt} /></td>
                <td className="px-4 py-3 text-right">
                  <Link to={`/exceptions/${encodeURIComponent(record.id)}`} aria-label={`View ${record.type.toLowerCase()} exception`} className="font-medium text-blue-700 hover:underline">
                    View
                  </Link>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </div>
  );
}
