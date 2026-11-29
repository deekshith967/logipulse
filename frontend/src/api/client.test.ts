import { http, HttpResponse } from 'msw';
import { describe, expect, it, vi } from 'vitest';
import { apiUrl, server } from '../test/server.ts';
import { TEST_API_KEY } from '../test/utils.tsx';
import { API_KEY_HEADER, buildUrl, createApiClient, pathSegment } from './client.ts';
import { ApiError } from './errors.ts';

function client(key: string | null = TEST_API_KEY, onUnauthorized = vi.fn()) {
  return { api: createApiClient({ getApiKey: () => key, onUnauthorized }), onUnauthorized };
}

describe('buildUrl', () => {
  it('leaves out empty parameters and keeps the given ones', () => {
    const url = new URL(buildUrl('', '/v1/shipments', { state: 'IN_TRANSIT', shipmentRef: undefined, page: 0, size: null, sort: '' }));
    expect(url.pathname).toBe('/v1/shipments');
    expect([...url.searchParams.entries()]).toEqual([['state', 'IN_TRANSIT'], ['page', '0']]);
  });

  it("encodes a '+' timezone offset as %2B (the backend rejects a raw '+')", () => {
    const url = buildUrl('', '/v1/shipments/S-1/state', { asOf: '2026-09-01T10:00:00+05:30' });
    expect(url).toContain('asOf=2026-09-01T10%3A00%3A00%2B05%3A30');
  });

  it('prefixes a configured base URL and rejects relative paths', () => {
    expect(buildUrl('/api/', '/v1/tenant')).toBe(apiUrl('/api/v1/tenant'));
    expect(() => buildUrl('', 'v1/tenant')).toThrow();
  });

  it('encodes path segments', () => {
    expect(pathSegment('SHP 1#2?x')).toBe('SHP%201%232%3Fx');
  });
});

describe('createApiClient', () => {
  it('sends the key only in the X-API-Key header, never in the URL', async () => {
    let seen: { key: string | null; url: string } | null = null;
    server.use(http.get(apiUrl('/v1/tenant'), ({ request }) => {
      seen = { key: request.headers.get(API_KEY_HEADER), url: request.url };
      return HttpResponse.json({ id: 't1', name: 'Acme', createdAt: '2026-01-01T00:00:00Z' });
    }));

    const tenant = await client().api.request('/v1/tenant');

    expect(tenant).toEqual({ id: 't1', name: 'Acme', createdAt: '2026-01-01T00:00:00Z' });
    expect(seen).not.toBeNull();
    expect(seen!.key).toBe(TEST_API_KEY);
    expect(seen!.url).not.toContain(TEST_API_KEY);
    expect(seen!.url).not.toContain('lp_');
  });

  it('refuses to send an authenticated request without a key (no request is made)', async () => {
    const error = await client(null).api.request('/v1/tenant').catch((e: unknown) => e);
    expect(error).toBeInstanceOf(ApiError);
    expect((error as ApiError).status).toBe(401);
  });

  it('sends no key to unauthenticated endpoints', async () => {
    let header: string | null = 'unset';
    server.use(http.get(apiUrl('/actuator/health'), ({ request }) => {
      header = request.headers.get(API_KEY_HEADER);
      return HttpResponse.json({ status: 'UP' });
    }));
    await client().api.request('/actuator/health', { authenticated: false });
    expect(header).toBeNull();
  });

  it('turns a problem response into an ApiError with the backend detail', async () => {
    server.use(http.get(apiUrl('/v1/shipments'), () => HttpResponse.json(
      { type: 'about:blank', title: 'Bad Request', status: 400, detail: "Unknown query parameter 'x'" },
      { status: 400, headers: { 'Content-Type': 'application/problem+json' } },
    )));
    const error = (await client().api.request('/v1/shipments').catch((e: unknown) => e)) as ApiError;
    expect(error).toMatchObject({ kind: 'http', status: 400, title: 'Bad Request', detail: "Unknown query parameter 'x'" });
    expect(error.isRetryable).toBe(false);
  });

  it('reports a rejected stored key through onUnauthorized', async () => {
    server.use(http.get(apiUrl('/v1/tenant'), () => HttpResponse.json(
      { title: 'Unauthorized', status: 401, detail: 'A valid API key is required in the X-API-Key header.' },
      { status: 401, headers: { 'Content-Type': 'application/problem+json' } },
    )));
    const { api, onUnauthorized } = client();
    const error = (await api.request('/v1/tenant').catch((e: unknown) => e)) as ApiError;
    expect(error.isUnauthorized).toBe(true);
    expect(onUnauthorized).toHaveBeenCalledTimes(1);
  });

  it('does not call onUnauthorized when an explicitly passed (candidate) key is rejected', async () => {
    server.use(http.get(apiUrl('/v1/tenant'), () => new HttpResponse(null, { status: 401 })));
    const { api, onUnauthorized } = client();
    await expect(api.request('/v1/tenant', { apiKey: `lp_ffffffff_${'B'.repeat(43)}` })).rejects.toBeInstanceOf(ApiError);
    expect(onUnauthorized).not.toHaveBeenCalled();
  });

  it('maps a failed connection to a retryable network error', async () => {
    server.use(http.get(apiUrl('/v1/tenant'), () => HttpResponse.error()));
    const error = (await client().api.request('/v1/tenant').catch((e: unknown) => e)) as ApiError;
    expect(error).toMatchObject({ kind: 'network', status: 0 });
    expect(error.isRetryable).toBe(true);
  });

  it('returns undefined for 204 and sends JSON bodies', async () => {
    let body: unknown = null;
    server.use(http.post(apiUrl('/v1/exceptions/e1/resolve'), async ({ request }) => {
      body = await request.json();
      return new HttpResponse(null, { status: 204 });
    }));
    const result = await client().api.request('/v1/exceptions/e1/resolve', { method: 'POST', body: { resolutionNote: 'done' } });
    expect(result).toBeUndefined();
    expect(body).toEqual({ resolutionNote: 'done' });
  });
});
