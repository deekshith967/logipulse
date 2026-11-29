import { formatDateTime, formatUtc } from '../../lib/format.ts';

/** A timestamp in the viewer's local time, with the exact UTC instant on hover; "—" when absent. */
export function DateTime({ value }: { value: string | null | undefined }) {
  if (!value) {
    return <span className="text-slate-400">—</span>;
  }
  return (
    <time dateTime={value} title={formatUtc(value)} className="whitespace-nowrap">
      {formatDateTime(value)}
    </time>
  );
}
