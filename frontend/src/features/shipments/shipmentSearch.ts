import {
  SHIPMENT_SORT_FIELDS,
  SHIPMENT_STATES,
  type IsoInstant,
  type ShipmentListQuery,
  type ShipmentSortField,
  type ShipmentState,
  type SortDirection,
} from '../../api/types.ts';

/**
 * The shipments page's state, kept in the page URL so it survives reloads and can be shared or bookmarked.
 *
 * The URL is user-editable, while the API rejects unknown or invalid parameters (400). So parsing keeps only known
 * parameters with valid values and drops the rest; the API query is then built only from this typed state.
 * `page` is 1-based in the URL (what people see) and 0-based in the API.
 */
export interface ShipmentSearch {
  state?: ShipmentState;
  shipmentRef?: string;
  createdFrom?: IsoInstant;
  createdTo?: IsoInstant;
  updatedFrom?: IsoInstant;
  updatedTo?: IsoInstant;
  sortField: ShipmentSortField;
  sortDirection: SortDirection;
  /** 1-based. */
  page: number;
  size: number;
}

export const PAGE_SIZES = [10, 20, 50, 100] as const;
export const DEFAULT_PAGE_SIZE = 20;
export const DEFAULT_SORT: { field: ShipmentSortField; direction: SortDirection } = { field: 'createdAt', direction: 'desc' };

/** Same limits as the backend: a ref is 1-100 characters. */
const MAX_REF_LENGTH = 100;

/** ISO-8601 with an explicit offset (Z or ±hh:mm), as the API requires. */
const ISO_WITH_OFFSET = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2}(\.\d{1,6})?)?(Z|[+-]\d{2}:\d{2})$/;

/** The value if it is an ISO-8601 instant with an explicit offset (as the API requires), else undefined. */
export function validInstant(value: string | null): IsoInstant | undefined {
  if (!value || !ISO_WITH_OFFSET.test(value) || Number.isNaN(Date.parse(value))) {
    return undefined;
  }
  return value;
}

function positiveInt(value: string | null): number | undefined {
  if (!value || !/^\d{1,9}$/.test(value)) {
    return undefined;
  }
  const n = Number(value);
  return n >= 1 ? n : undefined;
}

export function parseShipmentSearch(params: URLSearchParams): ShipmentSearch {
  const state = params.get('state');
  const ref = params.get('shipmentRef')?.trim();
  const [field, direction] = (params.get('sort') ?? '').split(',');
  const sortField = (SHIPMENT_SORT_FIELDS as readonly string[]).includes(field ?? '') ? (field as ShipmentSortField) : DEFAULT_SORT.field;
  const sortDirection: SortDirection = direction === 'asc' || direction === 'desc'
    ? direction
    : sortField === DEFAULT_SORT.field ? DEFAULT_SORT.direction : 'asc';
  const size = positiveInt(params.get('size'));
  return {
    state: (SHIPMENT_STATES as readonly string[]).includes(state ?? '') ? (state as ShipmentState) : undefined,
    shipmentRef: ref && ref.length <= MAX_REF_LENGTH ? ref : undefined,
    createdFrom: validInstant(params.get('createdFrom')),
    createdTo: validInstant(params.get('createdTo')),
    updatedFrom: validInstant(params.get('updatedFrom')),
    updatedTo: validInstant(params.get('updatedTo')),
    sortField,
    sortDirection,
    page: positiveInt(params.get('page')) ?? 1,
    size: size !== undefined && (PAGE_SIZES as readonly number[]).includes(size) ? size : DEFAULT_PAGE_SIZE,
  };
}

/** Page URL parameters for a search; defaults are left out to keep URLs short. */
export function toSearchParams(search: ShipmentSearch): URLSearchParams {
  const params = new URLSearchParams();
  const set = (name: string, value: string | undefined) => {
    if (value) {
      params.set(name, value);
    }
  };
  set('state', search.state);
  set('shipmentRef', search.shipmentRef);
  set('createdFrom', search.createdFrom);
  set('createdTo', search.createdTo);
  set('updatedFrom', search.updatedFrom);
  set('updatedTo', search.updatedTo);
  if (search.sortField !== DEFAULT_SORT.field || search.sortDirection !== DEFAULT_SORT.direction) {
    params.set('sort', `${search.sortField},${search.sortDirection}`);
  }
  if (search.page > 1) {
    params.set('page', String(search.page));
  }
  if (search.size !== DEFAULT_PAGE_SIZE) {
    params.set('size', String(search.size));
  }
  return params;
}

/** The API query for a search (explicit sort, 0-based page). */
export function toApiQuery(search: ShipmentSearch): ShipmentListQuery {
  return {
    state: search.state,
    shipmentRef: search.shipmentRef,
    createdFrom: search.createdFrom,
    createdTo: search.createdTo,
    updatedFrom: search.updatedFrom,
    updatedTo: search.updatedTo,
    sort: `${search.sortField},${search.sortDirection}`,
    page: search.page - 1,
    size: search.size,
  };
}

export function hasFilters(search: ShipmentSearch): boolean {
  return Boolean(search.state || search.shipmentRef || search.createdFrom || search.createdTo || search.updatedFrom || search.updatedTo);
}

/** The backend rejects a range whose start is after its end; the page checks it first. */
export function rangeError(from: IsoInstant | undefined, to: IsoInstant | undefined, label: string): string | null {
  return from && to && Date.parse(from) > Date.parse(to) ? `${label}: "from" must not be after "to".` : null;
}
