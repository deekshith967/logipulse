import {
  EXCEPTION_STATUS_FILTERS,
  EXCEPTION_TYPES,
  type ExceptionListQuery,
  type ExceptionStatusFilter,
  type ExceptionType,
} from '../../api/types.ts';

/**
 * The exceptions page's state, kept in the page URL. As for shipments, only known parameters with valid values are
 * kept (the API rejects anything else with 400), and `page` is 1-based in the URL, 0-based in the API.
 */
export interface ExceptionSearch {
  status: ExceptionStatusFilter;
  type?: ExceptionType;
  shipmentRef?: string;
  /** 1-based. */
  page: number;
  size: number;
}

export const EXCEPTION_PAGE_SIZES = [10, 20, 50, 100] as const;
export const DEFAULT_EXCEPTION_PAGE_SIZE = 20;
export const DEFAULT_EXCEPTION_STATUS: ExceptionStatusFilter = 'ACTIVE';

function positiveInt(value: string | null): number | undefined {
  if (!value || !/^\d{1,9}$/.test(value)) {
    return undefined;
  }
  const n = Number(value);
  return n >= 1 ? n : undefined;
}

export function parseExceptionSearch(params: URLSearchParams): ExceptionSearch {
  const status = params.get('status');
  const type = params.get('type');
  const ref = params.get('shipmentRef')?.trim();
  const size = positiveInt(params.get('size'));
  return {
    status: (EXCEPTION_STATUS_FILTERS as readonly string[]).includes(status ?? '') ? (status as ExceptionStatusFilter) : DEFAULT_EXCEPTION_STATUS,
    type: (EXCEPTION_TYPES as readonly string[]).includes(type ?? '') ? (type as ExceptionType) : undefined,
    shipmentRef: ref && ref.length <= 100 ? ref : undefined,
    page: positiveInt(params.get('page')) ?? 1,
    size: size !== undefined && (EXCEPTION_PAGE_SIZES as readonly number[]).includes(size) ? size : DEFAULT_EXCEPTION_PAGE_SIZE,
  };
}

/** Page URL parameters (defaults left out). */
export function toExceptionSearchParams(search: ExceptionSearch): URLSearchParams {
  const params = new URLSearchParams();
  if (search.status !== DEFAULT_EXCEPTION_STATUS) {
    params.set('status', search.status);
  }
  if (search.type) {
    params.set('type', search.type);
  }
  if (search.shipmentRef) {
    params.set('shipmentRef', search.shipmentRef);
  }
  if (search.page > 1) {
    params.set('page', String(search.page));
  }
  if (search.size !== DEFAULT_EXCEPTION_PAGE_SIZE) {
    params.set('size', String(search.size));
  }
  return params;
}

/** The API query (status always explicit, 0-based page). */
export function toExceptionApiQuery(search: ExceptionSearch): ExceptionListQuery {
  return { status: search.status, type: search.type, shipmentRef: search.shipmentRef, page: search.page - 1, size: search.size };
}
