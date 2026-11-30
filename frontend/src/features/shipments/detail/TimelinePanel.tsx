import { useQuery } from '@tanstack/react-query';
import { clsx } from 'clsx';
import { ChevronDown, ChevronRight, MapPin } from 'lucide-react';
import { useState } from 'react';
import { listExceptions } from '../../../api/exceptions.ts';
import { queryKeys } from '../../../api/queryKeys.ts';
import { getShipmentTimeline, refSupportsSubresources } from '../../../api/shipments.ts';
import type { ExceptionListQuery, TimelineEvent } from '../../../api/types.ts';
import { useApiConnection } from '../../../auth/connection.ts';
import { Alert } from '../../../components/ui/Alert.tsx';
import { Badge } from '../../../components/ui/Badge.tsx';
import { DateTime } from '../../../components/ui/DateTime.tsx';
import { JsonView } from '../../../components/ui/JsonView.tsx';
import { EmptyState, ErrorState, LoadingState } from '../../../components/ui/States.tsx';
import { formatNumber, humanizeEnum } from '../../../lib/format.ts';
import { anomaliesByEvent, type EventAnomaly } from './eventAnomalies.ts';

/**
 * Every stored event of the shipment (GET /v1/shipments/{ref}/timeline), in processing order. Events the state machine
 * did not apply are marked from the shipment's ANOMALY exception records (the timeline API has no per-event flag).
 */
export function TimelinePanel({ shipmentRef }: { shipmentRef: string }) {
  const { client } = useApiConnection();
  const supported = refSupportsSubresources(shipmentRef);
  const timeline = useQuery({
    queryKey: queryKeys.shipments.timeline(shipmentRef),
    queryFn: ({ signal }) => getShipmentTimeline(client, shipmentRef, signal),
    enabled: supported,
    staleTime: 60_000,
  });
  const anomalyQuery: ExceptionListQuery = { status: 'ALL', type: 'ANOMALY', shipmentRef, page: 0, size: 100 };
  const anomalyRecords = useQuery({
    queryKey: queryKeys.exceptions.list(anomalyQuery),
    queryFn: ({ signal }) => listExceptions(client, anomalyQuery, signal),
    enabled: supported,
    staleTime: 60_000,
  });
  const anomalies = anomalyRecords.data ? anomaliesByEvent(anomalyRecords.data.content) : NO_ANOMALIES;

  if (!supported) {
    return <UnaddressableRef what="The event timeline" />;
  }
  if (timeline.isPending) {
    return <LoadingState lines={5} label="Loading timeline" />;
  }
  if (timeline.isError) {
    return <ErrorState error={timeline.error} onRetry={() => void timeline.refetch()} />;
  }
  if (timeline.data.events.length === 0) {
    return <EmptyState title="No events stored for this shipment" />;
  }

  return (
    <div className="flex flex-col gap-4">
      <p className="text-sm text-slate-500">
        {formatNumber(timeline.data.eventCount)} event(s), in the order the state machine applies them (oldest first).
      </p>
      {anomalyRecords.isError && (
        <p className="text-xs text-slate-500">Could not check which events were not applied; the events themselves are complete.</p>
      )}
      <ol aria-label="Event timeline" className="relative flex flex-col gap-5 border-l border-slate-200 pl-6">
        {timeline.data.events.map((event) => <TimelineItem key={event.eventId} event={event} anomaly={anomalies.get(event.eventId)} />)}
      </ol>
    </div>
  );
}

const NO_ANOMALIES = new Map<string, EventAnomaly>();

function TimelineItem({ event, anomaly }: { event: TimelineEvent; anomaly?: EventAnomaly }) {
  const [open, setOpen] = useState(false);
  const Chevron = open ? ChevronDown : ChevronRight;
  return (
    <li className="relative">
      <span
        aria-hidden="true"
        className={clsx(
          'absolute top-1.5 -left-[1.95rem] size-3 rounded-full border-2 border-white ring-1',
          anomaly?.ignored ? 'bg-amber-500 ring-amber-500' : 'bg-blue-600 ring-blue-600',
        )}
      />
      <div className="flex flex-col gap-1 sm:flex-row sm:items-baseline sm:justify-between sm:gap-4">
        <p className="flex flex-wrap items-center gap-2 font-medium text-slate-900">
          <span title={event.eventType}>{humanizeEnum(event.eventType)}</span>
          {anomaly && (
            <Badge className="bg-amber-50 text-amber-800 ring-amber-600/30" title={anomaly.kind}>
              {anomaly.ignored ? `Not applied: ${humanizeEnum(anomaly.kind)}` : 'Expected delivery not used: invalid value'}
            </Badge>
          )}
        </p>
        <p className="text-sm text-slate-600">
          <span className="sr-only">Occurred </span>
          <DateTime value={event.occurredAt} />
        </p>
      </div>
      <div className="mt-1 flex flex-wrap gap-x-4 gap-y-1 text-xs text-slate-500">
        {event.location && (
          <span className="inline-flex items-center gap-1">
            <MapPin aria-hidden="true" className="size-3.5" />
            {event.location}
          </span>
        )}
        <span>Received <DateTime value={event.receivedAt} /></span>
      </div>
      <button
        type="button"
        onClick={() => setOpen((value) => !value)}
        aria-expanded={open}
        className="mt-2 inline-flex items-center gap-1 rounded text-xs font-medium text-blue-700 hover:underline focus-visible:outline-2 focus-visible:outline-blue-600"
      >
        <Chevron aria-hidden="true" className="size-3.5" />
        {open ? 'Hide payload' : 'Show payload'}
      </button>
      {open && (
        <div className="mt-2 flex flex-col gap-1">
          <JsonView value={event.payload} label={`Payload of ${event.eventType} event`} />
          <p className="font-mono text-[11px] break-all text-slate-400">SHA-256 {event.payloadSha256}</p>
        </div>
      )}
    </li>
  );
}

/** Refs containing '/' cannot be used in the per-shipment API routes (the server rejects an encoded slash). */
export function UnaddressableRef({ what }: { what: string }) {
  return (
    <Alert tone="info" title="Not available for this reference">
      {what} cannot be loaded for references that contain &quot;/&quot;: the API cannot address them in a URL path.
    </Alert>
  );
}
