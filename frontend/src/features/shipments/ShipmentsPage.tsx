import { keepPreviousData, useQuery } from '@tanstack/react-query';
import { PackageSearch, RefreshCw } from 'lucide-react';
import { useMemo } from 'react';
import { useSearchParams } from 'react-router';
import { queryKeys } from '../../api/queryKeys.ts';
import { listShipments } from '../../api/shipments.ts';
import type { ShipmentSortField } from '../../api/types.ts';
import { useApiConnection } from '../../auth/connection.ts';
import { Button } from '../../components/ui/Button.tsx';
import { Card } from '../../components/ui/Card.tsx';
import { PageHeader } from '../../components/ui/PageHeader.tsx';
import { Pagination } from '../../components/ui/Pagination.tsx';
import { EmptyState, ErrorState, LoadingState } from '../../components/ui/States.tsx';
import { useDocumentTitle } from '../../lib/useDocumentTitle.ts';
import { ShipmentFilters, type ShipmentFilterValues } from './ShipmentFilters.tsx';
import { ShipmentTable } from './ShipmentTable.tsx';
import { hasFilters, PAGE_SIZES, parseShipmentSearch, toApiQuery, toSearchParams, type ShipmentSearch } from './shipmentSearch.ts';

/** Shipment listing: filters, sort and paging live in the URL; data comes from GET /v1/shipments. */
export function ShipmentsPage() {
  useDocumentTitle('Shipments');
  const { client } = useApiConnection();
  const [params, setParams] = useSearchParams();
  const search = useMemo(() => parseShipmentSearch(params), [params]);
  const apiQuery = useMemo(() => toApiQuery(search), [search]);

  const shipments = useQuery({
    queryKey: queryKeys.shipments.list(apiQuery),
    queryFn: ({ signal }) => listShipments(client, apiQuery, signal),
    placeholderData: keepPreviousData,
  });

  function navigate(next: ShipmentSearch) {
    setParams(toSearchParams(next));
  }

  function applyFilters(filters: ShipmentFilterValues) {
    navigate({ ...search, state: undefined, shipmentRef: undefined, createdFrom: undefined, createdTo: undefined, updatedFrom: undefined, updatedTo: undefined, ...filters, page: 1 });
  }

  function sortBy(field: ShipmentSortField) {
    const direction = field === search.sortField
      ? (search.sortDirection === 'asc' ? 'desc' : 'asc')
      : field === 'shipmentRef' ? 'asc' : 'desc';
    navigate({ ...search, sortField: field, sortDirection: direction, page: 1 });
  }

  const data = shipments.data;
  const filtered = hasFilters(search);

  return (
    <div className="flex flex-col gap-6">
      <PageHeader
        title="Shipments"
        description="Filter, sort and page through this tenant's shipments."
        actions={(
          <Button variant="secondary" onClick={() => void shipments.refetch()} disabled={shipments.isFetching}>
            <RefreshCw aria-hidden="true" className={shipments.isFetching ? 'size-4 motion-safe:animate-spin' : 'size-4'} />
            Refresh
          </Button>
        )}
      />

      <Card>
        <ShipmentFilters search={search} onApply={applyFilters} />
      </Card>

      <Card aria-label="Shipment results" className="overflow-hidden">
        <div className="-mx-5 -my-4">
          {shipments.isPending && <div className="px-5 py-4"><LoadingState lines={6} label="Loading shipments" /></div>}

          {shipments.isError && !data && <ErrorState error={shipments.error} onRetry={() => void shipments.refetch()} />}

          {data && data.content.length > 0 && (
            <div aria-busy={shipments.isPlaceholderData || undefined} className={shipments.isPlaceholderData ? 'opacity-60 motion-safe:transition-opacity' : undefined}>
              <ShipmentTable
                shipments={data.content}
                sortField={search.sortField}
                sortDirection={search.sortDirection}
                onSort={sortBy}
                listSearch={params.toString() ? `?${params.toString()}` : ''}
              />
            </div>
          )}

          {data && data.content.length === 0 && data.totalElements > 0 && (
            <EmptyState
              icon={PackageSearch}
              title="No shipments on this page"
              description={`There are ${data.totalPages} page(s) of results.`}
              action={<Button variant="secondary" onClick={() => navigate({ ...search, page: data.totalPages })}>Go to the last page</Button>}
            />
          )}

          {data && data.totalElements === 0 && (filtered ? (
            <EmptyState
              icon={PackageSearch}
              title="No shipments match these filters"
              action={<Button variant="secondary" onClick={() => applyFilters({})}>Clear filters</Button>}
            />
          ) : (
            <EmptyState
              icon={PackageSearch}
              title="No shipments yet"
              description="Shipments appear here when tracking events are ingested through POST /v1/events."
            />
          ))}
        </div>
      </Card>

      {data && data.totalElements > 0 && (
        <Pagination
          page={search.page}
          size={search.size}
          totalElements={data.totalElements}
          totalPages={data.totalPages}
          sizes={PAGE_SIZES}
          onPageChange={(page) => navigate({ ...search, page })}
          onSizeChange={(size) => navigate({ ...search, size, page: 1 })}
          disabled={shipments.isFetching}
        />
      )}

      {shipments.isError && data && <ErrorState error={shipments.error} onRetry={() => void shipments.refetch()} />}
    </div>
  );
}
