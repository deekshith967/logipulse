import { useQuery, type UseQueryResult } from '@tanstack/react-query';
import { AlertTriangle, PackageSearch, RefreshCw, ShieldCheck } from 'lucide-react';
import { useMemo, useRef, useState, type ReactNode } from 'react';
import { Link, useSearchParams } from 'react-router';
import { queryKeys } from '../../api/queryKeys.ts';
import { getShipmentSummary } from '../../api/shipments.ts';
import { EXCEPTION_TYPES, SHIPMENT_STATES } from '../../api/types.ts';
import { useApiConnection } from '../../auth/connection.ts';
import { BarList } from '../../components/charts/BarList.tsx';
import { ColumnChart, type ChartSeries } from '../../components/charts/ColumnChart.tsx';
import { ShipmentStateBadge } from '../../components/status/StatusBadges.tsx';
import { Button } from '../../components/ui/Button.tsx';
import { Card } from '../../components/ui/Card.tsx';
import { DateTime } from '../../components/ui/DateTime.tsx';
import { PageHeader } from '../../components/ui/PageHeader.tsx';
import { StatTile } from '../../components/ui/StatTile.tsx';
import { EmptyState, ErrorState, LoadingState } from '../../components/ui/States.tsx';
import { EXCEPTION_TYPE_LABELS, SHIPMENT_STATE_LABELS } from '../../lib/constants.ts';
import { formatNumber } from '../../lib/format.ts';
import { useDocumentTitle } from '../../lib/useDocumentTitle.ts';
import { fetchCohort, fetchCreatedCounts, fetchDeliveries, fetchExceptionsOpened, fetchLongestInState, LONGEST_COUNT } from './analyticsData.ts';
import { buildWindow, parseRange, RANGE_KEYS, RANGES, type RangeKey } from './analyticsRange.ts';
import { createLimiter, SCAN_MAX_PAGES, SCAN_PAGE_SIZE, type Collected } from './collect.ts';
import { deliveryMetrics, exceptionMetrics, formatDuration, formatShare, TO_DELIVERY_BINS, type DurationStats } from './metrics.ts';

/** Analytics figures change slowly; they count as fresh for five minutes and refresh only on request. */
const STALE_MS = 5 * 60_000;
/** At most this many analytics requests in flight at once, across the whole page. */
const MAX_CONCURRENT = 6;

/**
 * Categorical colours for the exception types, validated as a set on the white card surface: lightness band, chroma,
 * colour-vision separation for every pair (worst ΔE 8.4, Anomaly vs Late) and at least 3:1 contrast each (Stalled
 * 4.42, Late 3.20, Anomaly 3.41). Used only for marks and swatches; text stays in ink colours.
 */
const TYPE_SERIES: ChartSeries[] = [
  { key: 'STALLED', label: EXCEPTION_TYPE_LABELS.STALLED, color: '#2a78d6' },
  { key: 'LATE', label: EXCEPTION_TYPE_LABELS.LATE, color: '#eb6834' },
  { key: 'ANOMALY', label: EXCEPTION_TYPE_LABELS.ANOMALY, color: '#199e70' },
];
const SINGLE_SERIES = (key: string, label: string): ChartSeries[] => [{ key, label, color: '#2a78d6' }];
const SCAN_LIMIT = SCAN_PAGE_SIZE * SCAN_MAX_PAGES;

const iso = (ms: number) => new Date(ms).toISOString();
const DATE = new Intl.DateTimeFormat(undefined, { day: 'numeric', month: 'short', year: 'numeric' });

/**
 * Trends for a chosen window (7, 30 or 90 days, in the URL as ?range=). Every figure is exact or says how it is
 * limited: counts are list requests with size=1; deliveries and exceptions are read page by page, newest first, up
 * to a cap (a section that hits it says so). Nothing here needs a backend change.
 */
export function AnalyticsPage() {
  useDocumentTitle('Analytics');
  const { client } = useApiConnection();
  const [searchParams] = useSearchParams();
  const range = parseRange(searchParams.get('range'));
  const [now, setNow] = useState(() => Date.now());
  const period = useMemo(() => buildWindow(range, new Date(now)), [range, now]);
  const [limit] = useState(() => createLimiter(MAX_CONCURRENT));
  const start = period.start.toISOString();
  const end = period.end.toISOString();
  const common = { staleTime: STALE_MS, refetchOnWindowFocus: false } as const;

  const created = useQuery({ ...common, queryKey: queryKeys.analytics.created(start, end, range), queryFn: ({ signal }) => fetchCreatedCounts(client, limit, period.buckets, signal) });
  const cohort = useQuery({ ...common, queryKey: queryKeys.analytics.cohort(start, end), queryFn: ({ signal }) => fetchCohort(client, limit, period, signal) });
  const deliveries = useQuery({ ...common, queryKey: queryKeys.analytics.deliveries(start, end), queryFn: ({ signal }) => fetchDeliveries(client, limit, period, signal) });
  const exceptions = useQuery({ ...common, queryKey: queryKeys.analytics.exceptions(start, end), queryFn: ({ signal }) => fetchExceptionsOpened(client, limit, period, signal) });
  const longest = useQuery({ ...common, queryKey: queryKeys.analytics.longest, queryFn: ({ signal }) => fetchLongestInState(client, limit, signal) });
  const summary = useQuery({ ...common, queryKey: queryKeys.shipments.summary, queryFn: ({ signal }) => limit(() => getShipmentSummary(client, signal)) });
  const all: UseQueryResult<unknown>[] = [created, cohort, deliveries, exceptions, longest, summary];

  const delivery = useMemo(() => deliveries.data && deliveryMetrics(deliveries.data.items, period.buckets), [deliveries.data, period.buckets]);
  const exception = useMemo(() => exceptions.data && exceptionMetrics(exceptions.data.items, period.buckets), [exceptions.data, period.buckets]);
  const createdTotal = created.data?.reduce((sum, n) => sum + n, 0);

  // Manual refresh only: re-anchor the window on today, then refetch every section; busy until all settle.
  const [refreshing, setRefreshing] = useState(false);
  const inFlight = useRef(false);
  async function refreshAll() {
    if (inFlight.current) {
      return;
    }
    inFlight.current = true;
    setRefreshing(true);
    setNow(Date.now());
    try {
      await Promise.all(all.map((q) => q.refetch()));
    } finally {
      inFlight.current = false;
      setRefreshing(false);
    }
  }

  const loadedAt = all.filter((q) => q.data !== undefined).map((q) => q.dataUpdatedAt);
  const lastDay = new Date(period.end.getTime() - 1);

  return (
    <div className="flex flex-col gap-6">
      <PageHeader
        title="Analytics"
        description={(
          <>
            {RANGES[range].label} ({DATE.format(period.start)} – {DATE.format(lastDay)}, local time)
            {loadedAt.length > 0 && <>; figures as of <DateTime value={iso(Math.min(...loadedAt))} /></>}.
          </>
        )}
        actions={(
          <Button variant="secondary" onClick={() => void refreshAll()} disabled={refreshing} aria-busy={refreshing}>
            <RefreshCw aria-hidden="true" className={refreshing ? 'size-4 motion-safe:animate-spin' : 'size-4'} />
            Refresh
          </Button>
        )}
      />

      <RangePicker selected={range} />

      <section aria-label="Key figures" className="grid grid-cols-2 gap-3 sm:gap-4 md:grid-cols-3 xl:grid-cols-6">
        <StatTile label="Shipments created" value={createdTotal} unavailable={created.isLoadingError} stale={created.isRefetchError} />
        <StatTile label="Delivered" value={delivery?.delivered} unavailable={deliveries.isLoadingError} stale={deliveries.isRefetchError} detail={deliveries.data?.truncated ? 'Partial: see Deliveries' : undefined} />
        <StatTile
          label="Delivered on time"
          value={delivery && formatShare(delivery.onTime, delivery.withEta)}
          unavailable={deliveries.isLoadingError}
          stale={deliveries.isRefetchError}
          detail={delivery && `${formatNumber(delivery.onTime)} of ${formatNumber(delivery.withEta)} with an ETA`}
        />
        <StatTile label="Median time to delivery" value={delivery && formatDuration(delivery.toDelivery.median)} unavailable={deliveries.isLoadingError} stale={deliveries.isRefetchError} detail="From the first tracking event" />
        <StatTile label="Exceptions opened" value={exception?.opened} unavailable={exceptions.isLoadingError} stale={exceptions.isRefetchError} detail={exceptions.data?.truncated ? 'Partial: see Exceptions' : undefined} />
        <StatTile
          label="Shipments with ignored events"
          value={summary.data?.withIgnoredEvents}
          unavailable={summary.isLoadingError}
          stale={summary.isRefetchError}
          detail={summary.data && `Of ${formatNumber(summary.data.totalShipments)} in total (all time)`}
        />
      </section>

      <div className="grid grid-cols-1 gap-6 xl:grid-cols-2">
        <Section title="Shipments created" description="By the day the first event for a shipment was received." query={created}>
          {(counts) => (
            <ColumnChart label="Shipments created per period" valueLabel="Shipments" categories={period.buckets} series={SINGLE_SERIES('created', 'Shipments')} values={[counts]} />
          )}
        </Section>

        <Section title="Where this period's shipments are now" description="Current state of the shipments created in the window; select a state to list them." query={cohort}>
          {(byState) => {
            const total = SHIPMENT_STATES.reduce((sum, s) => sum + byState[s], 0);
            return total === 0
              ? <EmptyState icon={PackageSearch} title="No shipments created in this period" />
              : (
                <BarList
                  label="Current state of shipments created in the window"
                  showShare
                  items={SHIPMENT_STATES.map((state) => ({
                    key: state,
                    label: SHIPMENT_STATE_LABELS[state],
                    value: byState[state],
                    to: `/shipments?${new URLSearchParams({ state, createdFrom: start, createdTo: end })}`,
                  }))}
                />
              );
          }}
        </Section>

        <Section title="Deliveries" description="By delivery time (the delivery event's time)." query={deliveries} className="xl:col-span-2" partial={deliveries.data && <PartialNote collected={deliveries.data} what="deliveries" timeOf={(s) => s.stateSince} />}>
          {() => delivery!.delivered === 0 ? <EmptyState icon={PackageSearch} title="No deliveries in this period" /> : (
            <div className="flex flex-col gap-6">
              <ColumnChart label="Deliveries per period" valueLabel="Delivered" categories={period.buckets} series={SINGLE_SERIES('delivered', 'Delivered')} values={[delivery!.perBucket]} />
              <div className="grid grid-cols-1 gap-6 lg:grid-cols-2">
                <div>
                  <h3 className="text-sm font-semibold text-slate-900">Time to delivery</h3>
                  <p className="mb-3 text-xs text-slate-500">
                    From the shipment's earliest tracking event of any type (label created, ETA update, scan) to the delivery event. This is
                    not pickup-to-delivery: the API does not expose a pickup time.
                  </p>
                  <Stats rows={[['Median', formatDuration(delivery!.toDelivery.median)], ['90th percentile', formatDuration(delivery!.toDelivery.p90)]]} />
                  <div className="mt-3">
                    <BarList label="Time to delivery distribution" showShare items={TO_DELIVERY_BINS.map((bin, i) => ({ key: bin.label, label: bin.label, value: delivery!.toDeliveryHistogram[i]! }))} />
                  </div>
                </div>
                <div>
                  <h3 className="text-sm font-semibold text-slate-900">Against the ETA</h3>
                  <p className="mb-3 text-xs text-slate-500">On time means delivered at or before the ETA the shipment had at delivery (the backend's grace period is not included).</p>
                  <Stats rows={[
                    ['With an ETA', formatNumber(delivery!.withEta)],
                    ['On time', `${formatNumber(delivery!.onTime)} (${formatShare(delivery!.onTime, delivery!.withEta)})`],
                    ['Late', `${formatNumber(delivery!.withEta - delivery!.onTime)} (${formatShare(delivery!.withEta - delivery!.onTime, delivery!.withEta)})`],
                    ['Median lateness', formatDuration(delivery!.lateness.median)],
                    ['90th percentile lateness', formatDuration(delivery!.lateness.p90)],
                    ['Without an ETA', formatNumber(delivery!.delivered - delivery!.withEta)],
                  ]} />
                </div>
              </div>
            </div>
          )}
        </Section>

        <Section title="Exceptions" description="Records opened in the window, by type, whatever their status now." query={exceptions} className="xl:col-span-2" partial={exceptions.data && <PartialNote collected={exceptions.data} what="exception records" timeOf={(r) => r.openedAt} />}>
          {() => exception!.opened === 0 ? <EmptyState icon={ShieldCheck} title="No exceptions opened in this period" /> : (
            <div className="flex flex-col gap-6">
              <ColumnChart
                label="Exceptions opened per period, by type"
                valueLabel="Opened"
                categories={period.buckets}
                series={TYPE_SERIES}
                values={EXCEPTION_TYPES.map((type) => exception!.perBucket.map((counts) => counts[type]))}
              />
              <HandlingTable rows={exception!.handling} />
            </div>
          )}
        </Section>

        <Section title="Longest in current state" description={`The in-progress shipments (up to ${LONGEST_COUNT}) that have been in their current state longest (pending shipments have no state change yet).`} query={longest} className="xl:col-span-2">
          {(shipments) => shipments.length === 0 ? <EmptyState icon={ShieldCheck} title="No shipments in progress" /> : (
            <div className="overflow-x-auto">
              <table className="w-full text-sm">
                <caption className="sr-only">In-progress shipments longest in their current state</caption>
                <thead className="text-left text-xs font-medium text-slate-500">
                  <tr><th scope="col" className="py-2 pr-3">Shipment</th><th scope="col" className="py-2 pr-3">State</th><th scope="col" className="hidden py-2 pr-3 sm:table-cell">In this state since</th><th scope="col" className="py-2 text-right">For</th></tr>
                </thead>
                <tbody className="divide-y divide-slate-100">
                  {shipments.map((s) => (
                    <tr key={s.shipmentId}>
                      <td className="py-2 pr-3"><Link to={`/shipments/${encodeURIComponent(s.shipmentRef)}`} className="font-mono font-medium break-all text-blue-700 hover:underline">{s.shipmentRef}</Link></td>
                      <td className="py-2 pr-3"><ShipmentStateBadge state={s.state} /></td>
                      <td className="hidden py-2 pr-3 text-slate-600 sm:table-cell"><DateTime value={s.stateSince} /></td>
                      <td className="py-2 text-right whitespace-nowrap tabular-nums">{formatDuration(now - new Date(s.stateSince!).getTime())}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </Section>
      </div>
    </div>
  );
}

function RangePicker({ selected }: { selected: RangeKey }) {
  return (
    <nav aria-label="Time range" className="flex flex-wrap gap-1 self-start rounded-lg border border-slate-200 bg-white p-1">
      {RANGE_KEYS.map((key) => (
        <Link
          key={key}
          to={`?range=${key}`}
          aria-current={key === selected ? 'page' : undefined}
          className={key === selected
            ? 'rounded-md bg-slate-900 px-3 py-1.5 text-sm font-medium text-white'
            : 'rounded-md px-3 py-1.5 text-sm font-medium text-slate-600 hover:bg-slate-100 focus-visible:outline-2 focus-visible:outline-blue-600'}
        >
          {RANGES[key].label}
        </Link>
      ))}
    </nav>
  );
}

/**
 * A card for one section's request: its data whenever there is some; a note (with a retry of this section) when the
 * latest refresh failed and the data shown is older; the error with a retry when it never loaded; else loading.
 */
function Section<T>({ title, description, query, className, partial, children }: {
  title: string;
  description: string;
  query: UseQueryResult<T>;
  className?: string;
  partial?: ReactNode;
  children: (data: T) => ReactNode;
}) {
  const retry = <Button variant="secondary" className="ml-auto shrink-0 px-2.5 py-1 text-xs" onClick={() => void query.refetch()} aria-label={`Retry section: ${title}`}>Retry section</Button>;
  return (
    <Card title={title} description={description} className={className}>
      {query.isRefetchError && (
        <Note>
          <span>Could not refresh this section; showing data from <DateTime value={iso(query.dataUpdatedAt)} />.</span>
          {retry}
        </Note>
      )}
      {query.data !== undefined && partial}
      {query.data !== undefined ? children(query.data) : query.isError
        ? <ErrorState error={query.error} onRetry={() => void query.refetch()} retryLabel="Retry section" retryAccessibleName={`Retry section: ${title}`} />
        : <LoadingState lines={5} label={`Loading ${title.toLowerCase()}`} />}
    </Card>
  );
}

function Note({ children }: { children: ReactNode }) {
  return (
    <div className="mb-4 flex flex-wrap items-center gap-2 rounded-md border border-amber-200 bg-amber-50 px-3 py-2 text-sm text-amber-900">
      <AlertTriangle aria-hidden="true" className="size-4 shrink-0" />
      {children}
    </div>
  );
}

/** Says when a scan stopped at its cap, and how far back the figures go. */
function PartialNote<T>({ collected, what, timeOf }: { collected: Collected<T>; what: string; timeOf: (item: T) => string | null }) {
  if (!collected.truncated) {
    return null;
  }
  const oldest = collected.items.at(-1);
  return (
    <Note>
      <span>
        Partial: only the latest {formatNumber(SCAN_LIMIT)} {what} were read
        {oldest && timeOf(oldest) && <>, back to <DateTime value={timeOf(oldest)} /></>}. Earlier days in this window are undercounted.
      </span>
    </Note>
  );
}

function Stats({ rows }: { rows: [string, string][] }) {
  return (
    <dl className="grid grid-cols-[auto_1fr] gap-x-4 gap-y-1 text-sm">
      {rows.map(([term, value]) => (
        <div key={term} className="contents">
          <dt className="text-slate-500">{term}</dt>
          <dd className="text-right font-medium text-slate-900 tabular-nums">{value}</dd>
        </div>
      ))}
    </dl>
  );
}

function HandlingTable({ rows }: { rows: ReturnType<typeof exceptionMetrics>['handling'] }) {
  const time = (stats: DurationStats) => (
    <>
      {formatDuration(stats.median)}
      {stats.count > 1 && <span className="block text-xs text-slate-500">90%: {formatDuration(stats.p90)}</span>}
    </>
  );
  return (
    <div>
      <h3 className="text-sm font-semibold text-slate-900">Handling</h3>
      <p className="mb-2 text-xs text-slate-500">Times are medians from opening; resolved records need not have been acknowledged first.</p>
      <div className="overflow-x-auto">
        <table className="w-full text-sm">
          <caption className="sr-only">Handling of exceptions opened in the window, by type</caption>
          <thead className="text-left text-xs font-medium text-slate-500">
            <tr>
              <th scope="col" className="py-2 pr-3">Type</th>
              <th scope="col" className="py-2 pr-3 text-right">Opened</th>
              <th scope="col" className="py-2 pr-3 text-right">Acknowledged</th>
              <th scope="col" className="py-2 pr-3 text-right">Time to acknowledge</th>
              <th scope="col" className="py-2 pr-3 text-right">Resolved</th>
              <th scope="col" className="py-2 pr-3 text-right">Time to resolve</th>
              <th scope="col" className="py-2 text-right">Still active</th>
            </tr>
          </thead>
          <tbody className="divide-y divide-slate-100">
            {rows.map((row) => (
              <tr key={row.type} className={row.type === 'ALL' ? 'font-medium' : undefined}>
                <th scope="row" className="py-2 pr-3 text-left font-[inherit]">{row.type === 'ALL' ? 'All types' : EXCEPTION_TYPE_LABELS[row.type]}</th>
                <td className="py-2 pr-3 text-right tabular-nums">{formatNumber(row.opened)}</td>
                <td className="py-2 pr-3 text-right tabular-nums">{formatNumber(row.acknowledged)}</td>
                <td className="py-2 pr-3 text-right tabular-nums">{time(row.toAcknowledge)}</td>
                <td className="py-2 pr-3 text-right tabular-nums">{formatNumber(row.resolved)} <span className="text-xs text-slate-500">({formatShare(row.resolved, row.opened)})</span></td>
                <td className="py-2 pr-3 text-right tabular-nums">{time(row.toResolve)}</td>
                <td className="py-2 text-right tabular-nums">{formatNumber(row.stillActive)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </div>
  );
}
