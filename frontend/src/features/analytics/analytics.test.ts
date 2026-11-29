import { describe, expect, it } from 'vitest';
import type { ExceptionRecord, Shipment } from '../../api/types.ts';
import { bucketIndex, buildWindow, parseRange } from './analyticsRange.ts';
import { collectWindow, createLimiter, type PageOf } from './collect.ts';
import { deliveryMetrics, exceptionMetrics, formatDuration, formatShare, histogram, percentile } from './metrics.ts';

const HOUR = 3_600_000;
const DAY = 24 * HOUR;
const NOW = new Date(2026, 10, 29, 15, 30); // 29 Nov 2026, 15:30 local

describe('analytics window', () => {
  it('reads the range parameter and falls back to 30 days', () => {
    expect(parseRange('7d')).toBe('7d');
    expect(parseRange('90d')).toBe('90d');
    expect(parseRange(null)).toBe('30d');
    expect(parseRange('365d')).toBe('30d');
  });

  it('covers whole local days ending with today, in contiguous day buckets', () => {
    const period = buildWindow('7d', NOW);
    expect(period.start).toEqual(new Date(2026, 10, 23));
    expect(period.end).toEqual(new Date(2026, 10, 30));
    expect(period.buckets).toHaveLength(7);
    period.buckets.forEach((bucket, i) => {
      expect(bucket.start).toEqual(new Date(2026, 10, 23 + i));
      expect(bucket.end).toEqual(new Date(2026, 10, 24 + i));
    });
  });

  it('starts every bucket at local midnight, so a daylight-saving change cannot shift a day', () => {
    for (const range of ['30d', '90d'] as const) {
      const { buckets, start, end } = buildWindow(range, NOW);
      expect(buckets[0]!.start).toEqual(start);
      expect(buckets.at(-1)!.end).toEqual(end);
      buckets.forEach((bucket, i) => {
        expect([bucket.start.getHours(), bucket.start.getMinutes()]).toEqual([0, 0]);
        if (i > 0) {
          expect(bucket.start).toEqual(buckets[i - 1]!.end); // no gaps, no overlaps
        }
      });
    }
  });

  it('groups 90 days into weeks counted back from today, the oldest taking the remainder', () => {
    const { buckets } = buildWindow('90d', NOW);
    expect(buckets).toHaveLength(13);
    const days = buckets.map((b) => Math.round((b.end.getTime() - b.start.getTime()) / DAY));
    expect(days[0]).toBe(6); // 90 = 6 + 12 * 7
    expect(days.slice(1).every((d) => d === 7)).toBe(true);
    expect(buckets.at(-1)!.end).toEqual(new Date(2026, 10, 30));
  });

  it('puts a time in the bucket whose start it is at or after and whose end it is before', () => {
    const { buckets } = buildWindow('7d', NOW);
    expect(bucketIndex(buckets, buckets[2]!.start.getTime())).toBe(2);
    expect(bucketIndex(buckets, buckets[2]!.end.getTime() - 1)).toBe(2);
    expect(bucketIndex(buckets, buckets[2]!.end.getTime())).toBe(3);
    expect(bucketIndex(buckets, buckets[0]!.start.getTime() - 1)).toBe(-1);
    expect(bucketIndex(buckets, buckets[6]!.end.getTime())).toBe(-1);
  });
});

describe('collectWindow', () => {
  const start = new Date(2026, 10, 1);
  const end = new Date(2026, 10, 30);
  type Item = { id: string; at: number };
  const item = (id: string, at: Date): Item => ({ id, at: at.getTime() });
  function pager(pages: Item[][]) {
    const requested: number[] = [];
    return {
      requested,
      fetchPage: async (page: number): Promise<PageOf<Item>> => {
        requested.push(page);
        return { content: pages[page] ?? [], totalPages: pages.length };
      },
    };
  }
  const options = { timeOf: (i: Item) => i.at, idOf: (i: Item) => i.id, start, end };

  it('stops at the first record older than the window, without reading further pages', async () => {
    const api = pager([
      [item('a', new Date(2026, 10, 20)), item('b', new Date(2026, 10, 10))],
      [item('c', new Date(2026, 10, 2)), item('d', new Date(2026, 9, 31)), item('e', new Date(2026, 9, 1))],
      [item('f', new Date(2026, 8, 1))],
    ]);
    const result = await collectWindow({ ...options, fetchPage: api.fetchPage });
    expect(result.items.map((i) => i.id)).toEqual(['a', 'b', 'c']);
    expect(result).toMatchObject({ truncated: false, pages: 2 });
    expect(api.requested).toEqual([0, 1]);
  });

  it('includes the window start, skips records at or after the end, and keeps a record seen twice once', async () => {
    const api = pager([
      [item('future', end), item('a', new Date(2026, 10, 29, 23, 59)), item('b', start)],
      [item('b', start)], // the list shifted while paging
    ]);
    const result = await collectWindow({ ...options, fetchPage: api.fetchPage });
    expect(result.items.map((i) => i.id)).toEqual(['a', 'b']);
    expect(result.truncated).toBe(false);
  });

  it('stops at the last page', async () => {
    const api = pager([[item('a', new Date(2026, 10, 5))]]);
    expect(await collectWindow({ ...options, fetchPage: api.fetchPage })).toMatchObject({ truncated: false, pages: 1 });
    expect(api.requested).toEqual([0]);
  });

  it('reports truncation when the cap is reached inside the window', async () => {
    const api = pager([[item('a', new Date(2026, 10, 20))], [item('b', new Date(2026, 10, 15))], [item('c', new Date(2026, 10, 10))]]);
    const result = await collectWindow({ ...options, fetchPage: api.fetchPage, maxPages: 2 });
    expect(result).toMatchObject({ truncated: true, pages: 2 });
    expect(result.items.map((i) => i.id)).toEqual(['a', 'b']);
    expect(api.requested).toEqual([0, 1]);
  });

  it('stops when cancelled', async () => {
    const controller = new AbortController();
    controller.abort();
    await expect(collectWindow({ ...options, fetchPage: pager([[]]).fetchPage, signal: controller.signal })).rejects.toThrow();
  });
});

describe('createLimiter', () => {
  it('never runs more than the limit at once and runs everything', async () => {
    const limit = createLimiter(2);
    let active = 0;
    let peak = 0;
    const releases: (() => void)[] = [];
    const tasks = Array.from({ length: 5 }, (_, i) => limit(async () => {
      active++;
      peak = Math.max(peak, active);
      await new Promise<void>((resolve) => releases.push(resolve));
      active--;
      return i;
    }));
    // Release whatever is waiting until all five have run.
    while (releases.length > 0 || active > 0) {
      await Promise.resolve();
      releases.shift()?.();
      await new Promise((resolve) => setTimeout(resolve, 0));
    }
    expect(await Promise.all(tasks)).toEqual([0, 1, 2, 3, 4]);
    expect(peak).toBe(2);
  });
});

describe('metrics', () => {
  it('computes percentiles by linear interpolation', () => {
    expect(percentile([], 50)).toBeUndefined();
    expect(percentile([4, 1, 3, 2], 50)).toBe(2.5);
    expect(percentile([10], 90)).toBe(10);
    expect(percentile([1, 2, 3, 4, 5, 6, 7, 8, 9, 10], 90)).toBeCloseTo(9.1);
  });

  it('bins times to delivery with each bin including its lower bound', () => {
    expect(histogram([0, DAY - 1, DAY, 2 * DAY, 5 * DAY - 1, 7 * DAY, 30 * DAY])).toEqual([2, 1, 1, 1, 0, 2]);
  });

  const shipment = (over: Partial<Shipment>): Shipment => ({
    shipmentId: over.shipmentRef ?? 's', shipmentRef: 's', state: 'DELIVERED', stateSince: null, expectedDeliveryAt: null,
    firstOccurredAt: null, lastOccurredAt: null, eventCount: 1, ignoredEventCount: 0, createdAt: '2026-11-01T00:00:00Z', updatedAt: '2026-11-01T00:00:00Z', ...over,
  });

  it('measures deliveries: per bucket, time to delivery, and on time against the ETA (on the ETA counts as on time)', () => {
    const { buckets } = buildWindow('7d', NOW);
    const at = (day: number, hour = 12) => new Date(buckets[day]!.start.getTime() + hour * HOUR).toISOString();
    const first = (iso: string, hoursBefore: number) => new Date(new Date(iso).getTime() - hoursBefore * HOUR).toISOString();
    const d1 = at(0);
    const d2 = at(3);
    const d3 = at(3, 18);
    const metrics = deliveryMetrics([
      shipment({ shipmentRef: 'a', stateSince: d1, firstOccurredAt: first(d1, 24), expectedDeliveryAt: d1 }), // exactly on the ETA
      shipment({ shipmentRef: 'b', stateSince: d2, firstOccurredAt: first(d2, 72), expectedDeliveryAt: first(d2, 2) }), // 2 h late
      shipment({ shipmentRef: 'c', stateSince: d3, firstOccurredAt: first(d3, 6), expectedDeliveryAt: null }), // no ETA
    ], buckets);
    expect(metrics.delivered).toBe(3);
    expect(metrics.perBucket).toEqual([1, 0, 0, 2, 0, 0, 0]);
    expect(metrics.toDelivery.median).toBe(24 * HOUR);
    expect(metrics.toDeliveryHistogram).toEqual([1, 1, 0, 1, 0, 0]);
    expect(metrics).toMatchObject({ withEta: 2, onTime: 1 });
    expect(metrics.lateness).toMatchObject({ count: 1, median: 2 * HOUR });
  });

  it('starts time to delivery at the earliest event time (firstOccurredAt), never at the receipt time (createdAt)', () => {
    const { buckets } = buildWindow('7d', NOW);
    const deliveredAt = buckets[4]!.start.getTime() + 12 * HOUR;
    const iso = (time: number) => new Date(time).toISOString();
    const metrics = deliveryMetrics([
      // First event happened 30 h before delivery but reached the backend 5 days late (backfilled).
      shipment({ shipmentRef: 'late-received', stateSince: iso(deliveredAt), firstOccurredAt: iso(deliveredAt - 30 * HOUR), createdAt: iso(deliveredAt + 5 * DAY) }),
      // Received promptly, 2 h after its first event.
      shipment({ shipmentRef: 'prompt', stateSince: iso(deliveredAt), firstOccurredAt: iso(deliveredAt - 30 * HOUR), createdAt: iso(deliveredAt - 28 * HOUR) }),
    ], buckets);
    expect(metrics.toDelivery).toMatchObject({ count: 2, median: 30 * HOUR, p90: 30 * HOUR });
  });

  it('measures exceptions opened in the window by type, with handling times for the cohort', () => {
    const { buckets } = buildWindow('7d', NOW);
    const opened = (day: number) => new Date(buckets[day]!.start.getTime() + 9 * HOUR).toISOString();
    const plus = (iso: string, hours: number) => new Date(new Date(iso).getTime() + hours * HOUR).toISOString();
    const record = (over: Partial<ExceptionRecord> & Pick<ExceptionRecord, 'id' | 'type' | 'openedAt'>): ExceptionRecord => ({
      shipmentId: 's', shipmentRef: 's', detectionKey: 'k', status: 'OPEN', details: {} as never, acknowledgedAt: null, acknowledgedBy: null,
      resolvedAt: null, resolvedBy: null, resolutionNote: null, conditionClearedAt: null, ...over,
    } as ExceptionRecord);
    const o1 = opened(1);
    const o2 = opened(1);
    const o3 = opened(5);
    const metrics = exceptionMetrics([
      record({ id: '1', type: 'STALLED', openedAt: o1, status: 'RESOLVED', acknowledgedAt: plus(o1, 1), resolvedAt: plus(o1, 5) }),
      record({ id: '2', type: 'LATE', openedAt: o2, status: 'RESOLVED', resolvedAt: plus(o2, 3) }), // resolved without acknowledging
      record({ id: '3', type: 'STALLED', openedAt: o3, status: 'ACKNOWLEDGED', acknowledgedAt: plus(o3, 2) }),
    ], buckets);
    expect(metrics.opened).toBe(3);
    expect(metrics.perBucket[1]).toEqual({ STALLED: 1, LATE: 1, ANOMALY: 0 });
    expect(metrics.perBucket[5]).toEqual({ STALLED: 1, LATE: 0, ANOMALY: 0 });
    const [all, stalled, late, anomaly] = metrics.handling;
    expect(all).toMatchObject({ type: 'ALL', opened: 3, acknowledged: 2, resolved: 2, stillActive: 1 });
    expect(all!.toAcknowledge.median).toBe(1.5 * HOUR);
    expect(all!.toResolve.median).toBe(4 * HOUR);
    expect(stalled).toMatchObject({ opened: 2, acknowledged: 2, resolved: 1, stillActive: 1 });
    expect(late).toMatchObject({ opened: 1, acknowledged: 0, resolved: 1, stillActive: 0 });
    expect(anomaly).toMatchObject({ opened: 0, toResolve: { count: 0, median: undefined } });
  });

  it('formats durations and shares for people', () => {
    expect(formatDuration(undefined)).toBe('—');
    expect(formatDuration(20_000)).toBe('under 1 min');
    expect(formatDuration(45 * 60_000)).toBe('45 min');
    expect(formatDuration(3 * HOUR + 20 * 60_000)).toBe('3 h 20 min');
    expect(formatDuration(30 * HOUR)).toBe('30 h');
    expect(formatDuration(52 * HOUR)).toBe('2 d 4 h');
    expect(formatDuration(3 * DAY)).toBe('3 d');
    expect(formatShare(1, 3)).toBe('33%');
    expect(formatShare(0, 0)).toBe('—');
  });
});
