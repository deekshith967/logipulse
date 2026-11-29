import { describe, expect, it } from 'vitest';
import { hasFilters, parseShipmentSearch, rangeError, toApiQuery, toSearchParams } from './shipmentSearch.ts';

const parse = (query: string) => parseShipmentSearch(new URLSearchParams(query));

describe('shipment search (page URL <-> API query)', () => {
  it('defaults to newest first, page 1, 20 per page', () => {
    const search = parse('');
    expect(search).toEqual({
      state: undefined, shipmentRef: undefined, createdFrom: undefined, createdTo: undefined, updatedFrom: undefined, updatedTo: undefined,
      sortField: 'createdAt', sortDirection: 'desc', page: 1, size: 20,
    });
    expect(toApiQuery(search)).toEqual(expect.objectContaining({ sort: 'createdAt,desc', page: 0, size: 20 }));
    expect(toSearchParams(search).toString()).toBe('');
  });

  it('keeps valid values and maps the 1-based URL page to the 0-based API page', () => {
    const search = parse('state=IN_TRANSIT&shipmentRef=SHP-1&createdFrom=2026-01-01T00:00:00Z&createdTo=2026-01-02T00:00:00%2B05:30&sort=updatedAt,asc&page=3&size=50');
    expect(toApiQuery(search)).toEqual({
      state: 'IN_TRANSIT', shipmentRef: 'SHP-1', createdFrom: '2026-01-01T00:00:00Z', createdTo: '2026-01-02T00:00:00+05:30',
      updatedFrom: undefined, updatedTo: undefined, sort: 'updatedAt,asc', page: 2, size: 50,
    });
    expect(parse(toSearchParams(search).toString())).toEqual(search); // round trip
  });

  it('drops unknown or invalid URL values instead of sending them (the API would reject them with 400)', () => {
    const search = parse('state=BOGUS&size=999&page=-3&sort=hack,sideways&createdFrom=yesterday&updatedTo=2026-01-01T00:00:00&foo=1&shipmentRef=' + 'x'.repeat(101));
    expect(toApiQuery(search)).toEqual({
      state: undefined, shipmentRef: undefined, createdFrom: undefined, createdTo: undefined, updatedFrom: undefined, updatedTo: undefined,
      sort: 'createdAt,desc', page: 0, size: 20,
    });
  });

  it('uses ascending as the default direction for a non-default sort field (like the API)', () => {
    expect(parse('sort=shipmentRef').sortDirection).toBe('asc');
  });

  it('knows when filters are active and rejects a range whose start is after its end', () => {
    expect(hasFilters(parse('sort=updatedAt,asc&page=2'))).toBe(false);
    expect(hasFilters(parse('state=DELIVERED'))).toBe(true);
    expect(rangeError('2026-01-02T00:00:00Z', '2026-01-01T00:00:00Z', 'Created')).toMatch(/must not be after/);
    expect(rangeError('2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z', 'Created')).toBeNull(); // equal is allowed (empty range)
    expect(rangeError(undefined, '2026-01-01T00:00:00Z', 'Created')).toBeNull();
  });
});
