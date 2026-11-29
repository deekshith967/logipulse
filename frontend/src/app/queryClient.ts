import { QueryClient } from '@tanstack/react-query';
import { ApiError } from '../api/errors.ts';

/**
 * Query defaults: data counts as fresh for 30 s, refetch when the window regains focus, and retry once only for
 * network and 5xx failures (a 4xx such as 400, 401, 404 or 409 is a definite answer). Mutations never retry.
 */
export function createQueryClient(): QueryClient {
  return new QueryClient({
    defaultOptions: {
      queries: {
        staleTime: 30_000,
        refetchOnWindowFocus: true,
        retry: (failureCount, error) => failureCount < 1 && error instanceof ApiError && error.isRetryable,
      },
      mutations: { retry: false },
    },
  });
}
