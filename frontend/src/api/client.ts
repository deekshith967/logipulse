import { ApiError, errorFromResponse, invalidResponseError, networkError } from './errors.ts';

/** Header carrying the API key. Keys are only ever sent here: never in a URL, a body or a log. */
export const API_KEY_HEADER = 'X-API-Key';

export type QueryValue = string | number | boolean | null | undefined;

export interface RequestOptions {
  method?: 'GET' | 'POST' | 'DELETE';
  /** Query parameters. `undefined`, `null` and '' are left out: the API rejects unknown or empty parameters. */
  query?: Record<string, QueryValue>;
  /** Sent as JSON. */
  body?: unknown;
  signal?: AbortSignal;
  /** false for the few endpoints outside /v1 that need no key (the health check). Default true. */
  authenticated?: boolean;
  /**
   * Use this key instead of the stored one, e.g. to validate a key before saving it. A 401 for an explicit key does
   * not trigger `onUnauthorized` (the stored key, if any, was not the one rejected).
   */
  apiKey?: string;
}

export interface ApiClientConfig {
  /** Prefix for request paths. '' (the default) means the page's own origin, through the dev or reverse proxy. */
  baseUrl?: string;
  /** Current stored API key, or null when not connected. */
  getApiKey: () => string | null;
  /** Called when the API rejects the stored key (401), e.g. to disconnect and clear cached data. */
  onUnauthorized?: () => void;
}

export interface ApiClient {
  request<T>(path: string, options?: RequestOptions): Promise<T>;
}

/** Builds the absolute request URL from a path such as "/v1/shipments" and typed query parameters. */
export function buildUrl(baseUrl: string, path: string, query?: Record<string, QueryValue>): string {
  if (!path.startsWith('/')) {
    throw new Error(`API paths must start with '/': ${path}`);
  }
  const url = new URL(`${baseUrl.replace(/\/+$/, '')}${path}`, window.location.origin);
  if (query) {
    for (const [name, value] of Object.entries(query)) {
      if (value === undefined || value === null || value === '') {
        continue;
      }
      url.searchParams.append(name, String(value));
    }
  }
  return url.toString();
}

/** Encodes one path segment (a shipment ref may contain spaces, '#', '?', and so on). */
export function pathSegment(value: string): string {
  return encodeURIComponent(value);
}

/**
 * Thin typed wrapper around fetch for the LogiPulse API: adds the API key header, sends and parses JSON, and turns
 * every failure into an {@link ApiError}. It never logs and never puts the key anywhere but the X-API-Key header.
 */
export function createApiClient(config: ApiClientConfig): ApiClient {
  const baseUrl = config.baseUrl ?? '';

  async function request<T>(path: string, options: RequestOptions = {}): Promise<T> {
    const { method = 'GET', query, body, signal, authenticated = true } = options;
    const headers = new Headers({ Accept: 'application/json, application/problem+json' });

    let usingStoredKey = false;
    if (authenticated) {
      const key = options.apiKey ?? config.getApiKey();
      if (!key) {
        throw new ApiError('http', 401, 'Unauthorized', 'Connect with an API key first.');
      }
      usingStoredKey = options.apiKey === undefined;
      headers.set(API_KEY_HEADER, key);
    }
    if (body !== undefined) {
      headers.set('Content-Type', 'application/json');
    }

    let response: Response;
    try {
      response = await fetch(buildUrl(baseUrl, path, query), {
        method,
        headers,
        body: body === undefined ? undefined : JSON.stringify(body),
        signal,
        cache: 'no-store',
        credentials: 'omit',
        referrerPolicy: 'no-referrer',
      });
    }
    catch (error) {
      if (error instanceof DOMException && error.name === 'AbortError') {
        throw error; // a cancelled query, not a failure
      }
      throw networkError();
    }

    if (!response.ok) {
      const error = await errorFromResponse(response);
      if (error.isUnauthorized && usingStoredKey) {
        config.onUnauthorized?.();
      }
      throw error;
    }
    if (response.status === 204) {
      return undefined as T;
    }
    try {
      return (await response.json()) as T;
    }
    catch {
      throw invalidResponseError(response.status);
    }
  }

  return { request };
}
