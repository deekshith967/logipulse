import { Filter, X } from 'lucide-react';
import { useId, useState, type FormEvent } from 'react';
import { SHIPMENT_STATES, type ShipmentState } from '../../api/types.ts';
import { Button } from '../../components/ui/Button.tsx';
import { SHIPMENT_STATE_LABELS } from '../../lib/constants.ts';
import { fromDateTimeLocal, toDateTimeLocal } from '../../lib/format.ts';
import { hasFilters, rangeError, type ShipmentSearch } from './shipmentSearch.ts';

export type ShipmentFilterValues = Pick<ShipmentSearch, 'state' | 'shipmentRef' | 'createdFrom' | 'createdTo' | 'updatedFrom' | 'updatedTo'>;

interface ShipmentFiltersProps {
  search: ShipmentSearch;
  onApply: (filters: ShipmentFilterValues) => void;
}

interface Draft {
  state: string;
  shipmentRef: string;
  createdFrom: string;
  createdTo: string;
  updatedFrom: string;
  updatedTo: string;
}

function draftFrom(search: ShipmentSearch): Draft {
  return {
    state: search.state ?? '',
    shipmentRef: search.shipmentRef ?? '',
    createdFrom: toDateTimeLocal(search.createdFrom),
    createdTo: toDateTimeLocal(search.createdTo),
    updatedFrom: toDateTimeLocal(search.updatedFrom),
    updatedTo: toDateTimeLocal(search.updatedTo),
  };
}

function valuesFrom(draft: Draft): ShipmentFilterValues {
  return {
    state: (draft.state || undefined) as ShipmentState | undefined,
    shipmentRef: draft.shipmentRef.trim() || undefined,
    createdFrom: fromDateTimeLocal(draft.createdFrom),
    createdTo: fromDateTimeLocal(draft.createdTo),
    updatedFrom: fromDateTimeLocal(draft.updatedFrom),
    updatedTo: fromDateTimeLocal(draft.updatedTo),
  };
}

const inputClass = 'w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-blue-500 focus:ring-2 focus:ring-blue-500/20 focus:outline-none';

/**
 * Filters of GET /v1/shipments. The state applies immediately; the reference and time ranges apply with "Apply"
 * (or Enter), so typing does not send a request per keystroke. Times are entered in local time and sent as UTC.
 */
export function ShipmentFilters({ search, onApply }: ShipmentFiltersProps) {
  const ids = { state: useId(), ref: useId(), createdFrom: useId(), createdTo: useId(), updatedFrom: useId(), updatedTo: useId(), error: useId() };
  const [draft, setDraft] = useState<Draft>(() => draftFrom(search));
  const [appliedSearch, setAppliedSearch] = useState(search);
  if (search !== appliedSearch) {
    // The URL changed (navigation, back/forward, "Clear filters" elsewhere): show what is applied.
    setAppliedSearch(search);
    setDraft(draftFrom(search));
  }

  const values = valuesFrom(draft);
  const error = rangeError(values.createdFrom, values.createdTo, 'Created') ?? rangeError(values.updatedFrom, values.updatedTo, 'Updated');

  function update(field: keyof Draft, value: string) {
    setDraft((current) => ({ ...current, [field]: value }));
  }

  function onSubmit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!error) {
      onApply(values);
    }
  }

  return (
    <form onSubmit={onSubmit} aria-label="Shipment filters" className="flex flex-col gap-4">
      <div className="grid grid-cols-1 gap-4 sm:grid-cols-2 xl:grid-cols-4">
        <div className="flex flex-col gap-1.5">
          <label htmlFor={ids.state} className="text-xs font-medium text-slate-600">State</label>
          <select
            id={ids.state}
            value={draft.state}
            onChange={(event) => {
              update('state', event.target.value);
              if (!error) {
                onApply({ ...values, state: (event.target.value || undefined) as ShipmentState | undefined });
              }
            }}
            className={inputClass}
          >
            <option value="">All states</option>
            {SHIPMENT_STATES.map((state) => <option key={state} value={state}>{SHIPMENT_STATE_LABELS[state]}</option>)}
          </select>
        </div>
        <div className="flex flex-col gap-1.5">
          <label htmlFor={ids.ref} className="text-xs font-medium text-slate-600">Shipment reference (exact)</label>
          <input
            id={ids.ref}
            type="search"
            value={draft.shipmentRef}
            maxLength={100}
            onChange={(event) => update('shipmentRef', event.target.value)}
            placeholder="e.g. SHP-100"
            spellCheck={false}
            autoComplete="off"
            className={`${inputClass} font-mono`}
          />
        </div>
        <DateRange
          label="Created"
          fromId={ids.createdFrom}
          toId={ids.createdTo}
          from={draft.createdFrom}
          to={draft.createdTo}
          onFrom={(value) => update('createdFrom', value)}
          onTo={(value) => update('createdTo', value)}
          errorId={error?.startsWith('Created') ? ids.error : undefined}
        />
        <DateRange
          label="Updated"
          fromId={ids.updatedFrom}
          toId={ids.updatedTo}
          from={draft.updatedFrom}
          to={draft.updatedTo}
          onFrom={(value) => update('updatedFrom', value)}
          onTo={(value) => update('updatedTo', value)}
          errorId={error?.startsWith('Updated') ? ids.error : undefined}
        />
      </div>
      {error && <p id={ids.error} role="alert" className="text-sm text-red-700">{error}</p>}
      <div className="flex flex-wrap gap-2">
        <Button type="submit" disabled={Boolean(error)}>
          <Filter aria-hidden="true" className="size-4" />
          Apply filters
        </Button>
        {hasFilters(search) && (
          <Button variant="ghost" onClick={() => onApply({})}>
            <X aria-hidden="true" className="size-4" />
            Clear filters
          </Button>
        )}
      </div>
    </form>
  );
}

interface DateRangeProps {
  label: string;
  fromId: string;
  toId: string;
  from: string;
  to: string;
  onFrom: (value: string) => void;
  onTo: (value: string) => void;
  errorId?: string;
}

function DateRange({ label, fromId, toId, from, to, onFrom, onTo, errorId }: DateRangeProps) {
  return (
    <fieldset className="flex flex-col gap-1.5">
      <legend className="mb-1.5 text-xs font-medium text-slate-600">{label} (local time)</legend>
      <div className="grid grid-cols-2 gap-2">
        <label className="sr-only" htmlFor={fromId}>{label} from</label>
        <input id={fromId} type="datetime-local" value={from} onChange={(e) => onFrom(e.target.value)} aria-invalid={errorId ? true : undefined} aria-describedby={errorId} className={inputClass} />
        <label className="sr-only" htmlFor={toId}>{label} to</label>
        <input id={toId} type="datetime-local" value={to} onChange={(e) => onTo(e.target.value)} aria-invalid={errorId ? true : undefined} aria-describedby={errorId} className={inputClass} />
      </div>
    </fieldset>
  );
}
