import type { ExceptionRecord, ExceptionType, Shipment } from '../../api/types.ts';
import { EXCEPTION_TYPES } from '../../api/types.ts';
import { bucketIndex, type Bucket } from './analyticsRange.ts';

/** Pure calculations behind the analytics page. Times are ms since the epoch; durations are ms. */

const HOUR = 3_600_000;
const DAY = 24 * HOUR;

const ms = (iso: string) => new Date(iso).getTime();

/** How many of `times` fall in each bucket (times outside every bucket are not counted). */
export function countByBucket(times: readonly number[], buckets: readonly Bucket[]): number[] {
  const counts = buckets.map(() => 0);
  for (const time of times) {
    const index = bucketIndex(buckets, time);
    if (index >= 0) {
      counts[index]! += 1;
    }
  }
  return counts;
}

/**
 * The p-th percentile (0-100) by linear interpolation between closest ranks (the common "type 7" definition, so the
 * median of [1, 2, 3, 4] is 2.5); undefined for no values.
 */
export function percentile(values: readonly number[], p: number): number | undefined {
  if (values.length === 0) {
    return undefined;
  }
  const sorted = [...values].sort((a, b) => a - b);
  const rank = (p / 100) * (sorted.length - 1);
  const low = Math.floor(rank);
  const high = Math.ceil(rank);
  return sorted[low]! + (sorted[high]! - sorted[low]!) * (rank - low);
}

export interface DurationStats {
  count: number;
  median: number | undefined;
  p90: number | undefined;
}

export function durationStats(values: readonly number[]): DurationStats {
  return { count: values.length, median: percentile(values, 50), p90: percentile(values, 90) };
}

/** Time-to-delivery histogram buckets, each [from, to) in ms; the last is open-ended. */
export const TO_DELIVERY_BINS: readonly { label: string; from: number; to: number }[] = [
  { label: 'Under 1 day', from: 0, to: DAY },
  { label: '1–2 days', from: DAY, to: 2 * DAY },
  { label: '2–3 days', from: 2 * DAY, to: 3 * DAY },
  { label: '3–5 days', from: 3 * DAY, to: 5 * DAY },
  { label: '5–7 days', from: 5 * DAY, to: 7 * DAY },
  { label: '7 days or more', from: 7 * DAY, to: Infinity },
];

export function histogram(values: readonly number[], bins = TO_DELIVERY_BINS): number[] {
  return bins.map(({ from, to }) => values.filter((v) => v >= from && v < to).length);
}

export interface DeliveryMetrics {
  delivered: number;
  perBucket: number[];
  /**
   * Delivery time minus the shipment's earliest tracking event of any type (firstOccurredAt: event time, not the
   * backend's receipt time createdAt). Not pickup-to-delivery: the list API has no pickup time.
   */
  toDelivery: DurationStats;
  toDeliveryHistogram: number[];
  /** Shipments that had an ETA when delivered. */
  withEta: number;
  /** Delivered at or before the ETA (strict: the backend's lateness grace is not exposed by the API). */
  onTime: number;
  /** How late the late ones were (delivery time minus ETA). */
  lateness: DurationStats;
}

/**
 * Delivered shipments' figures. A delivered shipment's stateSince is its delivery time (DELIVERED is terminal) and
 * expectedDeliveryAt is the ETA frozen just before delivery, so both comparisons are exact. Time to delivery starts
 * at firstOccurredAt, the earliest occurred_at over all the shipment's events (label created, ETA updates and ignored
 * events included), which is event time; createdAt (when the backend first received an event) is never used.
 */
export function deliveryMetrics(shipments: readonly Shipment[], buckets: readonly Bucket[]): DeliveryMetrics {
  const delivered = shipments.filter((s) => s.stateSince);
  const deliveredAt = delivered.map((s) => ms(s.stateSince!));
  const toDelivery = delivered.filter((s) => s.firstOccurredAt).map((s) => Math.max(0, ms(s.stateSince!) - ms(s.firstOccurredAt!)));
  const withEta = delivered.filter((s) => s.expectedDeliveryAt);
  const late = withEta.map((s) => ms(s.stateSince!) - ms(s.expectedDeliveryAt!)).filter((d) => d > 0);
  return {
    delivered: delivered.length,
    perBucket: countByBucket(deliveredAt, buckets),
    toDelivery: durationStats(toDelivery),
    toDeliveryHistogram: histogram(toDelivery),
    withEta: withEta.length,
    onTime: withEta.length - late.length,
    lateness: durationStats(late),
  };
}

export interface HandlingRow {
  type: ExceptionType | 'ALL';
  opened: number;
  acknowledged: number;
  resolved: number;
  stillActive: number;
  /** Opened -> acknowledged, for those acknowledged. */
  toAcknowledge: DurationStats;
  /** Opened -> resolved, for those resolved. */
  toResolve: DurationStats;
}

export interface ExceptionMetrics {
  opened: number;
  /** Per bucket, per type (in EXCEPTION_TYPES order). */
  perBucket: Record<ExceptionType, number>[];
  /** Overall first, then one row per type. */
  handling: HandlingRow[];
}

/** Figures for the exceptions opened in the window (the cohort), by the time they were opened. */
export function exceptionMetrics(records: readonly ExceptionRecord[], buckets: readonly Bucket[]): ExceptionMetrics {
  const perBucket = buckets.map(() => Object.fromEntries(EXCEPTION_TYPES.map((t) => [t, 0])) as Record<ExceptionType, number>);
  for (const record of records) {
    const index = bucketIndex(buckets, ms(record.openedAt));
    if (index >= 0) {
      perBucket[index]![record.type] += 1;
    }
  }
  const row = (type: HandlingRow['type'], subset: readonly ExceptionRecord[]): HandlingRow => ({
    type,
    opened: subset.length,
    acknowledged: subset.filter((r) => r.acknowledgedAt).length,
    resolved: subset.filter((r) => r.resolvedAt).length,
    stillActive: subset.filter((r) => r.status !== 'RESOLVED').length,
    toAcknowledge: durationStats(subset.filter((r) => r.acknowledgedAt).map((r) => ms(r.acknowledgedAt!) - ms(r.openedAt))),
    toResolve: durationStats(subset.filter((r) => r.resolvedAt).map((r) => ms(r.resolvedAt!) - ms(r.openedAt))),
  });
  return {
    opened: records.length,
    perBucket,
    handling: [row('ALL', records), ...EXCEPTION_TYPES.map((type) => row(type, records.filter((r) => r.type === type)))],
  };
}

/** A duration for people: "under 1 min", "45 min", "3 h 20 min", "2 d 4 h". */
export function formatDuration(value: number | undefined): string {
  if (value === undefined) {
    return '—';
  }
  const minutes = Math.round(value / 60_000);
  if (minutes < 1) {
    return 'under 1 min';
  }
  if (minutes < 60) {
    return `${minutes} min`;
  }
  const hours = Math.floor(minutes / 60);
  if (hours < 48) {
    const rest = minutes % 60;
    return rest ? `${hours} h ${rest} min` : `${hours} h`;
  }
  const days = Math.floor(hours / 24);
  const restHours = hours % 24;
  return restHours ? `${days} d ${restHours} h` : `${days} d`;
}

/** A share as a whole percentage, or "—" when there is nothing to divide by. */
export function formatShare(part: number, whole: number): string {
  return whole === 0 ? '—' : `${Math.round((part / whole) * 100)}%`;
}
