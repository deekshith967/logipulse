import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Eye, EyeOff, KeyRound, PlugZap, RefreshCw, ShieldCheck, Unplug } from 'lucide-react';
import { useId, useState, type FormEvent } from 'react';
import { useLocation, useNavigate } from 'react-router';
import { ApiError, describeError } from '../../api/errors.ts';
import { queryKeys } from '../../api/queryKeys.ts';
import { getHealth, getTenant } from '../../api/tenant.ts';
import { useApiConnection } from '../../auth/connection.ts';
import { isWellFormedApiKey } from '../../auth/keyStore.ts';
import type { ConnectRedirectState } from '../../auth/RequireApiKey.tsx';
import { Alert } from '../../components/ui/Alert.tsx';
import { Button } from '../../components/ui/Button.tsx';
import { Card } from '../../components/ui/Card.tsx';
import { PageHeader } from '../../components/ui/PageHeader.tsx';
import { formatDateTime, formatUtc } from '../../lib/format.ts';
import { useDocumentTitle } from '../../lib/useDocumentTitle.ts';

const FORMAT_HINT = 'API keys look like lp_ followed by 8 hex characters, an underscore and 43 more characters (55 in total).';

/** API configuration: backend status, connecting with an API key, and the connected tenant. */
export function ConnectionPage() {
  useDocumentTitle('API configuration');
  return (
    <div className="mx-auto flex w-full max-w-3xl flex-col gap-6">
      <PageHeader title="API configuration" description="Connect the dashboard to the LogiPulse API with a tenant API key." />
      <BackendStatusCard />
      <ApiKeyCard />
      <SecurityNote />
    </div>
  );
}

function BackendStatusCard() {
  const { client } = useApiConnection();
  const health = useQuery({
    queryKey: queryKeys.health,
    queryFn: ({ signal }) => getHealth(client, { signal }),
    retry: false,
    staleTime: 15_000,
  });

  let tone = 'bg-slate-300';
  let label = 'Checking…';
  if (health.isSuccess) {
    const up = health.data.status === 'UP';
    tone = up ? 'bg-green-500' : 'bg-amber-500';
    label = up ? 'Online' : `Status: ${health.data.status}`;
  }
  else if (health.isError) {
    tone = 'bg-red-500';
    label = 'Unreachable';
  }

  return (
    <Card
      title="Backend"
      description="The API is reached on this page's origin through the development or reverse proxy."
      actions={(
        <Button variant="secondary" onClick={() => void health.refetch()} disabled={health.isFetching}>
          <RefreshCw aria-hidden="true" className="size-4" />
          Check again
        </Button>
      )}
    >
      <p className="flex items-center gap-2 text-sm" role="status" aria-live="polite">
        <span aria-hidden="true" className={`size-2.5 rounded-full ${tone}`} />
        <span className="font-medium text-slate-900">{label}</span>
      </p>
      {health.isError && <p className="mt-2 text-sm text-slate-500">{describeError(health.error)}</p>}
    </Card>
  );
}

function ApiKeyCard() {
  const { isConnected, disconnectReason } = useApiConnection();
  return (
    <Card title="API key" description="Requests carry the key only in the X-API-Key header.">
      <div className="flex flex-col gap-4">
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
        {isConnected ? <ConnectedTenant /> : <ConnectForm />}
      </div>
    </Card>
  );
}

function ConnectForm() {
  const { client, connect } = useApiConnection();
  const queryClient = useQueryClient();
  const navigate = useNavigate();
  const redirect = (useLocation().state as ConnectRedirectState | null)?.from;
  const inputId = useId();
  const hintId = useId();
  const errorId = useId();
  const [value, setValue] = useState('');
  const [visible, setVisible] = useState(false);
  const [formatError, setFormatError] = useState<string | null>(null);

  const validate = useMutation({
    mutationFn: (candidate: string) => getTenant(client, { apiKey: candidate }),
    onSuccess: (tenant, candidate) => {
      connect(candidate);
      queryClient.setQueryData(queryKeys.tenant, tenant);
      setValue('');
      if (redirect) {
        // Back to the page that sent the user here (path and query only).
        void navigate(`${redirect.pathname}${redirect.search}`, { replace: true });
      }
    },
  });

  function onSubmit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const candidate = value.trim();
    if (!isWellFormedApiKey(candidate)) {
      setFormatError(FORMAT_HINT);
      return;
    }
    setFormatError(null);
    validate.mutate(candidate);
  }

  const requestError = validate.error instanceof ApiError && validate.error.isUnauthorized
    ? 'This API key was not accepted. It may be revoked, unknown or mistyped.'
    : validate.isError ? describeError(validate.error) : null;
  const error = formatError ?? requestError;

  return (
    <form onSubmit={onSubmit} className="flex flex-col gap-3" noValidate>
      <label htmlFor={inputId} className="text-sm font-medium text-slate-700">API key</label>
      <div className="flex gap-2">
        <div className="relative flex-1">
          <KeyRound aria-hidden="true" className="pointer-events-none absolute top-1/2 left-3 size-4 -translate-y-1/2 text-slate-400" />
          <input
            id={inputId}
            name="apiKey"
            type={visible ? 'text' : 'password'}
            value={value}
            onChange={(event) => {
              setValue(event.target.value);
              setFormatError(null);
              validate.reset();
            }}
            autoComplete="off"
            autoCapitalize="none"
            autoCorrect="off"
            spellCheck={false}
            placeholder="lp_xxxxxxxx_…"
            aria-invalid={error ? true : undefined}
            aria-describedby={error ? `${hintId} ${errorId}` : hintId}
            className="w-full rounded-md border border-slate-300 py-2 pr-10 pl-9 font-mono text-sm text-slate-900 placeholder:text-slate-400 focus:border-blue-500 focus:ring-2 focus:ring-blue-500/20 focus:outline-none aria-invalid:border-red-400"
          />
          <button
            type="button"
            onClick={() => setVisible((v) => !v)}
            aria-label={visible ? 'Hide API key' : 'Show API key'}
            aria-pressed={visible}
            className="absolute top-1/2 right-2 -translate-y-1/2 rounded p-1 text-slate-500 hover:text-slate-700 focus-visible:outline-2 focus-visible:outline-blue-600"
          >
            {visible ? <EyeOff aria-hidden="true" className="size-4" /> : <Eye aria-hidden="true" className="size-4" />}
          </button>
        </div>
        <Button type="submit" disabled={validate.isPending || value.trim() === ''}>
          <PlugZap aria-hidden="true" className="size-4" />
          {validate.isPending ? 'Connecting…' : 'Connect'}
        </Button>
      </div>
      <p id={hintId} className="text-xs text-slate-500">
        The key is checked against the API before it is saved, and kept only for this browser tab.
      </p>
      {error && <p id={errorId} role="alert" className="text-sm text-red-700">{error}</p>}
    </form>
  );
}

function ConnectedTenant() {
  const { client, keyPrefix, disconnect } = useApiConnection();
  const tenant = useQuery({
    queryKey: queryKeys.tenant,
    queryFn: ({ signal }) => getTenant(client, { signal }),
    staleTime: 5 * 60_000,
  });

  return (
    <div className="flex flex-col gap-4">
      {tenant.isPending && <p className="text-sm text-slate-500">Loading tenant…</p>}
      {tenant.isError && (
        <Alert tone="error" title="Could not load the tenant">
          {describeError(tenant.error)}
        </Alert>
      )}
      {tenant.isSuccess && (
        <dl className="grid grid-cols-1 gap-x-6 gap-y-3 text-sm sm:grid-cols-[max-content_1fr]">
          <dt className="text-slate-500">Tenant</dt>
          <dd className="font-medium text-slate-900">{tenant.data.name}</dd>
          <dt className="text-slate-500">Tenant ID</dt>
          <dd className="font-mono text-slate-700">{tenant.data.id}</dd>
          <dt className="text-slate-500">Created</dt>
          <dd className="text-slate-700" title={formatUtc(tenant.data.createdAt)}>{formatDateTime(tenant.data.createdAt)}</dd>
          <dt className="text-slate-500">API key</dt>
          <dd className="font-mono text-slate-700">{keyPrefix}_…</dd>
        </dl>
      )}
      <div>
        <Button variant="danger" onClick={() => disconnect()}>
          <Unplug aria-hidden="true" className="size-4" />
          Disconnect
        </Button>
      </div>
    </div>
  );
}

function SecurityNote() {
  return (
    <Card title={<span className="flex items-center gap-2"><ShieldCheck aria-hidden="true" className="size-4 text-slate-500" />How the key is handled</span>}>
      <ul className="list-disc space-y-1 pl-5 text-sm text-slate-600">
        <li>Sent only in the <code className="font-mono">X-API-Key</code> header: never in a URL and never logged.</li>
        <li>Kept in memory and in this tab's session storage; closing the tab or disconnecting removes it.</li>
        <li>Anyone who can run scripts on this page could read it, so use a key you can revoke, and revoke it when you are done.</li>
      </ul>
    </Card>
  );
}
