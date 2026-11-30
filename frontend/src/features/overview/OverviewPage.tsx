import { useQueries, useQuery, type UseQueryResult } from '@tanstack/react-query';
import { AlertTriangle, ArrowRight, PackageSearch, RefreshCw, ShieldCheck } from 'lucide-react';
import { useId, useRef, useState, type ReactNode } from 'react';
import { Link } from 'react-router';
import { describeError } from '../../api/errors.ts';
import { listExceptions } from '../../api/exceptions.ts';
import { queryKeys } from '../../api/queryKeys.ts';
import { getShipmentSummary, listShipments } from '../../api/shipments.ts';
import {
  EXCEPTION_TYPES,
  SHIPMENT_STATES,
  TERMINAL_SHIPMENT_STATES,
  type ExceptionListQuery,
  type ExceptionPage,
  type ShipmentListQuery,
} from '../../api/types.ts';
import { useApiConnection } from '../../auth/connection.ts';
import { BarList } from '../../components/charts/BarList.tsx';
import { ExceptionTypeBadge, ShipmentStateBadge } from '../../components/status/StatusBadges.tsx';
import { Button } from '../../components/ui/Button.tsx';
import { Card } from '../../components/ui/Card.tsx';
import { DateTime } from '../../components/ui/DateTime.tsx';
import { PageHeader } from '../../components/ui/PageHeader.tsx';
import { StatTile } from '../../components/ui/StatTile.tsx';
import { EmptyState, ErrorState, LoadingState } from '../../components/ui/States.tsx';
import { EXCEPTION_TYPE_LABELS, SHIPMENT_STATE_LABELS } from '../../lib/constants.ts';
import { formatDateTime, formatNumber } from '../../lib/format.ts';
import { useDocumentTitle } from '../../lib/useDocumentTitle.ts';
import { summarizeException } from '../exceptions/describeException.ts';

/** Refresh the overview every minute while the tab is visible. */
const REFRESH_MS = 60_000;

/** A count via the list endpoint: one row requested, `totalElements` read. */
const countQuery = (query: Omit<ExceptionListQuery, 'page' | 'size'>): ExceptionListQuery => ({ ...query, page: 0, size: 1 });

const ACTIVE_COUNT = countQuery({ status: 'ACTIVE' });
const OPEN_COUNT = countQuery({ status: 'OPEN' });
const LATEST_ACTIVE: ExceptionListQuery = { status: 'ACTIVE', page: 0, size: 5 };
const RECENT_SHIPMENTS: ShipmentListQuery = { sort: 'updatedAt,desc', page: 0, size: 5 };

const isoTime = (ms: number) => new Date(ms).toISOString();

/**
 * The tenant at a glance: headline numbers, shipments per state, active exceptions per type, and the latest
 * activity. Every figure comes from an existing endpoint (counts are list requests with size=1).
 *
 * Failure handling, all derived from TanStack Query's own state (no copy of the data is kept here):
 * - A request that has never succeeded (`isLoadingError`) shows its error and retry in the card that owns it. The two
 *   counts that belong to no card (active, unacknowledged) are named in the page notice instead.
 * - A request that succeeded before and then fails to refresh (`isRefetchError`) keeps showing its last data; the page
 *   notice names it with the time of that data, and the header shows the oldest data time on the page.
 * - The Refresh button reflects only refreshes the user asked for; the automatic one-minute refresh runs silently.
 */
export function OverviewPage() {
  useDocumentTitle('Overview');
  const { client } = useApiConnection();

  const summary = useQuery({
    queryKey: queryKeys.shipments.summary,
    queryFn: ({ signal }) => getShipmentSummary(client, signal),
    refetchInterval: REFRESH_MS,
  });
  const exceptionList = (query: ExceptionListQuery) => ({
    queryKey: queryKeys.exceptions.list(query),
    queryFn: ({ signal }: { signal: AbortSignal }) => listExceptions(client, query, signal),
    refetchInterval: REFRESH_MS,
  });
  const active = useQuery(exceptionList(ACTIVE_COUNT));
  const open = useQuery(exceptionList(OPEN_COUNT));
  const byType = useQueries({ queries: EXCEPTION_TYPES.map((type) => exceptionList(countQuery({ status: 'ACTIVE', type }))) });
  const latest = useQuery(exceptionList(LATEST_ACTIVE));
  const recent = useQuery({
    queryKey: queryKeys.shipments.list(RECENT_SHIPMENTS),
    queryFn: ({ signal }) => listShipments(client, RECENT_SHIPMENTS, signal),
    refetchInterval: REFRESH_MS,
  });

  // The eight requests behind the page, each with the name the notice uses for it.
  const sections: { name: string; query: UseQueryResult<unknown> }[] = [
    { name: 'Shipment summary', query: summary },
    { name: 'Active exceptions count', query: active },
    { name: 'Unacknowledged count', query: open },
    ...byType.map((query) => ({ name: 'Active exceptions by type', query })),
    { name: 'Latest active exceptions', query: latest },
    { name: 'Recently updated shipments', query: recent },
  ];

  // Manual refresh: busy until all eight refetches settle; never two at once (the ref also stops a second click
  // that lands before React has re-rendered the disabled button).
  const [manualRefreshing, setManualRefreshing] = useState(false);
  const refreshInFlight = useRef(false);
  async function refreshAll() {
    if (refreshInFlight.current) {
      return;
    }
    refreshInFlight.current = true;
    setManualRefreshing(true);
    try {
      await Promise.all(sections.map(({ query }) => query.refetch()));
    } finally {
      refreshInFlight.current = false;
      setManualRefreshing(false);
    }
  }

  const s = summary.data;
  const inProgress = s ? SHIPMENT_STATES.filter((state) => !TERMINAL_SHIPMENT_STATES.includes(state)).reduce((n, state) => n + s.byState[state], 0) : undefined;
  const needsAttention = s ? s.byState.EXCEPTION + s.byState.DELIVERY_FAILED : undefined;

  // The header's time is the oldest data on screen, so stale figures are never presented as just updated.
  const loadedAt = sections.filter(({ query }) => query.data !== undefined).map(({ query }) => query.dataUpdatedAt);
  const oldestData = loadedAt.length > 0 ? Math.min(...loadedAt) : undefined;

  // Sections showing earlier data after a failed refresh, by name, with the time of that data; then grouped by the
  // time as displayed, so sections loaded together are listed once with one time.
  const stale = new Map<string, number>();
  for (const { name, query } of sections) {
    if (query.isRefetchError) {
      stale.set(name, Math.min(stale.get(name) ?? Infinity, query.dataUpdatedAt));
    }
  }
  const staleGroups = new Map<string, { at: number; names: string[] }>();
  for (const [name, at] of stale) {
    const shown = formatDateTime(isoTime(at));
    const group = staleGroups.get(shown) ?? { at, names: [] };
    group.at = Math.min(group.at, at);
    group.names.push(name);
    staleGroups.set(shown, group);
  }
  const allStale = stale.size === new Set(sections.map(({ name }) => name)).size;
  // The two counts with no card of their own, when they have never loaded.
  const unavailableCounts = [{ name: 'Active exceptions count', query: active }, { name: 'Unacknowledged count', query: open }]
    .filter(({ query }) => query.isLoadingError);
  const noticeErrors = [...sections.filter(({ query }) => query.isRefetchError), ...unavailableCounts].map(({ query }) => query.error);
  const noticeTitle = noticeErrors.length === 0 ? '' : unavailableCounts.length > 0 ? 'Some figures are not available' : 'Some figures may be out of date';
  const noticeTitleId = useId();

  return (
    <div className="flex flex-col gap-6">
      <PageHeader
        title="Overview"
        description={oldestData ? <>Last updated <DateTime value={isoTime(oldestData)} />; refreshes every minute.</> : 'Shipment and exception status at a glance.'}
        actions={(
          <Button variant="secondary" onClick={() => void refreshAll()} disabled={manualRefreshing} aria-busy={manualRefreshing}>
            <RefreshCw aria-hidden="true" className={manualRefreshing ? 'size-4 motion-safe:animate-spin' : 'size-4'} />
            Refresh
          </Button>
        )}
      />

      {/*
        Polite announcement of the notice's headline only. The region is always mounted (a live region that appears
        together with its text is often not announced) and its text changes only when the kind of problem changes,
        not each time another section's refresh fails, so screen readers are told once instead of repeatedly.
      */}
      <p role="status" className="sr-only">{noticeTitle}</p>
      {noticeTitle && (
        <section aria-labelledby={noticeTitleId} className="flex gap-3 rounded-lg border border-amber-200 bg-amber-50 px-4 py-3 text-sm text-amber-900">
          <AlertTriangle aria-hidden="true" className="mt-0.5 size-4 shrink-0" />
          <div>
            <h2 id={noticeTitleId} className="font-medium">{noticeTitle}</h2>
            <ul className="mt-0.5 flex flex-col gap-0.5">
              {unavailableCounts.length > 0 && <li>Not available: {unavailableCounts.map(({ name }) => name).join(', ')}.</li>}
              {allStale && staleGroups.size === 1 ? (
                <li>Could not refresh; everything shown is from <DateTime value={isoTime([...staleGroups.values()][0]!.at)} />.</li>
              ) : stale.size > 0 && (
                <li>
                  Could not refresh, showing earlier data:{' '}
                  {[...staleGroups.values()].map(({ at, names }, i) => (
                    <span key={at}>{i > 0 && '; '}{names.join(', ')} (from <DateTime value={isoTime(at)} />)</span>
                  ))}
                  .
                </li>
              )}
              <li>{describeError(noticeErrors[0])}</li>
            </ul>
            <Button variant="secondary" className="mt-2" onClick={() => void refreshAll()} disabled={manualRefreshing}>
              <RefreshCw aria-hidden="true" className="size-4" />
              Refresh all figures
            </Button>
          </div>
        </section>
      )}

      <section aria-label="Key figures" className="grid grid-cols-2 gap-3 sm:gap-4 md:grid-cols-3 xl:grid-cols-5">
        <StatTile label="Shipments" value={s?.totalShipments} unavailable={summary.isLoadingError} stale={summary.isRefetchError} to="/shipments" detail={s && `${formatNumber(s.withExpectedDelivery)} with an expected delivery`} />
        <StatTile label="In progress" value={inProgress} unavailable={summary.isLoadingError} stale={summary.isRefetchError} detail="Not yet delivered, returned or cancelled" />
        <StatTile label="Out for delivery" value={s?.byState.OUT_FOR_DELIVERY} unavailable={summary.isLoadingError} stale={summary.isRefetchError} to="/shipments?state=OUT_FOR_DELIVERY" />
        <StatTile
          label="Needs attention"
          value={needsAttention}
          unavailable={summary.isLoadingError}
          stale={summary.isRefetchError}
          detail={s && `${formatNumber(s.byState.EXCEPTION)} in exception, ${formatNumber(s.byState.DELIVERY_FAILED)} delivery failed`}
        />
        <StatTile
          label="Active exceptions"
          value={active.data?.totalElements}
          unavailable={active.isLoadingError}
          stale={active.isRefetchError || open.isRefetchError}
          to="/exceptions"
          className="col-span-2 md:col-span-1"
          attention={(active.data?.totalElements ?? 0) > 0}
          detail={open.isLoadingError ? 'Unacknowledged count not available' : open.data && `${formatNumber(open.data.totalElements)} not yet acknowledged`}
        />
      </section>

      <div className="grid grid-cols-1 gap-6 xl:grid-cols-2">
        <Card title="Shipments by state" description="In lifecycle order; select a state to see its shipments.">
          <QueryContent query={summary} section="Shipments by state" label="Loading shipment states">
            {(data) => data.totalShipments === 0 ? (
              <EmptyState icon={PackageSearch} title="No shipments yet" description="Shipments appear when tracking events are ingested through POST /v1/events." />
            ) : (
              <BarList
                label="Shipments by state"
                showShare
                items={SHIPMENT_STATES.map((state) => ({ key: state, label: SHIPMENT_STATE_LABELS[state], value: data.byState[state], to: `/shipments?state=${state}` }))}
              />
            )}
          </QueryContent>
        </Card>

        <Card title="Active exceptions by type" description="Open and acknowledged records.">
          {byType.every((q) => q.data !== undefined) ? (
            byType.every((q) => q.data!.totalElements === 0)
              ? <EmptyState icon={ShieldCheck} title="No active exceptions" description="Every shipment is on track right now." />
              : (
                <BarList
                  label="Active exceptions by type"
                  items={EXCEPTION_TYPES.map((type, i) => ({ key: type, label: EXCEPTION_TYPE_LABELS[type], value: byType[i]!.data!.totalElements, to: `/exceptions?type=${type}` }))}
                />
              )
          ) : byType.some((q) => q.isLoadingError) ? (
            <ErrorState
              error={byType.find((q) => q.isLoadingError)?.error}
              onRetry={() => byType.forEach((q) => void q.refetch())}
              retryLabel="Retry section"
              retryAccessibleName="Retry section: Active exceptions by type"
            />
          ) : (
            <LoadingState lines={3} label="Loading exception counts" />
          )}
        </Card>

        <Card title="Latest active exceptions" actions={<ViewAll to="/exceptions" label="All exceptions" />}>
          <QueryContent query={latest} section="Latest active exceptions" label="Loading latest exceptions">
            {(data: ExceptionPage) => data.content.length === 0 ? (
              <EmptyState icon={ShieldCheck} title="No active exceptions" />
            ) : (
              <ul aria-label="Latest active exceptions" className="divide-y divide-slate-100">
                {data.content.map((record) => (
                  <li key={record.id} className="flex flex-col gap-1 py-2.5">
                    <div className="flex items-center justify-between gap-3">
                      <ExceptionTypeBadge type={record.type} />
                      <span className="text-xs text-slate-500"><DateTime value={record.openedAt} /></span>
                    </div>
                    <Link to={`/exceptions/${encodeURIComponent(record.id)}`} className="text-sm text-slate-700 hover:underline">
                      <span className="font-mono font-medium break-all text-blue-700">{record.shipmentRef}</span> · {summarizeException(record)}
                    </Link>
                  </li>
                ))}
              </ul>
            )}
          </QueryContent>
        </Card>

        <Card title="Recently updated shipments" actions={<ViewAll to="/shipments?sort=updatedAt,desc" label="All shipments" />}>
          <QueryContent query={recent} section="Recently updated shipments" label="Loading recent shipments">
            {(data) => data.content.length === 0 ? (
              <EmptyState icon={PackageSearch} title="No shipments yet" />
            ) : (
              <ul aria-label="Recently updated shipments" className="divide-y divide-slate-100">
                {data.content.map((shipment) => (
                  <li key={shipment.shipmentId} className="flex flex-wrap items-center gap-x-3 gap-y-1 py-2.5">
                    <Link to={`/shipments/${encodeURIComponent(shipment.shipmentRef)}`} className="min-w-0 flex-1 font-mono text-sm font-medium break-all text-blue-700 hover:underline">
                      {shipment.shipmentRef}
                    </Link>
                    <ShipmentStateBadge state={shipment.state} />
                    <span className="text-xs text-slate-500"><DateTime value={shipment.updatedAt} /></span>
                  </li>
                ))}
              </ul>
            )}
          </QueryContent>
        </Card>
      </div>
    </div>
  );
}

/**
 * One card's query: its data whenever there is some (also after a failed refresh; the page notice says it is stale),
 * its error with a retry of this section only when it has never loaded, otherwise a loading placeholder.
 */
function QueryContent<T>({ query, section, label, children }: { query: UseQueryResult<T>; section: string; label: string; children: (data: T) => ReactNode }) {
  if (query.data !== undefined) {
    return <>{children(query.data)}</>;
  }
  if (query.isError) {
    return <ErrorState error={query.error} onRetry={() => void query.refetch()} retryLabel="Retry section" retryAccessibleName={`Retry section: ${section}`} />;
  }
  return <LoadingState lines={4} label={label} />;
}

function ViewAll({ to, label }: { to: string; label: string }) {
  return (
    <Link to={to} className="inline-flex shrink-0 items-center gap-1 text-sm font-medium whitespace-nowrap text-blue-700 hover:underline">
      {label}
      <ArrowRight aria-hidden="true" className="size-4" />
    </Link>
  );
}
