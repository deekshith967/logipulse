/**
 * Collects the records of a newest-first list that fall in a time window, page by page, without a date filter on the
 * API: it stops at the first record older than the window start, at the last page, or at `maxPages` (then
 * `truncated` is true and the caller must say the figures are partial). Records newer than the window end are skipped
 * but scanning goes on. A record seen twice (the list shifted while paging) is kept once.
 */

export interface PageOf<T> {
  content: T[];
  totalPages: number;
}

export interface Collected<T> {
  /** Records inside [start, end), newest first. */
  items: T[];
  /** True when maxPages was reached before the window start: older records in the window were not read. */
  truncated: boolean;
  pages: number;
}

export const SCAN_PAGE_SIZE = 100;
export const SCAN_MAX_PAGES = 20;

export async function collectWindow<T>(options: {
  fetchPage: (page: number) => Promise<PageOf<T>>;
  /** The record's time in ms (the list's sort key, newest first). */
  timeOf: (item: T) => number;
  idOf: (item: T) => string;
  start: Date;
  end: Date;
  maxPages?: number;
  signal?: AbortSignal;
}): Promise<Collected<T>> {
  const { fetchPage, timeOf, idOf, start, end, maxPages = SCAN_MAX_PAGES, signal } = options;
  const startMs = start.getTime();
  const endMs = end.getTime();
  const seen = new Set<string>();
  const items: T[] = [];
  for (let page = 0; page < maxPages; page++) {
    signal?.throwIfAborted();
    const result = await fetchPage(page);
    for (const item of result.content) {
      const time = timeOf(item);
      if (time < startMs) {
        return { items, truncated: false, pages: page + 1 };
      }
      const id = idOf(item);
      if (time < endMs && !seen.has(id)) {
        seen.add(id);
        items.push(item);
      }
    }
    if (page + 1 >= result.totalPages || result.content.length === 0) {
      return { items, truncated: false, pages: page + 1 };
    }
  }
  return { items, truncated: true, pages: maxPages };
}

export type Limiter = <T>(task: () => Promise<T>) => Promise<T>;

/** At most `max` tasks run at once across everything that shares the limiter; the rest wait in order. */
export function createLimiter(max: number): Limiter {
  let active = 0;
  const waiting: (() => void)[] = [];
  return async (task) => {
    if (active >= max) {
      await new Promise<void>((resolve) => waiting.push(resolve));
    }
    active++;
    try {
      return await task();
    }
    finally {
      active--;
      waiting.shift()?.();
    }
  };
}
