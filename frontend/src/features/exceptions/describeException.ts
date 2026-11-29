import type { ExceptionRecord } from '../../api/types.ts';
import { formatDateTime, humanizeEnum } from '../../lib/format.ts';

/** A detail field as text, or undefined when the stored details lack it (details are stored JSON: be defensive). */
function field(details: unknown, name: string): string | undefined {
  if (details && typeof details === 'object' && name in details) {
    const value = (details as Record<string, unknown>)[name];
    return typeof value === 'string' && value ? value : undefined;
  }
  return undefined;
}

/** "PT48H" -> "48 h", "PT1H30M" -> "1 h 30 min"; other values unchanged. */
export function formatIsoDuration(value: string | undefined): string | undefined {
  if (!value) {
    return undefined;
  }
  const match = /^PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?$/.exec(value);
  if (!match || (!match[1] && !match[2] && !match[3])) {
    return value;
  }
  const parts = [match[1] && `${match[1]} h`, match[2] && `${match[2]} min`, match[3] && `${match[3]} s`].filter(Boolean);
  return parts.join(' ');
}

/** One line explaining why the record was opened, from its type-specific details. */
export function summarizeException(record: ExceptionRecord): string {
  const { details } = record;
  switch (record.type) {
    case 'STALLED': {
      const frontier = field(details, 'frontier');
      const threshold = formatIsoDuration(field(details, 'threshold'));
      return `No progress since ${formatDateTime(frontier)}${threshold ? ` (threshold ${threshold})` : ''}`;
    }
    case 'LATE': {
      const eta = field(details, 'expectedDeliveryAt');
      const grace = formatIsoDuration(field(details, 'grace'));
      return `Not delivered by ${formatDateTime(eta)}${grace ? ` (+ ${grace} grace)` : ''}`;
    }
    case 'ANOMALY': {
      const kind = field(details, 'kind');
      const eventType = field(details, 'eventType');
      return [kind && humanizeEnum(kind), eventType && `${humanizeEnum(eventType)} event`].filter(Boolean).join(': ') || 'Event could not be applied';
    }
    default:
      return 'Exception';
  }
}

/** Labelled type-specific details for the detail view (known fields only; the raw JSON is shown separately). */
export function exceptionDetailRows(record: ExceptionRecord): [string, string][] {
  const { details } = record;
  const rows: [string, string | undefined][] = record.type === 'STALLED'
    ? [
      ['State', field(details, 'state') && humanizeEnum(field(details, 'state')!)],
      ['Last progress (frontier)', field(details, 'frontier') && formatDateTime(field(details, 'frontier'))],
      ['Threshold', formatIsoDuration(field(details, 'threshold'))],
      ['Progress event', field(details, 'progressPointEventId')],
    ]
    : record.type === 'LATE'
      ? [
        ['State', field(details, 'state') && humanizeEnum(field(details, 'state')!)],
        ['Expected delivery', field(details, 'expectedDeliveryAt') && formatDateTime(field(details, 'expectedDeliveryAt'))],
        ['Grace', formatIsoDuration(field(details, 'grace'))],
      ]
      : [
        ['Anomaly', field(details, 'kind') && humanizeEnum(field(details, 'kind')!)],
        ['State before', field(details, 'stateBefore') && humanizeEnum(field(details, 'stateBefore')!)],
        ['Event type', field(details, 'eventType') && humanizeEnum(field(details, 'eventType')!)],
        ['Event occurred', field(details, 'occurredAt') && formatDateTime(field(details, 'occurredAt'))],
        ['Event', field(details, 'eventId')],
      ];
  return rows.filter((row): row is [string, string] => Boolean(row[1]));
}
