import { http, HttpResponse } from 'msw';
import { describe, expect, it } from 'vitest';
import { createApiKey, listApiKeys, revokeApiKey } from '../../../api/apiKeys.ts';
import { createApiClient } from '../../../api/client.ts';
import { ApiError } from '../../../api/errors.ts';
import type { ApiKeySummary } from '../../../api/types.ts';
import { apiUrl, server } from '../../../test/server.ts';
import { TEST_API_KEY } from '../../../test/utils.tsx';
import { findCurrentKey, labelError, revokeBlock } from './apiKeyRules.ts';

const client = createApiClient({ baseUrl: window.location.origin, getApiKey: () => TEST_API_KEY });
const summary = (id: string, over: Partial<ApiKeySummary> = {}): ApiKeySummary => ({
  id, keyPrefix: `lp_${id.padStart(8, '0')}`, label: `Key ${id}`, createdAt: '2026-11-01T00:00:00Z', revokedAt: null, active: true, ...over,
});

describe('API-key requests', () => {
  it('lists keys with the key only in the X-API-Key header', async () => {
    let seen: { url: string; key: string | null } | undefined;
    server.use(http.get(apiUrl('/v1/api-keys'), ({ request }) => {
      seen = { url: request.url, key: request.headers.get('X-API-Key') };
      return HttpResponse.json([summary('1')]);
    }));
    expect(await listApiKeys(client)).toEqual([summary('1')]);
    expect(seen).toEqual({ url: apiUrl('/v1/api-keys'), key: TEST_API_KEY });
  });

  it('creates a key with the label trimmed in a JSON body', async () => {
    let body: unknown;
    server.use(http.post(apiUrl('/v1/api-keys'), async ({ request }) => {
      body = await request.json();
      return HttpResponse.json({ id: 'n', keyPrefix: 'lp_aaaaaaaa', label: 'Reporting', createdAt: '2026-11-29T00:00:00Z', apiKey: `lp_aaaaaaaa_${'x'.repeat(43)}` }, { status: 201 });
    }));
    const created = await createApiKey(client, '  Reporting  ');
    expect(body).toEqual({ label: 'Reporting' });
    expect(created.keyPrefix).toBe('lp_aaaaaaaa');
  });

  it('revokes by id (path-encoded) and reads a 204 as done', async () => {
    let path: string | undefined;
    server.use(http.delete(apiUrl('/v1/api-keys/:id'), ({ request }) => {
      path = new URL(request.url).pathname;
      return new HttpResponse(null, { status: 204 });
    }));
    await expect(revokeApiKey(client, 'a/b')).resolves.toBeUndefined();
    expect(path).toBe('/v1/api-keys/a%2Fb');
  });

  it('turns 400 and 404 into ApiErrors with the backend message', async () => {
    server.use(
      http.post(apiUrl('/v1/api-keys'), () => HttpResponse.json({ title: 'Bad Request', status: 400, detail: 'Invalid request content.' }, { status: 400, headers: { 'Content-Type': 'application/problem+json' } })),
      http.delete(apiUrl('/v1/api-keys/:id'), () => HttpResponse.json({ title: 'Not Found', status: 404, detail: 'API key not found.' }, { status: 404, headers: { 'Content-Type': 'application/problem+json' } })),
    );
    await expect(createApiKey(client, 'x')).rejects.toMatchObject({ status: 400, detail: 'Invalid request content.' });
    const error = await revokeApiKey(client, 'gone').catch((e: unknown) => e);
    expect(error).toBeInstanceOf(ApiError);
    expect((error as ApiError).isNotFound).toBe(true);
  });
});

describe('API-key rules', () => {
  it('checks labels like the backend: 1-100 non-blank characters after trimming', () => {
    expect(labelError('')).toMatch(/Enter a label/);
    expect(labelError('   ')).toMatch(/Enter a label/);
    expect(labelError('a')).toBeNull();
    expect(labelError(`  ${'x'.repeat(100)}  `)).toBeNull();
    expect(labelError('x'.repeat(101))).toMatch(/at most 100/);
  });

  it('finds the key this browser uses by its prefix, among active keys only', () => {
    const keys = [summary('1'), summary('2', { active: false, revokedAt: '2026-11-02T00:00:00Z' }), summary('3')];
    expect(findCurrentKey(keys, 'lp_00000003')?.id).toBe('3');
    expect(findCurrentKey(keys, 'lp_00000002')).toBeUndefined(); // revoked
    expect(findCurrentKey(keys, null)).toBeUndefined();
  });

  it('never allows revoking the last active key, or a revoked one', () => {
    const one = summary('1');
    const revoked = summary('2', { active: false, revokedAt: '2026-11-02T00:00:00Z' });
    expect(revokeBlock([one, revoked], one)).toBe('last-active');
    expect(revokeBlock([one, revoked], revoked)).toBe('already-revoked');
    expect(revokeBlock([one, summary('3'), revoked], one)).toBeNull();
  });
});
