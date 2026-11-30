import { AlertTriangle, RefreshCw } from 'lucide-react';
import { isRouteErrorResponse, useRouteError } from 'react-router';
import { Button } from '../components/ui/Button.tsx';
import { isChunkLoadError } from '../lib/chunkLoadError.ts';
import { useDocumentTitle } from '../lib/useDocumentTitle.ts';

/**
 * Shown when rendering or loading a page fails unexpectedly, instead of React Router's developer screen. It shows no
 * error details (they are for developers and could include data) and offers a reload, which also fetches the newest
 * version of the app. It stands alone, without the app shell, because the shell itself may be what failed.
 */
export function RouteErrorPage() {
  const error = useRouteError();
  const chunk = isChunkLoadError(error);
  const notFound = isRouteErrorResponse(error) && error.status === 404;
  const title = chunk ? 'A newer version of LogiPulse is available' : notFound ? 'Page not found' : 'Something went wrong';
  useDocumentTitle(title);

  return (
    <main id="main" className="flex min-h-dvh items-center justify-center bg-slate-50 px-4 py-10">
      <div role="alert" className="flex w-full max-w-md flex-col items-center gap-3 rounded-xl border border-slate-200 bg-white px-6 py-8 text-center shadow-sm">
        <AlertTriangle aria-hidden="true" className="size-8 text-amber-500" />
        <h1 className="text-lg font-semibold text-slate-900">{title}</h1>
        <p className="text-sm text-slate-600">
          {chunk
            ? 'This page could not be loaded, usually because LogiPulse was updated while this tab was open. Reload to get the latest version.'
            : notFound
              ? 'There is nothing at this address.'
              : 'The page stopped working because of an unexpected error. Reloading usually helps; your API key stays connected for this tab.'}
        </p>
        <div className="mt-2 flex flex-wrap justify-center gap-2">
          <Button onClick={() => window.location.reload()}>
            <RefreshCw aria-hidden="true" className="size-4" />
            Reload
          </Button>
          {/* A full page load (not a router link): it also picks up a newly deployed version. */}
          <a href="/overview" className="inline-flex items-center rounded-md border border-slate-300 bg-white px-3.5 py-2 text-sm font-medium text-slate-700 hover:bg-slate-50 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-blue-600">
            Go to the overview
          </a>
        </div>
      </div>
    </main>
  );
}
