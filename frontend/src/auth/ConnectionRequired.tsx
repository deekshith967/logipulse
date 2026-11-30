import { PlugZap, TerminalSquare } from 'lucide-react';
import { Link, useLocation, useMatches } from 'react-router';
import { Alert } from '../components/ui/Alert.tsx';
import { Card } from '../components/ui/Card.tsx';
import { PageHeader } from '../components/ui/PageHeader.tsx';
import { useDocumentTitle } from '../lib/useDocumentTitle.ts';
import { useApiConnection } from './connection.ts';
import type { ConnectRedirectState, PageHandle } from './RequireApiKey.tsx';

/** The backend's one-time command that creates a tenant and prints its first key (see the README). */
const BOOTSTRAP_COMMAND = '.\\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=bootstrap" "-Dspring-boot.run.arguments=--tenant-name=Acme --key-label=initial"';

function usePageHandle(): PageHandle | undefined {
  const matches = useMatches();
  // The deepest route that names its page (an exception's drawer belongs to the Exceptions page).
  return matches.map((match) => match.handle as PageHandle | undefined).filter((handle) => handle?.title).at(-1);
}

/**
 * Shown in place of a page that needs an API key while none is connected. It sends no API request; it explains why
 * and links to the API configuration page, which comes back to this address after connecting.
 */
export function ConnectionRequired() {
  const handle = usePageHandle();
  const title = handle?.title ?? 'LogiPulse';
  const { pathname, search } = useLocation();
  const { disconnectReason } = useApiConnection();
  useDocumentTitle(title);
  const returnHere: ConnectRedirectState = { from: { pathname, search } };

  return (
    <div className="flex flex-col gap-6">
      <PageHeader title={title} description="Connect an API key to see this page." />
      {disconnectReason === 'rejected' && (
        <Alert tone="warning" title="Disconnected">
          The API rejected the stored key (it may have been revoked). Connect again with a valid key.
        </Alert>
      )}
      {disconnectReason === 'revoked-own-key' && (
        <Alert tone="info" title="Disconnected">
          You revoked the key this browser was using, so it no longer works here. Connect with another active key.
        </Alert>
      )}
      <Card aria-label="Connection required">
        <div className="flex flex-col items-center gap-3 px-4 py-8 text-center">
          <PlugZap aria-hidden="true" className="size-8 text-slate-400" />
          <h2 className="text-base font-semibold text-slate-900">Connect an API key to view {title}</h2>
          <p className="max-w-md text-sm text-slate-500">
            This page shows your tenant's data from the LogiPulse API, and every API request needs a tenant API key.
            Nothing is requested until you connect.
          </p>
          <Link
            to="/settings/connection"
            state={returnHere}
            className="mt-2 inline-flex items-center justify-center gap-2 rounded-md bg-blue-600 px-3.5 py-2 text-sm font-medium text-white hover:bg-blue-700 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-blue-600 motion-safe:transition-colors"
          >
            Go to API configuration
          </Link>
        </div>
      </Card>
      {handle?.firstKeyHelp && <FirstKeyHelp />}
    </div>
  );
}

function FirstKeyHelp() {
  return (
    <Card
      title={<span className="flex items-center gap-2"><TerminalSquare aria-hidden="true" className="size-4 text-slate-500" />No API key yet?</span>}
      aria-label="No API key yet?"
    >
      <div className="flex flex-col gap-3 text-sm text-slate-600">
        <p>
          A tenant's first key cannot be created on this page: managing keys through the API needs an active key
          already. Create the tenant and its first key with the backend's one-time bootstrap command, run from the
          project folder. It prints the key once.
        </p>
        <pre className="overflow-x-auto rounded-md bg-slate-900 p-3 font-mono text-xs text-slate-100"><code>{BOOTSTRAP_COMMAND}</code></pre>
        <p>Connect with that key on the API configuration page, then create further keys here (for example one per client).</p>
      </div>
    </Card>
  );
}
