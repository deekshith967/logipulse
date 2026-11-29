import { useEffect } from 'react';

/** Sets the browser tab title to "<page> · LogiPulse". */
export function useDocumentTitle(page: string) {
  useEffect(() => {
    document.title = `${page} · LogiPulse`;
  }, [page]);
}
