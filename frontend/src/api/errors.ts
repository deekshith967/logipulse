import type { ProblemDetail } from './types.ts';

/**
 * Why a request failed:
 * - `http`: the API answered with an error status (details from its RFC 9457 problem body);
 * - `network`: no response at all (backend down, proxy unreachable, connection reset);
 * - `invalid-response`: a success status whose body was not the expected JSON.
 */
export type ApiErrorKind = 'http' | 'network' | 'invalid-response';

/**
 * A failed API call. Messages come from the backend's problem `detail` (written to be safe to show) or from a fixed
 * local text; they never contain the API key or request headers.
 */
export class ApiError extends Error {
  readonly kind: ApiErrorKind;
  /** HTTP status, or 0 when there was no response. */
  readonly status: number;
  readonly title: string;
  readonly detail: string;

  constructor(kind: ApiErrorKind, status: number, title: string, detail: string) {
    super(detail || title);
    this.name = 'ApiError';
    this.kind = kind;
    this.status = status;
    this.title = title;
    this.detail = detail;
  }

  get isUnauthorized(): boolean {
    return this.kind === 'http' && this.status === 401;
  }

  get isNotFound(): boolean {
    return this.kind === 'http' && this.status === 404;
  }

  get isConflict(): boolean {
    return this.kind === 'http' && this.status === 409;
  }

  /** Worth retrying automatically: no response, or a server-side (5xx) failure. Never a 4xx. */
  get isRetryable(): boolean {
    return this.kind === 'network' || (this.kind === 'http' && this.status >= 500);
  }
}

const FALLBACK_TITLES: Record<number, string> = {
  400: 'Bad Request',
  401: 'Unauthorized',
  404: 'Not Found',
  409: 'Conflict',
  413: 'Content Too Large',
  415: 'Unsupported Media Type',
  500: 'Internal Server Error',
  502: 'Bad Gateway',
  503: 'Service Unavailable',
  504: 'Gateway Timeout',
};

/** Builds an ApiError from an error response, reading its problem body when there is one. */
export async function errorFromResponse(response: Response): Promise<ApiError> {
  let problem: ProblemDetail = {};
  const contentType = response.headers.get('content-type') ?? '';
  if (contentType.includes('json')) {
    try {
      const body: unknown = await response.json();
      if (body && typeof body === 'object') {
        problem = body as ProblemDetail;
      }
    }
    catch {
      // Unparseable error body: fall back to the status text below.
    }
  }
  const title = typeof problem.title === 'string' && problem.title ? problem.title
    : FALLBACK_TITLES[response.status] ?? `HTTP ${response.status}`;
  const detail = typeof problem.detail === 'string' && problem.detail ? problem.detail : defaultDetail(response.status);
  return new ApiError('http', response.status, title, detail);
}

function defaultDetail(status: number): string {
  if (status === 401) {
    return 'A valid API key is required.';
  }
  if (status === 502 || status === 503 || status === 504) {
    return 'The LogiPulse API is not reachable. Check that the backend is running.';
  }
  if (status >= 500) {
    return 'The LogiPulse API reported an internal error.';
  }
  return 'The request could not be completed.';
}

export function networkError(): ApiError {
  return new ApiError('network', 0, 'Network error', 'Could not reach the LogiPulse API. Check that the backend is running.');
}

export function invalidResponseError(status: number): ApiError {
  return new ApiError('invalid-response', status, 'Invalid response', 'The LogiPulse API returned an unexpected response.');
}

/** A short, user-facing message for any thrown value. */
export function describeError(error: unknown): string {
  if (error instanceof ApiError) {
    return error.detail || error.title;
  }
  return 'Something went wrong.';
}
