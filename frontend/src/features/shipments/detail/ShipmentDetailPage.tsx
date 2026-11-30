import { useQuery, useQueryClient } from '@tanstack/react-query';
import { ArrowLeft, RefreshCw } from 'lucide-react';
import { Link, useLocation, useParams, useSearchParams } from 'react-router';
import { queryKeys } from '../../../api/queryKeys.ts';
import { getShipment } from '../../../api/shipments.ts';
import type { ExceptionListQuery, Shipment } from '../../../api/types.ts';
import { useApiConnection } from '../../../auth/connection.ts';
import { ShipmentStateBadge } from '../../../components/status/StatusBadges.tsx';
import { Button } from '../../../components/ui/Button.tsx';
import { Card } from '../../../components/ui/Card.tsx';
import { DateTime } from '../../../components/ui/DateTime.tsx';
import { ErrorState, LoadingState } from '../../../components/ui/States.tsx';
import { Tabs } from '../../../components/ui/Tabs.tsx';
import { formatNumber } from '../../../lib/format.ts';
import { useDocumentTitle } from '../../../lib/useDocumentTitle.ts';
import { validInstant } from '../shipmentSearch.ts';
import { ShipmentExceptionsPanel } from './ShipmentExceptionsPanel.tsx';
import { TimelinePanel } from './TimelinePanel.tsx';
import { TimeTravelPanel } from './TimeTravelPanel.tsx';

const TABS = [
  { key: 'timeline', label: 'Timeline' },
  { key: 'replay', label: 'Time travel' },
  { key: 'exceptions', label: 'Exceptions' },
] as const;
type TabKey = (typeof TABS)[number]['key'];

/** Router state the shipments list passes along, so "Back" restores its filters and page. */
export interface FromListState {
  fromList?: string;
}

/** One shipment: header, facts and tabs (timeline, time travel, exceptions). Tab and time-travel instant are in the URL. */
export function ShipmentDetailPage() {
  const { shipmentRef = '' } = useParams();
  useDocumentTitle(`Shipment ${shipmentRef}`);
  const { client } = useApiConnection();
  const queryClient = useQueryClient();
  const location = useLocation();
  const [params, setParams] = useSearchParams();
  const backTo = `/shipments${(location.state as FromListState | null)?.fromList ?? ''}`;

  const tabParam = params.get('tab');
  const tab: TabKey = TABS.some((t) => t.key === tabParam) ? (tabParam as TabKey) : 'timeline';
  const asOf = validInstant(params.get('asOf'));

  const shipment = useQuery({
    queryKey: queryKeys.shipments.detail(shipmentRef),
    queryFn: ({ signal }) => getShipment(client, shipmentRef, signal),
  });

  function refresh() {
    // Header, timeline and time travel (all under the shipment's detail key) ...
    void queryClient.invalidateQueries({ queryKey: queryKeys.shipments.detail(shipmentRef) });
    // ... and this shipment's exception lists: the timeline's "not applied" markers and the Exceptions tab.
    void queryClient.invalidateQueries({
      queryKey: [...queryKeys.exceptions.all, 'list'],
      predicate: (query) => (query.queryKey[2] as ExceptionListQuery | undefined)?.shipmentRef === shipmentRef,
    });
  }

  function select(next: TabKey, nextAsOf: string | undefined = asOf) {
    const search = new URLSearchParams();
    if (next !== 'timeline') {
      search.set('tab', next);
    }
    if (next === 'replay' && nextAsOf) {
      search.set('asOf', nextAsOf);
    }
    setParams(search, { replace: true, state: location.state });
  }

  const back = (
    <Link to={backTo} className="inline-flex items-center gap-1 text-sm font-medium text-slate-600 hover:text-slate-900">
      <ArrowLeft aria-hidden="true" className="size-4" />
      Shipments
    </Link>
  );

  if (shipment.isPending) {
    return <div className="flex flex-col gap-6">{back}<LoadingState lines={6} label="Loading shipment" /></div>;
  }
  if (shipment.isError) {
    return (
      <div className="flex flex-col gap-6">
        {back}
        <h1 className="text-2xl font-semibold tracking-tight text-slate-900">Shipment <span className="font-mono">{shipmentRef}</span></h1>
        <Card><ErrorState error={shipment.error} onRetry={() => void shipment.refetch()} notFoundTitle="Shipment not found" /></Card>
      </div>
    );
  }

  const data = shipment.data;
  return (
    <div className="flex flex-col gap-6">
      {back}
      <header className="flex flex-col gap-3 sm:flex-row sm:items-start sm:justify-between">
        <div className="min-w-0">
          <h1 className="truncate text-2xl font-semibold tracking-tight text-slate-900">
            Shipment <span className="font-mono">{data.shipmentRef}</span>
          </h1>
          <p className="mt-2 flex flex-wrap items-center gap-2 text-sm text-slate-600">
            <ShipmentStateBadge state={data.state} />
            {data.stateSince && <span>since <DateTime value={data.stateSince} /></span>}
          </p>
        </div>
        <Button
          variant="secondary"
          onClick={refresh}
          disabled={shipment.isFetching}
        >
          <RefreshCw aria-hidden="true" className={shipment.isFetching ? 'size-4 motion-safe:animate-spin' : 'size-4'} />
          Refresh
        </Button>
      </header>

      <ShipmentFacts shipment={data} />

      <Card>
        <Tabs label="Shipment details" tabs={TABS} selected={tab} onSelect={(key) => select(key)}>
          {tab === 'timeline' && <TimelinePanel shipmentRef={data.shipmentRef} />}
          {tab === 'replay' && <TimeTravelPanel shipment={data} asOf={asOf} onAsOfChange={(value) => select('replay', value)} />}
          {tab === 'exceptions' && <ShipmentExceptionsPanel shipmentRef={data.shipmentRef} />}
        </Tabs>
      </Card>
    </div>
  );
}

function ShipmentFacts({ shipment }: { shipment: Shipment }) {
  const facts: [string, React.ReactNode][] = [
    ['Expected delivery', <DateTime value={shipment.expectedDeliveryAt} />],
    ['First event', <DateTime value={shipment.firstOccurredAt} />],
    ['Last event', <DateTime value={shipment.lastOccurredAt} />],
    ['Events', <>{formatNumber(shipment.eventCount)}{shipment.ignoredEventCount > 0 && <span className="text-amber-700"> ({formatNumber(shipment.ignoredEventCount)} ignored)</span>}</>],
    ['Created', <DateTime value={shipment.createdAt} />],
    ['Updated', <DateTime value={shipment.updatedAt} />],
  ];
  return (
    <Card aria-label="Shipment facts">
      <dl className="grid grid-cols-1 gap-x-8 gap-y-4 sm:grid-cols-2 lg:grid-cols-3">
        {facts.map(([label, value]) => (
          <div key={label}>
            <dt className="text-xs font-medium tracking-wide text-slate-500 uppercase">{label}</dt>
            <dd className="mt-1 text-sm text-slate-900">{value}</dd>
          </div>
        ))}
        <div className="sm:col-span-2 lg:col-span-3">
          <dt className="text-xs font-medium tracking-wide text-slate-500 uppercase">Shipment ID</dt>
          <dd className="mt-1 font-mono text-xs break-all text-slate-600">{shipment.shipmentId}</dd>
        </div>
      </dl>
    </Card>
  );
}
