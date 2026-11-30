import { describe, expect, it } from 'vitest';
import type { ExceptionRecord } from '../../../api/types.ts';
import { anomaliesByEvent } from './eventAnomalies.ts';

/** Details are stored JSON, so the tests also feed shapes the type does not allow. */
function record(overrides: Record<string, unknown>): ExceptionRecord {
  return {
    id: 'x', shipmentId: 's', shipmentRef: 'R', type: 'ANOMALY', detectionKey: 'EVENT=e', status: 'OPEN',
    openedAt: '2026-01-01T00:00:00Z', acknowledgedAt: null, acknowledgedBy: null, resolvedAt: null, resolvedBy: null,
    resolutionNote: null, conditionClearedAt: null,
    ...overrides,
  } as ExceptionRecord;
}

describe('anomaliesByEvent', () => {
  it('maps each still-anomalous event to its kind, and tells ignored events from applied ones', () => {
    const map = anomaliesByEvent([
      record({ details: { kind: 'AFTER_TERMINAL', eventId: 'e1' } }),
      record({ details: { kind: 'UNKNOWN_EVENT_TYPE', eventId: 'e2' }, status: 'RESOLVED' }), // resolution does not change the event
      record({ details: { kind: 'INVALID_ESTIMATED_DELIVERY', eventId: 'e3' } }),
    ]);
    expect(map.get('e1')).toEqual({ kind: 'AFTER_TERMINAL', ignored: true });
    expect(map.get('e2')).toEqual({ kind: 'UNKNOWN_EVENT_TYPE', ignored: true });
    expect(map.get('e3')).toEqual({ kind: 'INVALID_ESTIMATED_DELIVERY', ignored: false });
  });

  it('skips cleared conditions, other types and malformed details', () => {
    const map = anomaliesByEvent([
      record({ details: { kind: 'INVALID_TRANSITION', eventId: 'e1' }, conditionClearedAt: '2026-01-02T00:00:00Z' }),
      record({ type: 'STALLED', details: { kind: 'AFTER_TERMINAL', eventId: 'e2' } }),
      record({ details: null }),
      record({ details: { kind: 42, eventId: 'e3' } }),
      record({ details: { kind: 'AFTER_TERMINAL' } }),
    ]);
    expect(map.size).toBe(0);
  });

  it('keeps the first record for an event', () => {
    const map = anomaliesByEvent([
      record({ details: { kind: 'AFTER_TERMINAL', eventId: 'e1' } }),
      record({ details: { kind: 'INVALID_TRANSITION', eventId: 'e1' } }),
    ]);
    expect(map.get('e1')?.kind).toBe('AFTER_TERMINAL');
  });
});
