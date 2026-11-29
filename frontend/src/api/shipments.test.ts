import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';
import { apiUrl, server } from '../test/server.ts';
import { TEST_API_KEY } from '../test/utils.tsx';
import { createApiClient } from './client.ts';
import { ApiError } from './errors.ts';
import { getHistoricalState, getShipment, refNeedsListLookup, refSupportsSubresources } from './shipments.ts';

const client = createApiClient({ getApiKey: () => TEST_API_KEY });
const SHIPMENT = { shipmentId: 's1', shipmentRef: 'A/B', state: 'IN_TRANSIT' };

describe('shipment lookups', () => {
  it('knows which refs the per-shipment routes cannot address', () => {
    expect(refNeedsListLookup('SHP-1')).toBe(false);
    expect(refNeedsListLookup('A/B')).toBe(true);
    expect(refNeedsListLookup('summary')).toBe(true);
    expect(refSupportsSubresources('summary')).toBe(true);
    expect(refSupportsSubresources('A/B')).toBe(false);
  });

  it('reads a normal ref through GET /v1/shipments/{ref}, encoding it', async () => {
    let path = '';
    server.use(http.get(apiUrl('/v1/shipments/:ref'), ({ request }) => {
      path = new URL(request.url).pathname;
      return HttpResponse.json({ ...SHIPMENT, shipmentRef: 'SHP 1#x' });
    }));
    await getShipment(client, 'SHP 1#x');
    expect(path).toBe('/v1/shipments/SHP%201%23x');
  });

  it("finds refs with '/' (and 'summary') through the exact-ref list filter instead", async () => {
    const queries: string[] = [];
    server.use(http.get(apiUrl('/v1/shipments'), ({ request }) => {
      queries.push(new URL(request.url).search);
      return HttpResponse.json({ content: [SHIPMENT], page: 0, size: 1, totalElements: 1, totalPages: 1, sort: 'createdAt,desc' });
    }));
    expect(await getShipment(client, 'A/B')).toEqual(SHIPMENT);
    await getShipment(client, 'summary');
    expect(queries).toEqual(['?shipmentRef=A%2FB&page=0&size=1', '?shipmentRef=summary&page=0&size=1']);
  });

  it('reports a missing list match as 404 like the detail route', async () => {
    server.use(http.get(apiUrl('/v1/shipments'), () => HttpResponse.json({ content: [], page: 0, size: 1, totalElements: 0, totalPages: 0, sort: 'createdAt,desc' })));
    const error = (await getShipment(client, 'X/Y').catch((e: unknown) => e)) as ApiError;
    expect(error).toBeInstanceOf(ApiError);
    expect(error.isNotFound).toBe(true);
  });

  it("sends asOf with a '+' offset encoded as %2B", async () => {
    let search = '';
    server.use(http.get(apiUrl('/v1/shipments/SHP-1/state'), ({ request }) => {
      search = new URL(request.url).search;
      return HttpResponse.json({});
    }));
    await getHistoricalState(client, 'SHP-1', '2026-09-01T10:00:00+05:30');
    expect(search).toBe('?asOf=2026-09-01T10%3A00%3A00%2B05%3A30');
  });
});
