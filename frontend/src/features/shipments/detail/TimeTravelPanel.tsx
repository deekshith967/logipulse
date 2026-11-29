import { useQuery } from '@tanstack/react-query';
import { History } from 'lucide-react';
import { useId, useState, type FormEvent } from 'react';
import { queryKeys } from '../../../api/queryKeys.ts';
import { getHistoricalState, refSupportsSubresources } from '../../../api/shipments.ts';
import type { Shipment } from '../../../api/types.ts';
import { useApiConnection } from '../../../auth/connection.ts';
import { ShipmentStateBadge } from '../../../components/status/StatusBadges.tsx';
import { Button } from '../../../components/ui/Button.tsx';
import { DateTime } from '../../../components/ui/DateTime.tsx';
import { ErrorState, LoadingState } from '../../../components/ui/States.tsx';
import { formatNumber, fromDateTimeLocal, toDateTimeLocal } from '../../../lib/format.ts';
import { UnaddressableRef } from './TimelinePanel.tsx';

interface TimeTravelPanelProps {
  shipment: Shipment;
  /** The selected instant (ISO, kept in the page URL), or undefined before one is chosen. */
  asOf: string | undefined;
  onAsOfChange: (asOf: string) => void;
}

/**
 * The shipment as it was at a past instant (GET /v1/shipments/{ref}/state?asOf=): the state derived from the events
 * that had occurred by then (event time, so events received later but occurring earlier are included).
 */
export function TimeTravelPanel({ shipment, asOf, onAsOfChange }: TimeTravelPanelProps) {
  const { client } = useApiConnection();
  const inputId = useId();
  const supported = refSupportsSubresources(shipment.shipmentRef);
  const [draft, setDraft] = useState(() => toDateTimeLocal(asOf ?? shipment.lastOccurredAt ?? undefined));
  const [shownAsOf, setShownAsOf] = useState(asOf);
  if (asOf !== shownAsOf) {
    setShownAsOf(asOf);
    setDraft(toDateTimeLocal(asOf));
  }

  const state = useQuery({
    queryKey: queryKeys.shipments.state(shipment.shipmentRef, asOf ?? ''),
    queryFn: ({ signal }) => getHistoricalState(client, shipment.shipmentRef, asOf!, signal),
    enabled: supported && asOf !== undefined,
    staleTime: 5 * 60_000,
  });

  if (!supported) {
    return <UnaddressableRef what="Time travel" />;
  }

  function onSubmit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const iso = fromDateTimeLocal(draft);
    if (iso) {
      onAsOfChange(iso);
    }
  }

  return (
    <div className="flex flex-col gap-5">
      <form onSubmit={onSubmit} className="flex flex-col gap-3 sm:flex-row sm:items-end">
        <div className="flex flex-col gap-1.5">
          <label htmlFor={inputId} className="text-xs font-medium text-slate-600">Show the shipment as of (local time)</label>
          <input
            id={inputId}
            type="datetime-local"
            value={draft}
            onChange={(event) => setDraft(event.target.value)}
            className="rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-blue-500 focus:ring-2 focus:ring-blue-500/20 focus:outline-none"
          />
        </div>
        <Button type="submit" disabled={!draft}>
          <History aria-hidden="true" className="size-4" />
          Show state
        </Button>
        <div className="flex gap-2">
          {shipment.firstOccurredAt && (
            <Button variant="ghost" onClick={() => onAsOfChange(shipment.firstOccurredAt!)}>At first event</Button>
          )}
          {shipment.lastOccurredAt && (
            <Button variant="ghost" onClick={() => onAsOfChange(shipment.lastOccurredAt!)}>At last event</Button>
          )}
        </div>
      </form>

      {asOf === undefined && (
        <p className="text-sm text-slate-500">Choose a moment to see the state the shipment was in at that time.</p>
      )}
      {asOf !== undefined && state.isPending && <LoadingState lines={3} label="Loading historical state" />}
      {state.isError && <ErrorState error={state.error} onRetry={() => void state.refetch()} />}
      {state.isSuccess && (
        <section aria-label="Historical state" className="rounded-lg border border-slate-200 p-4">
          <p className="text-sm text-slate-500">State at <DateTime value={state.data.asOf} /></p>
          <div className="mt-2 flex flex-wrap items-center gap-3">
            <ShipmentStateBadge state={state.data.state} />
            {state.data.stateSince && <span className="text-sm text-slate-600">since <DateTime value={state.data.stateSince} /></span>}
            {state.data.state !== shipment.state && (
              <span className="flex items-center gap-2 text-sm text-slate-500">Now: <ShipmentStateBadge state={shipment.state} /></span>
            )}
          </div>
          <dl className="mt-4 grid grid-cols-1 gap-x-6 gap-y-2 text-sm sm:grid-cols-[max-content_1fr]">
            <dt className="text-slate-500">Events applied</dt>
            <dd className="text-slate-900">
              {formatNumber(state.data.eventCount)} of {formatNumber(state.data.totalEventCount)}
              {state.data.ignoredEventCount > 0 && ` (${formatNumber(state.data.ignoredEventCount)} ignored)`}
            </dd>
            <dt className="text-slate-500">Events after this time</dt>
            <dd className="text-slate-900">{formatNumber(state.data.eventsAfterAsOf)}</dd>
            <dt className="text-slate-500">Expected delivery</dt>
            <dd className="text-slate-900"><DateTime value={state.data.expectedDeliveryAt} /></dd>
          </dl>
          {state.data.eventCount === 0 && (
            <p className="mt-3 text-sm text-slate-500">No event had occurred yet at this time.</p>
          )}
        </section>
      )}
    </div>
  );
}
