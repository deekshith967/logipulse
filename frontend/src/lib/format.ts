/** Display helpers. API timestamps are UTC instants; the UI shows local time with the exact UTC value on hover. */

const DATE_TIME = new Intl.DateTimeFormat(undefined, { dateStyle: 'medium', timeStyle: 'short' });
const NUMBER = new Intl.NumberFormat();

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

export function formatNumber(value: number): string {
  return NUMBER.format(value);
}

/** ISO instant -> value for an <input type="datetime-local"> in the viewer's time zone ("YYYY-MM-DDTHH:mm"). */
export function toDateTimeLocal(iso: string | undefined): string {
  if (!iso) {
    return '';
  }
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) {
    return '';
  }
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}`;
}

/** Value of an <input type="datetime-local"> (local time) -> ISO instant in UTC for the API; undefined when empty. */
export function fromDateTimeLocal(value: string): string | undefined {
  if (!value) {
    return undefined;
  }
  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? undefined : date.toISOString();
}

/** An API enum value as words, e.g. "OUT_FOR_DELIVERY" -> "Out for delivery" (for values without a dedicated label). */
export function humanizeEnum(value: string): string {
  const words = value.toLowerCase().split('_').filter(Boolean).join(' ');
  return words ? words.charAt(0).toUpperCase() + words.slice(1) : value;
}
