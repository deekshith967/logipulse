import { keepPreviousData, useQuery } from '@tanstack/react-query';
import { Filter, RefreshCw, SearchX, ShieldCheck, X } from 'lucide-react';
import { useId, useMemo, useState, type FormEvent } from 'react';
import { Outlet, useSearchParams } from 'react-router';
import { listExceptions } from '../../api/exceptions.ts';
import { queryKeys } from '../../api/queryKeys.ts';
import { EXCEPTION_TYPES, type ExceptionStatusFilter, type ExceptionType } from '../../api/types.ts';
import { useApiConnection } from '../../auth/connection.ts';
import { Button } from '../../components/ui/Button.tsx';
import { Card } from '../../components/ui/Card.tsx';
import { PageHeader } from '../../components/ui/PageHeader.tsx';
import { Pagination } from '../../components/ui/Pagination.tsx';
import { EmptyState, ErrorState, LoadingState } from '../../components/ui/States.tsx';
import { Tabs } from '../../components/ui/Tabs.tsx';
import { EXCEPTION_TYPE_LABELS } from '../../lib/constants.ts';
import { useDocumentTitle } from '../../lib/useDocumentTitle.ts';
import { ExceptionTable } from './ExceptionTable.tsx';
import {
  EXCEPTION_PAGE_SIZES,
  parseExceptionSearch,
  toExceptionApiQuery,
  toExceptionSearchParams,
  type ExceptionSearch,
} from './exceptionSearch.ts';

const STATUS_TABS: { key: ExceptionStatusFilter; label: string }[] = [
  { key: 'ACTIVE', label: 'Active' },
  { key: 'OPEN', label: 'Open' },
  { key: 'ACKNOWLEDGED', label: 'Acknowledged' },
  { key: 'RESOLVED', label: 'Resolved' },
  { key: 'ALL', label: 'All' },
];

/** What the detail drawer (nested route) needs from the list page. */
export interface ExceptionsOutletContext {
  /** Where closing the drawer goes: the list with its current filters. */
  closeTo: string;
}

const inputClass = 'w-full rounded-md border border-slate-300 bg-white px-3 py-2 text-sm text-slate-900 focus:border-blue-500 focus:ring-2 focus:ring-blue-500/20 focus:outline-none';

/** Exception management: status tabs, type and shipment filters, paging (all in the URL); records open in a drawer. */
export function ExceptionsPage() {
  useDocumentTitle('Exceptions');
  const { client } = useApiConnection();
  const [params, setParams] = useSearchParams();
  const search = useMemo(() => parseExceptionSearch(params), [params]);
  const apiQuery = useMemo(() => toExceptionApiQuery(search), [search]);
  const listSearch = params.toString() ? `?${params.toString()}` : '';

  const exceptions = useQuery({
    queryKey: queryKeys.exceptions.list(apiQuery),
    queryFn: ({ signal }) => listExceptions(client, apiQuery, signal),
    placeholderData: keepPreviousData,
  });

  function navigate(next: ExceptionSearch) {
    setParams(toExceptionSearchParams(next));
  }

  const data = exceptions.data;
  const filtered = Boolean(search.type || search.shipmentRef);

  return (
    <div className="flex flex-col gap-6">
      <PageHeader
        title="Exceptions"
        description="Review, acknowledge and resolve stalled, late and anomalous shipments. Records are never resolved automatically."
        actions={(
          <Button variant="secondary" onClick={() => void exceptions.refetch()} disabled={exceptions.isFetching}>
            <RefreshCw aria-hidden="true" className={exceptions.isFetching ? 'size-4 motion-safe:animate-spin' : 'size-4'} />
            Refresh
          </Button>
        )}
      />

      <Card>
        <Tabs label="Exception status" tabs={STATUS_TABS} selected={search.status} onSelect={(status) => navigate({ ...search, status, page: 1 })}>
          <div className="flex flex-col gap-5">
            <ExceptionFilters search={search} onApply={(type, shipmentRef) => navigate({ ...search, type, shipmentRef, page: 1 })} />

            <section aria-label="Exception results" className="-mx-5 border-t border-slate-100">
              {exceptions.isPending && <div className="px-5 py-4"><LoadingState lines={5} label="Loading exceptions" /></div>}
              {exceptions.isError && !data && <ErrorState error={exceptions.error} onRetry={() => void exceptions.refetch()} />}

              {data && data.content.length > 0 && (
                <div aria-busy={exceptions.isPlaceholderData || undefined} className={exceptions.isPlaceholderData ? 'opacity-60 motion-safe:transition-opacity' : undefined}>
                  <ExceptionTable records={data.content} listSearch={listSearch} />
                </div>
              )}

              {data && data.content.length === 0 && data.totalElements > 0 && (
                <EmptyState
                  icon={SearchX}
                  title="No exceptions on this page"
                  action={<Button variant="secondary" onClick={() => navigate({ ...search, page: data.totalPages })}>Go to the last page</Button>}
                />
              )}

              {data && data.totalElements === 0 && (filtered ? (
                <EmptyState
                  icon={SearchX}
                  title="No exceptions match these filters"
                  action={<Button variant="secondary" onClick={() => navigate({ ...search, type: undefined, shipmentRef: undefined, page: 1 })}>Clear filters</Button>}
                />
              ) : search.status === 'ACTIVE' || search.status === 'OPEN' ? (
                <EmptyState icon={ShieldCheck} title={search.status === 'ACTIVE' ? 'No active exceptions' : 'No open exceptions'} description="Every shipment is on track right now." />
              ) : (
                <EmptyState icon={SearchX} title="No exceptions with this status" />
              ))}
            </section>
          </div>
        </Tabs>
      </Card>

      {data && data.totalElements > 0 && (
        <Pagination
          page={search.page}
          size={search.size}
          totalElements={data.totalElements}
          totalPages={data.totalPages}
          sizes={EXCEPTION_PAGE_SIZES}
          onPageChange={(page) => navigate({ ...search, page })}
          onSizeChange={(size) => navigate({ ...search, size, page: 1 })}
          disabled={exceptions.isFetching}
        />
      )}

      <Outlet context={{ closeTo: `/exceptions${listSearch}` } satisfies ExceptionsOutletContext} />
    </div>
  );
}

function ExceptionFilters({ search, onApply }: { search: ExceptionSearch; onApply: (type: ExceptionType | undefined, ref: string | undefined) => void }) {
  const typeId = useId();
  const refId = useId();
  const [ref, setRef] = useState(search.shipmentRef ?? '');
  const [appliedRef, setAppliedRef] = useState(search.shipmentRef);
  if (search.shipmentRef !== appliedRef) {
    setAppliedRef(search.shipmentRef);
    setRef(search.shipmentRef ?? '');
  }

  function onSubmit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    onApply(search.type, ref.trim() || undefined);
  }

  return (
    <form onSubmit={onSubmit} aria-label="Exception filters" className="flex flex-col gap-3 sm:flex-row sm:items-end">
      <div className="flex flex-col gap-1.5 sm:w-48">
        <label htmlFor={typeId} className="text-xs font-medium text-slate-600">Type</label>
        <select
          id={typeId}
          value={search.type ?? ''}
          onChange={(event) => onApply((event.target.value || undefined) as ExceptionType | undefined, search.shipmentRef)}
          className={inputClass}
        >
          <option value="">All types</option>
          {EXCEPTION_TYPES.map((type) => <option key={type} value={type}>{EXCEPTION_TYPE_LABELS[type]}</option>)}
        </select>
      </div>
      <div className="flex flex-col gap-1.5 sm:w-64">
        <label htmlFor={refId} className="text-xs font-medium text-slate-600">Shipment reference (exact)</label>
        <input
          id={refId}
          type="search"
          value={ref}
          maxLength={100}
          onChange={(event) => setRef(event.target.value)}
          placeholder="e.g. SHP-100"
          spellCheck={false}
          autoComplete="off"
          className={`${inputClass} font-mono`}
        />
      </div>
      <div className="flex gap-2">
        <Button type="submit" variant="secondary">
          <Filter aria-hidden="true" className="size-4" />
          Apply
        </Button>
        {(search.type || search.shipmentRef) && (
          <Button variant="ghost" onClick={() => onApply(undefined, undefined)}>
            <X aria-hidden="true" className="size-4" />
            Clear
          </Button>
        )}
      </div>
    </form>
  );
}
