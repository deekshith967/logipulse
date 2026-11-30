import type { ExceptionRecord } from '../../../api/types.ts';

/** Why the state machine did not (fully) use a stored event, as recorded on the shipment's ANOMALY exception. */
export interface EventAnomaly {
  /** The backend's anomaly kind, e.g. AFTER_TERMINAL. */
  kind: string;
  /** True if the event was skipped for the shipment's state (counted in ignoredEventCount). */
  ignored: boolean;
}

/** The one anomaly kind whose event is still applied to the state (only its invalid ETA is disregarded). */
const APPLIED_KIND = 'INVALID_ESTIMATED_DELIVERY';

function text(details: unknown, name: string): string | undefined {
  if (details && typeof details === 'object' && name in details) {
    const value = (details as Record<string, unknown>)[name];
    return typeof value === 'string' && value ? value : undefined;
  }
  return undefined;
}

/**
 * Anomalies by event id, from the shipment's ANOMALY exception records (one record per anomalous stored event, whatever
 * its status). A record whose condition has cleared no longer describes the event (later events changed how it is
 * classified), so it is left out. The timeline API itself has no per-event flag; this is where the backend reports it.
 */
export function anomaliesByEvent(records: readonly ExceptionRecord[]): Map<string, EventAnomaly> {
  const byEvent = new Map<string, EventAnomaly>();
  for (const record of records) {
    if (record.type !== 'ANOMALY' || record.conditionClearedAt !== null) {
      continue;
    }
    const eventId = text(record.details, 'eventId');
    const kind = text(record.details, 'kind');
    if (eventId && kind && !byEvent.has(eventId)) {
      byEvent.set(eventId, { kind, ignored: kind !== APPLIED_KIND });
    }
  }
  return byEvent;
}
