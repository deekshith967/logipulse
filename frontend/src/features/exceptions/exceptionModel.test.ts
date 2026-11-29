import { describe, expect, it } from 'vitest';
import type { ExceptionRecord } from '../../api/types.ts';
import { exceptionDetailRows, formatIsoDuration, summarizeException } from './describeException.ts';
import { parseExceptionSearch, toExceptionApiQuery, toExceptionSearchParams } from './exceptionSearch.ts';

const parse = (query: string) => parseExceptionSearch(new URLSearchParams(query));

describe('exception search (page URL <-> API query)', () => {
  it('defaults to active exceptions, page 1, 20 per page, with the status always sent', () => {
    const search = parse('');
    expect(toExceptionApiQuery(search)).toEqual({ status: 'ACTIVE', type: undefined, shipmentRef: undefined, page: 0, size: 20 });
    expect(toExceptionSearchParams(search).toString()).toBe('');
  });

  it('keeps valid values, round-trips, and drops invalid ones', () => {
    const search = parse('status=RESOLVED&type=LATE&shipmentRef=SHP-9&page=2&size=50');
    expect(toExceptionApiQuery(search)).toEqual({ status: 'RESOLVED', type: 'LATE', shipmentRef: 'SHP-9', page: 1, size: 50 });
    expect(parse(toExceptionSearchParams(search).toString())).toEqual(search);
    expect(toExceptionApiQuery(parse('status=closed&type=FIRE&page=0&size=7&tenant=x'))).toEqual(
      { status: 'ACTIVE', type: undefined, shipmentRef: undefined, page: 0, size: 20 },
    );
  });
});

function record(type: ExceptionRecord['type'], details: unknown): ExceptionRecord {
  return {
    id: 'x', shipmentId: 's', shipmentRef: 'SHP-1', type, detectionKey: 'k', status: 'OPEN', details, openedAt: '2026-09-01T00:00:00Z',
    acknowledgedAt: null, acknowledgedBy: null, resolvedAt: null, resolvedBy: null, resolutionNote: null, conditionClearedAt: null,
  } as ExceptionRecord;
}

describe('exception descriptions', () => {
  it('formats ISO durations', () => {
    expect(formatIsoDuration('PT48H')).toBe('48 h');
    expect(formatIsoDuration('PT1H30M')).toBe('1 h 30 min');
    expect(formatIsoDuration('P2D')).toBe('P2D');
    expect(formatIsoDuration(undefined)).toBeUndefined();
  });

  it('summarizes each type from its details', () => {
    expect(summarizeException(record('STALLED', { frontier: '2026-09-01T10:00:00Z', threshold: 'PT48H' }))).toMatch(/^No progress since .+ \(threshold 48 h\)$/);
    expect(summarizeException(record('LATE', { expectedDeliveryAt: '2026-09-01T18:00:00Z', grace: 'PT1H' }))).toMatch(/^Not delivered by .+ \(\+ 1 h grace\)$/);
    expect(summarizeException(record('ANOMALY', { kind: 'INVALID_TRANSITION', eventType: 'LABEL_CREATED' }))).toBe('Invalid transition: Label created event');
  });

  it('copes with details that lack the expected fields', () => {
    expect(summarizeException(record('ANOMALY', {}))).toBe('Event could not be applied');
    expect(summarizeException(record('STALLED', null))).toBe('No progress since —');
    expect(exceptionDetailRows(record('LATE', { grace: 42 }))).toEqual([]);
  });
});
