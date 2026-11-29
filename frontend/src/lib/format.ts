/** Display helpers. API timestamps are UTC instants; the UI shows local time with the exact UTC value on hover. */

const DATE_TIME = new Intl.DateTimeFormat(undefined, { dateStyle: 'medium', timeStyle: 'short' });

/** Local date and time, e.g. "29 Nov 2026, 11:42"; "—" for a missing or unparsable value. */
export function formatDateTime(iso: string | null | undefined): string {
  if (!iso) {
    return '—';
  }
  const date = new Date(iso);
  return Number.isNaN(date.getTime()) ? '—' : DATE_TIME.format(date);
}

/** The exact instant in UTC, for tooltips, e.g. "2026-11-29 06:12:00 UTC". */
export function formatUtc(iso: string | null | undefined): string | undefined {
  if (!iso) {
    return undefined;
  }
  const date = new Date(iso);
  return Number.isNaN(date.getTime()) ? undefined : `${date.toISOString().replace('T', ' ').replace(/\.\d+Z$|Z$/, '')} UTC`;
}
