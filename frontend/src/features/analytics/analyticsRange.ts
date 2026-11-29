/**
 * The analytics time window: a number of whole local days ending with today, split into day or week buckets.
 * Every bucket is half-open ([start, end)), like the API's createdFrom/createdTo, so buckets never overlap and their
 * counts add up to the window's. Days are the viewer's local calendar days, built with calendar arithmetic (not
 * 24-hour steps), so a bucket across a daylight-saving change is still exactly one day.
 */

export const RANGE_KEYS = ['7d', '30d', '90d'] as const;
export type RangeKey = (typeof RANGE_KEYS)[number];
export const DEFAULT_RANGE: RangeKey = '30d';

export const RANGES: Record<RangeKey, { days: number; bucketDays: 1 | 7; label: string }> = {
  '7d': { days: 7, bucketDays: 1, label: 'Last 7 days' },
  '30d': { days: 30, bucketDays: 1, label: 'Last 30 days' },
  '90d': { days: 90, bucketDays: 7, label: 'Last 90 days' },
};

/** The `range` URL parameter; anything else (missing, misspelt) falls back to the default. */
export function parseRange(value: string | null | undefined): RangeKey {
  return (RANGE_KEYS as readonly string[]).includes(value ?? '') ? (value as RangeKey) : DEFAULT_RANGE;
}

export interface Bucket {
  /** Inclusive. */
  start: Date;
  /** Exclusive. */
  end: Date;
  /** Short axis label, e.g. "29 Nov" or "17–23 Nov". */
  label: string;
  /** Full label for tooltips and tables, e.g. "Sun, 29 Nov 2026" or "17 Nov – 23 Nov 2026". */
  fullLabel: string;
}

export interface AnalyticsWindow {
  range: RangeKey;
  start: Date;
  end: Date;
  buckets: Bucket[];
}

const SHORT_DAY = new Intl.DateTimeFormat(undefined, { day: 'numeric', month: 'short' });
const FULL_DAY = new Intl.DateTimeFormat(undefined, { weekday: 'short', day: 'numeric', month: 'short', year: 'numeric' });
const FULL_DATE = new Intl.DateTimeFormat(undefined, { day: 'numeric', month: 'short', year: 'numeric' });

/** Local midnight `days` calendar days after `date`'s local midnight. */
function addDays(date: Date, days: number): Date {
  return new Date(date.getFullYear(), date.getMonth(), date.getDate() + days);
}

/**
 * The window for `range` at `now`: from local midnight (days - 1) days ago up to tomorrow's local midnight, so today
 * (so far) is the last day. Week buckets are counted back from the end, so the oldest one may be shorter; its labels
 * show its real dates.
 */
export function buildWindow(range: RangeKey, now: Date = new Date()): AnalyticsWindow {
  const { days, bucketDays } = RANGES[range];
  const end = addDays(now, 1);
  const start = addDays(end, -days);
  // Sizes in days, oldest first: a shorter first bucket takes the remainder, then whole buckets up to today.
  const remainder = days % bucketDays;
  const sizes = [...(remainder > 0 ? [remainder] : []), ...Array.from({ length: Math.floor(days / bucketDays) }, () => bucketDays)];
  const buckets: Bucket[] = [];
  let offset = 0;
  for (const size of sizes) {
    buckets.push(makeBucket(addDays(start, offset), addDays(start, offset + size), bucketDays));
    offset += size;
  }
  return { range, start, end, buckets };
}

function makeBucket(start: Date, end: Date, bucketDays: number): Bucket {
  if (bucketDays === 1) {
    return { start, end, label: SHORT_DAY.format(start), fullLabel: FULL_DAY.format(start) };
  }
  const last = addDays(end, -1);
  const sameDay = last.getTime() === start.getTime();
  return {
    start,
    end,
    label: sameDay ? SHORT_DAY.format(start) : `${SHORT_DAY.format(start)}–${SHORT_DAY.format(last)}`,
    fullLabel: sameDay ? FULL_DATE.format(start) : `${SHORT_DAY.format(start)} – ${FULL_DATE.format(last)}`,
  };
}

/** Index of the bucket containing `time` (ms), or -1 outside the window. */
export function bucketIndex(buckets: readonly Bucket[], time: number): number {
  for (let i = 0; i < buckets.length; i++) {
    if (time >= buckets[i]!.start.getTime() && time < buckets[i]!.end.getTime()) {
      return i;
    }
  }
  return -1;
}
